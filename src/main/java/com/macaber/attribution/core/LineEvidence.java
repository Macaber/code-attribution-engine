package com.macaber.attribution.core;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Evidence weight for a single normalized (whitespace-stripped, lowercased) line.
 *
 * A whole-line exact match is only meaningful attribution evidence when the
 * line itself is distinctive. Boilerplate that appears in almost every file
 * (braces, imports, {@code return null;}, getter/setter signatures, bare HTML
 * tags, annotations) carries no weight, so a chunk can no longer be classified
 * as AI-contributed on the strength of one such line. Distinctive lines are
 * weighted by length: the longer and more specific a line is, the less likely
 * an exact match is a coincidence.
 */
public final class LineEvidence {

    private LineEvidence() {
    }

    /** Exact boilerplate lines (normalized form) with zero evidence value. */
    private static final Set<String> BOILERPLATE = Set.of(
            "{", "}", "(", ")", "[", "]", ";", ",", "});", "},", "};",
            "return;", "returnnull;", "returntrue;", "returnfalse;", "return0;", "return-1;",
            "break;", "continue;", "else{", "}else{", "try{", "}catch", "finally{",
            "<div>", "</div>", "<span>", "</span>", "<p>", "</p>", "<br>", "<br/>",
            "public:", "private:", "protected:", "default:", "case", "pass", "end",
            "@override", "@deprecated", "@nullable", "@nonnull", "@inject", "@autowired"
    );

    /** Import / package / include style lines: shared by countless files. */
    private static final Pattern IMPORT_LIKE = Pattern.compile(
            "^(import|package|using|#include|from|require\\(|const\\{?\\w+\\}?=require\\().*");

    /** Getter/setter/is-accessor signatures, with or without opening brace. */
    private static final Pattern ACCESSOR_SIGNATURE = Pattern.compile(
            "^(public|private|protected)(static|final|synchronized)*[\\w<>\\[\\].,?]+(get|set|is)[a-z0-9_]+\\([^)]*\\)\\{?$");

    /** Bare annotation lines such as {@code @GetMapping("/x")} carry little signal alone. */
    private static final Pattern ANNOTATION_ONLY = Pattern.compile("^@[a-z0-9_.]+(\\([^)]*\\))?$");

    /** Bare HTML/XML tag lines. */
    private static final Pattern TAG_ONLY = Pattern.compile("^</?[a-z][a-z0-9-]*(\\s[^>]*)?/?>$");

    public static boolean isBoilerplate(String normalizedLine) {
        if (normalizedLine == null || normalizedLine.isEmpty()) {
            return true;
        }
        return BOILERPLATE.contains(normalizedLine)
                || IMPORT_LIKE.matcher(normalizedLine).matches()
                || ACCESSOR_SIGNATURE.matcher(normalizedLine).matches()
                || ANNOTATION_ONLY.matcher(normalizedLine).matches()
                || TAG_ONLY.matcher(normalizedLine).matches();
    }

    /**
     * Weight of one matched line. 0 for boilerplate, otherwise length-tiered
     * so that roughly two medium lines, or one long distinctive line, reach
     * the default minimum evidence of 1.0.
     */
    public static double weight(String normalizedLine) {
        if (isBoilerplate(normalizedLine)) {
            return 0.0;
        }
        int len = normalizedLine.length();
        if (len < 8) return 0.15;
        if (len < 16) return 0.40;
        if (len < 30) return 0.65;
        if (len < 50) return 1.00;
        return 1.30;
    }

    public static boolean isNonTrivial(String normalizedLine) {
        return weight(normalizedLine) > 0.0;
    }
}
