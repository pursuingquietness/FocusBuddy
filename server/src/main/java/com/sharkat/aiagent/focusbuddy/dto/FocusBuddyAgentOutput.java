package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Untrusted final model output; claims are checked against SQL before they become evidence. */
public record FocusBuddyAgentOutput(String reply, List<String> evidenceRecordIds, List<Claim> evidenceClaims) {
    public FocusBuddyAgentOutput {
        reply = BusinessText.required(reply, 4000, "reply");
        if (evidenceRecordIds == null || evidenceClaims == null || evidenceRecordIds.size() > 10
                || evidenceRecordIds.size() != evidenceClaims.size()) throw new IllegalArgumentException("Invalid evidence list");
        for (int i = 0; i < evidenceRecordIds.size(); i++) {
            String id = evidenceRecordIds.get(i);
            positiveId(id);
            if (evidenceClaims.get(i) == null || !id.equals(evidenceClaims.get(i).eventId())) {
                throw new IllegalArgumentException("Evidence claim does not match its ID");
            }
        }
        if (new HashSet<>(evidenceRecordIds).size() != evidenceRecordIds.size()) throw new IllegalArgumentException("Duplicate evidence IDs");
        evidenceRecordIds = List.copyOf(evidenceRecordIds);
        evidenceClaims = List.copyOf(evidenceClaims);
    }

    public static FocusBuddyAgentOutput from(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 3 || !body.path("reply").isTextual()
                || !body.path("evidence_record_ids").isArray() || !body.path("evidence_claims").isArray()
                || body.path("evidence_record_ids").size() > 10 || body.path("evidence_claims").size() > 10) {
            throw new IllegalArgumentException("Invalid final model output");
        }
        var ids = new ArrayList<String>();
        for (var id : body.get("evidence_record_ids")) ids.add(idText(id));
        var claims = new ArrayList<Claim>();
        for (var claim : body.get("evidence_claims")) {
            if (!claim.isObject() || claim.size() != 3 || !claim.path("reported_started").isBoolean()) {
                throw new IllegalArgumentException("Invalid evidence claim");
            }
            claims.add(new Claim(idText(claim.path("event_id")), positiveId(idText(claim.path("task_id"))),
                    claim.get("reported_started").booleanValue()));
        }
        return new FocusBuddyAgentOutput(body.get("reply").textValue(), ids, claims);
    }

    private static String idText(JsonNode node) {
        if (!node.isTextual()) throw new IllegalArgumentException("IDs must be decimal strings");
        positiveId(node.textValue());
        return node.textValue();
    }

    private static long positiveId(String text) {
        if (text == null || text.isEmpty() || text.length() > 19) throw new IllegalArgumentException("Invalid ID");
        long id = Long.parseLong(text);
        if (id <= 0 || !Long.toString(id).equals(text)) throw new IllegalArgumentException("Invalid ID");
        return id;
    }

    public record Claim(String eventId, long taskId, boolean reportedStarted) {
        public Claim {
            positiveId(eventId);
            if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        }
    }
}
