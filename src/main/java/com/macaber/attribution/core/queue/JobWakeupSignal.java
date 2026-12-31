package com.macaber.attribution.core.queue;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBlockingDeque;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Redis wakeup signal for the DB-backed job queue.
 *
 * Redis no longer carries job payloads and is not on the delivery path:
 * jobs live in {@code attribution_jobs} (transactional outbox) and workers
 * claim them from MySQL. This deque only nudges idle workers to poll the
 * database immediately instead of waiting for their next poll tick, so a
 * Redis outage degrades latency, never correctness.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JobWakeupSignal {

    static final String WAKEUP_QUEUE = "attribution-job-wakeup";
    /** Pre-outbox queue that carried serialized job payloads; drained for migration. */
    static final String LEGACY_QUEUE = "attribution-queue";

    private final RedissonClient redissonClient;

    /** Best-effort nudge. Never throws: DB polling is the fallback. */
    public void signal() {
        try {
            RBlockingDeque<String> deque = redissonClient.getBlockingDeque(WAKEUP_QUEUE);
            deque.offer("wake");
        } catch (Exception e) {
            log.warn("[Queue] Wakeup signal failed (workers will poll DB): {}", e.getMessage());
        }
    }

    /** Wait up to {@code timeout} for a nudge. Returns false on timeout/Redis error. */
    public boolean awaitSignal(long timeout, TimeUnit unit) {
        try {
            RBlockingDeque<String> deque = redissonClient.getBlockingDeque(WAKEUP_QUEUE);
            return deque.poll(timeout, unit) != null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            // Redis unavailable: fall back to timed DB polling.
            try {
                Thread.sleep(Math.min(unit.toMillis(timeout), 1000L));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /**
     * Poll one legacy serialized job left in the pre-outbox Redis queue, or
     * null. Used once during migration so in-flight jobs are converted to
     * durable outbox rows instead of being lost on deploy.
     */
    public com.macaber.attribution.dto.AttributionJobData pollLegacyJob() {
        try {
            RBlockingDeque<com.macaber.attribution.dto.AttributionJobData> deque =
                    redissonClient.getBlockingDeque(LEGACY_QUEUE);
            return deque.poll();
        } catch (Exception e) {
            log.warn("[Queue] Legacy queue drain failed: {}", e.getMessage());
            return null;
        }
    }
}
