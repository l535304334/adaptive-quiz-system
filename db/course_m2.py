"""Provision and test only the owner-approved quiz_course_m2 database."""
import hashlib
import http.cookiejar
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request

import course_m1 as host

SCHEMA = "quiz_course_m2"
JDBC = "jdbc:mysql://127.0.0.1:3307/" + SCHEMA
IDENTITY_FILE = host.ROOT / "run/instance.json"
VAULT = host.ROOT / "run/course-m2.dpapi"
EVIDENCE = host.PROJECT / ".local-evidence/2026-11-30-m2"
JAR_NAME = "backend/target/quiz-backend-0.1.0-SNAPSHOT.jar"
JAR = EVIDENCE / "build-02" / JAR_NAME
MIGRATION_SHA = "824028d56c3d9ba441368c4abf8f07eedcdfd7ae4d4219a28fcbe089cda42938"
ROLES = ("auth", "practice", "question", "observe")
FRONT = "http://127.0.0.1:18082"
BACK = "http://127.0.0.1:18081"
ADMIN = "m2_course_admin"
LEARNERS = tuple(f"m2_learner_{n:02d}" for n in range(1, 11))
CHAPTERS = ("绪论与复杂度", "线性表", "栈、队列与数组", "串", "树与二叉树", "图", "查找", "排序")
OBSERVE = host.OBSERVATION_COLUMNS | {
    "users": "id,account_code,role,status",
    "session_items": host.OBSERVATION_COLUMNS["session_items"] + ",question_revision,context_snapshot",
    "answer_attempts": host.OBSERVATION_COLUMNS["answer_attempts"] + ",reward_r",
}


def account(role):
    return role if role == "root" else "quiz_m2_" + role


def instance():
    identity, original = host.current()
    host.verify("root", original["root"], identity, schema=False)
    config = host.ROOT / "course-m1.ini"
    host.need(config.resolve() == config and config.read_text(encoding="ascii") == host.course_config(),
              "Course process configuration no longer matches the approved instance")
    return identity, original["root"]


def sql(role, password, identity, query, *, schema=True):
    pid, active = host.owned_instance()
    host.need(active == identity and json.loads(IDENTITY_FILE.read_text())["serverUuid"] == identity,
              "M2 listener identity changed before connection")
    flags = [host.MYSQL / "bin/mysql.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
             "--protocol=TCP", "--default-character-set=utf8mb4", "--batch", "--raw", "--skip-column-names",
             "--skip-reconnect", "--connect-timeout=5", "--ssl-mode=REQUIRED", "--user=" + account(role)]
    if schema:
        flags.append("--database=" + SCHEMA)
    child = host.env() | {"MYSQL_PWD": password, "MYSQL_TEST_LOGIN_FILE": str(host.ROOT / "run/unused-login-path")}
    result = host.run(flags, query, child, timeout=50)
    if result.returncode:
        error = re.search(r"ERROR (\d{4}) \(([A-Z0-9]{5})\)(?: at line (\d+))?", result.stderr)
        raise RuntimeError(f"M2 {role} SQL failed" + (f" {error.groups()}" if error else ""))
    return result.stdout.strip()


def verify(role, password, identity, *, schema=True):
    query = "SELECT @@server_uuid,@@port,COALESCE(DATABASE(),'NULL'),@@datadir,VERSION(),CURRENT_USER(),CURRENT_ROLE(),@@global.general_log;"
    result = sql(role, password, identity, query, schema=schema).split("\t")
    host.need(len(result) == 8 and result[:3] == [identity, "3307", SCHEMA if schema else "NULL"]
              and Path(result[3]).resolve() == host.ROOT / "data" and result[4] == "8.0.42"
              and result[5].split("@")[0] == account(role) and result[6:] == ["NONE", "0"],
              "M2 SQL identity or logging settings are unexpected")


def preflight():
    identity, root = instance()
    verify("root", root, identity, schema=False)
    status = sql("root", root, identity,
                 """SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='quiz_course_m2';
                    SELECT COUNT(*) FROM mysql.user WHERE LEFT(User,8)='quiz_m2_';""", schema=False).splitlines()
    host.need(status == ["0", "0"] and not VAULT.exists(), "M2 target or M2 named credentials already exist")
    return identity, root


def settings():
    state = json.loads((EVIDENCE / "schema.json").read_text(encoding="utf-8"))
    pid, identity = host.owned_instance()
    host.verify_process(pid)
    host.need(state["serverUuid"] == identity and state["jdbcUrl"] == JDBC, "M2 provisioning identity differs")
    return identity, json.loads(host.dpapi(VAULT.read_text(encoding="ascii"), protect=False))


def provision():
    identity, root = preflight()
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    raw = (host.PROJECT / "backend/src/main/resources/db/migration/V1__baseline.sql").read_bytes()
    host.need(hashlib.sha256(raw).hexdigest() == MIGRATION_SHA, "M2 V1 migration fingerprint differs")
    host.write_json(EVIDENCE / "preflight.json", {"status": "verified-absent", "serverUuid": identity, "jdbcUrl": JDBC,
        "pid": host.owned_instance()[0], "version": "8.0.42", "datadir": str(host.ROOT / "data"), "roleNamespaceAbsent": True})
    passwords = {role: secrets.token_hex(24) for role in (*ROLES, ADMIN, *LEARNERS)}
    with VAULT.open("x", encoding="ascii") as container:
        container.write(host.dpapi(json.dumps(passwords), protect=True))
    sql("root", root, identity, f"CREATE DATABASE {SCHEMA} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;", schema=False)
    verify("root", root, identity)
    sql("root", root, identity, raw.decode("utf-8-sig"))

    grants = {
        "auth": {"users": "SELECT(id,account_code,password_hash,role,status),INSERT(account_code,password_hash,role,status,created_at,updated_at)"},
        "practice": host.POLICY,
        "question": {"knowledge_points": "SELECT(id,code,name,sort_order,enabled)",
                     "questions": "SELECT,INSERT(code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,explanation,source_ref,review_ref,review_status,created_at,updated_at),UPDATE(knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,explanation,source_ref,review_ref,review_status,revision,updated_at)"},
        "observe": {table: f"SELECT({columns})" for table, columns in OBSERVE.items()},
    }
    statements = []
    for role, tables in grants.items():
        user = f"'{account(role)}'@'127.0.0.1'"
        statements.append(f"CREATE USER {user} IDENTIFIED BY '{passwords[role]}' REQUIRE SSL;")
        statements.extend(f"GRANT {access} ON {SCHEMA}.{table} TO {user};" for table, access in tables.items())
    sql("root", root, identity, "\n".join(statements))
    proofs = {}
    for role, tables in grants.items():
        verify(role, passwords[role], identity)
        full = sql("root", root, identity, f"SHOW GRANTS FOR '{account(role)}'@'127.0.0.1';").splitlines()
        scoped = [line for line in full if f" ON `{SCHEMA}`." in line]
        host.need(len(scoped) == len(tables) and len(full) == len(scoped) + 1 and full[0].startswith("GRANT USAGE ON *.*"),
                  "M2 grants exceed their dedicated schema")
        for table in tables:
            host.need(sum(f" ON `{SCHEMA}`.`{table}` TO " in line for line in scoped) == 1,
                      "M2 grant inventory disagrees with planned objects")
        # SHOW GRANTS across schemas may include role principals; verify() also requires CURRENT_ROLE() = NONE.
        proofs[role] = scoped

    seed_fixtures(root, identity)
    tables = sql("root", root, identity,
        "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND ENGINE='InnoDB' ORDER BY TABLE_NAME;").splitlines()
    host.need(tables == sorted(re.findall(r"^CREATE TABLE (\w+)", raw.decode("utf-8-sig"), re.M)), "M2 V1 table readback differs")
    counts = sql("observe", passwords["observe"], identity,
        """SELECT k.code, q.review_status, COUNT(*) FROM questions q JOIN knowledge_points k ON k.id=q.knowledge_point_id
           GROUP BY k.code,q.review_status ORDER BY k.code;""").splitlines()
    host.need(counts == [f"DS{n:02d}\tAPPROVED\t15" for n in range(1, 9)], "Unexpected synthetic fixture counts")
    host.write_json(EVIDENCE / "schema.json", {"status": "verified", "jdbcUrl": JDBC, "serverUuid": identity,
        "migrationSha256": MIGRATION_SHA, "tables": tables, "grants": proofs,
        "fixtureProvenance": "synthetic M2 acceptance only", "syntheticQuestionCount": 120, "counts": counts,
        "formallyHumanReviewed": 0})
    print("M2 schema, eight tables, four exclusive database roles, and 120 synthetic fixtures verified")


def sql_string(text):
    return "'" + text.replace("'", "''") + "'"


def seed_fixtures(password, identity):
    statements = ["START TRANSACTION;"]
    opts = sql_string(json.dumps([{"key": key, "text": f"合成选项 {key}"} for key in "ABCD"], ensure_ascii=False))
    for n, chapter_name in enumerate(CHAPTERS, start=1):
        code = f"DS{n:02d}"
        statements.append("INSERT INTO knowledge_points(code,name,sort_order,enabled,created_at,updated_at) "
                          f"VALUES('{code}',{sql_string(chapter_name)},{n},1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6));")
        for level in ("EASY", "MEDIUM", "HARD"):
            for index in range(1, 6):
                name = f"M2_FIX_{code}_{level}_{index:02d}"
                stem = sql_string("M2 合成验收题 " + name + "：请选择约定的测试选项。")
                explanation = sql_string("M2 合成验收解析 " + name + "，约定测试键 B。")
                statements.append("INSERT INTO questions(code,knowledge_point_id,question_type,difficulty,stem,options_json,"
                    "answer_keys_json,explanation,review_status,source_ref,review_ref,created_at,updated_at) "
                    f"SELECT '{name}',id,'SINGLE','{level}',{stem},{opts},'[\"B\"]',{explanation},'APPROVED',"
                    f"'synthetic-m2-fixture:{name}','synthetic-m2-only:{name}',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6) "
                    f"FROM knowledge_points WHERE code='{code}';")
    statements.append("COMMIT;")
    verify("root", password, identity)
    sql("root", password, identity, "\n".join(statements))


def app_env(identity, passwords):
    child = host.env() | {"QUIZ_DB_PROFILE": "course-m2", "QUIZ_COURSE_DB_EXPECTED_UUID": identity,
        "QUIZ_BACKEND_PORT": "18081", "QUIZ_ADMIN_INIT_ENABLED": "false", "QUIZ_QUESTION_DB_WRITE_ENABLED": "true"}
    for role in ("auth", "practice", "question"):
        prefix = f"QUIZ_{role.upper()}_DB_"
        child |= {prefix + "ENABLED": "true", prefix + "URL": JDBC, prefix + "USER": account(role),
                  prefix + "PASSWORD": passwords[role]}
    return child


def start_process(name, args, cwd, child):
    with (EVIDENCE / f"{name}.log").open("xb") as log:
        return subprocess.Popen([str(arg) for arg in args], cwd=cwd, env=child,
            stdin=subprocess.DEVNULL, stdout=log, stderr=log,
            creationflags=host.HIDE | subprocess.CREATE_NEW_PROCESS_GROUP)


def health():
    try:
        client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        for endpoint in (FRONT, BACK):
            with client.open(endpoint + "/api/v1/health", timeout=2) as response:
                if json.load(response)["data"] != {"status": "UP"}:
                    return False
        return True
    except (OSError, ValueError, KeyError):
        return False

def deployment_jar(build):
    host.need(build in {"build", "build-02", "package"}, "Unrecognized M2 build evidence")
    directory = host.PROJECT if build == "package" else EVIDENCE / build
    jar = directory / JAR_NAME
    host.need(jar.is_file() and jar.resolve() == jar, "M2 verified JAR is absent or redirected")
    return jar


def serve(stage=None):
    identity, passwords = settings()
    for role in ROLES:
        verify(role, passwords[role], identity)
    host.need(not host.listeners(18081) and not host.listeners(18082), "M2 application port is already occupied")
    build = "build-02" if JAR.is_file() else "package"
    jar = deployment_jar(build)
    host.need(stage in {None, "bootstrap"}, "Unknown M2 deployment mode")
    registration = stage == "bootstrap" and len(validate_actors(identity, passwords)) < 11
    child = app_env(identity, passwords) | {"QUIZ_M2_REGISTER_SYNTHETIC": str(registration).lower()}
    tag = str(time.time_ns())
    backend = start_process(f"java-{tag}", ["java.exe", "-jar", jar], host.PROJECT / "backend",
                            child)
    frontend = start_process(f"vue-{tag}", ["node.exe", "node_modules/vite/bin/vite.js",
                     "--host", "127.0.0.1", "--port", "18082", "--strictPort"], host.PROJECT / "frontend",
                     host.env() | {"QUIZ_BACKEND_PORT": "18081"})
    host.wait_for(health, "M2 Java/Vue health check timed out", 45)
    host.need(host.listeners(18081) == [("127.0.0.1:18081", backend.pid)]
              and host.listeners(18082) == [("127.0.0.1:18082", frontend.pid)], "M2 application listener mismatch")
    log = EVIDENCE / f"deployment-{tag}.json"
    host.write_json(log, {"status": "verified", "mode": "course-m2", "jdbcUrl": JDBC, "serverUuid": identity,
        "frontendOrigin": FRONT, "backendOrigin": BACK, "backendPid": backend.pid, "frontendPid": frontend.pid,
        "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(), "build": build,
        "registrationEnabled": registration})
    print(log)


def verify_app(path=None):
    evidence = Path(path).resolve() if path else sorted(EVIDENCE.glob("deployment-*.json"))[-1]
    host.need(evidence.parent == EVIDENCE and evidence.name.startswith("deployment-"), "Unknown M2 deployment evidence")
    state = json.loads(evidence.read_text(encoding="utf-8"))
    launch_jar = deployment_jar(state.get("build", "build"))
    identity, passwords = settings()
    verify("observe", passwords["observe"], identity)
    host.need(state["status"] == "verified" and state["mode"] == "course-m2" and state["jdbcUrl"] == JDBC
              and state["serverUuid"] == identity and state["frontendOrigin"] == FRONT and state["backendOrigin"] == BACK
              and host.listeners(18081) == [("127.0.0.1:18081", state["backendPid"])]
              and host.listeners(18082) == [("127.0.0.1:18082", state["frontendPid"])]
              and state["jarSha256"] == hashlib.sha256(launch_jar.read_bytes()).hexdigest() and health(),
              "M2 currently running application does not match verified deployment")
    return identity, passwords, evidence


def identities(identity, passwords):
    return [tuple(line.split("\t")) for line in sql("observe", passwords["observe"], identity,
                      "SELECT id,account_code,role FROM users ORDER BY id;").splitlines()]

def validate_actors(identity, passwords, complete=False):
    users = identities(identity, passwords)
    expected = [(ADMIN, "ADMIN"), *((learner, "LEARNER") for learner in LEARNERS)]
    host.need([(code, role) for _, code, role in users] == expected[:len(users)]
              and (not complete or len(users) == len(expected)), "Unexpected M2 actors; stopping")
    return users


def verified_suite_runtime(path=None):
    identity, passwords, evidence = verify_app(path)
    validate_actors(identity, passwords, complete=True)
    host.need(json.loads(evidence.read_text(encoding="utf-8")).get("registrationEnabled") is False,
              "M2 verification requires the closed-registration deployment")
    return identity, passwords, evidence


def stop():
    _, _, evidence = verify_app()
    state = json.loads(evidence.read_text(encoding="utf-8"))
    jar = deployment_jar(state.get("build", "build"))
    backend, frontend = (int(state[key]) for key in ("backendPid", "frontendPid"))
    for pid, marker in ((backend, str(jar)), (frontend, "--port 18082 --strictPort")):
        query = ("[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); "
                 f"(Get-CimInstance Win32_Process -Filter 'ProcessId={pid}').CommandLine")
        command = host.run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-Command", query])
        host.need(command.returncode == 0 and marker in command.stdout, "M2 process command does not match deployment")
    result = host.run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-Command",
                       f"Stop-Process -Id {backend},{frontend} -ErrorAction Stop"])
    host.need(result.returncode == 0, "Could not stop M2 application processes")
    host.wait_for(lambda: not host.listeners(18081) and not host.listeners(18082), "M2 ports failed to release")
    print("Stopped only the verified M2 Java/Vue application")


def init_actors():
    identity, passwords, deployment = verify_app()
    users = identities(identity, passwords)
    expected = [(ADMIN, "ADMIN"), *((learner, "LEARNER") for learner in LEARNERS)]
    host.need([(code, role) for _, code, role in users] == expected[:len(users)], "Unexpected M2 actors; stopping")
    if not users:
        launch_jar = deployment_jar(json.loads(deployment.read_text(encoding="utf-8")).get("build", "build"))
        child = app_env(identity, passwords) | {"QUIZ_ADMIN_INIT_ENABLED": "true", "QUIZ_M2_ADMIN_INIT_ALLOWED": "true",
            "QUIZ_ADMIN_ACCOUNT_CODE": ADMIN, "QUIZ_ADMIN_PASSWORD": passwords[ADMIN]}
        result = host.run(["java.exe", "-Dloader.main=app.quiz.auth.AdminInitializer", "-cp", launch_jar,
                           "org.springframework.boot.loader.launch.PropertiesLauncher"], child_env=child)
        host.need(result.returncode == 0, "M2 administrator initialization failed")
        users = identities(identity, passwords)
        host.need(len(users) == 1 and users[0][1:] == (ADMIN, "ADMIN"), "M2 administrator readback differs")

    for code, _ in expected[len(users):]:
        client = urllib.request.build_opener(urllib.request.ProxyHandler({}),
                                             urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        with client.open(FRONT + "/api/v1/auth/csrf", timeout=10) as response:
            csrf = json.load(response)["data"]
        data = json.dumps({"accountCode": code, "password": passwords[code]}).encode("utf-8")
        request = urllib.request.Request(FRONT + "/api/v1/auth/register", data=data,
            headers={csrf["headerName"]: csrf["token"], "Content-Type": "application/json"})
        try:
            with client.open(request, timeout=10) as response:
                host.need(response.status == 201 and json.load(response)["data"]["role"] == "LEARNER", "M2 registration differs")
        except urllib.error.HTTPError as error:
            details = json.load(error)
            raise RuntimeError(f"M2 learner registration status {error.code}, requestId {details.get('requestId', '')}") from None
    final = identities(identity, passwords)
    host.need([(code, role) for _, code, role in final] == expected, "M2 expected actor limit/role readback differs")
    host.write_json(EVIDENCE / "actors.json", {"status": "verified", "administrators": 1, "syntheticLearners": 10})
    print("M2 course administrator and ten synthetic learners verified")


def observe(learner, session, item):
    host.need(all(re.fullmatch(r"[1-9][0-9]{0,18}", value) for value in (learner, session, item)), "Invalid M2 observer ID")
    identity, passwords = settings()
    verify("observe", passwords["observe"], identity)
    query = f"""
       SELECT JSON_OBJECT(
       'attempts',(SELECT COUNT(*) FROM answer_attempts a JOIN session_items x ON a.item_id=x.id WHERE x.session_id=s.id),
       'items',(SELECT COUNT(*) FROM session_items x WHERE x.session_id=s.id),
       'submitCommands',(SELECT COUNT(*) FROM command_idempotency c JOIN session_items x ON c.resource_id=x.id
                         WHERE x.session_id=s.id AND c.command_type='SUBMIT' AND c.user_id=s.user_id),
       'sessionVersion',s.version,'completedCount',s.completed_count,'sessionStatus',s.status,
       'item', JSON_OBJECT('questionCode',q.code,'chapterCode',k.code,'status',i.status,'questionRevision',i.question_revision,
          'policyVersion',JSON_UNQUOTE(JSON_EXTRACT(i.recommendation_snapshot,'$.policyVersion')),
          'issuedModelVersion',JSON_EXTRACT(i.recommendation_snapshot,'$.modelVersion'),
          'chosenChapter',JSON_UNQUOTE(JSON_EXTRACT(i.recommendation_snapshot,'$.chosenChapter')),'context',i.context_snapshot),
       'attempt',(SELECT JSON_OBJECT('attemptId',CAST(a.id AS CHAR),'isCorrect',a.is_correct,'reward',a.reward_r,
          'modelVersionBefore',a.model_version_before,'modelVersionAfter',a.model_version_after)
          FROM answer_attempts a WHERE a.item_id=i.id))
       FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
       JOIN questions q ON q.id=i.question_id JOIN knowledge_points k ON k.id=i.knowledge_point_id
       WHERE s.id={session} AND s.user_id={learner} AND i.id={item};
       SELECT COALESCE(JSON_OBJECTAGG(cp.code, JSON_OBJECT('version',m.version,'effectiveUpdates',m.effective_updates,
             'a00',JSON_EXTRACT(m.a_matrix_json,'$[0][0]'),'b',m.b_vector_json,'a',m.a_matrix_json)),JSON_OBJECT())
         FROM linucb_model_states m JOIN knowledge_points cp ON cp.id=m.knowledge_point_id WHERE m.user_id={learner};
    """
    raw = sql("observe", passwords["observe"], identity, query).splitlines()
    host.need(len(raw) == 2, "M2 observation does not correspond to the requested item")
    result, models = map(json.loads, raw)
    result["models"] = {f"DS{i:02d}": models.get(f"DS{i:02d}") for i in range(1, 9)}
    if result["attempt"] is not None:
        result["attempt"]["isCorrect"] = bool(result["attempt"]["isCorrect"])
    print(json.dumps(result))


def run_suite(kind, result_name):
    identity, passwords, evidence = verified_suite_runtime()
    result = EVIDENCE / result_name
    host.need(result.suffix == ".json" and result.parent == EVIDENCE and not result.exists(), "Use a new M2 evidence filename")
    script = host.PROJECT / "frontend/test" / f"m2-course-{kind}.mjs"
    observer = host.PROJECT / "frontend/test/m2-course-observer.mjs"
    child = host.env() | {"M2_EVIDENCE_PREFLIGHT": str(evidence), "M2_SERVER_UUID": identity}
    if kind == "functional":
        child["M2_ADMIN_PASSWORD"] = passwords[ADMIN]
    for i, learner in enumerate(LEARNERS if kind == "load" else LEARNERS[:2], start=1):
        child[f"M2_LEARNER_{i:02d}_PASSWORD"] = passwords[learner]
    args = [observer, result] if kind == "functional" else [result, observer, evidence]
    run = host.run(["node.exe", script, *args], child_env=child, timeout=650)
    # Drivers emit only sanitized summaries; credentials are exclusively in child environment.
    if run.stdout:
        print(run.stdout.strip())
    if run.returncode:
        print(f"M2 {kind} did not pass. See its exclusive evidence receipt.", file=sys.stderr)
    raise SystemExit(run.returncode)

def screenshots(directory, scenario=None):
    host.need(scenario in {None, "g5-mobile-correction"}, "Unknown M2 browser scenario")
    _, passwords, evidence = verified_suite_runtime()
    target = EVIDENCE / directory
    host.need(target.parent == EVIDENCE and not target.exists(), "Use a new M2 screenshot directory")
    tools = host.LOG / "edge-tools/node_modules/playwright-core/index.mjs"
    edge = Path("C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe")
    script = host.PROJECT / "frontend/test/m2-course-screenshots.mjs"
    observer = host.PROJECT / "frontend/test/m2-course-observer.mjs"
    child = host.env() | {"M2_ADMIN_PASSWORD": passwords[ADMIN], "M2_LEARNER_01_PASSWORD": passwords[LEARNERS[0]],
                          "M2_EVIDENCE_PREFLIGHT": str(evidence)}
    args = ["node.exe", script, observer, tools, edge, target]
    if scenario:
        args.append(scenario)
    result = host.run(args, child_env=child, timeout=120 if scenario else 90)
    host.need(result.returncode == 0, "M2 live screenshot capture failed")
    print(result.stdout.strip())

def demo(role):
    host.need(role in {"learner", "admin"}, "M2 demo role must be learner or admin")
    _, passwords, evidence = verified_suite_runtime()
    tools = host.LOG / "edge-tools/node_modules/playwright-core/index.mjs"
    edge = Path("C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe")
    script = host.PROJECT / "frontend/test/m2-course-screenshots.mjs"
    observer = host.PROJECT / "frontend/test/m2-course-observer.mjs"
    key, actor = ("M2_ADMIN_PASSWORD", ADMIN) if role == "admin" else ("M2_LEARNER_01_PASSWORD", LEARNERS[0])
    child = host.env() | {key: passwords[actor], "M2_EVIDENCE_PREFLIGHT": str(evidence), "M2_INTERACTIVE_ROLE": role}
    result = subprocess.run([str(arg) for arg in ("node.exe", script, observer, tools, edge, EVIDENCE)], env=child)
    host.need(result.returncode == 0, "M2 interactive demo exited with an error")


if __name__ == "__main__":
    try:
        name, *args = sys.argv[1:]
        {"provision": provision, "serve": serve, "actors": init_actors, "check": verified_suite_runtime,
         "observe": observe, "stop": stop,
         "functional": lambda path: run_suite("functional", path), "load": lambda path: run_suite("load", path),
         "screenshots": screenshots, "demo": demo}[name](*args)
    except (RuntimeError, OSError, KeyError, ValueError, IndexError, subprocess.TimeoutExpired) as error:
        print(str(error) if isinstance(error, RuntimeError) else type(error).__name__, file=sys.stderr)
        raise SystemExit(1)
