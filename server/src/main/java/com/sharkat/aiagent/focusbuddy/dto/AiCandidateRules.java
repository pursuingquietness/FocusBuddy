package com.sharkat.aiagent.focusbuddy.dto;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared validation rules for AI-generated candidate titles, micro-steps, and per-step estimates. */
public final class AiCandidateRules {
    public static final int AI_TITLE_TARGET_CHARS = 18;
    public static final int AI_TITLE_MAX_CODE_POINTS = 24;
    public static final int AI_STEP_TARGET_CHARS = 20;
    public static final int AI_STEP_MAX_CODE_POINTS = 26;
    public static final int MIN_STEP_MINUTES = 1;
    public static final int MAX_STEP_MINUTES = 720;

    private static final Pattern EMBEDDED_DURATION = Pattern.compile(
            "(?:^|[^0-9A-Za-z])(?:\\d+|[零〇一二两三四五六七八九十百千]+|半)\\s*(?:分钟|小时|秒钟|秒|min(?:s|utes?)?|hr(?:s)?|hours?)(?:$|[^0-9A-Za-z])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern MULTI_SENTENCE_CJK = Pattern.compile("[。！？；;]\\s*\\S");
    private static final Pattern MULTI_SENTENCE_ASCII = Pattern.compile("\\S\\s*[.!?]\\s+[A-Za-z\\u4E00-\\u9FFF]");
    private static final Pattern PARENTHETICAL = Pattern.compile("[（(]([^）)]*)[）)]");
    private static final Pattern EXPLANATION_MARKER = Pattern.compile("(?:例如|比如|举例|说明|e\\.g\\.|i\\.e\\.)", Pattern.CASE_INSENSITIVE);

    private AiCandidateRules() { }

    public enum Violation {
        NONE(""),
        TITLE_TOO_LONG("标题请控制在18字左右（不超过24个可见字符），简短直接表达目标，不要加方法后缀或修饰词。"),
        STEP_TOO_LONG("每条微步骤必须是一句清晰的简单句，控制在20字左右（不超过26个可见字符），请精简动作描述。"),
        STEP_NOT_SIMPLE_SENTENCE("每条微步骤只能包含一句简单句，不能换行、分号串联多句或带括号举例/说明。"),
        STEP_CONTAINS_DURATION("微步骤正文中不能包含耗时描述（如“2分钟”“半小时”），请将用时填入 stepEstimatedMinutes。"),
        DUPLICATE_STEP("微步骤之间不能重复，请保留各不相同的具体动作。"),
        INVALID_STEP_ESTIMATES("必须提供与 steps 数量一致的 stepEstimatedMinutes 数组，每步为 1–720 的整数分钟。");

        private final String repairInstruction;

        Violation(String repairInstruction) {
            this.repairInstruction = repairInstruction;
        }

        public String repairInstruction() {
            return repairInstruction;
        }
    }

    public static int visibleLength(String text) {
        String normalized = BusinessText.normalize(text);
        return normalized.codePointCount(0, normalized.length());
    }

    public static boolean containsEmbeddedDuration(String step) {
        if (step == null || step.isBlank()) return false;
        return EMBEDDED_DURATION.matcher(step).find();
    }

    public static boolean isSingleSimpleSentence(String step) {
        if (step == null || step.isBlank()) return false;
        if (step.indexOf('\n') >= 0 || step.indexOf('\r') >= 0) return false;
        if (MULTI_SENTENCE_CJK.matcher(step).find() || MULTI_SENTENCE_ASCII.matcher(step).find()) return false;
        if (EXPLANATION_MARKER.matcher(step).find()) return false;
        Matcher parens = PARENTHETICAL.matcher(step);
        while (parens.find()) {
            String inner = BusinessText.normalize(parens.group(1));
            if (inner.codePointCount(0, inner.length()) > 4 || EXPLANATION_MARKER.matcher(inner).find()) {
                return false;
            }
        }
        return true;
    }

    public static Violation validateCandidate(String title, List<String> steps, List<Integer> stepEstimatedMinutes,
                                            boolean requireEstimates) {
        if (visibleLength(title) > AI_TITLE_MAX_CODE_POINTS) {
            return Violation.TITLE_TOO_LONG;
        }
        var seen = new HashSet<String>();
        for (String step : steps) {
            if (visibleLength(step) > AI_STEP_MAX_CODE_POINTS) {
                return Violation.STEP_TOO_LONG;
            }
            if (containsEmbeddedDuration(step)) {
                return Violation.STEP_CONTAINS_DURATION;
            }
            if (!isSingleSimpleSentence(step)) {
                return Violation.STEP_NOT_SIMPLE_SENTENCE;
            }
            if (!seen.add(BusinessText.normalize(step).toLowerCase(Locale.ROOT))) {
                return Violation.DUPLICATE_STEP;
            }
        }
        if (stepEstimatedMinutes == null) {
            return requireEstimates ? Violation.INVALID_STEP_ESTIMATES : Violation.NONE;
        }
        if (stepEstimatedMinutes.size() != steps.size()) {
            return Violation.INVALID_STEP_ESTIMATES;
        }
        for (Integer minutes : stepEstimatedMinutes) {
            if (minutes == null || minutes < MIN_STEP_MINUTES || minutes > MAX_STEP_MINUTES) {
                return Violation.INVALID_STEP_ESTIMATES;
            }
        }
        return Violation.NONE;
    }
}
