package com.macaber.attribution.core;

import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.List;

/**
 * Per-level threshold configuration for the escalation pipeline.
 * Aligned with TS: src/types/index.ts → PipelineConfig interface
 */
@Component
@Data
public class PipelineConfig {
    @Data
    public static class L1Config {
        private double fastPass = 0.90;
        private double fastFail = 0.15;
        /** STRICT requires at least this many normalized characters in the chunk. */
        private int strictMinNormalizedLength = 40;
        /** STRICT requires at least this many distinct Winnowing fingerprints. */
        private int strictMinFingerprints = 3;
        /** STRICT requires at least this many non-boilerplate lines in the chunk. */
        private int strictMinNonTrivialLines = 2;
    }
    @Data
    public class L2Config {
        private double fastPass = 0.80;
        private double fastFail = 0.30;

        public boolean isFilterTrivialEnabled() {
            return filterTrivialEnabled;
        }

        public void setFilterTrivialEnabled(boolean filterTrivialEnabled) {
            PipelineConfig.this.filterTrivialEnabled = filterTrivialEnabled;
        }

        public List<String> getTrivialLines() {
            return trivialLines;
        }

        public void setTrivialLines(List<String> trivialLines) {
            PipelineConfig.this.trivialLines = trivialLines;
        }

        public List<String> getNormalizedTrivialLines() {
            if (trivialLines == null) {
                return java.util.Collections.emptyList();
            }
            List<String> list = new java.util.ArrayList<>();
            for (String line : trivialLines) {
                if (line != null) {
                    String normalized = line.replaceAll("\\s+", "").toLowerCase();
                    if (!normalized.isEmpty()) {
                        list.add(normalized);
                    }
                }
            }
            return list;
        }
    }
    @Data
    public static class L3Config {
        private double pass = 0.60;
    }
    @Data
    public static class MultiMessageConfig {
        /** Minimum L2 score required for a message to be considered a multi-message contributor */
        private double threshold = 0.10;
        /** Minimum exact contributed lines required for a message to be considered a multi-message contributor */
        private int minLines = 3;
    }

    private L1Config l1 = new L1Config();
    private L2Config l2 = new L2Config();
    private L3Config l3 = new L3Config();
    private int maxLinesForL3 = 1000;
    /** Per-line match threshold to count a line as AI contributed */
    private double perLineMatchThreshold = 0.70;
    private MultiMessageConfig multiMessage = new MultiMessageConfig();

    /**
     * Minimum summed {@link LineEvidence} weight of matched lines before a
     * chunk may be classified as AI-contributed. Prevents a single
     * boilerplate line (brace, import, {@code return null;}, getter
     * signature) from counting as attribution evidence.
     */
    @Value("${attribution.evidence.min-weight:1.0}")
    private double minEvidenceWeight = 1.0;

    @Value("${attribution.l2.filter-trivial.enabled:false}")
    private boolean filterTrivialEnabled = false;

    @Value("${attribution.worker.single-line-threshold:20}")
    private int singleLineThreshold = 20;

    @Value("${attribution.l2.filter-trivial.lines:{,}}")
    private List<String> trivialLines = java.util.Arrays.asList("{", "}");

    @Value("${attribution.filter.enabled:true}")
    private boolean filterEnabled = true;

    @Value("${attribution.filter.exclude-filenames:package-lock.json,pnpm-lock.yaml,yarn.lock,bun.lockb,bun.lock,npm-shrinkwrap.json,go.sum,go.work.sum,Cargo.lock,composer.lock,Podfile.lock,Package.resolved,packages.lock.json,pubspec.lock,Pipfile.lock,poetry.lock,uv.lock,pdm.lock,schema.rb}")
    private List<String> excludeFilenames = java.util.Arrays.asList(
            "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "bun.lockb", "bun.lock",
            "npm-shrinkwrap.json", "go.sum", "go.work.sum", "Cargo.lock", "composer.lock",
            "Podfile.lock", "Package.resolved", "packages.lock.json", "pubspec.lock",
            "Pipfile.lock", "poetry.lock", "uv.lock", "pdm.lock", "schema.rb"
    );

    @Value("${attribution.filter.exclude-paths:vendor/,node_modules/,Pods/,dist/,build/,target/,out/,bin/,obj/,third_party/,thirdparty/,extern/,__snapshots__/,coverage/,.next/,.nuxt/}")
    private List<String> excludePaths = java.util.Arrays.asList(
            "vendor/", "node_modules/", "Pods/", "dist/", "build/", "target/", "out/",
            "bin/", "obj/", "third_party/", "thirdparty/", "extern/", "__snapshots__/", "coverage/",
            ".next/", ".nuxt/"
    );

    @Value("${attribution.filter.exclude-patterns:.*\\.min\\.(js|css)$,.*\\.pb\\.go$,.*_pb2\\.py$,.*_pb2_grpc\\.py$,.*\\.map$,.*\\.snap$,.*\\.pbxproj$}")
    private List<String> excludePatterns = java.util.Arrays.asList(
            ".*\\.min\\.(js|css)$", ".*\\.pb\\.go$", ".*_pb2\\.py$", ".*_pb2_grpc\\.py$",
            ".*\\.map$", ".*\\.snap$", ".*\\.pbxproj$"
    );

    @Value("${attribution.filter.exclude-extensions:log,txt,png,jpg,jpeg,gif,pdf,zip,tar,gz,exe,dll,so,bin,woff,ttf,class,jar,lock,csv,tsv,xlsx}")
    private List<String> excludeExtensions = java.util.Arrays.asList(
            "log", "txt", "png", "jpg", "jpeg", "gif", "pdf", "zip", "tar", "gz", "exe", "dll", "so",
            "bin", "woff", "ttf", "class", "jar", "lock", "csv", "tsv", "xlsx"
    );

    @Value("${attribution.filter.code-extensions:java,ts,js,vue,py,go,c,cpp,h,cs,php,rb,html,css,sql,sh,json,xml,yml,yaml}")
    private List<String> codeExtensions = java.util.Arrays.asList(
            "java", "ts", "js", "vue", "py", "go", "c", "cpp", "h", "cs", "php", "rb", "html", "css", "sql", "sh", "json", "xml", "yml", "yaml"
    );

    @Value("${attribution.filter.max-file-size-kb:500}")
    private int maxFileSizeKb = 500;

    @Value("${attribution.filter.max-diff-size-kb:100}")
    private int maxDiffSizeKb = 100;

    @Value("${attribution.filter.max-file-lines:5000}")
    private int maxFileLines = 5000;

    @Value("${attribution.filter.hard-max-file-size-kb:2048}")
    private int hardMaxFileSizeKb = 2048;

    @Value("${attribution.filter.hard-max-diff-size-kb:500}")
    private int hardMaxDiffSizeKb = 500;

    @Value("${attribution.filter.hard-max-file-lines:10000}")
    private int hardMaxFileLines = 10000;

    @Value("${attribution.filter.filter-binary:true}")
    private boolean filterBinary = true;

    @Value("${attribution.filter.filter-logs:true}")
    private boolean filterLogs = true;

}

