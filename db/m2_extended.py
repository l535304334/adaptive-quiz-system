"""Additional real M2 checks for admin creation and all answer formats."""
import http.cookiejar
import json
import sys
import urllib.error
import urllib.request
from uuid import uuid4

import course_m2 as course
import course_m1 as host

API = course.FRONT + "/api/v1"
PRACTICE = "/practice/sessions"


class Client:
    def __init__(self, name, password, receipts):
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                    urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self.receipts = receipts
        self.request("/auth/login", 200, {"accountCode": name, "password": password}, method="POST")

    def request(self, path, expected=200, payload=None, *, method="GET", idempotent=False):
        headers = {}
        if method != "GET":
            csrf = self.request("/auth/csrf")
            headers |= {csrf["headerName"]: csrf["token"], "Content-Type": "application/json"}
        if idempotent:
            headers["Idempotency-Key"] = str(uuid4())
        data = json.dumps(payload).encode("utf-8") if payload is not None else None
        request = urllib.request.Request(API + path, data=data, method=method, headers=headers)
        try:
            response = self.http.open(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            body = json.load(response)
            self.receipts.append({"method": method, "path": path.split("?")[0], "status": response.status,
                                  "requestId": body["requestId"]})
            host.need(response.status == expected, f"M2 extended HTTP {method} {path.split('?')[0]} returned {response.status}")
            return body["data"] if expected < 400 else body["error"]["code"]

    def command(self, path, payload, expected=200):
        return self.request(path, expected, payload, method="POST", idempotent=True)


def seed_types(identity, passwords):
    actual, password = course.instance()
    host.need(actual == identity, "M2 instance identity changed")
    course.verify("root", password, identity)
    probe = course.sql("observe", passwords["observe"], identity,
        "SELECT COUNT(*) FROM questions WHERE code IN ('M2_TYPE_MULTIPLE','M2_TYPE_TRUE_FALSE');")
    host.need(probe == "0", "M2 typed fixtures already exist")
    one = [{"key": k, "text": f"合成选项 {k}"} for k in "ABCD"]
    two = [{"key": "true", "text": "正确"}, {"key": "false", "text": "错误"}]
    sql = ["START TRANSACTION;"]
    for typ, chapter, options, answer in (("MULTIPLE", "DS07", one, ["A", "C"]), ("TRUE_FALSE", "DS08", two, False)):
        code = "M2_TYPE_" + typ
        parts = map(course.sql_string, [f"M2 合成判分夹具 {code}", json.dumps(options, ensure_ascii=False),
                         json.dumps(answer), f"仅用于 M2 验收的解析 {code}"])
        stem, option_json, answer_json, explanation = parts
        sql.append("INSERT INTO questions(code,knowledge_point_id,question_type,difficulty,stem,options_json,"
                   "answer_keys_json,explanation,review_status,source_ref,review_ref,created_at,updated_at) "
                   f"SELECT '{code}',id,'{typ}','HARD',{stem},{option_json},{answer_json},{explanation},"
                   f"'APPROVED','synthetic-m2-fixture:{code}','synthetic-m2-only:{code}',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6) "
                   f"FROM knowledge_points WHERE code='{chapter}';")
    course.sql("root", password, identity, "\n".join(sql + ["COMMIT;"]))


def grade(client, chapter, kind, answer, expected):
    session = client.command(PRACTICE, {"mode": "SPECIAL", "scope": {"chapterCode": chapter, "difficulty": "HARD"},
                                       "targetCount": 1}, 201)
    path = PRACTICE + "/" + session["sessionId"] + "/items"
    for _ in range(6):
        item = client.command(path, {})["item"]
        host.need(item["question"]["chapterCode"] == chapter, "M2 special item escaped its chapter")
        cur = f"{path}/{item['itemId']}"
        if item["question"]["type"] != kind:
            client.command(cur + "/skip", {})
            continue
        host.need("explanation" not in item["question"] and "correctKeys" not in item["question"], "M2 pending answer leaked")
        feedback = client.command(cur + "/answers", answer)
        host.need(feedback["isCorrect"] and feedback["correctKeys"] == expected
                  and feedback["progress"]["status"] == "COMPLETED", "M2 typed grading differs")
        return {"questionType": kind, "sessionId": session["sessionId"], "itemId": item["itemId"],
                "attemptId": feedback["attemptId"], "correct": True}
    raise RuntimeError("M2 typed fixture was not issued before the scope exhausted")


def run():
    identity, secrets, _ = course.verified_suite_runtime()
    out = course.EVIDENCE / "extended-01.json"
    host.need(not out.exists(), "M2 extended receipt already exists")
    report = {"status": "FAIL", "requests": [], "typedAnswers": []}
    stage = "admin-create"
    try:
        admin = Client(course.ADMIN, secrets[course.ADMIN], report["requests"])
        user = Client(course.LEARNERS[2], secrets[course.LEARNERS[2]], report["requests"])
        chapters = user.request("/chapters")
        draft = {"code": "M2_ADMIN_CREATED_DRAFT", "chapterId": chapters[0]["chapterId"], "type": "SINGLE",
                 "difficulty": "EASY", "stem": "仅用于 M2 管理新增验收",
                 "options": [{"key": "A", "text": "合成选项 A"}, {"key": "B", "text": "合成选项 B"}],
                 "answerKeys": ["B"], "explanation": "仅用于 M2 管理员回读验证。",
                 "sourceRef": "synthetic-m2-admin", "reviewRef": None, "reviewStatus": "DRAFT"}
        created = admin.request("/admin/questions", 201, draft, method="POST")
        detail = admin.request("/admin/questions/" + created["questionId"])
        host.need(detail == created and detail["reviewStatus"] == "DRAFT" and detail["revision"] == 1,
                  "M2 admin draft readback differs")
        denied = admin.request("/admin/questions", 422, draft | {"code": "M2_UNREVIEWED_PUBLISH",
                               "reviewStatus": "APPROVED", "reviewRef": "no-review-fixture"}, method="POST")
        host.need(denied == "INVALID_QUESTION", "M2 unreviewed publication was not blocked")
        report["admin"] = {"draftCreatedAndReadBack": True, "unreviewedPublicationDenied": True}
        stage = "typed-fixtures"
        seed_types(identity, secrets)
        stage = "multiple"
        report["typedAnswers"].append(grade(user, "DS07", "MULTIPLE", {"selectedKeys": ["C", "A"]}, ["A", "C"]))
        stage = "true-false"
        report["typedAnswers"].append(grade(user, "DS08", "TRUE_FALSE", {"answer": False}, ["false"]))
        stage = "final-readback"
        course.validate_actors(identity, secrets, complete=True)
        count = course.sql("observe", secrets["observe"], identity, "SELECT COUNT(*) FROM practice_sessions WHERE status='ACTIVE';")
        host.need(count == "0", "M2 extended run left an active session")
        report["status"] = "PASS"
    except RuntimeError:
        report["failureStage"] = stage
        raise
    finally:
        host.write_json(out, report)
    print("M2 extended real PASS: admin created/read draft, unauthorized publication denied, MULTIPLE and FALSE graded")

def retire_types():
    identity, secrets, _ = course.verified_suite_runtime()
    proof = json.loads((course.EVIDENCE / "extended-01.json").read_text(encoding="utf-8"))
    host.need(proof["status"] == "PASS", "M2 typed proof must be preserved before retirement")
    out = course.EVIDENCE / "typed-retirement-01.json"
    host.need(not out.exists(), "M2 typed retirement receipt already exists")
    receipts = []
    admin = Client(course.ADMIN, secrets[course.ADMIN], receipts)
    rows = course.sql("observe", secrets["observe"], identity, """SELECT id,code,review_status FROM questions
        WHERE code IN ('M2_TYPE_MULTIPLE','M2_TYPE_TRUE_FALSE') ORDER BY code;""").splitlines()
    host.need(len(rows) == 2, "M2 typed fixture inventory differs")
    for row in rows:
        question, code, status = row.split("\t")
        path = "/admin/questions/" + question
        detail = admin.request(path)
        host.need(detail["code"] == code and detail["sourceRef"] == "synthetic-m2-fixture:" + code,
                  "M2 typed fixture provenance differs")
        if status != "DISABLED":
            result = admin.request(path + "/disable", 200, {"expectedRevision": detail["revision"]}, method="POST")
            host.need(result["status"] == "DISABLED", "M2 typed fixture was not disabled")
    host.write_json(out, {"status": "PASS", "disabledFixtures": 2, "historyRetained": True, "requests": receipts})
    print("M2 two supplemental fixtures disabled through admin, preserving historical answers")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["retire"]:
            retire_types()
        elif not sys.argv[1:]:
            run()
        else:
            raise RuntimeError("Unknown M2 extended command")
    except (RuntimeError, OSError, ValueError, KeyError) as failure:
        print(str(failure) if isinstance(failure, RuntimeError) else type(failure).__name__, file=sys.stderr)
        raise SystemExit(1)
