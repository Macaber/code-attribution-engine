package com.macaber.attribution.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.macaber.attribution.core.AttributionFilter;
import com.macaber.attribution.dao.AttributionReportsMapper;
import com.macaber.attribution.dto.AttributionJobData;
import com.macaber.attribution.dto.DoMergePayload;
import com.macaber.attribution.dto.MergeFileDetail;
import com.macaber.attribution.entity.AttributionChunkDetail;
import com.macaber.attribution.entity.AttributionFileDetail;
import com.macaber.attribution.entity.AttributionJob;
import com.macaber.attribution.entity.AttributionReports;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Transactional webhook ingestion.
 *
 * Report upsert, file-detail replacement and the outbox job row commit in
 * ONE database transaction, so a failure can no longer leave a half-updated
 * report with no job (or a job pointing at stale file details). Redis is
 * only signalled after commit by the controller; workers also poll the DB.
 *
 * Idempotency: the SHA-256 of the canonical payload is stored on the
 * report. A CI retry with an identical payload returns the existing
 * generation/job instead of enqueueing duplicate work. A changed payload
 * increments the report generation, supersedes still-pending older jobs,
 * and any already-running older job loses the generation CAS on save.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookIngestionService {

    private final AttributionReportsMapper reportsMapper;
    private final AttributionReportsService reportsService;
    private final AttributionFileDetailService fileDetailService;
    private final AttributionChunkDetailService chunkDetailService;
    private final AttributionJobService jobService;
    private final AttributionFilter attributionFilter;

    public enum Outcome { ACCEPTED, DUPLICATE, SKIPPED }

    public record IngestResult(Outcome outcome, Long reportId, int generation,
                               String jobId, int filesCount) {
    }

    @Transactional(rollbackFor = Exception.class)
    public IngestResult ingest(DoMergePayload payload, List<MergeFileDetail> fileDetails) {
        String sysCode = payload.getSysCode() != null ? payload.getSysCode() : "";
        String payloadHash = payloadHash(payload);

        AttributionReports report = reportsMapper.selectBySysCodeMergeIdForUpdate(sysCode, payload.getMergeId());

        if (report != null && payloadHash.equals(report.getPayloadHash())
                && !"failed".equals(report.getStatus())) {
            int generation = report.getGeneration() != null ? report.getGeneration() : 0;
            log.info("[Webhook] Duplicate delivery ignored mergeId={} generation={}",
                    payload.getMergeId(), generation);
            return new IngestResult(Outcome.DUPLICATE, report.getId(), generation, null,
                    fileDetails != null ? fileDetails.size() : 0);
        }

        int generation = report == null
                ? 1
                : (report.getGeneration() != null ? report.getGeneration() : 0) + 1;

        if (report == null) {
            report = AttributionReports.builder()
                    .mergeId(payload.getMergeId())
                    .createdAt(LocalDateTime.now())
                    .build();
        }
        report.setRepoName(payload.getRepoName());
        report.setUserId(payload.getOa());
        report.setSysCode(sysCode);
        report.setTitle(payload.getTitle());
        report.setSource(payload.getSource());
        report.setTarget(payload.getTarget());
        report.setGeneration(generation);
        report.setPayloadHash(payloadHash);
        report.setStatus("pending");
        report.setUpdatedAt(LocalDateTime.now());
        if (report.getId() == null) {
            reportsService.save(report);
        } else {
            reportsService.updateById(report);
        }
        final Long reportId = report.getId();

        // Replace stored file details inside the same transaction.
        fileDetailService.remove(new LambdaQueryWrapper<AttributionFileDetail>()
                .eq(AttributionFileDetail::getReportId, reportId));
        if (fileDetails != null && !fileDetails.isEmpty()) {
            List<AttributionFileDetail> dbFileDetails = fileDetails.stream()
                    .map(f -> {
                        String extension = getFileExtension(f.getPath()).toLowerCase();
                        boolean excludeContent = NO_CONTENT_EXTENSIONS.contains(extension) || isBinary(f);
                        return AttributionFileDetail.builder()
                                .reportId(reportId)
                                .filePath(f.getPath())
                                .code(excludeContent ? null : truncate(f.getCode()))
                                .diff(excludeContent ? null : truncate(f.getDiff()))
                                .createdAt(LocalDateTime.now())
                                .build();
                    })
                    .collect(Collectors.toList());
            fileDetailService.saveBatch(dbFileDetails);
        }

        List<MergeFileDetail> analyzable = fileDetails == null ? List.of() : fileDetails.stream()
                .filter(f -> f.getDiff() != null && !f.getDiff().trim().isEmpty())
                .filter(f -> !attributionFilter.shouldFilter(f))
                .collect(Collectors.toList());

        // Older pending jobs must not run against the new inputs.
        jobService.supersedePendingJobs(reportId, generation);

        if (analyzable.isEmpty()) {
            report.setTotalCodeLines(0);
            report.setDiffLines(0);
            report.setAnalyzedLines(0);
            report.setAiContributedLines(0.0);
            report.setAiContributionRatio(0.0);
            report.setSkippedLines(0);
            report.setSkippedFileCount(0);
            report.setStrictMatches(0);
            report.setFuzzyMatches(0);
            report.setDeepRefactorMatches(0);
            report.setNoMatches(0);
            report.setElapsedMs(0);
            report.setStatus("skipped");
            report.setUpdatedAt(LocalDateTime.now());
            reportsService.updateById(report);
            // Clear stale chunk details so a skipped report never shows the
            // previous generation's breakdown.
            chunkDetailService.remove(new LambdaQueryWrapper<AttributionChunkDetail>()
                    .eq(AttributionChunkDetail::getReportId, reportId));
            return new IngestResult(Outcome.SKIPPED, reportId, generation, null, 0);
        }

        AttributionJobData jobData = AttributionJobData.builder()
                .mergeId(payload.getMergeId())
                .reportId(reportId)
                .generation(generation)
                .repoName(payload.getRepoName())
                .userId(payload.getOa())
                .sysCode(sysCode)
                .title(payload.getTitle())
                .source(payload.getSource())
                .target(payload.getTarget())
                .fileDetails(analyzable)
                .build();

        String idempotencyKey = "webhook:" + sysCode + ":" + payload.getMergeId() + ":" + payloadHash;
        AttributionJob job = jobService.enqueue(jobData, idempotencyKey);

        log.info("[Webhook] Ingested mergeId={} reportId={} generation={} files={} jobId={}",
                payload.getMergeId(), reportId, generation, analyzable.size(), job.getJobId());
        return new IngestResult(Outcome.ACCEPTED, reportId, generation, job.getJobId(), analyzable.size());
    }

    static String payloadHash(DoMergePayload payload) {
        String canonical = String.join("\n",
                nullToEmpty(payload.getSysCode()),
                nullToEmpty(payload.getMergeId()),
                nullToEmpty(payload.getRepoName()),
                nullToEmpty(payload.getOa()),
                nullToEmpty(payload.getTitle()),
                nullToEmpty(payload.getSource()),
                nullToEmpty(payload.getTarget()),
                nullToEmpty(payload.getDetail()));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    private static final Set<String> NO_CONTENT_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "gif", "bmp", "webp", "ico", "mp4", "mp3", "wav", "avi", "mov",
            "docx", "doc", "xlsx", "xls", "pptx", "ppt", "pdf",
            "zip", "tar", "gz", "rar", "7z",
            "exe", "dll", "so", "dylib", "bin", "class", "jar", "war", "ear"
    );

    private static final int MAX_CHAR_LIMIT = 1_000_000;

    private String getFileExtension(String path) {
        if (path == null) return "";
        int lastIndex = path.lastIndexOf('.');
        if (lastIndex > 0 && lastIndex < path.length() - 1) {
            return path.substring(lastIndex + 1);
        }
        return "";
    }

    private boolean isBinary(MergeFileDetail file) {
        String diff = file.getDiff();
        if (diff != null && (diff.contains("Binary files ") || diff.contains(" differ\n"))) {
            return true;
        }
        String code = file.getCode();
        return (code != null && code.contains("\0")) || (diff != null && diff.contains("\0"));
    }

    private String truncate(String text) {
        if (text == null || text.length() <= MAX_CHAR_LIMIT) {
            return text;
        }
        return text.substring(0, MAX_CHAR_LIMIT) + "\n[Content truncated due to size limit...]";
    }
}
