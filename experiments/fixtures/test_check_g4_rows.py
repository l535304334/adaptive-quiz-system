from copy import deepcopy
import json
import unittest

from check_g4_rows import CHAPTERS, unique_fields, verify_report


def fixture():
    matrix = [[2, .5, 0, .5, 0, 0, 0], [.5, 1.25, 0, .25, 0, 0, 0], [0, 0, 1, 0, 0, 0, 0],
              [.5, .25, 0, 1.25, 0, 0, 0], [0, 0, 0, 0, 1, 0, 0], [0, 0, 0, 0, 0, 1, 0],
              [0, 0, 0, 0, 0, 0, 1]]
    item = {"questionCode": "M2_FIX_DS01_MEDIUM_01", "chapterCode": "DS01", "chosenChapter": "DS01", "policyVersion": "linucb-v1",
            "issuedModelVersion": 0, "status": "ISSUED", "questionRevision": 1,
            "context": {"schemaVersion": 1, "featureVersion": "context-v1", "asOf": "2026-11-30T00:00:00Z",
                        "qBefore": .5, "x": [1, .5, 0, .5, 0, 0, 0]}}
    before = {"attempts": 0, "items": 1, "submitCommands": 0, "completedCount": 0, "sessionVersion": 1,
              "sessionStatus": "ACTIVE", "item": item, "attempt": None,
              "models": dict.fromkeys(sorted(CHAPTERS))}
    observations = []
    for i, mode in enumerate(("SPECIAL", "SMART", "WRONG"), start=1):
        correct = mode != "SMART"
        reward = .9475 if correct else 0
        attempt = {"attemptId": str(i), "isCorrect": correct, "reward": reward,
                   "modelVersionBefore": 0, "modelVersionAfter": 1}
        updated = {"version": 1, "effectiveUpdates": 1, "a": deepcopy(matrix),
                   "b": [reward, .5 * reward, 0, .5 * reward, 0, 0, 0]}
        after = {**before, "attempts": 1, "submitCommands": 1, "completedCount": 1, "sessionVersion": 2,
                 "sessionStatus": "COMPLETED", "item": {**item, "status": "ANSWERED"}, "attempt": attempt,
                 "models": {**before["models"], "DS01": updated}}
        observations.append({"actor": "learner-01", "mode": mode, "chapter": "DS01", "difficulty": "MEDIUM",
                             "sequenceNo": 1, "before": deepcopy(before), "after": after,
                             "afterReplay": deepcopy(after), "afterConflict": deepcopy(after)})
    return {"schemaVersion": 1, "scope": "g4-offline-fixture", "status": "PASS",
            "modelObservations": observations}


def course_fixture():
    report = fixture()
    source = report["modelObservations"]
    rows = [source[0], source[1], deepcopy(source[0]), source[2]]
    report["scope"] = "course-m2-synthetic"
    report["fixtureOnly"] = True
    report["modelObservations"] = rows
    for i, (row, mode) in enumerate(zip(rows, ("SPECIAL", "SMART", "SMART", "WRONG")), start=1):
        row.update(mode=mode, itemId=str(i + 10), sessionId=str(min(i, 2) if i < 4 else 3),
                   submittedAt=f"2026-11-30T00:00:{2 * i - 1:02}Z")
        before, after = row["before"], row["after"]
        chapter = "DS02" if i == 3 else "DS01"
        row["chapter"] = chapter
        global_rate = (.5, .6, .5, 4 / 7)[i - 1]
        chapter_rate = (.5, .6, .5, .5)[i - 1]
        practice = (0, 1 / 11, 0, 2 / 12)[i - 1]
        elapsed = (.5, 1 / 259201, .5, 3 / 259203)[i - 1]
        context = {"schemaVersion": 1, "featureVersion": "context-v1", "asOf": f"2026-11-30T00:00:{2 * i - 2:02}Z",
                   "qBefore": chapter_rate, "x": [1, global_rate, global_rate, chapter_rate, practice, chapter_rate, elapsed]}
        for phase in (before, after):
            phase["item"].update(chapterCode=chapter, chosenChapter=chapter,
                                 questionCode=f"M2_FIX_{chapter}_MEDIUM_0{2 if i == 4 else i}", context=deepcopy(context))
        if i == 2:
            after["sessionStatus"] = "ACTIVE"
        if i == 3:
            row["sequenceNo"] = 2
            before.update(attempts=1, items=2, submitCommands=1, completedCount=1, sessionVersion=3)
            after.update(attempts=2, items=2, submitCommands=2, completedCount=2, sessionVersion=4)
            del row["afterReplay"], row["afterConflict"]
    rebuild_course_models(rows)
    witness = deepcopy(rows[0]["before"])
    skipped = deepcopy(witness)
    skipped["sessionVersion"] = 2
    skipped["item"]["status"] = "SKIPPED"
    report["isolationObservation"] = {"actor": "learner-02", "before": witness, "afterSkip": skipped}
    return report


def rebuild_course_models(rows):
    models = dict.fromkeys(sorted(CHAPTERS))
    for attempt_id, row in enumerate(rows, start=1):
        before, after = row["before"], row["after"]
        before["models"] = deepcopy(models)
        chapter = row["chapter"]
        old = models[chapter]
        version = old["version"] if old else 0
        previous_a = old["a"] if old else [[int(i == j) for j in range(7)] for i in range(7)]
        previous_b = old["b"] if old else [0] * 7
        before["item"]["issuedModelVersion"] = after["item"]["issuedModelVersion"] = version
        attempt = after["attempt"]
        context = before["item"]["context"]
        x = context["x"]
        reward = .7 + .3 * (.175 + .65 * (1 - abs(.5 - context["qBefore"]))) if attempt["isCorrect"] else 0
        attempt.update(attemptId=str(attempt_id), modelVersionBefore=version, modelVersionAfter=version + 1, reward=reward)
        previous_a = [[previous_a[i][j] + x[i] * x[j] for j in range(7)] for i in range(7)]
        previous_b = [previous_b[i] + reward * x[i] for i in range(7)]
        models[chapter] = {"version": version + 1, "effectiveUpdates": version + 1, "a": previous_a, "b": previous_b}
        after["models"] = deepcopy(models)
        if "afterReplay" in row:
            row["afterReplay"] = deepcopy(after)
            row["afterConflict"] = deepcopy(after)


class ReplayTests(unittest.TestCase):
    def test_all_modes_and_both_outcomes_with_same_key_recovery(self):
        result = verify_report(fixture())
        self.assertEqual(result["observations"], 3)
        self.assertEqual(result["modes"], ["SMART", "SPECIAL", "WRONG"])
        self.assertEqual(result["formalG4"], "NOT_EMITTED_BY_OFFLINE_VERIFIER")

    def test_wrong_answer_updates_existing_a_without_changing_b(self):
        report = fixture()
        trained = report["modelObservations"][0]["after"]["models"]["DS01"]
        row = report["modelObservations"][1]
        row["before"]["models"]["DS01"] = deepcopy(trained)
        row["before"]["item"]["issuedModelVersion"] = 1
        after = row["after"]
        after["item"]["issuedModelVersion"] = 1
        after["attempt"].update(modelVersionBefore=1, modelVersionAfter=2)
        updated = after["models"]["DS01"]
        updated.update(version=2, effectiveUpdates=2, b=trained["b"])
        updated["a"] = [[3, 1, 0, 1, 0, 0, 0], [1, 1.5, 0, .5, 0, 0, 0], [0, 0, 1, 0, 0, 0, 0],
                        [1, .5, 0, 1.5, 0, 0, 0], [0, 0, 0, 0, 1, 0, 0], [0, 0, 0, 0, 0, 1, 0],
                        [0, 0, 0, 0, 0, 0, 1]]
        row["afterReplay"] = deepcopy(after)
        row["afterConflict"] = deepcopy(after)
        self.assertEqual(verify_report(report)["observations"], 3)

    def test_rejects_score_and_row_tampering(self):
        for field in ("a", "b", "reward", "other"):
            with self.subTest(field=field):
                report = fixture()
                after = report["modelObservations"][0]["after"]
                model = after["models"]["DS01"]
                if field == "a":
                    model["a"][6][6] += .01
                elif field == "b":
                    model["b"][6] += .01
                elif field == "reward":
                    after["attempt"]["reward"] = .9
                else:
                    after["models"]["DS02"] = model
                messages = {
                    "a": "observed A differs", "b": "observed b differs",
                    "reward": "observed effective reward differs", "other": "unselected chapter changed",
                }
                row = report["modelObservations"][0]
                row["afterReplay"] = deepcopy(after)
                row["afterConflict"] = deepcopy(after)
                with self.assertRaisesRegex(ValueError, messages[field]):
                    verify_report(report)

    def test_rejects_missing_replay_or_replay_that_changes_model_or_attempt(self):
        for mutation in ("missing", "count", "attempt"):
            with self.subTest(mutation=mutation):
                report = fixture()
                row = report["modelObservations"][0]
                if mutation == "missing":
                    del row["afterReplay"]
                elif mutation == "count":
                    row["afterReplay"]["completedCount"] = 2
                else:
                    row["afterConflict"]["attempt"]["attemptId"] = "77"
                with self.assertRaisesRegex(ValueError, "replay or conflict"):
                    verify_report(report)

    def test_refuses_old_or_failed_receipt_and_incomplete_mode_coverage(self):
        report = fixture()
        report["modelObservations"].pop()
        with self.assertRaisesRegex(ValueError, "all modes"):
            verify_report(report)
        report["status"] = "FAIL"
        with self.assertRaisesRegex(ValueError, "successful"):
            verify_report(report)
        with self.assertRaisesRegex(ValueError, "does not contain"):
            verify_report({"schemaVersion": 1, "scope": "course-m2-synthetic", "status": "PASS"})

    def test_duplicate_fields_and_bad_numeric_inputs_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "duplicate"):
            json.loads('{"status":"FAIL","status":"PASS"}', object_pairs_hook=unique_fields)
        report = fixture()
        report["modelObservations"][0]["before"]["item"]["context"]["x"][1] = float("nan")
        with self.assertRaisesRegex(ValueError, "invalid issued context"):
            verify_report(report)


    def test_course_scope_requires_ordered_four_rows_and_second_learner(self):
        result = verify_report(course_fixture())
        self.assertEqual(result["observations"], 4)
        self.assertTrue(result["fixtureOnly"])
        report = fixture()
        report["scope"] = "course-m2-synthetic"
        with self.assertRaisesRegex(ValueError, "four consecutive"):
            verify_report(report)
        report = course_fixture()
        report["modelObservations"][1], report["modelObservations"][2] = (
            report["modelObservations"][2], report["modelObservations"][1]
        )
        with self.assertRaisesRegex(ValueError, "submit order"):
            verify_report(report)
        report = course_fixture()
        report["modelObservations"][2]["sessionId"] = "56"
        with self.assertRaisesRegex(ValueError, "session linkage"):
            verify_report(report)
        report = course_fixture()
        report["isolationObservation"]["afterSkip"]["models"]["DS01"] = (
            report["modelObservations"][0]["after"]["models"]["DS01"]
        )
        with self.assertRaisesRegex(ValueError, "cross-learner leakage"):
            verify_report(report)
        report = course_fixture()
        del report["isolationObservation"]["before"]["item"]["context"]
        del report["isolationObservation"]["afterSkip"]["item"]["context"]
        with self.assertRaises(KeyError):
            verify_report(report)
        report = course_fixture()
        row = report["modelObservations"][1]
        row["after"]["sessionStatus"] = "COMPLETED"
        row["afterReplay"] = deepcopy(row["after"])
        row["afterConflict"] = deepcopy(row["after"])
        with self.assertRaisesRegex(ValueError, "session progression"):
            verify_report(report)
        report = course_fixture()
        row = report["modelObservations"][3]
        for phase in ("before", "after", "afterReplay", "afterConflict"):
            row[phase]["item"]["questionRevision"] = 2
        with self.assertRaisesRegex(ValueError, "correction differs"):
            verify_report(report)

    def test_course_rejects_wrong_features_even_with_consistent_model_updates(self):
        for position in (1, 2, 3, 4, 5, 6):
            with self.subTest(feature=position):
                report = course_fixture()
                rows = report["modelObservations"]
                for phase in ("before", "after"):
                    context = rows[1][phase]["item"]["context"]
                    context["x"][position] = .25
                    if position == 3:
                        context["qBefore"] = .25
                rebuild_course_models(rows)
                with self.assertRaisesRegex(ValueError, "features differ from observed history"):
                    verify_report(report)

    def test_course_rejects_unordered_submit_times(self):
        report = course_fixture()
        report["modelObservations"][0]["submittedAt"] = "2026-11-30T00:00:02.000000001Z"
        with self.assertRaisesRegex(ValueError, "issued before a previous submission"):
            verify_report(report)

    def test_course_rejects_locally_valid_but_disconnected_model_chain(self):
        report = course_fixture()
        cold_wrong = fixture()["modelObservations"][1]
        cold_wrong["after"]["sessionStatus"] = "ACTIVE"
        cold_wrong["afterReplay"] = deepcopy(cold_wrong["after"])
        cold_wrong["afterConflict"] = deepcopy(cold_wrong["after"])
        report["modelObservations"][1] = {**cold_wrong, "itemId": "12", "sessionId": "2"}
        with self.assertRaisesRegex(ValueError, "model chain"):
            verify_report(report)

    def test_rejects_changed_scalar_type_missing_context_and_indefinite_matrix(self):
        report = fixture()
        report["modelObservations"][0]["afterReplay"]["attempt"]["isCorrect"] = 1
        with self.assertRaisesRegex(ValueError, "replay or conflict"):
            verify_report(report)
        report = fixture()
        del report["modelObservations"][0]["before"]["item"]["context"]["asOf"]
        with self.assertRaisesRegex(ValueError, "missing or malformed"):
            verify_report(report)
        report = fixture()
        report["modelObservations"][0]["before"]["sessionVersion"] = True
        with self.assertRaisesRegex(ValueError, "session counters"):
            verify_report(report)
        report = fixture()
        report["modelObservations"][0]["after"]["models"]["DS01"]["a"][6][6] = -1
        with self.assertRaisesRegex(ValueError, "non-positive or near-singular"):
            verify_report(report)

    def test_formal_live_scope_verifies_formal_codes_and_rejects_m2_or_wrong_level(self):
        report = course_fixture()
        report["scope"] = "course-formal-live"
        report["fixtureOnly"] = False
        codes = ["FORMAL_DS01_H01", "FORMAL_DS01_H03", "FORMAL_DS02_M01", "FORMAL_DS01_H03"]
        revs = [2, 2, 1, 2]
        for row, code, rev in zip(report["modelObservations"], codes, revs):
            for key in ("before", "after", "afterReplay", "afterConflict"):
                if key in row:
                    row[key]["item"]["questionCode"] = code
                    row[key]["item"]["questionRevision"] = rev
        for key in ("before", "afterSkip"):
            report["isolationObservation"][key]["item"]["questionCode"] = "FORMAL_DS01_H01"
            report["isolationObservation"][key]["item"]["questionRevision"] = 2
        catalog = {
            "FORMAL_DS01_H01": {"chapterCode": "DS01", "difficulty": "MEDIUM", "revision": 2},
            "FORMAL_DS01_H03": {"chapterCode": "DS01", "difficulty": "MEDIUM", "revision": 2},
            "FORMAL_DS02_M01": {"chapterCode": "DS02", "difficulty": "MEDIUM", "revision": 1},
        }
        result = verify_report(report, formal_catalog=catalog)
        self.assertEqual(result["scope"], "course-formal-live")
        self.assertFalse(result["fixtureOnly"])
        self.assertTrue(result["featureHistoryRecomputed"])
        self.assertTrue(result["formalCatalogVerified"])
        bad = deepcopy(report)
        for key in ("before", "after", "afterReplay", "afterConflict"):
            bad["modelObservations"][0][key]["item"]["questionCode"] = "M2_FIX_DS01_MEDIUM_01"
        with self.assertRaisesRegex(ValueError, "question identity differs"):
            verify_report(bad, formal_catalog=catalog)
        wrong_level = deepcopy(report)
        bad_catalog = deepcopy(catalog)
        bad_catalog["FORMAL_DS01_H01"]["difficulty"] = "HARD"
        with self.assertRaisesRegex(ValueError, "signed formal release catalog"):
            verify_report(wrong_level, formal_catalog=bad_catalog)


if __name__ == "__main__":
    unittest.main()

