package com.macaber.attribution.service;

import com.macaber.attribution.dto.AttributionJobData;
import com.macaber.attribution.entity.AttributionJob;

import java.util.Optional;

/**
 * Durable job delivery on top of the {@code attribution_jobs} outbox table.
 *
 * Delivery semantics: at-least-once with lease-based claiming, exponential
 * backoff retries and a dead-letter terminal state. Result writes are
 * generation-guarded, so redelivery and stale jobs cannot overwrite newer
 * report data.
 */
public interface AttributionJobService {

    /**
     * Insert an outbox row for {@code jobData}. Must be called inside the
     * caller's transaction when the job has to commit atomically with the
     * report/file-detail writes (webhook ingestion); the wakeup signal is
     * sent after commit by the caller.
     *
     * @return the persisted job, or the existing job when the idempotency
     *         key was already enqueued
     */
    AttributionJob enqueue(AttributionJobData jobData, String idempotencyKey);

    /**
     * Atomically claim the next due job for {@code workerId}: pending jobs
     * whose retry time arrived, or running jobs whose lease expired.
     * Increments attempt_count and sets the lease via compare-and-swap, so
     * two workers can never claim the same job.
     */
    Optional<AttributionJob> claimNext(String workerId);

    /** Extend the lease of a job this worker still owns. */
    void extendLease(AttributionJob job, String workerId);

    /** Mark a claimed job succeeded (only if this worker still owns the lease). */
    void markSucceeded(AttributionJob job, String workerId);

    /** Mark a claimed job superseded by a newer report generation. */
    void markSuperseded(AttributionJob job, String workerId);

    /**
     * Record a failure: schedules a retry with exponential backoff while
     * attempts remain, otherwise moves the job to dead-letter and marks the
     * report failed (when it is still the current generation).
     *
     * @return true when a retry was scheduled, false when dead-lettered
     */
    boolean markFailed(AttributionJob job, String workerId, Throwable error);

    /**
     * Enqueue an explicit recalculation: locks the report row, increments
     * its generation (invalidating any in-flight older job), marks it
     * pending, supersedes older pending jobs and inserts the outbox row,
     * all in one transaction.
     *
     * @return the persisted job with its assigned generation
     */
    AttributionJob enqueueRecalculation(AttributionJobData jobData);

    /** Supersede all still-pending jobs of a report from older generations. */
    void supersedePendingJobs(Long reportId, int currentGeneration);

    /** Exponential backoff for the given (1-based) attempt, capped. */
    long backoffSeconds(int attemptCount);
}
