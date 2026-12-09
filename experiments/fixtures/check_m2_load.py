"""Recompute the frozen M2 load scenario from a saved receipt, with no database access."""

import argparse
from collections import defaultdict
import hashlib
import json
import math
from pathlib import Path


LEARNERS = {f"learner-{i:02}" for i in range(1, 11)}
PRACTICE = ("START", "ISSUE_1", "SUBMIT_1", "ISSUE_2", "SUBMIT_2", "RECOVER", "SESSION_HISTORY")
PHASES = {
    "setup": ("CSRF_LOGIN", "LOGIN", "IDENTITY", "CSRF_PRACTICE", "ACTIVE_BEFORE", "CHAPTER_COUNTS_BEFORE"),
    "warmup": PRACTICE,
    "measured": PRACTICE,
    "final": ("ACTIVE_AFTER", "CHAPTER_COUNTS_AFTER"),
}
ROUNDS = {"setup": (None,), "warmup": (1,), "measured": range(1, 9), "final": (None,)}
SMART = {"ISSUE_1", "ISSUE_2"}
POST = SMART | {"START", "SUBMIT_1", "SUBMIT_2", "LOGIN"}
THRESHOLDS = {"ordinary": 1000, "smartIssue": 2000}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def duration(value):
    return type(value) in (float, int) and math.isfinite(value) and value >= 0


def recompute(report):
    require(type(report["schemaVersion"]) is int and report["schemaVersion"] == 1 and report["status"] == "PASS",
            "expected a successful version 1 load receipt")
    require(report["deployment"]["preflight"] == report["deployment"]["postflight"] == "PASS",
            "deployment checks are missing or failed")
    expected = {(phase, round_id, op, actor)
                for phase, operations in PHASES.items() for round_id in ROUNDS[phase]
                for op in operations for actor in LEARNERS}
    seen = set()
    waves = defaultdict(list)
    times = defaultdict(list)
    for sample in report["samples"]:
        phase, op = sample["phase"], sample["operation"]
        round_id = sample.get("round")
        require(round_id is None or type(round_id) is int, "invalid round number")
        key = (phase, round_id, op, sample["learner"])
        require(key in expected and key not in seen, "unexpected or repeated sample")
        seen.add(key)
        category = "smartIssue" if op in SMART else "ordinary"
        require(sample["category"] == category and sample["method"] == ("POST" if op in POST else "GET")
                and sample["httpStatus"] == (201 if op == "START" else 200) and sample["ok"] is True,
                "sample differs from expected category, method or successful status")
        elapsed, started = sample["durationMs"], sample["startOffsetMs"]
        require(duration(elapsed) and duration(started) and math.isfinite(started + elapsed), "invalid sample timing")
        if phase == "measured":
            times[category].append(elapsed)
            waves[(sample["round"], op)].append((started, started + elapsed))
    require(seen == expected, "missing planned sample")

    observed_peak = 0
    simultaneous_waves = 0
    previous_end = 0
    for wave in ((round_id, op) for round_id in ROUNDS["measured"] for op in PRACTICE):
        spans = waves[wave]
        require(min(begin for begin, _ in spans) >= previous_end, "measured waves overlap or run out of order")
        previous_end = max(end for _, end in spans)
        events = sorted([(begin, 1) for begin, end in spans if begin < end]
                        + [(end, -1) for begin, end in spans if begin < end])
        running = peak = 0
        for _, delta in events:
            running += delta
            peak = max(peak, running)
        observed_peak = max(peak, observed_peak)
        simultaneous_waves += peak == len(LEARNERS)
    require(observed_peak == len(LEARNERS) == report["peakInFlight"]["measured"],
            "measured timings do not demonstrate ten simultaneous client requests")

    measured = {}
    for category, threshold in THRESHOLDS.items():
        durations = sorted(times[category])
        p95 = durations[math.ceil(.95 * len(durations)) - 1]
        recorded = report["measured"][category]
        require(recorded["planned"] == recorded["attempted"] == recorded["successful"] == len(durations)
                and recorded["failed"] == recorded["missing"] == 0 and recorded["successRate"] == 1
                and recorded["p95Ms"] == p95 and recorded["thresholdMs"] == threshold and recorded["passed"] is True,
                "recorded measured summary differs from recomputation")
        require(p95 <= threshold, "measured latency exceeds the approved threshold")
        measured[category] = {"successful": len(durations), "p95Ms": p95, "thresholdMs": threshold}

    return {"status": "PASS", "scope": "HISTORICAL_RECEIPT_RECOMPUTATION_ONLY", "samples": len(seen),
            "measured": measured, "measuredWaves": len(waves), "tenSimultaneousClientWaves": simultaneous_waves,
            "measuredClientPeak": observed_peak, "formalG6": "NOT_EMITTED_BY_OFFLINE_VERIFIER"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("receipt", type=Path)
    args = parser.parse_args()
    try:
        raw = args.receipt.read_bytes()
        result = recompute(json.loads(raw))
    except (OSError, ValueError, KeyError, TypeError, IndexError, OverflowError) as error:
        detail = str(error) if type(error) is ValueError else "missing or malformed load receipt"
        parser.exit(1, f"Load replay rejected: {detail}\n")
    result["receiptSha256"] = hashlib.sha256(raw).hexdigest()
    print(json.dumps(result))


if __name__ == "__main__":
    main()
