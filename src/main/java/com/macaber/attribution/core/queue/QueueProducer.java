package com.macaber.attribution.core.queue;

import com.macaber.attribution.dto.AttributionJobData;

/**
 * Enqueues attribution jobs durably.
 *
 * Implementations persist an outbox row in MySQL and then nudge workers via
 * Redis; the database row, not the Redis message, is what guarantees
 * delivery.
 */
public interface QueueProducer {

    /**
     * Persist and enqueue a job. The idempotency key is derived from the
     * job data when present, so safe retries do not create duplicate jobs.
     */
    void addJob(AttributionJobData jobData);

    /** Best-effort wakeup for idle workers after an outbox row commits. */
    default void signalWakeup() {
    }
}
