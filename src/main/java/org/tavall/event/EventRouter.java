package org.tavall.event;

import org.tavall.enums.EventPriority;
import org.tavall.enums.EventScope;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Canonical runtime routing and dispatch implementation for Tavall events.
 * Manages thread-safe subscription registries, priority ordering, cancellation semantics,
 * leak-free lifecycle unloading, bounded replay logging, and observability hooks.
 */
public class EventRouter implements IEventRouter, AutoCloseable {

    public static final int DEFAULT_REPLAY_CAPACITY = 1_000;

    private static final EventRouter DEFAULT_INSTANCE = new EventRouter();

    private final ConcurrentMap<Class<?>, List<DefaultEventSubscription<?>>> subscriptions = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<ObserverRegistration> observers = new CopyOnWriteArrayList<>();
    private final BoundedReplayLog replayLog;
    private final ThreadLocal<String> currentTraceId = new ThreadLocal<>();
    private final ExecutorService executorService;
    private final boolean ownedExecutor;

    public EventRouter() {
        this(ForkJoinPool.commonPool(), false, DEFAULT_REPLAY_CAPACITY);
    }

    public EventRouter(int replayCapacity) {
        this(ForkJoinPool.commonPool(), false, replayCapacity);
    }

    public EventRouter(ExecutorService executorService) {
        this(executorService, true, DEFAULT_REPLAY_CAPACITY);
    }

    public EventRouter(ExecutorService executorService, int replayCapacity) {
        this(executorService, true, replayCapacity);
    }

    private EventRouter(ExecutorService executorService, boolean ownedExecutor, int replayCapacity) {
        this.executorService = Objects.requireNonNull(executorService, "executorService cannot be null");
        this.ownedExecutor = ownedExecutor;
        this.replayLog = new BoundedReplayLog(replayCapacity);
    }

    public static EventRouter getDefault() {
        return DEFAULT_INSTANCE;
    }

    @Override
    public <E> EventSubscription<E> register(TavallEvent<E> eventDefinition, EventHandler<E> handler) {
        return register(eventDefinition, null, eventDefinition.getSettings().getPriority(), handler);
    }

    @Override
    public <E> EventSubscription<E> register(TavallEvent<E> eventDefinition, Object owner, EventHandler<E> handler) {
        return register(eventDefinition, owner, eventDefinition.getSettings().getPriority(), handler);
    }

    @Override
    public <E> EventSubscription<E> register(TavallEvent<E> eventDefinition, Object owner, EventPriority priority, EventHandler<E> handler) {
        Objects.requireNonNull(eventDefinition, "eventDefinition cannot be null");
        Objects.requireNonNull(priority, "priority cannot be null");
        Objects.requireNonNull(handler, "handler cannot be null");

        DefaultEventSubscription<E> subscription = new DefaultEventSubscription<>(
                this,
                eventDefinition.getPayloadType(),
                owner,
                priority,
                handler
        );

        subscriptions.compute(eventDefinition.getPayloadType(), (key, existing) -> {
            List<DefaultEventSubscription<?>> list = existing == null ? new CopyOnWriteArrayList<>() : existing;
            list.add(subscription);
            return list;
        });

        return subscription;
    }

    @Override
    public void registerObserver(Object owner, EventObserver observer) {
        Objects.requireNonNull(owner, "owner cannot be null");
        Objects.requireNonNull(observer, "observer cannot be null");
        observers.add(new ObserverRegistration(owner, observer));
    }

    @Override
    public <E> void dispatch(TavallEvent<E> eventDefinition, E payload) {
        Objects.requireNonNull(eventDefinition, "eventDefinition cannot be null");
        Objects.requireNonNull(payload, "payload cannot be null");

        if (eventDefinition.getSettings().isAsync()) {
            dispatchAsync(eventDefinition, payload).join();
            return;
        }

        executeDispatch(eventDefinition, payload);
    }

    @Override
    public <E> CompletableFuture<Void> dispatchAsync(TavallEvent<E> eventDefinition, E payload) {
        Objects.requireNonNull(eventDefinition, "eventDefinition cannot be null");
        Objects.requireNonNull(payload, "payload cannot be null");

        CompletableFuture<Void> future = CompletableFuture.runAsync(
                () -> executeDispatch(eventDefinition, payload),
                executorService
        );
        Duration timeout = eventDefinition.getSettings().getTimeout();
        if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
            future = future.orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS);
        }
        return future;
    }

    @SuppressWarnings("unchecked")
    private <E> void executeDispatch(TavallEvent<E> eventDefinition, E payload) {
        String inheritedTrace = currentTraceId.get();
        boolean ownsTrace = inheritedTrace == null;
        String traceId = ownsTrace ? UUID.randomUUID().toString() : inheritedTrace;
        if (ownsTrace) {
            currentTraceId.set(traceId);
        }

        try {
            EventSettings settings = eventDefinition.getSettings();
            EventContext context = new EventContext(settings.isCancellable(), traceId, 1, EventScope.SYSTEM, null);
            context.setEventType(eventDefinition.getPayloadType().getName());
            context.setReplayable(settings.isReplayable());

            long startNanos = System.nanoTime();
            Throwable error = null;
            try {
                eventDefinition.beforeDispatch(payload, context);
                invokeHandlers(eventDefinition, payload, context);
                eventDefinition.afterDispatch(payload, context);
            } catch (Throwable t) {
                error = t;
                throw t;
            } finally {
                EventEnvelope envelope = context.getEnvelope();
                if (envelope.replayable()) {
                    replayLog.add(envelope);
                }
                notifyObservers(envelope, System.nanoTime() - startNanos, error);
            }
        } finally {
            if (ownsTrace) {
                currentTraceId.remove();
            } else {
                currentTraceId.set(inheritedTrace);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <E> void invokeHandlers(TavallEvent<E> eventDefinition, E payload, EventContext context) {
        List<DefaultEventSubscription<?>> rawList = subscriptions.get(eventDefinition.getPayloadType());
        if (rawList == null || rawList.isEmpty()) {
            return;
        }

        List<DefaultEventSubscription<E>> sorted = new ArrayList<>();
        for (DefaultEventSubscription<?> sub : rawList) {
            if (sub.isActive()) {
                sorted.add((DefaultEventSubscription<E>) sub);
            }
        }

        // Sort descending by priority level (CRITICAL 15 first down to LOW 0)
        sorted.sort((a, b) -> Integer.compare(b.getPriority().getLevel(), a.getPriority().getLevel()));

        for (DefaultEventSubscription<E> sub : sorted) {
            if (!sub.isActive()) {
                continue;
            }
            if (context.isCancelled()) {
                break;
            }
            try {
                sub.handler.handle(payload, context);
            } catch (Exception ex) {
                throw new EventDispatchException(
                        eventDefinition.getPayloadType(),
                        "Handler execution failed for event: " + eventDefinition.getPayloadType().getName(),
                        ex
                );
            }
        }
    }

    private void notifyObservers(EventEnvelope envelope, long durationNanos, Throwable error) {
        for (ObserverRegistration registration : observers) {
            try {
                registration.observer().onDispatched(envelope, durationNanos, error);
            } catch (Throwable ignored) {
                // Observability must never break event dispatch.
            }
        }
    }

    @Override
    public List<EventEnvelope> replayByTrace(String traceId) {
        if (traceId == null) {
            return List.of();
        }
        return replayLog.byTrace(traceId);
    }

    @Override
    public List<EventEnvelope> replayByScope(EventScope scope, String scopeId, int limit) {
        if (scope == null || limit <= 0) {
            return List.of();
        }
        return replayLog.byScope(scope, scopeId, limit);
    }

    @Override
    public void unregister(EventSubscription<?> subscription) {
        if (subscription instanceof DefaultEventSubscription<?> defSub) {
            defSub.deactivate();
            List<DefaultEventSubscription<?>> list = subscriptions.get(defSub.getPayloadType());
            if (list != null) {
                list.remove(defSub);
                if (list.isEmpty()) {
                    subscriptions.remove(defSub.getPayloadType(), list);
                }
            }
        }
    }

    @Override
    public void unregisterAll(Object owner) {
        if (owner == null) return;
        for (List<DefaultEventSubscription<?>> list : subscriptions.values()) {
            list.removeIf(sub -> {
                if (owner.equals(sub.getOwner())) {
                    sub.deactivate();
                    return true;
                }
                return false;
            });
        }
        subscriptions.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        observers.removeIf(registration -> owner.equals(registration.owner()));
    }

    @Override
    public void reset() {
        for (List<DefaultEventSubscription<?>> list : subscriptions.values()) {
            for (DefaultEventSubscription<?> sub : list) {
                sub.deactivate();
            }
            list.clear();
        }
        subscriptions.clear();
        observers.clear();
    }

    @Override
    public int subscriptionCount() {
        int count = 0;
        for (List<DefaultEventSubscription<?>> list : subscriptions.values()) {
            count += list.size();
        }
        return count;
    }

    @Override
    public int subscriptionCount(Class<?> payloadType) {
        List<DefaultEventSubscription<?>> list = subscriptions.get(payloadType);
        return list == null ? 0 : list.size();
    }

    @Override
    public void close() {
        reset();
        if (ownedExecutor && !executorService.isShutdown()) {
            executorService.shutdown();
        }
    }

    private record ObserverRegistration(Object owner, EventObserver observer) {}

    private static final class BoundedReplayLog {
        private final int capacity;
        private final Deque<EventEnvelope> entries = new ArrayDeque<>();

        private BoundedReplayLog(int capacity) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("replayCapacity must be positive");
            }
            this.capacity = capacity;
        }

        synchronized void add(EventEnvelope envelope) {
            if (entries.size() >= capacity) {
                entries.removeFirst();
            }
            entries.addLast(envelope);
        }

        synchronized List<EventEnvelope> byTrace(String traceId) {
            List<EventEnvelope> result = new ArrayList<>();
            for (EventEnvelope envelope : entries) {
                if (traceId.equals(envelope.traceId())) {
                    result.add(envelope);
                }
            }
            return Collections.unmodifiableList(result);
        }

        synchronized List<EventEnvelope> byScope(EventScope scope, String scopeId, int limit) {
            List<EventEnvelope> result = new ArrayList<>();
            for (EventEnvelope envelope : entries) {
                if (result.size() >= limit) {
                    break;
                }
                if (envelope.scope() == scope && Objects.equals(envelope.scopeId(), scopeId)) {
                    result.add(envelope);
                }
            }
            return Collections.unmodifiableList(result);
        }
    }

    private static final class DefaultEventSubscription<E> implements EventSubscription<E> {
        private final EventRouter router;
        private final Class<E> payloadType;
        private final Object owner;
        private final EventPriority priority;
        private final EventHandler<E> handler;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private DefaultEventSubscription(
                EventRouter router,
                Class<E> payloadType,
                Object owner,
                EventPriority priority,
                EventHandler<E> handler
        ) {
            this.router = router;
            this.payloadType = payloadType;
            this.owner = owner;
            this.priority = priority;
            this.handler = handler;
        }

        @Override
        public Class<E> getPayloadType() {
            return payloadType;
        }

        @Override
        public EventPriority getPriority() {
            return priority;
        }

        @Override
        public Object getOwner() {
            return owner;
        }

        @Override
        public boolean isActive() {
            return active.get();
        }

        @Override
        public void unsubscribe() {
            router.unregister(this);
        }

        void deactivate() {
            active.set(false);
        }
    }
}
