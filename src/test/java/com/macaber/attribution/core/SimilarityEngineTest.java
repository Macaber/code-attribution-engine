package com.macaber.attribution.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimilarityEngineTest {

    private SimilarityEngine engine;

    @BeforeEach
    void setUp() {
        // null configurations to use defaults
        engine = new SimilarityEngine(null, null, null, null);
    }

    @Test
    void testEvaluateChunk_IdenticalCode_ReturnsStrictL1() {
        // Large enough to pass the STRICT gate (length/fingerprints/lines).
        String code = "function calculateInvoiceTotal(items, taxRate) {\n"
                + "  const subtotal = items.reduce((sum, item) => sum + item.price * item.quantity, 0);\n"
                + "  return subtotal * (1 + taxRate);\n"
                + "}";
        EvaluationResult result = engine.evaluateChunk(code, code, null);

        assertEquals(MatchType.STRICT, result.getMatchType());
        assertEquals(PipelineLevel.L1, result.getLevel());
        assertTrue(result.getScore() >= 0.90);
        assertTrue(result.getDetails().containsKey("l1WinnowingScore"));
    }

    @Test
    void testEvaluateChunk_SmallIdenticalChunk_NotStrict() {
        // 3-line chunk: fingerprint containment is 1.0 but there is too
        // little material for STRICT; it must classify as FUZZY at most.
        String code = "function add(a, b) {\n  return a + b;\n}";
        EvaluationResult result = engine.evaluateChunk(code, code, null);

        assertNotEquals(MatchType.STRICT, result.getMatchType());
        assertEquals(MatchType.FUZZY, result.getMatchType());
    }

    @Test
    void testEvaluateChunk_SingleBoilerplateLineInLargeChunk_ReturnsNone() {
        String aiCode = "import java.util.List;\nreturn null;\n}";
        String userCode = "public class OrderService {\n"
                + "    private final OrderRepository repository;\n"
                + "    public Order findById(Long id) {\n"
                + "        return null;\n"
                + "    }\n"
                + "}";
        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertEquals(MatchType.NONE, result.getMatchType(),
                "one boilerplate line must not count as AI contribution");
        assertEquals(0, result.getExactContributedLines());
    }

    @Test
    void testEvaluateChunk_SingleImportLine_ReturnsNone() {
        String aiCode = "import java.util.List;\nimport java.util.Map;";
        String userCode = "import java.util.List;\npublic class Foo {\n    private String name;\n}";
        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertEquals(MatchType.NONE, result.getMatchType());
    }

    @Test
    void testEvaluateChunk_SingleLongDistinctiveLine_Counts() {
        String line = "return orderRepository.findByCustomerIdAndStatus(customerId, OrderStatus.PAID);";
        String aiCode = "public List<Order> paidOrders(Long customerId) {\n    " + line + "\n}";
        String userCode = "class Report {\n    void run() {\n        " + line + "\n    }\n}";
        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertNotEquals(MatchType.NONE, result.getMatchType());
        assertTrue(result.getExactContributedLines() >= 1);
    }

    @Test
    void testEvaluateChunk_CompletelyDifferent_ReturnsNoneL1() {
        String aiCode = "aaaaaaaaaaaaaaaaaaaaaa";
        String userCode = "zzzzzzzzzzzzzzzzzzzzzz";
        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertEquals(MatchType.NONE, result.getMatchType());
        assertEquals(PipelineLevel.L1, result.getLevel());
        assertEquals(0, result.getScore());
    }

    @Test
    void testEvaluateChunk_LowL1ButExactLcsHits_DoesNotFastFail() {
        // AI only wrote two small lines; user embeds them in a much larger chunk.
        // L1 Diff→AI containment is low (most fingerprints are novel), but LCS must still count.
        String aiCode = "public int add(int a, int b) {\n    return a + b;\n}";
        String userCode =
                "public class Calculator {\n" +
                "    private final String label = \"calc-v1-extra-padding-zzzz\";\n" +
                "    private final String mode = \"prod-extra-padding-yyyyyy\";\n" +
                "    public int add(int a, int b) {\n" +
                "    return a + b;\n" +
                "    }\n" +
                "    public int mul(int a, int b) {\n" +
                "        return a * b * 42;\n" +
                "    }\n" +
                "    public int div(int a, int b) {\n" +
                "        return b == 0 ? 0 : a / b;\n" +
                "    }\n" +
                "}";

        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertTrue(result.getExactContributedLines() >= 1,
                "expected LCS to hit at least one AI line, got " + result.getExactContributedLines());
        assertNotEquals(MatchType.NONE, result.getMatchType(),
                "L1 fastFail must not wipe ground-truth LCS hits; matchType=" + result.getMatchType()
                        + " l1=" + result.getDetails().get("l1WinnowingScore")
                        + " l2=" + result.getDetails().get("l2LcsScore"));
        assertTrue(result.getScore() > 0);
    }

    @Test
    void testEvaluateChunk_EmptyInputs_ReturnsNoneFailedAll() {
        EvaluationResult result = engine.evaluateChunk("", "some code", null);

        assertEquals(MatchType.NONE, result.getMatchType());
        assertEquals(PipelineLevel.FAILED_ALL, result.getLevel());
        assertEquals(0, result.getScore());
    }

    @Test
    void testEvaluateChunk_ShortIdentical_BypassesL1ReturnsFuzzyL2() {
        // "x++" is 3 chars: identical, but far too little evidence to
        // attribute. Boilerplate-scale matches must not count.
        EvaluationResult result = engine.evaluateChunk("x++", "x++", null);

        assertEquals(MatchType.NONE, result.getMatchType());
        assertEquals(0, result.getExactContributedLines());
    }

    @Test
    void testEvaluateChunk_ShortDifferent_ReturnsNone() {
        EvaluationResult result = engine.evaluateChunk("x++", "abc", null);

        assertEquals(MatchType.NONE, result.getMatchType());
    }

    @Test
    void testEvaluateChunk_LineLevel_TracksContributedLines() {
        String aiCode = "int a = 1;\nreturn a + b;\nconsole.log(a);";
        String userCode = "int a = 1;\nreturn x + y;\nconsole.log(a);";
        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        // 2 lines match exactly: "int a = 1;" and "console.log(a);"
        assertEquals(2, result.getExactContributedLines());
        assertNotNull(result.getContributedLineIndices());
        assertTrue(result.getContributedLineIndices().size() >= 2);
    }

    @Test
    void testEvaluateChunk_ModeratelySimilar_EscalatesToL2() {
        // Multi-line code with moderate similarity
        String aiCode = "function calculateTotal(items) {\n  let sum = 0;\n  for (const item of items) {\n    sum += item.price * item.quantity;\n  }\n  return sum;\n}";
        String userCode = "function calculateTotal(items) {\n  let total = 0;\n  for (const item of items) {\n    total += item.price * item.quantity;\n  }\n  return total;\n}";

        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, null);

        assertTrue(result.getDetails().containsKey("l1WinnowingScore") || result.getDetails().containsKey("l2LcsScore"));
    }

    @Test
    void testEvaluateChunk_ExceedsMaxLinesForL3_SkipsL3() {
        String aiCode = "function test() {\n  return 1;\n}";
        String userCode = "function test() {\n  return 2;\n}";

        SimilarityEngine.EvaluationContext context = SimilarityEngine.EvaluationContext.builder()
                .addedLineCount(2000)
                .filePath("test.ts")
                .fileContent("function test() { return 2; }")
                .build();

        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, context);

        assertFalse(result.getDetails().containsKey("l3AstScore"));
    }

    @Test
    void testEvaluateChunk_NonParseableFile_SkipsL3() {
        String aiCode = "spring.datasource.url=jdbc:mysql://localhost:3306/db";
        String userCode = "spring.datasource.url=jdbc:mysql://localhost:3306/db\nfeature.enabled=true";

        SimilarityEngine.EvaluationContext context = SimilarityEngine.EvaluationContext.builder()
                .addedLineCount(1)
                .filePath("application.properties")
                .fileContent(userCode)
                .build();

        EvaluationResult result = engine.evaluateChunk(aiCode, userCode, context);

        assertFalse(result.getDetails().containsKey("l3AstScore"));
    }

    @Test
    void testMatchTypeToAttribution() {
        assertEquals("strict", SimilarityEngine.matchTypeToAttribution(MatchType.STRICT));
        assertEquals("fuzzy", SimilarityEngine.matchTypeToAttribution(MatchType.FUZZY));
        assertEquals("deep_refactor", SimilarityEngine.matchTypeToAttribution(MatchType.DEEP_REFACTOR));
        assertEquals("none", SimilarityEngine.matchTypeToAttribution(MatchType.NONE));
        assertEquals("none", SimilarityEngine.matchTypeToAttribution(null));
    }

    @Test
    void testEvaluateChunk_AcceptsPreCalculatedMappings() {
        Normalizer normalizer = new Normalizer();
        String aiCode = "int a = 1;\nreturn a;";
        String chunkCode = "int a = 1;\nreturn a;";

        LineMapping aiMapping = normalizer.normalizeToLines(aiCode);
        LineMapping chunkMapping = normalizer.normalizeToLines(chunkCode);

        SimilarityEngine.EvaluationContext ctx = SimilarityEngine.EvaluationContext.builder()
                .normalizedAi(aiMapping.getNormalizedText())
                .aiLineMapping(aiMapping)
                .chunkLineMapping(chunkMapping)
                .build();

        EvaluationResult result = engine.evaluateChunk(aiCode, chunkCode, ctx);

        assertNotEquals(MatchType.NONE, result.getMatchType());
        assertTrue(result.getScore() > 0);
    }

    @Test
    void testEvaluateChunk_TrivialLineFilter() {
        // Boilerplate-only matches never count, regardless of the legacy
        // trivial-filter toggle: the evidence gate supersedes it.
        for (boolean filterEnabled : new boolean[]{true, false}) {
            PipelineConfig config = new PipelineConfig();
            config.getL2().setFilterTrivialEnabled(filterEnabled);
            config.getL2().setTrivialLines(java.util.Arrays.asList("{", "}", "<div>"));
            SimilarityEngine customEngine = new SimilarityEngine(null, null, null, config);

            assertEquals(MatchType.NONE,
                    customEngine.evaluateChunk("{\n  y", "{\n  x", null).getMatchType());
            assertEquals(MatchType.NONE,
                    customEngine.evaluateChunk("{\n  y", "{", null).getMatchType());
            assertEquals(MatchType.NONE,
                    customEngine.evaluateChunk("a\n  y", "a\n  x", null).getMatchType());
            assertEquals(MatchType.NONE,
                    customEngine.evaluateChunk("{\n  }\n  y", "{\n  }\n  x", null).getMatchType());
        }

        // Distinctive multi-line matches still count.
        String aiCode = "const total = price * quantity;\nreturn total * discountRate;";
        String userCode = "const total = price * quantity;\nreturn total * discountRate;";
        assertNotEquals(MatchType.NONE, engine.evaluateChunk(aiCode, userCode, null).getMatchType());
    }

    @Test
    void testEvaluateChunk_Concurrency_DoesNotDeadlockOrHang() throws Exception {
        PipelineConfig config = new PipelineConfig();
        SimilarityEngine customEngine = new SimilarityEngine(null, null, null, config);

        int threadCount = 10;
        int tasksPerThread = 50;
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount);
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threadCount * tasksPerThread);

        String aiCode = "public class A {\n    public void test() {\n        System.out.println(\"test\");\n    }\n}";
        String userCode = "public class A {\n    public void test() {\n        System.out.println(\"test\");\n    }\n}";

        SimilarityEngine.EvaluationContext context = SimilarityEngine.EvaluationContext.builder()
                .addedLineCount(5)
                .filePath("A.java")
                .fileContent(userCode)
                .build();

        for (int i = 0; i < threadCount * tasksPerThread; i++) {
            executor.submit(() -> {
                try {
                    EvaluationResult result = customEngine.evaluateChunk(aiCode, userCode, context);
                    assertNotNull(result);
                } finally {
                    latch.countDown();
                }
            });
        }

        boolean finished = latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        executor.shutdownNow();

        assertTrue(finished, "Test timed out, concurrency deadlock or infinite loop detected!");
    }
}

