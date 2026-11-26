"""Compare two offline FocusBuddy output-guard evaluation reports."""

import argparse
from collections import Counter
import csv
import json
from pathlib import Path
import re
import sys


FINGERPRINTS = (
    ("code", "gitHead"),
    ("code", "productionScopeSha256"),
    ("code", "harnessSha256"),
    ("dataset", "sha256"),
)
MISSING = object()
DISPOSITIONS = (
    "PASSED", "CLEANED_PASSED", "REPAIRED_PASSED", "PARTIALLY_SUCCEEDED", "REJECTED",
)
JOB_STATUSES = ("SUCCEEDED", "PARTIALLY_SUCCEEDED", "FAILED")
MODEL_ROUND_BUDGET = 3
DELTA_TYPES = (
    "UNCHANGED", "FIXED_BY_FENCE_CLEAN", "FIXED_BY_REPAIR", "ERROR_RECLASSIFIED",
    "STRATEGY_SHIFT", "REGRESSED", "OTHER_CHANGE",
)
OUTCOME_DEFAULTS = {
    "disposition": "unavailable",
    "jobStatus": "unavailable",
    "appErrorCode": "NONE",
    "formatCleaned": False,
    "repairAttempts": 0,
    "modelRounds": 0,
    "toolCalls": 0,
    "replySource": "unavailable",
    "streaming": False,
    "repairDeltaCount": 0,
    "verifiedReplyDelivered": False,
}
CSV_FIELDS = (
    "case_id", "category", "streaming", "base_status", "cand_status",
    "base_disposition", "cand_disposition", "base_job_status", "cand_job_status",
    "base_app_error", "cand_app_error", "base_guard_violations", "cand_guard_violations",
    "base_format_cleaned", "cand_format_cleaned", "base_repair_attempts",
    "cand_repair_attempts", "repair_attempts_delta", "base_model_rounds",
    "cand_model_rounds", "model_rounds_delta", "base_tool_calls", "cand_tool_calls",
    "base_reply_source", "cand_reply_source", "cand_repair_delta_count",
    "cand_verified_reply_delivered", "delta_type",
)
GUARD_EVENT = re.compile(r"^(?:[^=]*?\s)?event=focusbuddy_output_guard(?=\s|$)")
LOG_FIELD = re.compile(
    r"""\s+([A-Za-z][A-Za-z0-9_]*)=("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|[A-Za-z0-9_./:-]+)(?=\s|$)"""
)
GUARD_LOG_VALUES = {
    "disposition": DISPOSITIONS,
    "violation": ("NONE", "INVALID_JSON", "INVALID_SCHEMA", "INVALID_EVIDENCE",
                  "FORBIDDEN", "EVIDENCE_UNAVAILABLE"),
    "formatCleaned": ("true", "false"),
    "passed": ("true", "false"),
}


def as_object(value):
    return value if isinstance(value, dict) else {}


def nonempty_string(value):
    return isinstance(value, str) and bool(value.strip())


def read_report(path, side):
    try:
        with path.open(encoding="utf-8-sig") as source:
            report = json.load(source)
    except (OSError, ValueError) as error:
        raise ValueError(f"{side} report {path}: {error}") from error

    if not isinstance(report, dict):
        raise ValueError(f"{side} report must be a JSON object")
    if type(report.get("schemaVersion")) is not int or report["schemaVersion"] != 1:
        raise ValueError(f"{side} schemaVersion must be 1")
    if not nonempty_string(report.get("suite")):
        raise ValueError(f"{side} suite must be a non-empty string")
    if report.get("status") == "ERROR":
        raise ValueError(f"{side} report status is ERROR")
    if as_object(report.get("runner")).get("inputsChangedDuringRun") is True:
        raise ValueError(f"{side} runner.inputsChangedDuringRun is true")
    return report


def check_fingerprints(baseline, candidate):
    verified = {}
    errors = []
    for section, field in FINGERPRINTS:
        name = f"{section}.{field}"
        base = as_object(baseline.get(section)).get(field, MISSING)
        cand = as_object(candidate.get(section)).get(field, MISSING)
        if nonempty_string(base) and nonempty_string(cand) and base == cand:
            verified[name] = base
        else:
            base_value = "<missing>" if base is MISSING else repr(base)
            cand_value = "<missing>" if cand is MISSING else repr(cand)
            errors.append(f"{name}: baseline={base_value}, candidate={cand_value}")
    if errors:
        raise ValueError("invalid or mismatched fingerprints:\n  " + "\n  ".join(errors))
    return verified


def index_cases(report, side):
    cases = report.get("cases")
    if not isinstance(cases, list) or not cases:
        raise ValueError(f"{side} cases must be a non-empty list")
    by_id = {}
    for index, case in enumerate(cases):
        if not isinstance(case, dict) or not nonempty_string(case.get("id")):
            raise ValueError(f"{side} cases[{index}] must be an object with a non-empty string id")
        case_id = case["id"]
        if case_id in by_id:
            raise ValueError(f"{side} has duplicate case id {case_id!r}")
        by_id[case_id] = case
    return by_id


def outcome_value(value, default):
    if isinstance(default, bool):
        return value is True or value == "true"
    if isinstance(default, int):
        if type(value) is int:
            return value
        if isinstance(value, str) and re.fullmatch(r"[0-9]+", value):
            return int(value)
        return default
    return value if nonempty_string(value) else default


def extract_outcome(case):
    telemetry = case.get("telemetry")
    events = [event for event in telemetry if isinstance(event, dict)] if isinstance(telemetry, list) else []
    source = case.get("outcome")
    if not isinstance(source, dict):
        terminal = {event.get("event"): event for event in events
                    if event.get("event") in ("focusbuddy_agent_request", "focusbuddy_output_guard_eval")}
        request = terminal.get("focusbuddy_agent_request", {})
        source = {
            "modelRounds": request.get("modelRoundsUsed"),
            "toolCalls": request.get("toolCallsUsed"),
            **request,
            **terminal.get("focusbuddy_output_guard_eval", {}),
        }
    outcome = {key: outcome_value(source.get(key), default)
               for key, default in OUTCOME_DEFAULTS.items()}
    violations = [event["violation"] for event in events
                  if event.get("event") == "focusbuddy_output_guard"
                  and nonempty_string(event.get("violation"))]
    outcome["guardViolations"] = " -> ".join(violations) or "NONE"
    return outcome


def classify_delta(base, cand):
    error_fields = ("appErrorCode", "formatCleaned", "repairAttempts")
    compared = ("disposition", "jobStatus", "modelRounds", *error_fields)
    if all(base[key] == cand[key] for key in compared):
        return "UNCHANGED"

    base_succeeded = base["jobStatus"] == "SUCCEEDED"
    cand_succeeded = cand["jobStatus"] == "SUCCEEDED"
    base_disposition = base["disposition"]
    cand_disposition = cand["disposition"]
    if not base_succeeded and cand_disposition == "CLEANED_PASSED":
        return "FIXED_BY_FENCE_CLEAN"
    if not base_succeeded and cand_disposition == "REPAIRED_PASSED":
        return "FIXED_BY_REPAIR"
    if base_disposition == cand_disposition == "REJECTED" and any(
        base[key] != cand[key] for key in error_fields
    ):
        return "ERROR_RECLASSIFIED"
    if base_succeeded and cand_succeeded and base_disposition != cand_disposition:
        return "STRATEGY_SHIFT"
    if base_succeeded and not cand_succeeded:
        return "REGRESSED"
    return "OTHER_CHANGE"


def comparison_row(case_id, base_case, cand_case, base, cand):
    return (
        case_id, base_case.get("category", "unavailable"), base["streaming"],
        base_case.get("status", "unavailable"), cand_case.get("status", "unavailable"),
        base["disposition"], cand["disposition"], base["jobStatus"], cand["jobStatus"],
        base["appErrorCode"], cand["appErrorCode"], base["guardViolations"], cand["guardViolations"],
        base["formatCleaned"], cand["formatCleaned"], base["repairAttempts"], cand["repairAttempts"],
        cand["repairAttempts"] - base["repairAttempts"], base["modelRounds"], cand["modelRounds"],
        cand["modelRounds"] - base["modelRounds"], base["toolCalls"], cand["toolCalls"],
        base["replySource"], cand["replySource"], cand["repairDeltaCount"],
        cand["verifiedReplyDelivered"], classify_delta(base, cand),
    )


def count_guard_log(path):
    counts = Counter()
    with path.open(encoding="utf-8-sig") as source:
        for line in source:
            event = GUARD_EVENT.match(line)
            if not event:
                continue
            counts[("event", "focusbuddy_output_guard")] += 1
            fields = {}
            end = event.end()
            for field in LOG_FIELD.finditer(line, end):
                if field.start() != end:
                    break
                end = field.end()
                key, value = field.groups()
                if value in GUARD_LOG_VALUES.get(key, ()) or (
                    key == "repairAttempt" and re.fullmatch(r"[0-9]+", value)
                ):
                    fields.setdefault(key, value)
            counts.update(fields.items())
    return counts


def overhead(outcomes):
    return {
        "formatCleanedCount": sum(row["formatCleaned"] for row in outcomes),
        "repairTriggeredCount": sum(row["repairAttempts"] > 0 for row in outcomes),
        "modelRounds": sum(row["modelRounds"] for row in outcomes),
        "modelRoundBudgetViolations": sum(row["modelRounds"] > MODEL_ROUND_BUDGET for row in outcomes),
        "repairStreamingDeltaLeaks": sum(
            row["streaming"] and row["repairAttempts"] > 0 and row["repairDeltaCount"] > 0
            for row in outcomes
        ),
        "verifiedReplyDelivered": sum(row["verifiedReplyDelivered"] for row in outcomes),
    }


def display(value):
    return str(value).lower() if isinstance(value, bool) else str(value)


def markdown_cell(value):
    text = " ".join(display(value).splitlines())
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return text.replace("\\", "\\\\").replace("|", r"\|").replace("`", r"\`").replace("[", r"\[")


def add_table(lines, title, columns, rows):
    lines.extend(("", f"## {title}", "", "| " + " | ".join(columns) + " |",
                  "| " + " | ".join("---" for _ in columns) + " |"))
    lines.extend("| " + " | ".join(map(markdown_cell, row)) + " |" for row in rows)


def infer_label(props, path):
    clean_fence = props.get("cleanFence")
    max_repairs = props.get("maxRepairs")
    labels = {
        (False, 0): "baseline",
        (True, 0): "fence-only",
        (False, 1): "repair-only",
        (True, 1): "combined",
    }
    if isinstance(clean_fence, bool) and type(max_repairs) is int:
        label = labels.get((clean_fence, max_repairs))
        if label is not None:
            return label
    return path.absolute().parent.name


def run_metadata(report, path, label):
    props = as_object(report.get("evalJvmProps"))
    return {
        "label": label if label is not None else infer_label(props, path),
        "suite": report["suite"],
        "runId": report.get("runId", "unavailable"),
        "evalJvmProps.cleanFence": props.get("cleanFence", "unavailable"),
        "evalJvmProps.maxRepairs": props.get("maxRepairs", "unavailable"),
        "models.configuredDefault": as_object(report.get("models")).get("configuredDefault", "unavailable"),
        "realQwenCalls": report.get("realQwenCalls", 0),
    }


def build_markdown(base_meta, cand_meta, fingerprints, base, cand, rows, base_log, cand_log):
    lines = ["# FocusBuddy output guard comparison"]
    sides = ("Baseline", "Candidate")
    add_table(lines, "Run metadata", ("Field", *sides),
              ((key, value, cand_meta[key]) for key, value in base_meta.items()))
    add_table(lines, "Four-fingerprint verification", ("Fingerprint", "Shared value", "Result"),
              ((key, value, "MATCH") for key, value in fingerprints.items()))

    for title, field, expected in (
        ("Disposition distribution", "disposition", DISPOSITIONS),
        ("Job terminal status distribution", "jobStatus", JOB_STATUSES),
        ("App error attribution", "appErrorCode", ("NONE", "INVALID_MODEL_OUTPUT", "INVALID_EVIDENCE")),
    ):
        base_counts = Counter(row[field] for row in base)
        cand_counts = Counter(row[field] for row in cand)
        extras = sorted((base_counts.keys() | cand_counts.keys()) - set(expected))
        add_table(lines, title, (field, *sides),
                  ((value, base_counts[value], cand_counts[value]) for value in (*expected, *extras)))

    base_overhead, cand_overhead = overhead(base), overhead(cand)
    add_table(lines, "Overhead and safety", ("Metric", *sides, "Candidate - baseline"),
              ((key, value, cand_overhead[key], cand_overhead[key] - value)
               for key, value in base_overhead.items()))
    changes = Counter(row[-1] for row in rows)
    add_table(lines, "Single-variable changes", ("delta_type", "Cases"),
              ((kind, changes[kind]) for kind in DELTA_TYPES))
    add_table(lines, "Per-case comparison", CSV_FIELDS, rows)

    if base_log is not None or cand_log is not None:
        log_keys = {("event", "focusbuddy_output_guard")} | set(base_log or ()) | set(cand_log or ())
        add_table(lines, "Guard log aggregates", ("Field", "Value", *sides),
                  ((*key, base_log[key] if base_log is not None else "—",
                    cand_log[key] if cand_log is not None else "—") for key in sorted(log_keys)))
    lines.extend(("", "This comparison is for offline deterministic fixtures. The script makes no "
                  "model calls (`realQwenCalls = 0`) and omits raw prompts and model outputs.", ""))
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True, help="baseline report.json")
    parser.add_argument("--candidate", type=Path, required=True, help="candidate report.json")
    parser.add_argument("--output-dir", type=Path, required=True, help="destination for Markdown and CSV")
    parser.add_argument("--baseline-label", help="display label for the baseline")
    parser.add_argument("--candidate-label", help="display label for the candidate")
    parser.add_argument("--baseline-log", type=Path, help="optional baseline guard log")
    parser.add_argument("--candidate-log", type=Path, help="optional candidate guard log")
    args = parser.parse_args()

    try:
        baseline = read_report(args.baseline, "baseline")
        candidate = read_report(args.candidate, "candidate")
        if baseline["suite"] != candidate["suite"]:
            raise ValueError(f"suite mismatch: baseline={baseline['suite']!r}, candidate={candidate['suite']!r}")
        fingerprints = check_fingerprints(baseline, candidate)
        base_cases = index_cases(baseline, "baseline")
        cand_cases = index_cases(candidate, "candidate")
        missing = sorted(base_cases.keys() - cand_cases.keys())
        extra = sorted(cand_cases.keys() - base_cases.keys())
        if missing or extra:
            raise ValueError(f"case ID mismatch: missing from candidate={missing!r}, extra in candidate={extra!r}")

        base = [extract_outcome(case) for case in base_cases.values()]
        cand = [extract_outcome(cand_cases[case_id]) for case_id in base_cases]
        rows = [comparison_row(case_id, base_cases[case_id], cand_cases[case_id], before, after)
                for case_id, before, after in zip(base_cases, base, cand)]
        markdown = build_markdown(
            run_metadata(baseline, args.baseline, args.baseline_label),
            run_metadata(candidate, args.candidate, args.candidate_label),
            fingerprints, base, cand, rows,
            count_guard_log(args.baseline_log) if args.baseline_log else None,
            count_guard_log(args.candidate_log) if args.candidate_log else None,
        )

        args.output_dir.mkdir(parents=True, exist_ok=True)
        with (args.output_dir / "compare-cases.csv").open("w", encoding="utf-8", newline="") as target:
            writer = csv.writer(target)
            writer.writerow(CSV_FIELDS)
            writer.writerows(map(display, row) for row in rows)
        (args.output_dir / "compare-report.md").write_text(markdown, encoding="utf-8")
    except (OSError, ValueError) as error:
        print(f"eval_compare_report: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
