package org.tavall.event;

import org.tavall.enums.EventScope;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable canonical envelope describing a single dispatched event occurrence.
 * Carries correlation identifiers, scope, versioning, replayability, and metadata.
 */
public record EventEnvelope(
        String eventId,
        String traceId,
        int eventVersion,
        EventScope scope,
        String scopeId,
        String eventType,
        Instant occurredAt,
        boolean replayable,
        Map<String, Object> metadata
) {

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId cannot be null");
        Objects.requireNonNull(traceId, "traceId cannot be null");
        Objects.requireNonNull(eventType, "eventType cannot be null");
        Objects.requireNonNull(occurredAt, "occurredAt cannot be null");
        if (scope == null) {
            scope = EventScope.SYSTEM;
        }
        metadata = metadata == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
