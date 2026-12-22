package org.tavall.enums;

/**
 * Canonical ownership scope for a dispatched Tavall event.
 * Scopes allow replay and observability queries to be narrowed to an account, organization,
 * thread, task, module, or the whole system.
 */
public enum EventScope {
    ACCOUNT,
    ORGANIZATION,
    THREAD,
    TASK,
    MODULE,
    SYSTEM
}
