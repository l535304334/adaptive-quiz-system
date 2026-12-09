"""Independently verify model row observations from a completed M2 receipt."""

import argparse
from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import re

import numpy as np

from check_c1d import reference

CHAPTERS = {f"DS{i:02}" for i in range(1, 9)}
MODES = {"SMART", "SPECIAL", "WRONG"}
DIFFICULTY = {"EASY": .25, "MEDIUM": .5, "HARD": .75}
QUESTION_CODE = re.compile(r"M2_FIX_(DS0[1-8])_(EASY|MEDIUM|HARD)_0[1-5]")
FORMAL_QUESTION_CODE = re.compile(r"FORMAL_(DS0[1-8])_[EMH]0[1-9]")
SCOPES = {"course-m2-synthetic", "course-formal-live", "g4-offline-fixture"}
COURSE_SCOPES = {"course-m2-synthetic", "course-formal-live"}


def check_question_identity(code, revision, chapter, difficulty, scope, formal_catalog=None):
    if scope == "course-formal-live":
        match = FORMAL_QUESTION_CODE.fullmatch(code)
        require(match is not None and match[1] == chapter, "question identity differs from formal release")
        if formal_catalog is not None:
            meta = formal_catalog.get(code)
            require(meta is not None and meta["chapterCode"] == chapter
                    and (difficulty is None or meta["difficulty"] == difficulty)
                    and meta["revision"] == revision,
                    "question identity differs from signed formal release catalog")
        return
    match = QUESTION_CODE.fullmatch(code)
    require(match is not None and match[1] == chapter and (difficulty is None or match[2] == difficulty),
            "question identity differs from course fixture")
UTC_INSTANT = re.compile(r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?Z")
EPOCH = datetime(1970, 1, 1)
NANOSECONDS_PER_SECOND = 10**9


def require(condition, message):
    if not condition:
        raise ValueError(message)


def close(actual, expected):
    return abs(actual - expected) <= 1e-10 + 1e-9 * max(abs(actual), abs(expected))


def counter(value, minimum=0):
    return type(value) is int and minimum <= value <= 2**53 - 1


def same_rows(left, right):
    # The JavaScript receipt uses one numeric representation on every read.
    return json.dumps(left, sort_keys=True, allow_nan=False) == json.dumps(right, sort_keys=True, allow_nan=False)


def vector(values):
    return isinstance(values, list) and len(values) == 7 and all(
        type(value) in (int, float) and math.isfinite(value) for value in values
    )


def check_model(model):
    if model is None:
        return
    version = model["version"]
    matrix, weights = model["a"], model["b"]
    require(counter(version, 1) and counter(model["effectiveUpdates"]) and model["effectiveUpdates"] == version,
            "invalid persisted model version")
    require(isinstance(matrix, list) and len(matrix) == 7 and all(map(vector, matrix))
            and vector(weights), "invalid persisted model dimensions or numbers")
    require(matrix[0][0] == version + 1 and all(
        matrix[i][j] == matrix[j][i] for i in range(7) for j in range(i)
    ), "invalid model exposure or symmetry")
    zeros = np.zeros(7)
    require(reference(np.asarray(matrix, dtype=np.float64), zeros, zeros) is not None,
            "persisted model is non-positive or near-singular")


def check_issued_context(item):
    features = item["context"]
    x = features["x"]
    require(counter(features["schemaVersion"], 1) and features["schemaVersion"] == 1
            and features["featureVersion"] == "context-v1"
            and vector(x) and x[0] == 1 and all(0 <= value <= 1 for value in x)
            and type(features["qBefore"]) in (int, float) and features["qBefore"] == x[3], "invalid issued context")
    instant_ns(features["asOf"])
    return x


def instant_ns(value):
    instant = UTC_INSTANT.fullmatch(value) if isinstance(value, str) else None
    require(instant is not None, "invalid observed UTC instant")
    try:
        seconds = datetime.fromisoformat(instant[1]) - EPOCH
    except ValueError:
        raise ValueError("invalid observed UTC instant") from None
    return (seconds.days * 86400 + seconds.seconds) * NANOSECONDS_PER_SECOND + int((instant[2] or "").ljust(9, "0"))


def check_course_features(item, history):
    # The pinned four-submit scenario begins with no attempts and sends one operation at a time.
    issued_at = instant_ns(item["context"]["asOf"])
    require(not history or issued_at >= history[-1][2], "item issued before a previous submission")
    chapter = [event for event in history if event[0] == item["chapterCode"]]

    def smoothed_rate(events):
        return (sum(correct for _, correct, _ in events) + 2) / (len(events) + 4)

    elapsed_seconds = (issued_at - chapter[-1][2]) / NANOSECONDS_PER_SECOND if chapter else None
    elapsed = .5 if elapsed_seconds is None else elapsed_seconds / (elapsed_seconds + 3 * 86400)
    expected = [1., smoothed_rate(history), smoothed_rate(history[-20:]), smoothed_rate(chapter),
                len(chapter) / (len(chapter) + 10), smoothed_rate(chapter[-5:]), elapsed]
    require(all(close(actual, value) for actual, value in zip(item["context"]["x"], expected)),
            "issued features differ from observed history")
    return issued_at


def check_transition(row, scope="course-m2-synthetic", formal_catalog=None):
    counts = ("attempts", "items", "submitCommands", "completedCount", "sessionVersion")
    before, after = row["before"], row["after"]
    prior_item, current_item = before["item"], after["item"]
    chapter = row["chapter"]
    require(chapter in CHAPTERS and row["mode"] in MODES and row["difficulty"] in DIFFICULTY,
            "invalid mode, chapter or difficulty")
    require(row["actor"] in {"learner-01", "learner-02"}, "not a synthetic observer actor")
    require(prior_item["chapterCode"] == prior_item["chosenChapter"] == chapter
            and prior_item["policyVersion"] == "linucb-v1", "incorrect issued policy or chapter")
    if "questionCode" in prior_item:
        check_question_identity(prior_item["questionCode"], prior_item.get("questionRevision"),
                                chapter, row["difficulty"], scope, formal_catalog)
    x = check_issued_context(prior_item)
    require(counter(prior_item["questionRevision"], 1) and counter(prior_item["issuedModelVersion"])
            and prior_item["status"] == "ISSUED"
            and same_rows(current_item, prior_item | {"status": "ANSWERED"})
            and before["attempt"] is None, "before/after issued snapshot changed")
    require(all(counter(snapshot[field]) for snapshot in (before, after) for field in counts),
            "invalid observed session counters")
    sequence = row["sequenceNo"]
    require(counter(sequence, 1) and before["sessionStatus"] == "ACTIVE"
            and after["sessionStatus"] in {"ACTIVE", "COMPLETED"}
            and after["sessionVersion"] == before["sessionVersion"] + 1
            and before["items"] == after["items"] == sequence, "invalid session transition")
    for field in ("attempts", "submitCommands", "completedCount"):
        require(before[field] == sequence - 1 and after[field] == sequence,
                f"one submission must advance {field} exactly once")

    old_models, updated_models = before["models"], after["models"]
    require(set(old_models) == CHAPTERS == set(updated_models), "model rows do not cover all eight chapters")
    for model in (*old_models.values(), *updated_models.values()):
        check_model(model)
    require(all(same_rows(old_models[other], updated_models[other]) for other in CHAPTERS - {chapter}),
            "model from an unselected chapter changed")

    old, updated = old_models[chapter], updated_models[chapter]
    version = old["version"] if old else 0
    attempt = after["attempt"]
    require(updated is not None and updated["version"] == version + 1
            and prior_item["issuedModelVersion"] == version
            and counter(attempt["modelVersionBefore"]) and counter(attempt["modelVersionAfter"], 1)
            and attempt["modelVersionBefore"] == version and attempt["modelVersionAfter"] == version + 1,
            "unexpected chosen model version transition")
    correct = attempt["isCorrect"]
    require(type(correct) is bool and identifier(attempt["attemptId"]), "invalid attempt observation")
    d = DIFFICULTY[row["difficulty"]]
    reward = .7 + .3 * (.35 * d + .65 * (1 - abs(d - x[3]))) if correct else 0
    observed_reward = attempt["reward"]
    require(type(observed_reward) in (int, float) and math.isfinite(observed_reward)
            and close(observed_reward, reward), "observed effective reward differs from independent computation")
    for i in range(7):
        prior_weight = old["b"][i] if old else 0
        require(close(updated["b"][i], prior_weight + reward * x[i]), "observed b differs from independent computation")
        for j in range(7):
            prior_value = old["a"][i][j] if old else int(i == j)
            require(close(updated["a"][i][j], prior_value + x[i] * x[j]),
                    "observed A differs from independent computation")

    replayed = "afterReplay" in row or "afterConflict" in row
    if replayed:
        require(same_rows(row.get("afterReplay"), after) and same_rows(row.get("afterConflict"), after),
                "same-key replay or conflict changed observed rows, or its observation is missing")
    return correct, replayed


def identifier(value):
    return isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{0,18}", value) is not None


def verify_course_isolation(witness, scope="course-m2-synthetic", formal_catalog=None):
    before, after = witness["before"], witness["afterSkip"]
    require(witness["actor"] == "learner-02" and before["sessionStatus"] == after["sessionStatus"] == "ACTIVE"
            and before["item"]["status"] == "ISSUED" and before["attempt"] is None,
            "missing second learner isolation baseline")
    require(same_rows(before["items"], 1) and same_rows(before["sessionVersion"], 1)
            and all(same_rows(before[key], 0) for key in ("attempts", "submitCommands", "completedCount")),
            "unexpected second learner baseline counts")
    require(set(before["models"]) == CHAPTERS and all(value is None for value in before["models"].values()),
            "second learner should have eight empty arm observations")
    item = before["item"]
    check_issued_context(item)
    check_course_features(item, [])
    require(item["chapterCode"] == item["chosenChapter"] and item["chapterCode"] in CHAPTERS
            and item["policyVersion"] == "linucb-v1" and counter(item["questionRevision"], 1)
            and same_rows(item["issuedModelVersion"], 0), "invalid second learner issued item")
    check_question_identity(item["questionCode"], item["questionRevision"], item["chapterCode"], None, scope, formal_catalog)
    expected = before | {"sessionVersion": 2, "item": item | {"status": "SKIPPED"}}
    require(same_rows(after, expected), "skip or cross-learner leakage changed durable data")


def verify_report(report, formal_catalog=None):
    scope = report["scope"]
    require(counter(report["schemaVersion"], 1) and report["schemaVersion"] == 1
            and scope in SCOPES and report["status"] == "PASS",
            "expected a successful versioned M2 or offline fixture receipt")
    rows = report.get("modelObservations")
    require(isinstance(rows, list) and rows, "receipt does not contain before/after model rows")
    modes, replay_modes, outcomes, attempts = set(), set(), set(), set()
    course_steps = [("SPECIAL", True, True), ("SMART", False, True), ("SMART", True, False), ("WRONG", True, True)]
    prior_models = dict.fromkeys(CHAPTERS)
    items, sessions, history = set(), [], []
    is_course = scope in COURSE_SCOPES
    if is_course:
        require(len(rows) == len(course_steps), "course M2 requires four consecutive standard submits")
    for index, row in enumerate(rows, start=1):
        try:
            correct, replayed = check_transition(row, scope, formal_catalog)
            attempt_id = row["after"]["attempt"]["attemptId"]
            require(attempt_id not in attempts, "duplicated attempt observation")
            if is_course:
                require(row["actor"] == "learner-01" and (row["mode"], correct, replayed) == course_steps[index - 1],
                        "unexpected course M2 submit order or outcome")
                require(same_rows(row["before"]["models"], prior_models),
                        "course M2 model chain does not match the preceding observation")
                item_id, session_id = row["itemId"], row["sessionId"]
                require(identifier(item_id) and identifier(session_id) and item_id not in items,
                        "invalid or duplicated course item identity")
                items.add(item_id)
                sessions.append(session_id)
                require(row["sequenceNo"] == (2 if index == 3 else 1), "unexpected course item sequence")
                require(row["before"]["sessionVersion"] == (3 if index == 3 else 1)
                        and row["after"]["sessionStatus"] == ("ACTIVE" if index == 2 else "COMPLETED"),
                        "unexpected course session progression")
                item = row["before"]["item"]
                require("questionCode" in item, "missing observed course question")
                issued_at = check_course_features(item, history)
                submitted_at = instant_ns(row["submittedAt"])
                require(submitted_at >= issued_at, "submission precedes its issue")
                history.append((row["chapter"], correct, submitted_at))
                prior_models = row["after"]["models"]
        except (ValueError, KeyError, TypeError, IndexError, OverflowError) as error:
            detail = str(error) if type(error) is ValueError else "missing or malformed observation field"
            raise ValueError(f"observation {index}: {detail}") from None
        attempts.add(attempt_id)
        modes.add(row["mode"])
        outcomes.add(correct)
        if replayed:
            replay_modes.add(row["mode"])
    require(modes == replay_modes == MODES and outcomes == {False, True},
            "all modes, same-key recovery, correct and wrong answers are required")
    if is_course:
        require(sessions[1] == sessions[2] and len(set(sessions)) == 3, "unexpected course session linkage")
        missed, corrected = (rows[i]["before"]["item"] for i in (1, 3))
        require(missed["questionCode"] == corrected["questionCode"]
                and missed["questionRevision"] == corrected["questionRevision"],
                "WRONG correction differs from the missed question revision")
        verify_course_isolation(report["isolationObservation"], scope, formal_catalog)
    fixture_only = scope == "g4-offline-fixture" or report.get("fixtureOnly") is True
    return {"status": "PASS", "scope": scope, "fixtureOnly": fixture_only, "observations": len(rows),
            "modes": sorted(modes), "sameKeyAndConflictModes": sorted(replay_modes),
            "featureHistoryRecomputed": is_course,
            "formalCatalogVerified": formal_catalog is not None,
            "formalG4": "NOT_EMITTED_BY_OFFLINE_VERIFIER"}


def unique_fields(pairs):
    values = {}
    for key, value in pairs:
        require(key not in values, "duplicate JSON field")
        values[key] = value
    return values


def load_formal_catalog(path: Path):
    raw = path.read_bytes()
    data = json.loads(raw, object_pairs_hook=unique_fields)
    questions = data.get("questions")
    require(isinstance(questions, list) and len(questions) == 120, "expected 120 questions in formal release catalog")
    catalog = {}
    for q in questions:
        catalog[q["code"]] = {
            "chapterCode": q["chapterCode"],
            "difficulty": q["difficulty"],
            "revision": q["revision"],
        }
    return catalog, hashlib.sha256(raw).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("receipt", type=Path)
    parser.add_argument("--formal-release", type=Path)
    args = parser.parse_args()
    try:
        catalog, catalog_sha = (load_formal_catalog(args.formal_release) if args.formal_release else (None, None))
        raw = args.receipt.read_bytes()
        result = verify_report(json.loads(raw, object_pairs_hook=unique_fields), formal_catalog=catalog)
        if catalog_sha:
            result["formalReleaseSha256"] = catalog_sha
    except (ValueError, KeyError, TypeError, IndexError, OverflowError, OSError) as error:
        detail = str(error) if type(error) is ValueError else "missing, malformed or unreadable receipt"
        parser.exit(1, f"Replay rejected: {detail}\n")
    result["receiptSha256"] = hashlib.sha256(raw).hexdigest()
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()

