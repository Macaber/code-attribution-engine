package com.macaber.attribution.core;

import lombok.Builder;
import lombok.Data;
import lombok.Getter;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SimilarityEngine — 3-layer escalation pipeline for code attribution.
 *
 * Funnel architecture:
 *   L1 Winnowing (fast)  → fast-pass / fast-fail / continue →
 *   L2 Line LCS (medium) → fast-pass / continue →
 *   L3 AST Features (heavy, conditional)
 *
 * Aligned with TS: src/domains/attribution/similarity-engine.ts
 */
public class SimilarityEngine {
    /**
     * -- GETTER --
     *  Expose normalizer for worker pre-normalization.
     */
    @Getter
    private final Normalizer normalizer;
    private final Winnowing winnowing;
    private final LCS lcs;
    private final PipelineConfig config;
    private final int winnowingMinLength;
    private final SimilarityWeights weights;

    private static final double THRESHOLD_STRICT = 0.95;
    private static final double THRESHOLD_FUZZY = 0.60;

    public SimilarityEngine(
            SimilarityWeights weights,
            WinnowingConfig winnowingConfig,
            LcsConfig lcsConfig,
            PipelineConfig pipelineConfig) {

        this.normalizer = new Normalizer();
        this.winnowing = new Winnowing(winnowingConfig);
        this.winnowingMinLength = winnowingConfig != null ? winnowingConfig.getKgramLength() : 5;
        this.lcs = new LCS(lcsConfig);
        this.weights = weights != null ? weights : new SimilarityWeights();
        this.config = pipelineConfig != null ? pipelineConfig : new PipelineConfig();
    }

    @Data
    @Builder
    public static class EvaluationContext {
        private String fileContent;
        private String filePath;
        private int addedLineCount;
        private Integer chunkStartLine;
        private Integer chunkEndLine;
        /** Pre-calculated normalized AI text (for Winnowing) */
        private String normalizedAi;
        /** Pre-calculated line mapping for AI code */
        private LineMapping aiLineMapping;
        /** Pre-calculated line mapping for diff chunk */
        private LineMapping chunkLineMapping;
        /** Pre-calculated Winnowing fingerprints of the AI code (cache across chunks) */
        private java.util.Set<Long> aiFingerprints;
        /** Pre-calculated Winnowing fingerprints of the diff chunk (cache across messages) */
        private java.util.Set<Long> chunkFingerprints;
    }

    /**
     * Evaluate a diff chunk against AI code using the escalation pipeline.
     *
     * Each layer can short-circuit with a fast-pass (high confidence match)
     * or fast-fail (clearly no match). Only ambiguous cases escalate.
     *
     * Aligned with TS: evaluateChunk() in similarity-engine.ts
     *
     * @param aiCode           Raw AI-generated code
     * @param diffChunkContent Raw diff chunk content (added lines)
     * @param options          Optional context for L3 analysis and pre-calculated mappings
     * @return EvaluationResult with score, matchType, level, and per-layer details
     */
    public EvaluationResult evaluateChunk(String aiCode, String diffChunkContent, EvaluationContext options) {
        // Use pre-calculated mappings if available, otherwise calculate
        LineMapping aiLineMapping = (options != null && options.getAiLineMapping() != null)
                ? options.getAiLineMapping()
                : normalizer.normalizeToLines(aiCode);
        String normalizedAi = (options != null && options.getNormalizedAi() != null)
                ? options.getNormalizedAi()
                : aiLineMapping.getNormalizedText();
        LineMapping chunkLineMapping = (options != null && options.getChunkLineMapping() != null)
                ? options.getChunkLineMapping()
                : normalizer.normalizeToLines(diffChunkContent);
        String normalizedChunk = chunkLineMapping.getNormalizedText();

        if (normalizedAi == null || normalizedAi.isEmpty() || normalizedChunk == null || normalizedChunk.isEmpty()) {
            return EvaluationResult.builder()
                    .score(0)
                    .matchType(MatchType.NONE)
                    .level(PipelineLevel.FAILED_ALL)
                    .details(new HashMap<>())
                    .exactContributedLines(0)
                    .contributedLineIndices(new HashSet<>())
                    .build();
        }

        // ── Evidence bookkeeping helpers ──
        // A matched line only counts as attribution evidence when the line
        // itself is distinctive (see LineEvidence). Boilerplate lines
        // (braces, imports, return null;, getter signatures, bare tags)
        // have weight 0 and can never, on their own, classify a chunk.
        int chunkNonTrivialLines = 0;
        for (String line : chunkLineMapping.getNormalizedLines()) {
            if (LineEvidence.isNonTrivial(line)) chunkNonTrivialLines++;
        }

        // ═════════════════════════════════════════════════════
        // L1: Winnowing — Document fingerprint (ultra fast)
        // Runs BEFORE the line LCS so clearly-unrelated pairs are rejected
        // without paying for DP. Uses Containment rather than Jaccard:
        // |fpDiff ∩ fpAI| / |fpDiff|
        // ═════════════════════════════════════════════════════
        boolean isShortText =
                normalizedChunk.length() < winnowingMinLength ||
                normalizedAi.length() < winnowingMinLength;

        double l1Score = 0.0;
        int chunkFingerprintCount = 0;
        Map<String, Double> details = new HashMap<>();

        if (!isShortText) {
            Set<Long> fpAi = (options != null && options.getAiFingerprints() != null)
                    ? options.getAiFingerprints()
                    : winnowing.getFingerprints(normalizedAi);
            Set<Long> fpDiff = (options != null && options.getChunkFingerprints() != null)
                    ? options.getChunkFingerprints()
                    : winnowing.getFingerprints(normalizedChunk);
            chunkFingerprintCount = fpDiff.size();

            if (!fpDiff.isEmpty()) {
                int contained = 0;
                for (long fp : fpDiff) {
                    if (fpAi.contains(fp)) contained++;
                }
                l1Score = (double) contained / fpDiff.size();
            }
        }
        details.put("l1WinnowingScore", l1Score);

        // Cheap exact-overlap probe (hash set intersection over distinctive
        // lines) so the L1 fast-fail below does not need the LCS DP, and so
        // a few copied lines buried in a large chunk are never masked.
        boolean hasDistinctiveExactOverlap = false;
        {
            Set<String> aiLineSet = new HashSet<>(aiLineMapping.getNormalizedLines());
            for (String line : chunkLineMapping.getNormalizedLines()) {
                if (LineEvidence.isNonTrivial(line) && aiLineSet.contains(line)) {
                    hasDistinctiveExactOverlap = true;
                    break;
                }
            }
        }

        if (!isShortText
                && l1Score <= config.getL1().getFastFail()
                && !hasDistinctiveExactOverlap) {
            return EvaluationResult.builder()
                    .score(0)
                    .matchType(MatchType.NONE)
                    .level(PipelineLevel.L1)
                    .details(details)
                    .exactContributedLines(0)
                    .contributedLineIndices(new HashSet<>())
                    .lineMatches(new java.util.ArrayList<>())
                    .build();
        }

        // ── Line-level LCS: each normalized line is an atomic comparison unit ──
        List<LCS.LcsLineMatch> matches = lcs.calculateTraceableLcsLineMatches(
                aiLineMapping.getNormalizedLines(), chunkLineMapping.getNormalizedLines()
        );

        int exactContributedLines = matches.size();
        Set<Integer> contributedLineIndices = new HashSet<>();
        List<Map<String, Integer>> lineMatches = new java.util.ArrayList<>();
        double evidenceWeight = 0.0;
        int matchedNonTrivialLines = 0;
        for (LCS.LcsLineMatch match : matches) {
            int origTgt = chunkLineMapping.getOriginalLineIndices().get(match.getTgtIndex());
            int origRef = aiLineMapping.getOriginalLineIndices().get(match.getRefIndex());
            contributedLineIndices.add(origTgt);
            lineMatches.add(Map.of("chunkLineIdx", origTgt, "aiLineIdx", origRef));
            String matchedLine = chunkLineMapping.getNormalizedLines().get(match.getTgtIndex());
            double w = LineEvidence.weight(matchedLine);
            evidenceWeight += w;
            if (w > 0) matchedNonTrivialLines++;
        }
        details.put("evidenceWeight", evidenceWeight);
        details.put("matchedNonTrivialLines", (double) matchedNonTrivialLines);

        // ── Minimum-evidence gate ──
        // Classification requires enough distinctive matched material:
        // either the summed evidence weight reaches the configured minimum,
        // or at least two distinctive lines covering at least half of the
        // chunk's distinctive lines matched, or the chunk is a single
        // distinctive line that matched in full.
        boolean strictEligible = !isShortText
                && normalizedChunk.length() >= config.getL1().getStrictMinNormalizedLength()
                && chunkFingerprintCount >= config.getL1().getStrictMinFingerprints()
                && chunkNonTrivialLines >= config.getL1().getStrictMinNonTrivialLines();
        // Rewrapped code can have zero whole-line matches yet near-total
        // fingerprint containment; that is strong evidence on its own, but
        // only for chunks large enough to pass the STRICT gate above.
        boolean fingerprintEvidence = strictEligible && l1Score >= config.getL1().getFastPass();
        boolean evidenceSufficient = fingerprintEvidence
                || evidenceWeight >= config.getMinEvidenceWeight()
                || (matchedNonTrivialLines >= 2
                    && evidenceWeight >= 0.5
                    && chunkNonTrivialLines > 0
                    && (double) matchedNonTrivialLines / chunkNonTrivialLines >= 0.5)
                || (chunkNonTrivialLines == 1
                    && matchedNonTrivialLines == 1
                    && evidenceWeight >= 0.65);
        if (!evidenceSufficient) {
            details.put("l2LcsScore", 0.0);
            details.put("evidenceFiltered", 1.0);
            return EvaluationResult.builder()
                    .score(0)
                    .matchType(MatchType.NONE)
                    .level(PipelineLevel.L2)
                    .details(details)
                    .exactContributedLines(0)
                    .contributedLineIndices(new HashSet<>())
                    .lineMatches(new java.util.ArrayList<>())
                    .build();
        }

        // ── STRICT gate ──
        // High fingerprint containment only means STRICT when there is
        // enough material for the statistic to mean anything. Tiny chunks
        // (one import, a 3-line getter) trivially reach containment 1.0;
        // they fall through to L2 and are classified FUZZY at most.
        if (fingerprintEvidence) {
            return EvaluationResult.builder()
                    .score(l1Score)
                    .matchType(MatchType.STRICT)
                    .level(PipelineLevel.L1)
                    .details(details)
                    .exactContributedLines(exactContributedLines)
                    .contributedLineIndices(contributedLineIndices)
                    .lineMatches(lineMatches)
                    .build();
        }

        // ═════════════════════════════════════════════════════
        // L2: Line LCS — matched lines / total non-blank lines in the chunk
        // ═════════════════════════════════════════════════════
        double l2Score = chunkLineMapping.getNonBlankLineCount() > 0
                ? (double) exactContributedLines / chunkLineMapping.getNonBlankLineCount()
                : 0;
        details.put("l2LcsScore", l2Score);

        if (l2Score >= config.getL2().getFastPass()) {
            return EvaluationResult.builder()
                    .score(l2Score)
                    .matchType(MatchType.FUZZY)
                    .level(PipelineLevel.L2)
                    .details(details)
                    .exactContributedLines(exactContributedLines)
                    .contributedLineIndices(contributedLineIndices)
                    .lineMatches(lineMatches)
                    .build();
        }

        return buildFallbackResult(l1Score, l2Score, exactContributedLines, contributedLineIndices, lineMatches, details);
    }

    /**
     * Build a fallback result using L1+L2 scores and exact line tracking when L3 is skipped or fails.
     *
     * Aligned with TS: buildFallbackResult() in similarity-engine.ts
     */
    private EvaluationResult buildFallbackResult(
            double l1Score,
            double l2Score,
            int exactContributedLines,
            Set<Integer> contributedLineIndices,
            List<Map<String, Integer>> lineMatches,
            Map<String, Double> details) {

        double combinedScore = weights.getWinnowing() * l1Score + weights.getLcs() * l2Score;
        MatchType matchType = MatchType.NONE;

        // Exact copied lines classify as FUZZY only after passing the
        // minimum-evidence gate in evaluateChunk (details carry the weight).
        double evidenceWeight = details.getOrDefault("evidenceWeight", 0.0);
        if (exactContributedLines > 0 && evidenceWeight > 0) {
            matchType = MatchType.FUZZY;
        } else {
            if (combinedScore >= THRESHOLD_STRICT) matchType = MatchType.STRICT;
            else if (combinedScore >= THRESHOLD_FUZZY) matchType = MatchType.FUZZY;
        }

        return EvaluationResult.builder()
                .score(matchType == MatchType.NONE ? 0 : Math.max(combinedScore, l2Score))
                .matchType(matchType)
                .level(PipelineLevel.L2)
                .details(details)
                .exactContributedLines(exactContributedLines)
                .contributedLineIndices(contributedLineIndices)
                .lineMatches(lineMatches)
                .build();
    }

    /** Winnowing fingerprints of already-normalized text, for caller-side caching. */
    public java.util.Set<Long> fingerprintsOf(String normalizedText) {
        if (normalizedText == null || normalizedText.length() < winnowingMinLength) {
            return java.util.Collections.emptySet();
        }
        return winnowing.getFingerprints(normalizedText);
    }

    /**
     * Map pipeline MatchType to attribution string.
     * Aligned with TS: matchTypeToAttribution() in similarity-engine.ts
     */
    public static String matchTypeToAttribution(MatchType matchType) {
        if (matchType == null) return "none";
        switch (matchType) {
            case STRICT: return "strict";
            case FUZZY: return "fuzzy";
            case DEEP_REFACTOR: return "deep_refactor";
            case NONE: return "none";
            default: return "none";
        }
    }

    /**
     * Legacy evaluate method for backward compatibility with existing tests.
     * @deprecated Use evaluateChunk() for pipeline evaluation.
     */
    @Deprecated
    public LegacyResult evaluate(String aiCode, String commitCode) {
        String normalizedAi = normalizer.normalizeText(aiCode);
        String normalizedCommit = normalizer.normalizeText(commitCode);

        if (normalizedAi == null || normalizedAi.isEmpty() || normalizedCommit == null || normalizedCommit.isEmpty()) {
            return new LegacyResult(0, 0, 0);
        }

        double winnowingScore = winnowing.calculateScore(normalizedAi, normalizedCommit);
        double lcsScore = lcs.calculateScore(normalizedAi, normalizedCommit);
        double combinedScore = weights.getWinnowing() * winnowingScore + weights.getLcs() * lcsScore;

        return new LegacyResult(winnowingScore, lcsScore, combinedScore);
    }

    @Data
    public static class LegacyResult {
        private final double winnowingScore;
        private final double lcsScore;
        private final double combinedScore;

        public LegacyResult(double winnowingScore, double lcsScore, double combinedScore) {
            this.winnowingScore = winnowingScore;
            this.lcsScore = lcsScore;
            this.combinedScore = combinedScore;
        }
    }

    /**
     * Classify a combined score into an attribution category.
     * @deprecated Use matchType from EvaluationResult instead.
     */
    @Deprecated
    public static String classify(double combinedScore) {
        if (combinedScore >= THRESHOLD_STRICT) return "strict";
        if (combinedScore >= THRESHOLD_FUZZY) return "fuzzy";
        return "none";
    }

}
