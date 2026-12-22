package org.tavall.event;

/**
 * Observability hook invoked after each event dispatch completes (successfully or exceptionally).
 * Observer failures are isolated and never affect dispatch results.
 */
@FunctionalInterface
public interface EventObserver {

    /**
     * Called once per dispatch after handlers and lifecycle hooks have completed.
     *
     * @param envelope      the canonical envelope of the dispatched event
     * @param durationNanos total dispatch duration in nanoseconds
     * @param error         the dispatch failure, or {@code null} when dispatch succeeded
     */
    void onDispatched(EventEnvelope envelope, long durationNanos, Throwable error);
}
