package com.macaber.attribution.core.queue;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.macaber.attribution.core.*;
import com.macaber.attribution.entity.AiMessage;
import com.macaber.attribution.entity.AttributionReports;
import com.macaber.attribution.service.AiMessageService;
import com.macaber.attribution.service.AttributionReportsService;
import com.macaber.attribution.service.AttributionChunkDetailService;
import com.macaber.attribution.service.AttributionJobService;
import com.macaber.attribution.entity.AttributionChunkDetail;
import com.macaber.attribution.entity.AttributionJob;
import com.macaber.attribution.dto.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

/**
 * AttributionWorker — Pipeline orchestrator for code attribution analysis.
 *
 * Takes a job containing file details (diff + full code) and AI message history,
 * then runs the 3-layer escalation pipeline for each chunk:
 *   L1 Winnowing → L2 LCS → L3 AST Features
 *
 * Key behaviors:
 * - Pre-normalizes all AI messages once per job (normalizeToLines)
 * - Passes full file content (from doMerge `code` field) to enable L3 AST parsing
 * - Counts added lines per file for L3 circuit breaker (>1000 lines skips AST)
 * - Each chunk is scored against all AI messages, best match wins
 * - Multi-message support: union-merges contributedLineIndices across qualifying messages
 *
 * Aligned with TS: src/domains/attribution/attribution.worker.ts
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AttributionWorker {

    private final SimilarityEngine similarityEngine;
    private final AiMessageService aiMessageService;
    private final AttributionReportsService resultService;
    private final AttributionChunkDetailService chunkDetailService;
    private final ObjectMapper objectMapper;
    private final AttributionJobService jobService;
    private final JobWakeupSignal wakeupSignal;
    private final DiffParser diffParser = new DiffParser();
    private final Normalizer normalizer = new Normalizer();
    private final PipelineConfig pipelineConfig;

    private ExecutorService executorService;
    private volatile boolean isRunning = true;

    @Value("${attribution.worker.threads:2}")
    private int threadCount = 2;

    @Value("${attribution.worker.ai-message.limit:1000}")
    private int aiMessageLimit = 1000;

    @Value("${attribution.worker.ai-message.timeframe-days:30}")
    private int aiMessageTimeframeDays = 30;

    @PostConstruct
    public void init() {
        executorService = new java.util.concurrent.ThreadPoolExecutor(
                threadCount,
                threadCount,
                0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(threadCount),
                new CustomizableThreadFactory("attribution-worker-"),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
        );
        for (int i = 0; i < threadCount; i++) {
            executorService.submit(this::processQueue);
        }
        log.info("[Worker] AttributionWorker started with {} threads, claiming jobs from attribution_jobs", threadCount);
    }

    /**
     * Claim loop over the durable outbox table.
     *
     * Delivery is at-least-once: a job is claimed with a lease via CAS,
     * acknowledged only after its results commit, retried with exponential
     * backoff on failure, and reclaimed by another worker when a lease
     * expires (crash/OOM/kill). Redis only wakes idle workers sooner;
     * without it this loop still polls MySQL once per second.
     */
    private void processQueue() {
        String workerId = workerId();
        while (isRunning) {
            Optional<AttributionJob> claimed;
            try {
                claimed = jobService.claimNext(workerId);
            } catch (Exception e) {
                // DB unavailable etc.: back off instead of hot-looping.
                log.error("[Worker] Failed to claim job, backing off", e);
                sleepQuietly(2000);
                continue;
            }

            if (claimed.isPresent()) {
                processClaimedJob(claimed.get(), workerId);
                continue;
            }

            // Migration path: convert any pre-outbox Redis payloads into
            // durable job rows so in-flight work survives the deploy.
            AttributionJobData legacy = wakeupSignal.pollLegacyJob();
            if (legacy != null) {
                enqueueLegacyJob(legacy);
                continue;
            }

            wakeupSignal.awaitSignal(1, TimeUnit.SECONDS);
        }
    }

    private void processClaimedJob(AttributionJob job, String workerId) {
        AttributionJobData jobData;
        try {
            jobData = objectMapper.readValue(job.getPayloadJson(), AttributionJobData.class);
        } catch (Exception e) {
            // Poison payload: retrying will never fix it, but markFailed
            // still bounds attempts and dead-letters with a record.
            jobService.markFailed(job, workerId, e);
            return;
        }
        // The job row is authoritative for identity/generation.
        jobData.setJobId(job.getJobId());
        jobData.setGeneration(job.getGeneration());
        jobData.setReportId(job.getReportId());

        try {
            boolean applied = processJob(jobData, job, workerId);
            if (applied) {
                jobService.markSucceeded(job, workerId);
            } else {
                // A newer generation superseded this job while it ran.
                jobService.markSuperseded(job, workerId);
            }
        } catch (Exception ex) {
            if (Thread.currentThread().isInterrupted()
                    || ex.getCause() instanceof InterruptedException) {
                // Shutdown mid-job: leave the lease to expire so another
                // worker (or the next start) reclaims and retries the job.
                log.info("[Worker] Interrupted during job {}; lease will expire for reclaim",
                        job.getJobId());
                Thread.currentThread().interrupt();
                return;
            }
            jobService.markFailed(job, workerId, ex);
        }
    }

    private void enqueueLegacyJob(AttributionJobData legacy) {
        try {
            if (legacy.getGeneration() == null && legacy.getReportId() != null) {
                AttributionReports report = resultService.getById(legacy.getReportId());
                if (report != null) {
                    legacy.setGeneration(report.getGeneration() != null ? report.getGeneration() : 0);
                }
            }
            if (legacy.getGeneration() == null) legacy.setGeneration(0);
            String key = "legacy:" + legacy.getSysCode() + ":" + legacy.getMergeId()
                    + ":" + legacy.getReportId() + ":" + legacy.getGeneration();
            jobService.enqueue(legacy, key);
            log.info("[Worker] Converted legacy Redis job for mergeId {} to outbox row",
                    legacy.getMergeId());
        } catch (Exception e) {
            log.error("[Worker] Failed to convert legacy job for mergeId {}", legacy.getMergeId(), e);
        }
    }

    private String workerId() {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown-host";
        }
        return host + "/" + ProcessHandle.current().pid() + "/" + Thread.currentThread().getName();
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    String simplifyErrorMessage(Throwable t) {
        if (t == null) {
            return "";
        }
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String mainMsg = t.getClass().getSimpleName() + ": " + t.getMessage();
        if (t != root) {
            return mainMsg + " [Root Cause: " + root.getClass().getSimpleName() + ": " + root.getMessage() + "]";
        }
        return mainMsg;
    }

    String simplifyErrorStack(Throwable t) {
        if (t == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Set<Throwable> visited = new HashSet<>();
        buildSimplifiedStack(t, sb, false, visited);
        return sb.toString();
    }

    private void buildSimplifiedStack(Throwable t, StringBuilder sb, boolean isCause, Set<Throwable> visited) {
        if (!visited.add(t)) {
            sb.append("\n[Circular reference detected]");
            return;
        }
        if (isCause) {
            sb.append("\nCaused by: ");
        }
        sb.append(t.getClass().getName()).append(": ").append(t.getMessage()).append("\n");

        StackTraceElement[] trace = t.getStackTrace();
        int frameCount = 0;
        int maxTopFrames = 8;

        for (int i = 0; i < trace.length; i++) {
            StackTraceElement element = trace[i];
            String className = element.getClassName();
            boolean isProjectFrame = className.startsWith("com.macaber.");
            boolean isTopFrame = i < maxTopFrames;

            if (isProjectFrame || isTopFrame) {
                sb.append("\tat ").append(element.toString()).append("\n");
                frameCount++;
            }
        }

        if (trace.length > frameCount) {
            sb.append("\t... ").append(trace.length - frameCount).append(" more framework/internal frames truncated\n");
        }

        Throwable cause = t.getCause();
        if (cause != null) {
            buildSimplifiedStack(cause, sb, true, visited);
        }
    }


    private boolean processJob(AttributionJobData jobData, AttributionJob job, String workerId) {
        long startTime = System.currentTimeMillis();
        log.info("[Worker] Processing attribution job for mergeId: {}", jobData.getMergeId());

        List<EnrichedChunk> enrichedChunks = new ArrayList<>();

        // ── Step 1: Parse diffs and enrich chunks with file context ──
        for (var file : jobData.getFileDetails()) {
            if (file.getDiff() == null || file.getDiff().trim().isEmpty()) continue;

            List<DiffChunk> chunks = diffParser.parse(file.getDiff());
            // Count total added lines in this file
            int fileAddedLineCount = chunks.stream()
                    .mapToInt(c -> c.getEndLine() - c.getStartLine() + 1)
                    .sum();

            for (DiffChunk chunk : chunks) {
                enrichedChunks.add(new EnrichedChunk(
                        chunk,
                        file.getCode(),
                        fileAddedLineCount,
                        file.getPath() != null ? file.getPath() : chunk.getFilePath()
                ));
            }
        }

        if (enrichedChunks.isEmpty()) {
            // Still write a terminal summary so the pre-created report is not left pending forever
            log.info("[Worker] No valid diff chunks found for mergeId: {} — saving empty summary", jobData.getMergeId());
            long elapsedMs = System.currentTimeMillis() - startTime;
            return saveSummary(Collections.emptyList(), jobData, elapsedMs, job, workerId);
        }

        // ── Step 2: Collect involved userIds from parsed chunks and fetch AI messages from DB ──
        Set<String> involvedUserIds = new LinkedHashSet<>();
        for (EnrichedChunk chunk : enrichedChunks) {
            if (chunk.getUserId() != null) {
                involvedUserIds.add(chunk.getUserId());
            }
        }
        // Fallback: if no user prefixes found (old diff format), use the job submitter's userId
        if (involvedUserIds.isEmpty() && jobData.getUserId() != null) {
            involvedUserIds.add(jobData.getUserId());
        }

        List<AiMessageDto> aiMessages = fetchAiMessages(involvedUserIds, jobData.getTimeframeDays());
        log.info("[Worker] Fetched {} AI messages for users {} (mergeId: {})",
                aiMessages.size(), involvedUserIds, jobData.getMergeId());

        List<NormalizedAiMessage> normalizedMessages = normalizeMessages(aiMessages);

        // ── Step 3: Run pipeline for each chunk ──
        log.info("[Worker] Job {} — Starting pipeline processing for {} chunks", jobData.getMergeId(), enrichedChunks.size());
        List<MatchResult> results = new ArrayList<>();
        int processedCount = 0;
        for (EnrichedChunk chunk : enrichedChunks) {
            MatchResult result = processChunk(chunk, normalizedMessages);
            results.add(result);
            processedCount++;
            if (processedCount % 5 == 0 || processedCount == enrichedChunks.size()) {
                log.info("[Worker] Job {} — Processed {}/{} chunks", jobData.getMergeId(), processedCount, enrichedChunks.size());
            }
        }

        // ── Step 4: Summarize and Save to DB ──
        log.info("[Worker] Job {} — Saving summary and details to database...", jobData.getMergeId());
        long elapsedMs = System.currentTimeMillis() - startTime;
        return saveSummary(results, jobData, elapsedMs, job, workerId);
    }

    /**
     * Fetch AI messages from DB for the given set of userIds.
     * Queries ai_messages table for edit/write function calls within the last month,
     * extracts the raw code content from function arguments.
     */
    List<AiMessageDto> fetchAiMessages(Set<String> userIds, Integer timeframeDays) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyList();
        }

        int days = timeframeDays != null ? timeframeDays : aiMessageTimeframeDays;
        LocalDateTime startTime = LocalDateTime.now().minusDays(days);

        List<AiMessage> rows = new ArrayList<>();
        for (String userId : userIds) {
            if (userId == null || userId.trim().isEmpty()) {
                continue;
            }
            LambdaQueryWrapper<AiMessage> queryWrapper = new LambdaQueryWrapper<>();
            queryWrapper.eq(AiMessage::getUserOa, userId)
                    .in(AiMessage::getFunctionName, Arrays.asList("edit", "write"))
                    .ge(AiMessage::getCreatedAt, startTime)
                    .orderByDesc(AiMessage::getCreatedAt)
                    .last("LIMIT " + aiMessageLimit);

            rows.addAll(aiMessageService.list(queryWrapper));
        }

        List<AiMessageDto> aiMessages = new ArrayList<>();

        for (AiMessage row : rows) {
            try {
                Map<String, Object> args = objectMapper.readValue(row.getFunctionArguments(),
                        new TypeReference<Map<String, Object>>() {});
                String rawContent = "";

                if ("edit".equals(row.getFunctionName()) && args.containsKey("newString")) {
                    rawContent = (String) args.get("newString");
                } else if ("write".equals(row.getFunctionName()) && args.containsKey("content")) {
                    rawContent = (String) args.get("content");
                }

                if (rawContent != null && !rawContent.trim().isEmpty()) {
                    aiMessages.add(AiMessageDto.builder()
                            .messageId(String.valueOf(row.getId()))
                            .userId(row.getUserOa())
                            .timestamp(row.getCreatedAt())
                            .rawContent(rawContent)
                            .fileName(row.getFileName())
                            .build());
                }
            } catch (Exception e) {
                log.warn("[Worker] Failed to parse ai_message arguments for id {}", row.getId());
            }
        }

        return aiMessages;
    }

    /**
     * Pre-normalize all AI messages for comparison.
     * Aligned with TS: normalizeMessages() in attribution.worker.ts
     */
    private List<NormalizedAiMessage> normalizeMessages(List<AiMessageDto> messages) {
        List<NormalizedAiMessage> normalized = new ArrayList<>();
        for (AiMessageDto msg : messages) {
            LineMapping lineMapping = normalizer.normalizeToLines(msg.getRawContent());
            String normalizedContent = msg.getNormalizedContent() != null
                    ? msg.getNormalizedContent()
                    : lineMapping.getNormalizedText();
            Set<String> distinctiveLines = new HashSet<>();
            for (String line : lineMapping.getNormalizedLines()) {
                if (LineEvidence.isNonTrivial(line)) distinctiveLines.add(line);
            }
            normalized.add(new NormalizedAiMessage(msg, normalizedContent, lineMapping,
                    similarityEngine.fingerprintsOf(normalizedContent), distinctiveLines));
        }
        return normalized;
    }

    /**
     * Run the escalation pipeline for a single chunk against all AI messages.
     *
     * Multi-message strategy (aligned with TS processChunk):
     *   1. Evaluate each AI message against this chunk
     *   2. Keep all messages whose L2 score >= threshold (meaningful contribution)
     *      OR exactContributedLines >= minLines
     *   3. Union all contributedLineIndices across qualifying messages (dedup)
     *   4. Final exactContributedLines = union set size
     *   5. Best match = highest-scoring message (drives attribution classification)
     */
    MatchResult processChunk(EnrichedChunk chunk, List<NormalizedAiMessage> messages) {
        // Collect all qualifying message evaluations
        List<CandidateMatch> candidates = new ArrayList<>();
        CandidateMatch bestCandidate = null;

        // PRE-CALCULATE chunk line mapping once per chunk to avoid repeating it for each AI message
        LineMapping chunkLineMapping = normalizer.normalizeToLines(chunk.getContent());
        Set<Long> chunkFingerprints = similarityEngine.fingerprintsOf(chunkLineMapping.getNormalizedText());
        if (chunkFingerprints == null) chunkFingerprints = Collections.emptySet();
        List<String> chunkDistinctiveLines = new ArrayList<>();
        for (String line : chunkLineMapping.getNormalizedLines()) {
            if (LineEvidence.isNonTrivial(line)) chunkDistinctiveLines.add(line);
        }

        // Get multi-message config
        double multiMsgThreshold = this.pipelineConfig.getMultiMessage().getThreshold();
        int multiMsgMinLines = this.pipelineConfig.getMultiMessage().getMinLines();

        for (NormalizedAiMessage msg : messages) {
            if (msg.normalizedContent == null || msg.normalizedContent.isEmpty()) continue;

            // Only compare against AI messages belonging to the same user as this chunk's author.
            // If chunk has no userId (backward compat with plain diff format), compare against all messages.
            if (chunk.getUserId() != null && msg.original.getUserId() != null
                    && !chunk.getUserId().equals(msg.original.getUserId())) {
                continue;
            }

            // Match by file name if the AI message has it populated
            if (msg.original.getFileName() != null && !msg.original.getFileName().trim().isEmpty()) {
                if (!isSameFileName(chunk.getFilePath(), msg.original.getFileName())) {
                    continue;
                }
            }

            // ── Candidate prefilter ──
            // With up to 1000 AI messages per user, running the full
            // pipeline (fingerprint containment + line LCS) against every
            // message for every chunk is the dominant cost. A message can
            // only contribute if it shares a distinctive exact line with
            // the chunk, or shares enough fingerprints to plausibly reach
            // STRICT/FUZZY despite rewrapping. Both probes are hash-set
            // lookups against per-message caches built once per job.
            if (!msg.distinctiveLines.isEmpty() || !msg.fingerprints.isEmpty()) {
                boolean sharesDistinctiveLine = false;
                for (String line : chunkDistinctiveLines) {
                    if (msg.distinctiveLines.contains(line)) { sharesDistinctiveLine = true; break; }
                }
                if (!sharesDistinctiveLine) {
                    double containment = 0.0;
                    if (!chunkFingerprints.isEmpty() && !msg.fingerprints.isEmpty()) {
                        int shared = 0;
                        for (Long fp : chunkFingerprints) {
                            if (msg.fingerprints.contains(fp)) shared++;
                        }
                        containment = (double) shared / chunkFingerprints.size();
                    }
                    if (containment < 0.30) continue;
                }
            }

            SimilarityEngine.EvaluationContext ctx = SimilarityEngine.EvaluationContext.builder()
                    .fileContent(chunk.getFileContent())
                    .filePath(chunk.getFilePath())
                    .addedLineCount(chunk.getFileAddedLineCount())
                    .chunkStartLine(chunk.getStartLine())
                    .chunkEndLine(chunk.getEndLine())
                    .normalizedAi(msg.normalizedContent)
                    .aiLineMapping(msg.lineMapping)
                    .chunkLineMapping(chunkLineMapping)
                    .aiFingerprints(msg.fingerprints.isEmpty() ? null : msg.fingerprints)
                    .chunkFingerprints(chunkFingerprints.isEmpty() ? null : chunkFingerprints)
                    .build();

            EvaluationResult result = similarityEngine.evaluateChunk(
                    msg.original.getRawContent(), chunk.getContent(), ctx);


            // Collect all messages with >= threshold contribution (L2 score basis) and >= minLines exact contribution
            Double l2Score = result.getDetails().get("l2LcsScore");
            double effectiveL2Score = l2Score != null ? l2Score : result.getScore();

            boolean isSingleLineMatch = false;
            if (chunkLineMapping.getNormalizedLines().size() == 1) {
                String normLine = chunkLineMapping.getNormalizedLines().get(0);
                if (normLine.length() >= pipelineConfig.getSingleLineThreshold()
                        && result.getExactContributedLines() == 1) {
                    isSingleLineMatch = true;
                }
            }

            double evidenceWeight = result.getDetails().getOrDefault("evidenceWeight", 0.0);
            boolean qualified = result.getMatchType() != MatchType.NONE &&
                    (effectiveL2Score >= multiMsgThreshold ||
                            result.getExactContributedLines() >= multiMsgMinLines ||
                            evidenceWeight >= pipelineConfig.getMinEvidenceWeight() ||
                            isSingleLineMatch);
            if (qualified) {
                CandidateMatch candidate = new CandidateMatch(msg.original.getMessageId(), result);
                candidates.add(candidate);
                if (bestCandidate == null || result.getScore() > bestCandidate.result.getScore()) {
                    bestCandidate = candidate;
                }
            }

            // No early exit on the first STRICT: a later message may explain
            // the chunk better (more lines, higher evidence). Only stop when
            // a STRICT match already covers every distinctive chunk line.
            if (result.getMatchType() == MatchType.STRICT
                    && !chunkDistinctiveLines.isEmpty()
                    && result.getDetails().getOrDefault("matchedNonTrivialLines", 0.0)
                            >= chunkDistinctiveLines.size()) {
                break;
            }
        }
        // NOTE: bestCandidate is deliberately NOT force-added to candidates.
        // A message that fails the qualification thresholds above (e.g. one
        // boilerplate line in a large chunk) must not drive attribution.

        // Sort candidates by the number of matched lines descending.
        // If the number of matched lines is the same, sort by score descending.
        candidates.sort((c1, c2) -> {
            int len1 = c1.result.getContributedLineIndices() != null ? c1.result.getContributedLineIndices().size() : 0;
            int len2 = c2.result.getContributedLineIndices() != null ? c2.result.getContributedLineIndices().size() : 0;
            if (len1 != len2) {
                return Integer.compare(len2, len1); // Descending order of size
            }
            return Double.compare(c2.result.getScore(), c1.result.getScore()); // Descending order of score
        });

        // ── Greedy Set Cover / Deduplication ──
        // Keep STRICT even when contributedLineIndices is empty: fingerprint
        // STRICT can legitimately have zero whole-line LCS hits (rewrapped lines).
        List<CandidateMatch> filteredCandidates = new ArrayList<>();
        List<CandidateMatch> emptyIndexStrict = new ArrayList<>();
        Set<Integer> mergedLineIndices = new HashSet<>();
        for (CandidateMatch c : candidates) {
            Set<Integer> lineIndices = c.result.getContributedLineIndices();
            if (lineIndices == null || lineIndices.isEmpty()) {
                if (c.result.getMatchType() == MatchType.STRICT) {
                    emptyIndexStrict.add(c);
                }
                continue;
            }
            boolean contributesNewLines = false;
            for (int lineIdx : lineIndices) {
                if (!mergedLineIndices.contains(lineIdx)) {
                    contributesNewLines = true;
                    break;
                }
            }
            if (contributesNewLines) {
                filteredCandidates.add(c);
                mergedLineIndices.addAll(lineIndices);
            }
        }

        // Re-attach STRICT matches that had no line indices so attribution is not zeroed
        for (CandidateMatch c : emptyIndexStrict) {
            boolean already = filteredCandidates.stream()
                    .anyMatch(f -> f.messageId.equals(c.messageId));
            if (!already) {
                filteredCandidates.add(c);
            }
        }

        // Recalculate bestCandidate from the filtered candidates to keep it consistent
        bestCandidate = null;
        for (CandidateMatch c : filteredCandidates) {
            if (bestCandidate == null || c.result.getScore() > bestCandidate.result.getScore()) {
                bestCandidate = c;
            }
        }

        // ── Build attribution from best match ──
        String attribution = bestCandidate != null
                ? SimilarityEngine.matchTypeToAttribution(bestCandidate.result.getMatchType())
                : "none";

        // If no message met the threshold to claim this chunk, it's not attributed at all.
        if ("none".equals(attribution)) {
            return MatchResult.builder()
                    .chunk(chunk)
                    .bestMatch(null)
                    .matchedMessages(Collections.emptyList())
                    .matchedMessageIds("")
                    .attribution("none")
                    .contributedLines(0)
                    .build();
        }

        int totalLines = chunk.getEndLine() - chunk.getStartLine() + 1;
        double contributedLines;

        // Use union-merged line count instead of single-message count
        int unionContributedLines = mergedLineIndices.size();

        contributedLines = switch (attribution) {
            case "strict" ->
                // STRICT means fingerprint containment >= fastPass, not that
                // literally every line came from AI. Estimate from the
                // containment score, floored by the exact traced lines and
                // capped at the chunk's non-blank line count.
                    Math.min(
                            chunk.getNonBlankLineCount() > 0 ? chunk.getNonBlankLineCount() : totalLines,
                            Math.max(
                                    unionContributedLines,
                                    Math.round((chunk.getNonBlankLineCount() > 0
                                            ? chunk.getNonBlankLineCount() : totalLines)
                                            * bestCandidate.result.getScore())));
            case "fuzzy" ->
                // Fuzzy relies purely on exact traced lines (now union-merged)
                    unionContributedLines;
            case "deep_refactor" ->
                // Deep refactor: max of union lines vs structural estimate
                    Math.max(
                            unionContributedLines,
                            totalLines * bestCandidate.result.getScore()
                    );
            default -> 0;
        };

        // ── Build matchedMessages array ──
        List<MatchResult.MessageContribution> matchedMessages = filteredCandidates.stream()
                .map(c -> MatchResult.MessageContribution.builder()
                        .messageId(c.messageId)
                        .score(c.result.getScore())
                        .matchType(c.result.getMatchType().name())
                        .level(c.result.getLevel().name())
                        .details(c.result.getDetails())
                        .build())
                .sorted((a, b) -> Double.compare(b.getScore(), a.getScore()))
                .collect(Collectors.toList());

        String matchedMessageIds = matchedMessages.stream()
                .map(MatchResult.MessageContribution::getMessageId)
                .collect(Collectors.joining(","));

        MatchResult.BestMatch matchDetail = null;
        matchDetail = MatchResult.BestMatch.builder()
                .messageId(bestCandidate.messageId)
                .score(bestCandidate.result.getScore())
                .matchType(bestCandidate.result.getMatchType().name())
                .level(bestCandidate.result.getLevel().name())
                .details(bestCandidate.result.getDetails())
                .build();

        return MatchResult.builder()
                .chunk(chunk)
                .bestMatch(matchDetail)
                .matchedMessages(matchedMessages)
                .matchedMessageIds(matchedMessageIds)
                .attribution(attribution)
                .contributedLines(Math.round(contributedLines * 100.0) / 100.0)
                .build();
    }

    /**
     * Summarize results and save to DB.
     * Aligned with TS: summarize() in attribution.worker.ts
     */
    private boolean saveSummary(List<MatchResult> results, AttributionJobData jobData, long elapsedMs,
                              AttributionJob job, String workerId) {
        double totalAiContributedLines = results.stream()
                .mapToDouble(MatchResult::getContributedLines).sum();

        // ── Analyzed lines = non-blank lines only (matches exactContributedLines counting basis) ──
        int totalAnalyzedLines = results.stream()
                .mapToInt(r -> r.getChunk().getNonBlankLineCount())
                .sum();

        int diffLines = 0;
        int strictMatches = 0;
        int fuzzyMatches = 0;
        int deepRefactorMatches = 0;
        int noMatches = 0;

        for (MatchResult r : results) {
            String attr = r.getAttribution();
            if ("strict".equals(attr)) strictMatches++;
            else if ("fuzzy".equals(attr)) fuzzyMatches++;
            else if ("deep_refactor".equals(attr)) deepRefactorMatches++;
            else noMatches++;

            diffLines += (r.getChunk().getEndLine() - r.getChunk().getStartLine() + 1);
        }

        // ── Total code lines (from fileDetails) ──
        int totalCodeLines = 0;
        int skippedFileCount = 0;
        if (jobData.getFileDetails() != null) {
            for (var f : jobData.getFileDetails()) {
                if (f.getDiff() == null || f.getDiff().trim().isEmpty()) {
                    skippedFileCount++;
                }
                if (f.getCode() != null && !f.getCode().isEmpty()) {
                    // Count newlines + 1 (matching TS: (code.match(/\n/g)?.length ?? 0) + 1)
                    int lineCount = 1;
                    for (int i = 0; i < f.getCode().length(); i++) {
                        if (f.getCode().charAt(i) == '\n') lineCount++;
                    }
                    totalCodeLines += lineCount;
                }
            }
        }

        double ratio = totalAnalyzedLines > 0
                ? Math.round((totalAiContributedLines / totalAnalyzedLines) * 10000.0) / 10000.0
                : 0;

        AttributionReports resultRecord = null;
        if (jobData.getReportId() != null) {
            resultRecord = resultService.getById(jobData.getReportId());
        }
        if (resultRecord == null && jobData.getMergeId() != null) {
            String sysCode = jobData.getSysCode() != null ? jobData.getSysCode() : "";
            resultRecord = resultService.getOne(new LambdaQueryWrapper<AttributionReports>()
                    .eq(AttributionReports::getMergeId, jobData.getMergeId())
                    .eq(AttributionReports::getSysCode, sysCode));
        }
        if (resultRecord == null) {
            resultRecord = AttributionReports.builder()
                    .mergeId(jobData.getMergeId())
                    .repoName(jobData.getRepoName())
                    .userId(jobData.getUserId())
                    .sysCode(jobData.getSysCode() != null ? jobData.getSysCode() : "")
                    .title(jobData.getTitle())
                    .source(jobData.getSource())
                    .target(jobData.getTarget())
                    .createdAt(LocalDateTime.now())
                    .build();
        }

        resultRecord.setTotalCodeLines(totalCodeLines);
        resultRecord.setDiffLines(diffLines);
        resultRecord.setAnalyzedLines(totalAnalyzedLines);
        resultRecord.setAiContributedLines(Math.round(totalAiContributedLines * 100.0) / 100.0);
        resultRecord.setAiContributionRatio(ratio);
        resultRecord.setSkippedLines(0);
        resultRecord.setSkippedFileCount(skippedFileCount);
        resultRecord.setStrictMatches(strictMatches);
        resultRecord.setFuzzyMatches(fuzzyMatches);
        resultRecord.setDeepRefactorMatches(deepRefactorMatches);
        resultRecord.setNoMatches(noMatches);
        resultRecord.setElapsedMs((int) elapsedMs);

        List<AttributionChunkDetail> chunkDetails = new ArrayList<>();
        for (MatchResult r : results) {
            AttributionChunkDetail detail = AttributionChunkDetail.builder()
                    .reportId(resultRecord.getId())
                    .userId(r.getChunk().getUserId())
                    .filePath(r.getChunk().getFilePath())
                    .startLine(r.getChunk().getStartLine())
                    .endLine(r.getChunk().getEndLine())
                    .totalLines(r.getChunk().getEndLine() - r.getChunk().getStartLine() + 1)
                    .analyzedLines(r.getChunk().getNonBlankLineCount())
                    .attribution(r.getAttribution())
                    .contributedLines(r.getContributedLines())
                    .matchedMessageId(r.getBestMatch() != null ? r.getBestMatch().getMessageId() : null)
                    .matchedMessageIds(r.getMatchedMessageIds().isEmpty() ? null : r.getMatchedMessageIds())
                    .score(r.getBestMatch() != null ? r.getBestMatch().getScore() : 0.0)
                    .matchType(r.getBestMatch() != null ? r.getBestMatch().getMatchType() : "NONE")
                    .level(r.getBestMatch() != null ? r.getBestMatch().getLevel() : "FAILED_ALL")
                    .build();
            chunkDetails.add(detail);
        }

        // Extend the lease before the write so a long pipeline run is not
        // reclaimed by another worker mid-save.
        if (job != null) {
            jobService.extendLease(job, workerId);
        }
        // Generation-guarded save: stale jobs discard their results instead
        // of overwriting a newer generation's report/chunk details.
        boolean applied = resultService.saveReportWithChunkDetails(
                resultRecord, chunkDetails, jobData.getGeneration());

        log.info("[Worker] Finished processing job for mergeId: {}. AI Contributed Lines: {}, Ratio: {}, applied: {}",
                jobData.getMergeId(), totalAiContributedLines, ratio, applied);
        return applied;
    }

    @PreDestroy
    public void destroy() {
        isRunning = false;
        log.info("[Worker] Shutting down AttributionWorker gracefully...");
        if (executorService != null) {
            executorService.shutdown();
            try {
                if (!executorService.awaitTermination(10, TimeUnit.SECONDS)) {
                    log.warn("[Worker] ExecutorService did not terminate gracefully in 10s, forcing shutdown...");
                    executorService.shutdownNow();
                }
            } catch (InterruptedException e) {
                log.warn("[Worker] Graceful shutdown interrupted, forcing shutdown...");
                executorService.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        log.info("[Worker] AttributionWorker graceful shutdown completed.");
    }

    boolean isSameFileName(String pathA, String pathB) {
        if (pathA == null || pathB == null) {
            return false;
        }
        String pA = pathA.trim().replace('\\', '/');
        String pB = pathB.trim().replace('\\', '/');
        if (pA.equalsIgnoreCase(pB)) {
            return true;
        }
        String nameA = pA.substring(pA.lastIndexOf('/') + 1);
        String nameB = pB.substring(pB.lastIndexOf('/') + 1);
        return nameA.equalsIgnoreCase(nameB);
    }

    // ── Internal helper classes ──

    /**
     * Pre-normalized AI message with LineMapping for reuse across chunks.
     */
    static class NormalizedAiMessage {
        final AiMessageDto original;
        final String normalizedContent;
        final LineMapping lineMapping;
        /** Cached Winnowing fingerprints, computed once per job. */
        final Set<Long> fingerprints;
        /** Cached set of distinctive (non-boilerplate) normalized lines. */
        final Set<String> distinctiveLines;

        NormalizedAiMessage(AiMessageDto original, String normalizedContent, LineMapping lineMapping) {
            this(original, normalizedContent, lineMapping, Collections.emptySet(), Collections.emptySet());
        }

        NormalizedAiMessage(AiMessageDto original, String normalizedContent, LineMapping lineMapping,
                            Set<Long> fingerprints, Set<String> distinctiveLines) {
            this.original = original;
            this.normalizedContent = normalizedContent;
            this.lineMapping = lineMapping;
            this.fingerprints = fingerprints != null ? fingerprints : Collections.emptySet();
            this.distinctiveLines = distinctiveLines != null ? distinctiveLines : Collections.emptySet();
        }
    }

    /**
     * Internal candidate match for multi-message tracking.
     */
    private static class CandidateMatch {
        final String messageId;
        final EvaluationResult result;

        CandidateMatch(String messageId, EvaluationResult result) {
            this.messageId = messageId;
            this.result = result;
        }
    }
}
