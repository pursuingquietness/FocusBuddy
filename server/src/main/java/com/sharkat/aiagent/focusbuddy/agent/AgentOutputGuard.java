package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.springframework.dao.DataAccessException;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

public final class AgentOutputGuard {
    private static final String FENCE = "```";
    private static final Pattern OPENING_TAG = Pattern.compile("[\r \t]*(?:json[\r \t]*)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLOSING_FENCE = Pattern.compile("[ \t]*```[ \t]*");

    private final ObjectReader strictReader;
    private final OutputGuardPolicy policy;

    public record OutputGuardPolicy(boolean cleanMarkdownFence, int maxRepairs) {
        public static final String EVAL_CLEAN_FENCE_PROP = "focusbuddy.eval.cleanFence";
        public static final String EVAL_MAX_REPAIRS_PROP = "focusbuddy.eval.maxRepairs";

        public OutputGuardPolicy {
            validateMaxRepairs(maxRepairs);
        }

        public static OutputGuardPolicy disabled() {
            return new OutputGuardPolicy(false, 0);
        }

        public static OutputGuardPolicy fromSystemPropertiesOrDisabled() {
            return resolve(false, 0);
        }

        public static OutputGuardPolicy resolve(boolean configuredCleanMarkdownFence, int configuredMaxRepairs) {
            validateMaxRepairs(configuredMaxRepairs);
            String cleanOverride = System.getProperty(EVAL_CLEAN_FENCE_PROP);
            String repairsOverride = System.getProperty(EVAL_MAX_REPAIRS_PROP);
            boolean clean = cleanOverride == null || cleanOverride.isBlank()
                    ? configuredCleanMarkdownFence : "true".equals(cleanOverride.trim());
            int repairs = repairsOverride == null || repairsOverride.isBlank()
                    ? configuredMaxRepairs : ("1".equals(repairsOverride.trim()) ? 1 : 0);
            return new OutputGuardPolicy(clean, repairs);
        }

        private static void validateMaxRepairs(int maxRepairs) {
            if (maxRepairs < 0 || maxRepairs > 1) {
                throw new IllegalArgumentException("maxRepairs must be 0 or 1");
            }
        }
    }

    public enum Disposition {
        PASSED, CLEANED_PASSED, REPAIRED_PASSED, PARTIALLY_SUCCEEDED, REJECTED
    }

    public enum Violation {
        NONE(false), INVALID_JSON(true), INVALID_SCHEMA(true), INVALID_EVIDENCE(false), FORBIDDEN(false),
        EVIDENCE_UNAVAILABLE(false);

        private final boolean repairable;

        Violation(boolean repairable) {
            this.repairable = repairable;
        }

        public boolean repairable() {
            return repairable;
        }
    }

    public record CheckResult(boolean passed, Disposition disposition, Violation violation, boolean formatCleaned,
                              FocusBuddyAgentOutput output, List<RecentTaskRecordsTool.Evidence> verifiedEvidence,
                              String failurePhase, String exceptionType, Throwable cause) {
        public CheckResult {
            Objects.requireNonNull(disposition);
            Objects.requireNonNull(violation);
            verifiedEvidence = List.copyOf(verifiedEvidence);
        }

        public boolean repairable() {
            return !passed && violation.repairable();
        }
    }

    public static ObjectReader strictReader(ObjectMapper json) {
        return Objects.requireNonNull(json).reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    public AgentOutputGuard(ObjectReader strictReader, OutputGuardPolicy policy) {
        this.strictReader = Objects.requireNonNull(strictReader);
        this.policy = Objects.requireNonNull(policy);
    }

    public AgentOutputGuard(ObjectMapper json, OutputGuardPolicy policy) {
        this(strictReader(json), policy);
    }

    public OutputGuardPolicy policy() {
        return policy;
    }

    public CheckResult check(String rawText, List<RecentTaskRecordsTool.Evidence> suppliedEvidence,
                             EvidenceValidationService evidenceValidator) {
        Objects.requireNonNull(evidenceValidator);
        var supplied = suppliedEvidence == null ? List.<RecentTaskRecordsTool.Evidence>of() : suppliedEvidence;
        String cleaned = policy.cleanMarkdownFence() && rawText != null ? stripSingleFence(rawText) : null;
        boolean formatCleaned = cleaned != null;
        String candidate = formatCleaned ? cleaned : rawText;

        if (candidate == null || candidate.isBlank()) {
            return rejected(Violation.INVALID_JSON, formatCleaned, "JSON_PARSE", null);
        }
        JsonNode body;
        try {
            body = strictReader.readTree(candidate);
        } catch (IOException | IllegalArgumentException failure) {
            return rejected(Violation.INVALID_JSON, formatCleaned, "JSON_PARSE", failure);
        }
        if (body == null || body.isMissingNode()) {
            return rejected(Violation.INVALID_JSON, formatCleaned, "JSON_PARSE", null);
        }

        FocusBuddyAgentOutput output;
        try {
            output = FocusBuddyAgentOutput.from(body);
        } catch (IllegalArgumentException failure) {
            return rejected(Violation.INVALID_SCHEMA, formatCleaned, "DTO_VALIDATION", failure);
        }

        List<RecentTaskRecordsTool.Evidence> verified;
        try {
            verified = evidenceValidator.validate(output, supplied);
        } catch (BusinessDataException failure) {
            var violation = failure.reason() == BusinessDataException.Reason.FORBIDDEN
                    ? Violation.FORBIDDEN : Violation.INVALID_EVIDENCE;
            return rejected(violation, formatCleaned, "EVIDENCE_VALIDATION", failure);
        } catch (DataAccessException failure) {
            return rejected(Violation.EVIDENCE_UNAVAILABLE, formatCleaned, "EVIDENCE_VALIDATION", failure);
        }

        var disposition = formatCleaned ? Disposition.CLEANED_PASSED : Disposition.PASSED;
        return new CheckResult(true, disposition, Violation.NONE, formatCleaned, output, verified, null, null, null);
    }

    private static CheckResult rejected(Violation violation, boolean formatCleaned, String phase, Throwable cause) {
        String exceptionType = cause == null ? "" : cause.getClass().getSimpleName();
        return new CheckResult(false, Disposition.REJECTED, violation, formatCleaned, null, List.of(), phase,
                exceptionType.isBlank() ? "IllegalArgumentException" : exceptionType, cause);
    }

    public static String stripSingleFence(String rawText) {
        if (rawText == null) return null;
        String trimmed = rawText.trim();
        int firstNewline = trimmed.indexOf('\n');
        if (!trimmed.startsWith(FENCE) || firstNewline < 0
                || !OPENING_TAG.matcher(trimmed.substring(FENCE.length(), firstNewline)).matches()) {
            return null;
        }
        int lastNewline = trimmed.lastIndexOf('\n');
        if (lastNewline <= firstNewline || !CLOSING_FENCE.matcher(trimmed.substring(lastNewline + 1)).matches()) {
            return null;
        }
        String inner = trimmed.substring(firstNewline + 1, lastNewline);
        return inner.isBlank() || inner.contains(FENCE) ? null : inner.trim();
    }
}
