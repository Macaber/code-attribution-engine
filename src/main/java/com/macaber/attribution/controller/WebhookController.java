package com.macaber.attribution.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.macaber.attribution.core.queue.QueueProducer;
import com.macaber.attribution.dto.DoMergePayload;
import com.macaber.attribution.dto.MergeFileDetail;
import com.macaber.attribution.service.WebhookIngestionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * WebhookController — REST API for receiving CICD doMerge webhooks.
 *
 * Thin controller: parses the payload and delegates to
 * {@link WebhookIngestionService}, which persists the report, file details
 * and the durable outbox job in one transaction. Redis is only signalled
 * after commit; if the signal is lost, workers still poll the database, so
 * this endpoint no longer returns 503 for a Redis outage after the data
 * has been safely stored.
 *
 * POST /api/coding/doMerge
 */
@Slf4j
@RestController
@RequestMapping("/api/coding")
@RequiredArgsConstructor
public class WebhookController {

    private final ObjectMapper objectMapper;
    private final QueueProducer queueProducer;
    private final WebhookIngestionService ingestionService;

    @PostMapping("/doMerge")
    public ResponseEntity<?> doMerge(@RequestBody DoMergePayload payload) {
        if (payload.getMergeId() == null || payload.getRepoName() == null || payload.getDetail() == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Missing required fields: mergeId, repoName, detail"));
        }

        List<MergeFileDetail> fileDetails;
        try {
            fileDetails = objectMapper.readValue(payload.getDetail(),
                    new TypeReference<List<MergeFileDetail>>() {});
        } catch (JsonProcessingException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Invalid detail field: expected JSON array of {path, code, diff}"));
        }

        WebhookIngestionService.IngestResult result;
        try {
            result = ingestionService.ingest(payload, fileDetails);
        } catch (DuplicateKeyException e) {
            // Concurrent first delivery for the same (sysCode, mergeId):
            // the winner committed, retry once and take the update/duplicate path.
            log.info("[Webhook] Concurrent insert for mergeId {}, retrying ingestion", payload.getMergeId());
            result = ingestionService.ingest(payload, fileDetails);
        }

        // Best-effort wakeup after the outbox transaction has committed.
        queueProducer.signalWakeup();

        return switch (result.outcome()) {
            case SKIPPED -> ResponseEntity.ok(Map.of(
                    "status", "skipped",
                    "mergeId", payload.getMergeId(),
                    "reportId", result.reportId(),
                    "generation", result.generation(),
                    "message", "No file diffs to analyze"));
            case DUPLICATE -> ResponseEntity.accepted().body(Map.of(
                    "status", "duplicate",
                    "mergeId", payload.getMergeId(),
                    "reportId", result.reportId(),
                    "generation", result.generation(),
                    "message", "Identical payload already accepted; no duplicate job enqueued"));
            case ACCEPTED -> ResponseEntity.accepted().body(Map.of(
                    "status", "accepted",
                    "mergeId", payload.getMergeId(),
                    "repoName", payload.getRepoName(),
                    "reportId", result.reportId(),
                    "generation", result.generation(),
                    "jobId", result.jobId() != null ? result.jobId() : "",
                    "filesCount", result.filesCount(),
                    "message", "Attribution analysis job queued"));
        };
    }
}
