package org.tavall.event;

import org.tavall.enums.EventScope;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Execution context for a specific event dispatch invocation.
 * Carries dispatch metadata, correlation identifiers, scope, cancellation state,
 * and dynamic pipeline attributes.
 */
public final class EventContext {

    private final String eventId = UUID.randomUUID().toString();
    private final Instant createdAt = Instant.now();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final boolean cancellable;
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();

    private volatile String traceId;
    private volatile int eventVersion;
    private volatile EventScope scope;
    private volatile String scopeId;
    private volatile String eventType = "";
    private volatile boolean replayable = true;

    public EventContext(boolean cancellable) {
        this(cancellable, null, 1, EventScope.SYSTEM, null);
    }

    /**
     * Constructs an execution context with canonical correlation and scope metadata.
     * A {@code null} traceId is replaced with a freshly generated UUID, a non-positive
     * eventVersion defaults to {@code 1}, and a {@code null} scope defaults to {@link EventScope#SYSTEM}.
     */
    public EventContext(boolean cancellable, String traceId, int eventVersion, EventScope scope, String scopeId) {
        this.cancellable = cancellable;
        this.traceId = traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId;
        this.eventVersion = eventVersion <= 0 ? 1 : eventVersion;
        this.scope = scope == null ? EventScope.SYSTEM : scope;
        this.scopeId = scopeId;
    }

    public boolean isCancellable() {
        return cancellable;
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Attempts to cancel further processing of this event.
     *
     * @return true if the event was successfully cancelled, false if it was already cancelled
     * @throws UnsupportedOperationException if the event is non-cancellable
     */
    public boolean cancel() {
        if (!cancellable) {
            throw new UnsupportedOperationException("Event is marked non-cancellable by its EventSettings");
        }
        return cancelled.compareAndSet(false, true);
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getEventId() {
        return eventId;
    }

    public String getTraceId() {
        return traceId;
    }

    public EventContext setTraceId(String traceId) {
        this.traceId = traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId;
        return this;
    }

    public int getEventVersion() {
        return eventVersion;
    }

    public EventContext setEventVersion(int eventVersion) {
        this.eventVersion = eventVersion <= 0 ? 1 : eventVersion;
        return this;
    }

    public EventScope getScope() {
        return scope;
    }

    public EventContext setScope(EventScope scope) {
        this.scope = scope == null ? EventScope.SYSTEM : scope;
        return this;
    }

    public String getScopeId() {
        return scopeId;
    }

    public EventContext setScopeId(String scopeId) {
        this.scopeId = scopeId;
        return this;
    }

    public String getEventType() {
        return eventType;
    }

    EventContext setEventType(String eventType) {
        this.eventType = eventType == null ? "" : eventType;
        return this;
    }

    public boolean isReplayable() {
        return replayable;
    }

    EventContext setReplayable(boolean replayable) {
        this.replayable = replayable;
        return this;
    }

    /**
     * @return an immutable envelope snapshot reflecting the current metadata of this context
     */
    public EventEnvelope getEnvelope() {
        return new EventEnvelope(
                eventId,
                traceId,
                eventVersion,
                scope,
                scopeId,
                eventType,
                createdAt,
                replayable,
                getAttributes()
        );
    }

    public EventContext setAttribute(String key, Object value) {
        Objects.requireNonNull(key, "key cannot be null");
        if (value == null) {
            attributes.remove(key);
        } else {
            attributes.put(key, value);
        }
        return this;
    }

    @SuppressWarnings("unchecked")
    public <T> T getAttribute(String key) {
        Objects.requireNonNull(key, "key cannot be null");
        return (T) attributes.get(key);
    }

    public Map<String, Object> getAttributes() {
        return Collections.unmodifiableMap(attributes);
    }
}
