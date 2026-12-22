package org.tavall.event;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tavall.enums.EventDomain;
import org.tavall.enums.EventScope;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EventEnvelopeObservabilityTest {

    private EventRouter router;

    @BeforeEach
    void setUp() {
        router = new EventRouter();
    }

    @AfterEach
    void tearDown() {
        router.close();
    }

    record OrderPayload(String orderId) {}

    record InnerPayload(String id) {}

    static class InnerEvent extends TavallEvent<InnerPayload> {
        InnerEvent(IEventRouter router) {
            super(InnerPayload.class, EventSettings.defaultSettings(), router);
        }
    }

    static class OrderEvent extends TavallEvent<OrderPayload> {
        OrderEvent(IEventRouter router) {
            super(OrderPayload.class, EventSettings.builder()
                    .domain(EventDomain.CORE)
                    .build(), router);
        }
    }

    static class NonReplayableEvent extends TavallEvent<OrderPayload> {
        NonReplayableEvent(IEventRouter router) {
            super(OrderPayload.class, EventSettings.builder()
                    .replayable(false)
                    .build(), router);
        }
    }

    static class AsyncSlowEvent extends TavallEvent<OrderPayload> {
        AsyncSlowEvent(IEventRouter router, Duration timeout) {
            super(OrderPayload.class, EventSettings.builder()
                    .async(true)
                    .timeout(timeout)
                    .build(), router);
        }
    }

    @Test
    void testEventScopeEnumContainsCanonicalValues() {
        assertEquals(List.of("ACCOUNT", "ORGANIZATION", "THREAD", "TASK", "MODULE", "SYSTEM"),
                List.of(EventScope.values()).stream().map(Enum::name).toList());
    }

    @Test
    void testEventContextDefaultsAndEnvelopeAccessors() {
        EventContext context = new EventContext(true);

        assertNotNull(context.getTraceId());
        assertDoesNotThrow(() -> UUID.fromString(context.getTraceId()));
        assertEquals(1, context.getEventVersion());
        assertEquals(EventScope.SYSTEM, context.getScope());
        assertNull(context.getScopeId());
        assertTrue(context.isReplayable());

        EventEnvelope envelope = context.getEnvelope();
        assertEquals(context.getEventId(), envelope.eventId());
        assertEquals(context.getTraceId(), envelope.traceId());
        assertEquals(1, envelope.eventVersion());
        assertEquals(EventScope.SYSTEM, envelope.scope());
        assertEquals(context.getCreatedAt(), envelope.occurredAt());
        assertTrue(envelope.replayable());
        assertTrue(envelope.metadata().isEmpty());

        context.setScope(EventScope.ACCOUNT).setScopeId("acct-1").setAttribute("key", "value");
        EventEnvelope updated = context.getEnvelope();
        assertEquals(EventScope.ACCOUNT, updated.scope());
        assertEquals("acct-1", updated.scopeId());
        assertEquals("value", updated.metadata().get("key"));
        assertEquals(context.getEventId(), updated.eventId(), "eventId must remain stable across envelope snapshots");
    }

    @Test
    void testExplicitCorrelationMetadataConstructor() {
        EventContext context = new EventContext(false, "trace-123", 3, EventScope.ORGANIZATION, "org-9");

        assertEquals("trace-123", context.getTraceId());
        assertEquals(3, context.getEventVersion());
        assertEquals(EventScope.ORGANIZATION, context.getScope());
        assertEquals("org-9", context.getScopeId());
        assertTrue(context.isReplayable());
        assertThrows(UnsupportedOperationException.class, context::cancel);

        EventContext normalized = new EventContext(true, null, 0, null, null);
        assertNotNull(normalized.getTraceId());
        assertEquals(1, normalized.getEventVersion());
        assertEquals(EventScope.SYSTEM, normalized.getScope());
    }

    @Test
    void testEventEnvelopeMetadataIsImmutable() {
        List<String> mutable = new ArrayList<>(List.of("a"));
        EventEnvelope envelope = new EventEnvelope(
                "e1", "t1", 1, null, null, "type",
                java.time.Instant.now(), true, java.util.Map.of("k", mutable)
        );
        assertEquals(EventScope.SYSTEM, envelope.scope());
        assertThrows(UnsupportedOperationException.class, () -> envelope.metadata().put("x", "y"));
    }

    @Test
    void testTracePropagatesAcrossNestedEventDispatches() {
        OrderEvent outer = new OrderEvent(router);
        InnerEvent inner = new InnerEvent(router);
        AtomicReference<String> outerTrace = new AtomicReference<>();
        AtomicReference<String> innerTrace = new AtomicReference<>();

        outer.subscribe((payload, context) -> {
            outerTrace.set(context.getTraceId());
            inner.fire(new InnerPayload("inner"));
        });
        inner.subscribe((payload, context) -> innerTrace.set(context.getTraceId()));

        outer.fire(new OrderPayload("outer"));

        assertNotNull(outerTrace.get());
        assertEquals(outerTrace.get(), innerTrace.get(), "Nested dispatch must inherit correlation traceId");
        assertEquals(2, router.replayByTrace(outerTrace.get()).size());
    }

    @Test
    void testReplayByTraceAndScope() {
        EventRouter scopedRouter = new EventRouter(2);
        try {
            OrderEvent event = new OrderEvent(scopedRouter);
            List<String> captured = new CopyOnWriteArrayList<>();
            event.subscribe((payload, context) -> {
                if ("scoped".equals(payload.orderId())) {
                    context.setScope(EventScope.ACCOUNT).setScopeId("acct-42");
                }
                context.setAttribute("orderId", payload.orderId());
                captured.add(context.getTraceId());
            });

            event.fire(new OrderPayload("one"));
            event.fire(new OrderPayload("scoped"));
            event.fire(new OrderPayload("three"));

            // Capacity 2: first envelope evicted
            assertTrue(scopedRouter.replayByTrace(captured.get(0)).isEmpty());
            List<EventEnvelope> second = scopedRouter.replayByTrace(captured.get(1));
            assertEquals(1, second.size());
            assertEquals("scoped", second.get(0).metadata().get("orderId"));
            assertEquals(EventScope.ACCOUNT, second.get(0).scope());
            assertEquals(OrderPayload.class.getName(), second.get(0).eventType());

            List<EventEnvelope> byScope = scopedRouter.replayByScope(EventScope.ACCOUNT, "acct-42", 10);
            assertEquals(1, byScope.size());
            assertEquals(second.get(0).eventId(), byScope.get(0).eventId());
            assertTrue(scopedRouter.replayByScope(EventScope.ACCOUNT, "other", 10).isEmpty());
            assertTrue(scopedRouter.replayByScope(EventScope.SYSTEM, null, 0).isEmpty());
            assertEquals(1, scopedRouter.replayByScope(EventScope.SYSTEM, null, 1).size());
            assertTrue(scopedRouter.replayByTrace(null).isEmpty());
        } finally {
            scopedRouter.close();
        }
    }

    @Test
    void testNonReplayableEventIsNotLoggedButStillObserved() {
        EventRouter custom = new EventRouter(10);
        try {
            NonReplayableEvent event = new NonReplayableEvent(custom);
            List<EventEnvelope> observed = new CopyOnWriteArrayList<>();
            custom.registerObserver(this, (envelope, durationNanos, error) -> observed.add(envelope));

            event.fire(new OrderPayload("ephemeral"));

            assertEquals(1, observed.size());
            assertFalse(observed.get(0).replayable());
            assertTrue(custom.replayByTrace(observed.get(0).traceId()).isEmpty());
        } finally {
            custom.close();
        }
    }

    @Test
    void testObserverNotifiedWithEnvelopeDurationAndError() {
        OrderEvent event = new OrderEvent(router);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<EventEnvelope> successEnvelope = new AtomicReference<>();
        AtomicReference<Throwable> successError = new AtomicReference<>();
        AtomicReference<Throwable> failureError = new AtomicReference<>();
        AtomicReference<Long> duration = new AtomicReference<>();

        router.registerObserver(this, (envelope, durationNanos, error) -> {
            calls.incrementAndGet();
            if (error == null) {
                successEnvelope.set(envelope);
                successError.set(null);
                duration.set(durationNanos);
            } else {
                failureError.set(error);
            }
        });
        router.registerObserver(this, (envelope, durationNanos, error) -> {
            throw new IllegalStateException("observer failure must be isolated");
        });

        event.subscribe((payload, context) -> context.setAttribute("ok", true));
        event.fire(new OrderPayload("success"));

        assertEquals(1, calls.get());
        assertNotNull(successEnvelope.get());
        assertEquals(OrderPayload.class.getName(), successEnvelope.get().eventType());
        assertEquals(Boolean.TRUE, successEnvelope.get().metadata().get("ok"));
        assertNull(successError.get());
        assertTrue(duration.get() >= 0);

        event.subscribe((payload, context) -> {
            throw new RuntimeException("boom");
        });
        assertThrows(EventDispatchException.class, () -> event.fire(new OrderPayload("fail")));

        assertEquals(2, calls.get());
        assertInstanceOf(EventDispatchException.class, failureError.get());
        assertEquals("boom", failureError.get().getCause().getMessage());
    }

    @Test
    void testUnregisterAllCleansUpObserversOnModuleReload() {
        OrderEvent event = new OrderEvent(router);
        Object moduleA = new Object();
        Object moduleB = new Object();
        AtomicInteger countA = new AtomicInteger();
        AtomicInteger countB = new AtomicInteger();

        router.registerObserver(moduleA, (envelope, durationNanos, error) -> countA.incrementAndGet());
        router.registerObserver(moduleB, (envelope, durationNanos, error) -> countB.incrementAndGet());
        event.subscribe(moduleA, (payload, context) -> {});

        event.fire(new OrderPayload("first"));
        assertEquals(1, countA.get());
        assertEquals(1, countB.get());

        router.unregisterAll(moduleA);

        event.fire(new OrderPayload("second"));
        assertEquals(1, countA.get(), "Unloaded module observer must not be invoked");
        assertEquals(2, countB.get(), "Other module observers must stay active");
    }

    @Test
    void testAsyncTimeoutEnforcedWhenConfigured() {
        var executor = Executors.newSingleThreadExecutor();
        EventRouter timedRouter = new EventRouter(executor, 10);
        try {
            AsyncSlowEvent event = new AsyncSlowEvent(timedRouter, Duration.ofMillis(50));
            event.subscribe((payload, context) -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            CompletableFuture<Void> future = event.fireAsync(new OrderPayload("slow"));
            CompletionException ex = assertThrows(CompletionException.class, future::join);
            assertInstanceOf(TimeoutException.class, ex.getCause());
        } finally {
            timedRouter.close();
            executor.shutdownNow();
        }
    }

    @Test
    void testAsyncDispatchCompletesWithinTimeout() {
        var executor = Executors.newSingleThreadExecutor();
        EventRouter timedRouter = new EventRouter(executor, 10);
        try {
            AsyncSlowEvent event = new AsyncSlowEvent(timedRouter, Duration.ofSeconds(5));
            List<String> seen = new CopyOnWriteArrayList<>();
            event.subscribe((payload, context) -> seen.add(payload.orderId()));

            event.fire(new OrderPayload("fast"));

            assertEquals(List.of("fast"), seen);
            assertEquals(1, timedRouter.replayByScope(EventScope.SYSTEM, null, 10).size());
        } finally {
            timedRouter.close();
            executor.shutdownNow();
        }
    }
}
