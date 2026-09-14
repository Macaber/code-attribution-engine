package com.macaber.attribution.core;

import com.macaber.attribution.dto.MergeFileDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class AttributionFilterTest {

    private PipelineConfig pipelineConfig;
    private AttributionFilter filter;

    @BeforeEach
    void setUp() {
        pipelineConfig = new PipelineConfig();
        // Set standard defaults manually since we are not running a full Spring boot context
        pipelineConfig.setFilterEnabled(true);
        pipelineConfig.setExcludeExtensions(Arrays.asList(
                "log", "txt", "png", "jpg", "jpeg", "gif", "pdf", "zip", "tar", "gz", "exe", "dll", "so",
                "bin", "woff", "ttf", "class", "jar", "lock", "csv", "tsv", "xlsx"
        ));
        pipelineConfig.setMaxFileSizeKb(500);
        pipelineConfig.setMaxDiffSizeKb(100);
        pipelineConfig.setMaxFileLines(5000);
        pipelineConfig.setFilterBinary(true);
        pipelineConfig.setFilterLogs(true);

        filter = new AttributionFilter(pipelineConfig);
    }

    @Test
    void testShouldNotFilter_ValidJavaFile() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/main/java/com/macaber/attribution/core/SimilarityEngine.java");
        file.setCode("package com.macaber.attribution.core;\n\npublic class SimilarityEngine {\n}");
        file.setDiff("@@ -1,3 +1,3 @@\n+public class SimilarityEngine {\n}");

        assertFalse(filter.shouldFilter(file));
    }

    @Test
    void testShouldNotFilter_MarkdownFile() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("AGENT.md");
        file.setCode("# CodeGraph\nThis project is cool.");
        file.setDiff("@@ -1,2 +1,3 @@\n # CodeGraph\n+This project is cool.");

        assertFalse(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_ExcludedExtension() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("logs/app.log");
        file.setCode("some log content");
        file.setDiff("some diff");

        assertTrue(filter.shouldFilter(file));

        MergeFileDetail imageFile = new MergeFileDetail();
        imageFile.setPath("assets/logo.png");
        assertTrue(filter.shouldFilter(imageFile));
    }

    @Test
    void testShouldFilter_BinaryIndicatorInDiff() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("bin/program");
        file.setDiff("Binary files a/bin/program and b/bin/program differ\n");

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_NullBytesInContent() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("data/cache.dat");
        file.setCode("some text \0 with null byte");
        file.setDiff("diff \0");

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_OverLimitFileSize() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/LargeFile.data");

        // Build a string slightly over 500KB
        char[] chars = new char[501 * 1024];
        Arrays.fill(chars, 'a');
        file.setCode(new String(chars));
        file.setDiff("diff content");

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_OverLimitDiffSize() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/LargeDiff.data");
        file.setCode("short code");

        // Build a diff slightly over 100KB
        char[] chars = new char[101 * 1024];
        Arrays.fill(chars, 'a');
        file.setDiff(new String(chars));

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_OverLimitLinesCount() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/LongFile.data");

        // 5001 lines of short code
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= 5000; i++) {
            sb.append("line\n");
        }
        file.setCode(sb.toString());
        file.setDiff("diff content");

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldNotFilter_LargeCodeFile() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/STMS_FlowOne.vue");

        // 6000 lines of code
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= 6000; i++) {
            sb.append("console.log('line');\n");
        }
        file.setCode(sb.toString());
        file.setDiff("diff content");

        assertFalse(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_LogFileByContentDetection() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("data/output.txt"); // txt is in excluded extensions by default, but let's test content matching

        // Content clearly looks like a log with timestamps and levels
        String content = "2026-05-22 14:46:03.123 [INFO] Application started\n" +
                "2026-05-22 14:46:04.223 [DEBUG] Initializing bean\n" +
                "2026-05-25 14:49:44.000 [WARN] Rate limit reached\n" +
                "2026-05-25 14:50:00.000 [ERROR] Connection failed\n";
        file.setCode(content);
        file.setDiff(content);

        assertTrue(filter.shouldFilter(file));
    }

    @Test
    void testShouldNotFilter_IfFilterDisabled() {
        pipelineConfig.setFilterEnabled(false);

        MergeFileDetail file = new MergeFileDetail();
        file.setPath("logs/app.log");
        file.setCode("some log content");

        assertFalse(filter.shouldFilter(file));
    }

    @Test
    void testShouldFilter_ExcludeFilenames_PackageLockJson() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("package-lock.json");
        file.setCode("{\"name\": \"test\", \"lockfileVersion\": 3}");
        file.setDiff("@@ -1,3 +1,3 @@");

        assertTrue(filter.shouldFilter(file), "package-lock.json should be filtered even though extension is json");
    }

    @Test
    void testShouldFilter_ExcludeFilenames_GoSumAndNestedPath() {
        MergeFileDetail file1 = new MergeFileDetail();
        file1.setPath("go.sum");
        file1.setCode("github.com/pkg/errors v0.9.1 h1:...");
        file1.setDiff("@@ -0,0 +1,1 @@");
        assertTrue(filter.shouldFilter(file1), "go.sum should be filtered");

        MergeFileDetail file2 = new MergeFileDetail();
        file2.setPath("frontend/web/package-lock.json");
        file2.setCode("{\"lockfileVersion\": 2}");
        file2.setDiff("diff");
        assertTrue(filter.shouldFilter(file2), "nested package-lock.json should be filtered");

        MergeFileDetail file3 = new MergeFileDetail();
        file3.setPath("pnpm-lock.yaml");
        file3.setCode("lockfileVersion: '6.0'");
        file3.setDiff("diff");
        assertTrue(filter.shouldFilter(file3), "pnpm-lock.yaml should be filtered even though extension is yaml");
    }

    @Test
    void testShouldFilter_ExcludePaths() {
        // vendor/
        MergeFileDetail file1 = new MergeFileDetail();
        file1.setPath("vendor/github.com/gin-gonic/gin/gin.go");
        file1.setCode("package gin");
        file1.setDiff("diff");
        assertTrue(filter.shouldFilter(file1), "vendor path should be filtered");

        // nested Pods/
        MergeFileDetail file2 = new MergeFileDetail();
        file2.setPath("ios/Pods/AFNetworking/AFNetworking.m");
        file2.setCode("#import \"AFNetworking.h\"");
        file2.setDiff("diff");
        assertTrue(filter.shouldFilter(file2), "Pods directory should be filtered");

        // dist/
        MergeFileDetail file3 = new MergeFileDetail();
        file3.setPath("dist/bundle.js");
        file3.setCode("console.log('bundled');");
        file3.setDiff("diff");
        assertTrue(filter.shouldFilter(file3), "dist directory should be filtered");

        // node_modules/
        MergeFileDetail file4 = new MergeFileDetail();
        file4.setPath("node_modules/vue/dist/vue.js");
        file4.setCode("module.exports = {};");
        file4.setDiff("diff");
        assertTrue(filter.shouldFilter(file4), "node_modules directory should be filtered");
    }

    @Test
    void testShouldFilter_ExcludePatterns() {
        // minified JS
        MergeFileDetail minJs = new MergeFileDetail();
        minJs.setPath("static/js/app.min.js");
        minJs.setCode("var a=1;");
        minJs.setDiff("diff");
        assertTrue(filter.shouldFilter(minJs), "*.min.js should be filtered");

        // minified CSS
        MergeFileDetail minCss = new MergeFileDetail();
        minCss.setPath("assets/style.min.css");
        minCss.setCode("body{margin:0}");
        minCss.setDiff("diff");
        assertTrue(filter.shouldFilter(minCss), "*.min.css should be filtered");

        // Protobuf generated code
        MergeFileDetail pbGo = new MergeFileDetail();
        pbGo.setPath("api/v1/user.pb.go");
        pbGo.setCode("package v1");
        pbGo.setDiff("diff");
        assertTrue(filter.shouldFilter(pbGo), "*.pb.go should be filtered");

        // Python protobuf
        MergeFileDetail pbPy = new MergeFileDetail();
        pbPy.setPath("protos/service_pb2.py");
        pbPy.setCode("# -*- coding: utf-8 -*-");
        pbPy.setDiff("diff");
        assertTrue(filter.shouldFilter(pbPy), "*_pb2.py should be filtered");

        // Source map
        MergeFileDetail mapFile = new MergeFileDetail();
        mapFile.setPath("bundle.js.map");
        mapFile.setCode("{\"version\":3}");
        mapFile.setDiff("diff");
        assertTrue(filter.shouldFilter(mapFile), "*.map should be filtered");
    }

    @Test
    void testShouldFilter_CodeExtensionExceedsHardLineLimit() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/GeneratedMegaCode.java");

        // 10001 lines of code exceeds hard limit of 10,000 lines
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= 10000; i++) {
            sb.append("int a = ").append(i).append(";\n");
        }
        file.setCode(sb.toString());
        file.setDiff("diff content");

        assertTrue(filter.shouldFilter(file), "Code file exceeding hard line limit (10,000) should be filtered");
    }

    @Test
    void testShouldFilter_CodeExtensionExceedsHardFileSizeLimit() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/GiantClass.java");

        // 2049 KB exceeds 2048 KB hard limit
        char[] chars = new char[2049 * 1024];
        Arrays.fill(chars, 'x');
        file.setCode(new String(chars));
        file.setDiff("diff content");

        assertTrue(filter.shouldFilter(file), "Code file exceeding hard file size limit (2048 KB) should be filtered");
    }

    @Test
    void testShouldNotFilter_CodeExtensionWithinHardLimit() {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/LargeController.java");

        // 7000 lines is over soft limit (5000) but within hard limit (10000)
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= 7000; i++) {
            sb.append("System.out.println(\"line\");\n");
        }
        file.setCode(sb.toString());
        file.setDiff("diff content");

        assertFalse(filter.shouldFilter(file), "Valid code file within hard limit should pass filter");
    }
}
