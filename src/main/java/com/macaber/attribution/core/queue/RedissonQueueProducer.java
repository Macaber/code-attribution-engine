package com.macaber.attribution.core.queue;

import com.macaber.attribution.dto.AttributionJobData;
import com.macaber.attribution.service.AttributionJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Outbox-backed producer: writes the job row to MySQL (joining the caller's
 * transaction when there is one, e.g. webhook ingestion) and signals Redis
 * only after commit. If the signal is lost, workers still find the job by
 * polling the database.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RedissonQueueProducer implements QueueProducer {

    private final AttributionJobService jobService;
    private final JobWakeupSignal wakeupSignal;

    @Override
    public void addJob(AttributionJobData jobData) {
        String idempotencyKey = jobData.getIdempotencyKey() != null
                ? jobData.getIdempotencyKey()
                : "job:" + jobData.getSysCode() + ":" + jobData.getMergeId()
                        + ":" + jobData.getReportId() + ":" + jobData.getGeneration();
        jobService.enqueue(jobData, idempotencyKey);
        signalAfterCommit();
        log.info("[Queue] Persisted job for mergeId: {} generation: {}",
                jobData.getMergeId(), jobData.getGeneration());
    }

    @Override
    public void signalWakeup() {
        wakeupSignal.signal();
    }

    private void signalAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    wakeupSignal.signal();
                }
            });
        } else {
            wakeupSignal.signal();
        }
    }
}
