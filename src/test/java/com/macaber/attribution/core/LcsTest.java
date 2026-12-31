package com.macaber.attribution.core;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LcsTest {

    @Test
    void testCalculateLcsLength() {
        LCS lcs = new LCS();
        assertEquals(2, lcs.calculateLcsLength("abc", "acd"));
        assertEquals(3, lcs.calculateLcsLength("stone", "longest"));
        assertEquals(0, lcs.calculateLcsLength("", "abc"));
        assertEquals(0, lcs.calculateLcsLength(null, "abc"));
    }

    @Test
    void testCalculateTraceableLcs() {
        LCS lcs = new LCS();
        List<Integer> indices = lcs.calculateTraceableLcs("abc", "acd");
        assertEquals(List.of(0, 1), indices); // 'a' at 0, 'c' at 1 in "acd"
    }

    @Test
    void testCalculateTraceableLcs_EmptyInput() {
        LCS lcs = new LCS();
        assertEquals(List.of(), lcs.calculateTraceableLcs("", "abc"));
        assertEquals(List.of(), lcs.calculateTraceableLcs("abc", ""));
        assertEquals(List.of(), lcs.calculateTraceableLcs(null, "abc"));
    }

    @Test
    void testCalculateTraceableLcsLines() {
        LCS lcs = new LCS();

        // Exact line match
        List<String> refLines = Arrays.asList("inta=1;", "returnb;", "console.log();");
        List<String> tgtLines = Arrays.asList("inta=1;", "returnc;", "console.log();");

        List<Integer> matched = lcs.calculateTraceableLcsLines(refLines, tgtLines);
        // "inta=1;" matches at index 0, "console.log();" matches at index 2
        assertEquals(List.of(0, 2), matched);
    }

    @Test
    void testCalculateTraceableLcsLines_AllMatch() {
        LCS lcs = new LCS();

        List<String> refLines = Arrays.asList("line1", "line2", "line3");
        List<String> tgtLines = Arrays.asList("line1", "line2", "line3");

        List<Integer> matched = lcs.calculateTraceableLcsLines(refLines, tgtLines);
        assertEquals(List.of(0, 1, 2), matched);
    }

    @Test
    void testCalculateTraceableLcsLines_NoMatch() {
        LCS lcs = new LCS();

        List<String> refLines = Arrays.asList("aaa", "bbb", "ccc");
        List<String> tgtLines = Arrays.asList("xxx", "yyy", "zzz");

        List<Integer> matched = lcs.calculateTraceableLcsLines(refLines, tgtLines);
        assertEquals(List.of(), matched);
    }

    @Test
    void testCalculateTraceableLcsLines_EmptyInput() {
        LCS lcs = new LCS();
        assertEquals(List.of(), lcs.calculateTraceableLcsLines(List.of(), Arrays.asList("a")));
        assertEquals(List.of(), lcs.calculateTraceableLcsLines(Arrays.asList("a"), List.of()));
        assertEquals(List.of(), lcs.calculateTraceableLcsLines(null, Arrays.asList("a")));
    }

    @Test
    void testLineMatches_LargeInput_UsesSparsePathWithoutOom() {
        // 10k x 10k lines would be a 100M-cell (~400MB) DP matrix.
        // The circuit breaker must switch to the sparse LIS path.
        LcsConfig config = new LcsConfig();
        config.setMaxCells(1_000_000);
        LCS lcs = new LCS(config);

        java.util.List<String> ref = new java.util.ArrayList<>();
        java.util.List<String> tgt = new java.util.ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            ref.add("ref-line-" + i + "-distinctive-content");
            tgt.add("tgt-line-" + i + "-distinctive-content");
        }
        // Plant 50 shared lines in order.
        for (int k = 0; k < 50; k++) {
            String shared = "shared-line-" + k + "-distinctive-content";
            ref.set(100 + k * 100, shared);
            tgt.set(200 + k * 100, shared);
        }

        java.util.List<LCS.LcsLineMatch> matches = lcs.calculateTraceableLcsLineMatches(ref, tgt);
        assertEquals(50, matches.size());
        for (int k = 1; k < matches.size(); k++) {
            assertTrue(matches.get(k).getRefIndex() > matches.get(k - 1).getRefIndex());
            assertTrue(matches.get(k).getTgtIndex() > matches.get(k - 1).getTgtIndex());
        }
    }

    @Test
    void testLineMatches_DuplicateBoilerplateExplosion_StaysBounded() {
        LcsConfig config = new LcsConfig();
        config.setMaxCells(10_000);
        LCS lcs = new LCS(config);
        java.util.List<String> ref = java.util.Collections.nCopies(5_000, "}");
        java.util.List<String> tgt = java.util.Collections.nCopies(5_000, "}");

        java.util.List<LCS.LcsLineMatch> matches = lcs.calculateTraceableLcsLineMatches(ref, tgt);
        assertEquals(5_000, matches.size());
    }

    @Test
    void testCalculateScore() {
        LCS lcs = new LCS();
        assertEquals(1.0, lcs.calculateScore("abc", "abc"));
        assertEquals(0.0, lcs.calculateScore("abc", ""));
        assertEquals(0.0, lcs.calculateScore("", "abc"));
        assertTrue(lcs.calculateScore("abcdef", "ace") > 0.5);
    }
}
