package com.macaber.attribution.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.macaber.attribution.dao.AttributionJobMapper;
import com.macaber.attribution.dao.AttributionReportsMapper;
import com.macaber.attribution.dto.AttributionJobData;
import com.macaber.attribution.entity.AttributionFailedJob;
import com.macaber.attribution.entity.AttributionJob;
import com.macaber.attribution.entity.AttributionReports;
import com.macaber.attribution.service.AttributionFailedJobService;
import com.macaber.attribution.service.AttributionJobService;
import com.macaber.attribution.service.AttributionReportsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AttributionJobServiceImpl
        extends ServiceImpl<AttributionJobMapper, AttributionJob>
        implements AttributionJobService {

    private final ObjectMapper objectMapper;
    private final AttributionReportsMapper reportsMapper;
    private final AttributionReportsService reportsService;
    private final AttributionFailedJobService failedJobService;

    @Value("${attribution.job.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${attribution.job.lease-minutes:15}")
    private int leaseMinutes = 15;

    @Value("${attribution.job.backoff-base-seconds:30}")
    private long backoffBaseSeconds = 30;

    @Value("${attribution.job.backoff-max-seconds:1800}")
    private long backoffMaxSeconds = 1800;

    @Override
    public AttributionJob enqueue(AttributionJobData jobData, String idempotencyKey) {
        AttributionJob existing = getOne(new LambdaQueryWrapper<AttributionJob>()
                .eq(AttributionJob::getIdempotencyKey, idempotencyKey), false);
        if (existing != null) {
            log.info("[Job] Idempotent enqueue hit for key {}, jobId {}",
                    idempotencyKey, existing.getJobId());
            return existing;
        }

        String jobId = UUID.randomUUID().toString();
        jobData.setJobId(jobId);
        jobData.setIdempotencyKey(idempotencyKey);
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(jobData);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize attribution job", e);
        }

        AttributionJob job = AttributionJob.builder()
                .jobId(jobId)
                .reportId(jobData.getReportId())
                .mergeId(jobData.getMergeId())
                .sysCode(jobData.getSysCode() != null ? jobData.getSysCode() : "")
                .generation(jobData.getGeneration() != null ? jobData.getGeneration() : 0)
                .idempotencyKey(idempotencyKey)
                .payloadJson(payloadJson)
                .status(AttributionJob.STATUS_PENDING)
                .attemptCount(0)
                .maxAttempts(maxAttempts)
                .nextRetryAt(LocalDateTime.now())
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        try {
            save(job);
        } catch (DuplicateKeyException e) {
            // Concurrent enqueue with the same idempotency key won the race.
            AttributionJob winner = getOne(new LambdaQueryWrapper<AttributionJob>()
                    .eq(AttributionJob::getIdempotencyKey, idempotencyKey), false);
            if (winner != null) return winner;
            throw e;
        }
        log.info("[Job] Enqueued job {} for mergeId {} generation {}",
                jobId, jobData.getMergeId(), job.getGeneration());
        return job;
    }

    @Override
    public Optional<AttributionJob> claimNext(String workerId) {
        LocalDateTime now = LocalDateTime.now();
        List<Long> candidateIds = baseMapper.selectClaimableIds(now, 5);
        for (Long id : candidateIds) {
            // Compare-and-swap claim: only succeeds if the job is still
            // claimable at update time, so concurrent workers cannot both win.
            LambdaUpdateWrapper<AttributionJob> claim = new LambdaUpdateWrapper<>();
            claim.eq(AttributionJob::getId, id)
                    .and(w -> w
                            .and(p -> p.eq(AttributionJob::getStatus, AttributionJob.STATUS_PENDING)
                                    .and(r -> r.isNull(AttributionJob::getNextRetryAt)
                                            .or().le(AttributionJob::getNextRetryAt, now)))
                            .or(r -> r.eq(AttributionJob::getStatus, AttributionJob.STATUS_RUNNING)
                                    .le(AttributionJob::getLeaseUntil, now)))
                    .set(AttributionJob::getStatus, AttributionJob.STATUS_RUNNING)
                    .set(AttributionJob::getLeasedBy, workerId)
                    .set(AttributionJob::getLeaseUntil, now.plusMinutes(leaseMinutes))
                    .set(AttributionJob::getUpdatedAt, now)
                    .setSql("attempt_count = attempt_count + 1");
            if (update(claim)) {
                AttributionJob job = getById(id);
                markReportRunning(job);
                log.info("[Job] Claimed job {} mergeId {} attempt {}/{} by {}",
                        job.getJobId(), job.getMergeId(), job.getAttemptCount(),
                        job.getMaxAttempts(), workerId);
                return Optional.of(job);
            }
        }
        return Optional.empty();
    }

    private void markReportRunning(AttributionJob job) {
        if (job.getReportId() == null) return;
        LambdaUpdateWrapper<AttributionReports> update = new LambdaUpdateWrapper<>();
        update.eq(AttributionReports::getId, job.getReportId())
                .eq(AttributionReports::getGeneration, job.getGeneration())
                .set(AttributionReports::getStatus, "running")
                .set(AttributionReports::getUpdatedAt, LocalDateTime.now());
        reportsService.update(update);
    }

    @Override
    public void extendLease(AttributionJob job, String workerId) {
        LambdaUpdateWrapper<AttributionJob> update = new LambdaUpdateWrapper<>();
        update.eq(AttributionJob::getId, job.getId())
                .eq(AttributionJob::getStatus, AttributionJob.STATUS_RUNNING)
                .eq(AttributionJob::getLeasedBy, workerId)
                .set(AttributionJob::getLeaseUntil, LocalDateTime.now().plusMinutes(leaseMinutes))
                .set(AttributionJob::getUpdatedAt, LocalDateTime.now());
        update(update);
    }

    @Override
    public void markSucceeded(AttributionJob job, String workerId) {
        transitionOwned(job, workerId, AttributionJob.STATUS_SUCCEEDED, null, null);
    }

    @Override
    public void markSuperseded(AttributionJob job, String workerId) {
        transitionOwned(job, workerId, AttributionJob.STATUS_SUPERSEDED, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean markFailed(AttributionJob job, String workerId, Throwable error) {
        int attempts = job.getAttemptCount() != null ? job.getAttemptCount() : 1;
        int max = job.getMaxAttempts() != null ? job.getMaxAttempts() : maxAttempts;
        String errorText = error != null
                ? error.getClass().getSimpleName() + ": " + error.getMessage()
                : "unknown error";

        if (attempts < max) {
            LocalDateTime nextRetry = LocalDateTime.now().plusSeconds(backoffSeconds(attempts));
            boolean updated = transitionOwned(job, workerId, AttributionJob.STATUS_PENDING,
                    nextRetry, errorText);
            if (updated) {
                // Report goes back to pending while a retry is scheduled.
                updateReportStatusIfCurrentGeneration(job, "pending");
                log.warn("[Job] Job {} failed attempt {}/{}, retry at {}: {}",
                        job.getJobId(), attempts, max, nextRetry, errorText);
            }
            return updated;
        }

        boolean updated = transitionOwned(job, workerId, AttributionJob.STATUS_DEAD, null, errorText);
        if (updated) {
            updateReportStatusIfCurrentGeneration(job, "failed");
            // Keep the legacy failed-jobs table as the dead-letter record.
            try {
                failedJobService.save(AttributionFailedJob.builder()
                        .jobId(job.getJobId())
                        .mergeId(job.getMergeId())
                        .userId(null)
                        .sysCode(job.getSysCode())
                        .jobData(job.getPayloadJson())
                        .errorMessage(errorText)
                        .errorStack(errorText)
                        .attemptCount(attempts)
                        .status("abandoned")
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build());
            } catch (Exception e) {
                log.error("[Job] Failed to write dead-letter record for job {}", job.getJobId(), e);
            }
            log.error("[Job] Job {} dead-lettered after {} attempts: {}",
                    job.getJobId(), attempts, errorText);
        }
        return false;
    }

    private boolean transitionOwned(AttributionJob job, String workerId, String status,
                                    LocalDateTime nextRetryAt, String lastError) {
        LambdaUpdateWrapper<AttributionJob> update = new LambdaUpdateWrapper<>();
        update.eq(AttributionJob::getId, job.getId())
                .eq(AttributionJob::getStatus, AttributionJob.STATUS_RUNNING)
                .eq(AttributionJob::getLeasedBy, workerId)
                .set(AttributionJob::getStatus, status)
                .set(AttributionJob::getLeaseUntil, null)
                .set(AttributionJob::getLeasedBy, null)
                .set(AttributionJob::getNextRetryAt, nextRetryAt)
                .set(AttributionJob::getLastError, lastError)
                .set(AttributionJob::getUpdatedAt, LocalDateTime.now());
        return update(update);
    }

    private void updateReportStatusIfCurrentGeneration(AttributionJob job, String status) {
        if (job.getReportId() == null) return;
        LambdaUpdateWrapper<AttributionReports> update = new LambdaUpdateWrapper<>();
        update.eq(AttributionReports::getId, job.getReportId())
                .eq(AttributionReports::getGeneration, job.getGeneration())
                .set(AttributionReports::getStatus, status)
                .set(AttributionReports::getUpdatedAt, LocalDateTime.now());
        reportsService.update(update);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AttributionJob enqueueRecalculation(AttributionJobData jobData) {
        AttributionReports report = reportsMapper.selectByIdForUpdate(jobData.getReportId());
        if (report == null) {
            throw new IllegalArgumentException("Report not found: " + jobData.getReportId());
        }
        int generation = (report.getGeneration() != null ? report.getGeneration() : 0) + 1;
        report.setGeneration(generation);
        report.setStatus("pending");
        report.setUpdatedAt(LocalDateTime.now());
        reportsService.updateById(report);

        supersedePendingJobs(report.getId(), generation);
        jobData.setGeneration(generation);
        String idempotencyKey = "recalc:" + report.getId() + ":" + generation;
        return enqueue(jobData, idempotencyKey);
    }

    @Override
    public void supersedePendingJobs(Long reportId, int currentGeneration) {
        LambdaUpdateWrapper<AttributionJob> update = new LambdaUpdateWrapper<>();
        update.eq(AttributionJob::getReportId, reportId)
                .lt(AttributionJob::getGeneration, currentGeneration)
                .eq(AttributionJob::getStatus, AttributionJob.STATUS_PENDING)
                .set(AttributionJob::getStatus, AttributionJob.STATUS_SUPERSEDED)
                .set(AttributionJob::getUpdatedAt, LocalDateTime.now());
        update(update);
    }

    @Override
    public long backoffSeconds(int attemptCount) {
        int attempt = Math.max(1, attemptCount);
        long backoff = backoffBaseSeconds << Math.min(attempt - 1, 10);
        return Math.min(backoff, backoffMaxSeconds);
    }
}
