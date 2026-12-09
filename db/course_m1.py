"""Local course-only MySQL and application launcher. Never uses a G3 connection."""
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import urllib.request
import uuid

PROJECT = Path(__file__).resolve().parents[1]
ROOT = Path(os.environ["LOCALAPPDATA"]) / "QuizCourseMySQL"
MYSQL = Path("C:/MySQL/mysql-8.0.42-winx64")
LOG = PROJECT / ".local-evidence" / "2026-11-29"
SCHEMA = "quiz_course_m1"
JDBC = "jdbc:mysql://127.0.0.1:3307/" + SCHEMA
PORT = 3307
HIDE = subprocess.CREATE_NO_WINDOW
VAULT = ROOT / "run" / "credentials.dpapi"
JAR = PROJECT / "backend/target/quiz-backend-0.1.0-SNAPSHOT.jar"
ACCOUNTS = {role: "quiz_course_" + role for role in ("auth", "practice", "seed", "observe")}
POLICY = {
    "users": "SELECT(id,role,status),UPDATE(id)",
    "knowledge_points": "SELECT(id,code,enabled)",
    "questions": "SELECT(id,code,knowledge_point_id,question_type,difficulty,revision,review_status,stem,options_json,answer_keys_json,explanation)",
    "practice_sessions": "SELECT,INSERT(user_id,mode,scope_json,target_count,started_at),UPDATE(status,completed_count,end_reason,ended_at,version)",
    "session_items": "SELECT,INSERT(session_id,question_id,knowledge_point_id,sequence_no,question_revision,public_snapshot,grading_snapshot,context_snapshot,recommendation_snapshot,issued_at),UPDATE(status,resolved_at)",
    "answer_attempts": "SELECT(id,item_id,is_correct,submitted_at),INSERT(item_id,selected_keys_json,is_correct,outcome_y,challenge_c,reward_r,scoring_version,reward_version,model_version_before,model_version_after,submitted_at)",
    "linucb_model_states": "SELECT(user_id,knowledge_point_id,version,effective_updates,feature_version,policy_version,a_matrix_json,b_vector_json),INSERT(user_id,knowledge_point_id,feature_version,policy_version,a_matrix_json,b_vector_json,effective_updates,version,created_at,updated_at),UPDATE(a_matrix_json,b_vector_json,effective_updates,version,updated_at)",
    "command_idempotency": "SELECT(user_id,command_type,idempotency_key,request_fingerprint,fingerprint_version,http_status,response_body_json,resource_id),INSERT(user_id,command_type,idempotency_key,request_fingerprint,fingerprint_version,http_status,response_body_json,resource_id,completed_at)",
}
OBSERVATION_COLUMNS = {
    "knowledge_points": "id,code",
    "questions": "id,code,knowledge_point_id,review_status",
    "practice_sessions": "id,user_id,version,completed_count,status",
    "session_items": "id,session_id,question_id,knowledge_point_id,status,recommendation_snapshot",
    "answer_attempts": "id,item_id,is_correct,model_version_before,model_version_after",
    "linucb_model_states": "user_id,knowledge_point_id,version,effective_updates,a_matrix_json,b_vector_json",
    "command_idempotency": "user_id,resource_id,command_type",
}


def need(condition, message):
    if not condition:
        raise RuntimeError(message)


def env():
    return {k: v for k, v in os.environ.items()
            if not k.upper().startswith(("MYSQL", "QUIZ_", "SPRING_"))
            and k.upper() not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"}}


def run(args, input_text=None, child_env=None, timeout=30):
    return subprocess.run([str(arg) for arg in args], input=input_text, encoding="utf-8",
                          errors="replace", capture_output=True, env=child_env or env(),
                          timeout=timeout, creationflags=HIDE)


def write_json(path, value):
    with path.open("x", encoding="utf-8") as file:
        json.dump(value, file, indent=2)
        file.write("\n")


def dpapi(value, protect):
    command = ("$s=ConvertTo-SecureString ([Console]::In.ReadToEnd()) -AsPlainText -Force; ConvertFrom-SecureString $s"
               if protect else
               "$s=ConvertTo-SecureString ([Console]::In.ReadToEnd()); "
               "$p=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($s); "
               "try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($p) } "
               "finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($p) }")
    result = run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop'; " + command], value)
    need(result.returncode == 0 and result.stdout.strip(), "DPAPI operation failed")
    return result.stdout.strip()


def vault():
    return json.loads(dpapi(VAULT.read_text(encoding="ascii"), protect=False))


def root_dir_check():
    expected = Path(os.environ["USERPROFILE"]) / "AppData/Local/QuizCourseMySQL"
    need(ROOT == expected and ROOT.parent.resolve() == ROOT.parent,
         "Unexpected or redirected course root")
    for path in (ROOT, ROOT / "data", ROOT / "run", ROOT / "logs", ROOT / "tmp"):
        if path.exists():
            need(path.resolve() == path and not path.is_symlink() and not path.is_junction(),
                 "Course directory resolves outside its assigned path")


def listeners(port):
    rows = run(["netstat.exe", "-ano", "-p", "tcp"]).stdout.splitlines()
    return [(fields[1], int(fields[-1])) for row in rows
            if len(fields := row.split()) == 5 and fields[1].endswith(f":{port}")
            and fields[2].endswith(":0") and fields[-1].isdigit()]


def owned_instance():
    root_dir_check()
    pid = int((ROOT / "run/course-m1.pid").read_text(encoding="ascii").strip())
    need(listeners(PORT) == [("127.0.0.1:3307", pid)], "Course TCP listener or PID differs")
    actual = ROOT / "data/auto.cnf"
    need(actual.is_file() and actual.resolve() == actual, "Missing course UUID record")
    match = re.search(r"^server-uuid=([0-9a-f-]{36})\s*$", actual.read_text(encoding="ascii"), re.M)
    need(match and str(uuid.UUID(match[1])) == match[1], "Invalid course UUID record")
    return pid, match[1]


def verify_process(pid, parent=None):
    command = (f"Get-CimInstance Win32_Process -Filter 'ProcessId={pid}' | "
               "Select-Object ParentProcessId,ExecutablePath,CommandLine | ConvertTo-Json -Compress")
    result = run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-Command", command])
    need(result.returncode == 0 and result.stdout.strip(), "Course listener process cannot be inspected")
    process = json.loads(result.stdout)
    exact_args = f"--defaults-file={ROOT / 'course-m1.ini'}"
    need(Path(process["ExecutablePath"]).resolve() == MYSQL / "bin/mysqld.exe"
         and process["CommandLine"].endswith(" " + exact_args)
         and (parent is None or parent in {pid, process["ParentProcessId"]}),
         "Course listener must use the approved binary and independent config")
    return process["ParentProcessId"]


def mysql(role, password, expected_uuid, sql, *, schema=True, expired=False):
    _, actual_uuid = owned_instance()
    need(actual_uuid == expected_uuid, "Course UUID changed before opening TCP")
    child_env = env() | {"MYSQL_PWD": password, "MYSQL_TEST_LOGIN_FILE": str(ROOT / "run/unused-login-path")}
    args = [MYSQL / "bin/mysql.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
            "--protocol=TCP", "--default-character-set=utf8mb4", "--batch", "--raw",
            "--skip-column-names", "--skip-reconnect", "--connect-timeout=3", "--ssl-mode=REQUIRED",
            "--user=" + ACCOUNTS.get(role, role)]
    if schema:
        args.append("--database=" + SCHEMA)
    if expired:
        args.append("--connect-expired-password")
    result = run(args, sql, child_env)
    if result.returncode:
        error = re.search(r"ERROR (\d{4}) \(([A-Z0-9]{5})\)(?: at line (\d+))?", result.stderr)
        raise RuntimeError(f"Course SQL {role} failed" + (f" {error.groups()}" if error else ""))
    return result.stdout.strip()


IDENTITY_QUERY = "SELECT @@server_uuid, @@port, COALESCE(DATABASE(),'NULL'), @@datadir, VERSION(), CURRENT_USER();\n"


def verify(role, password, expected_uuid, *, schema=True):
    fields = mysql(role, password, expected_uuid, IDENTITY_QUERY, schema=schema).split("\t")
    need(len(fields) == 6 and fields[:3] == [expected_uuid, "3307", SCHEMA if schema else "NULL"]
         and Path(fields[3]).resolve() == ROOT / "data" and fields[4] == "8.0.42"
         and fields[5].split("@")[0] == ACCOUNTS.get(role, role), "SQL course identity differs")
    return fields[5]


def start_process(args, cwd, prefix, child_env=None):
    with (LOG / f"{prefix}.stdout.log").open("xb") as out, (LOG / f"{prefix}.stderr.log").open("xb") as err:
        return subprocess.Popen([str(arg) for arg in args], cwd=cwd, env=child_env or env(),
                                stdin=subprocess.DEVNULL, stdout=out, stderr=err,
                                creationflags=HIDE | subprocess.CREATE_NEW_PROCESS_GROUP)


def wait_for(predicate, message, seconds=30):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if predicate():
            return
        time.sleep(0.3)
    raise RuntimeError(message)


def course_config():
    template = (PROJECT / "db/course-m1.my.ini.example").read_text(encoding="utf-8")
    config = template.replace("@MYSQL_BASEDIR@", MYSQL.as_posix()).replace("@COURSE_ROOT@", ROOT.as_posix())
    return config + "\ngeneral-log=OFF\nslow-query-log=OFF\n"


def provision(recover=False):
    root_dir_check()
    need(not listeners(PORT) and not listeners(33070), "Course port is occupied")
    need((MYSQL / "bin/mysqld.exe").is_file(), "Approved mysqld binary missing")
    probe = "course-dpapi-check"
    need(dpapi(dpapi(probe, True), False) == probe, "DPAPI round-trip failed")
    LOG.mkdir(parents=True, exist_ok=True)
    if recover:
        first = LOG / "course-m1-initialize.json"
        original = ROOT / "data"
        preserved = ROOT / "data-initial-attempt"
        need(first.is_file() and original.resolve() == original and original.is_dir()
             and preserved.resolve() == preserved and not preserved.exists()
             and not VAULT.exists() and not (ROOT / "run/instance.json").exists()
             and not (ROOT / "run/course-m1.pid").exists(),
             "Course initialization cannot be recovered by preserving the unused data")
        original.rename(preserved)
        original.mkdir()
    else:
        need(not ROOT.exists(), "Course root already exists, use the existing-instance steps")
        ROOT.mkdir()
        for subdir in ("data", "run", "logs", "tmp"):
            (ROOT / subdir).mkdir()
    root_dir_check()
    paths = {"@MYSQL_BASEDIR@": MYSQL.as_posix(), "@COURSE_ROOT@": ROOT.as_posix()}
    config = "[mysqld]\nbasedir=\"@MYSQL_BASEDIR@\"\ndatadir=\"@COURSE_ROOT@/data\"\n"
    for key, value in paths.items():
        config = config.replace(key, value)
    init_file = ROOT / "init.ini"
    init_file.write_text(config, encoding="ascii")
    (ROOT / "course-m1.ini").write_text(course_config(), encoding="ascii")
    initialized = run([MYSQL / "bin/mysqld.exe", f"--defaults-file={init_file}",
                       "--initialize", "--console"], timeout=180)
    temporary = re.search(r"temporary password is generated for root@localhost:\s*(\S+)", initialized.stderr)
    safe_summary = {"exitCode": initialized.returncode, "temporaryPasswordCaptured": bool(temporary)}
    if initialized.returncode:
        safe_summary["mysqlErrorCodes"] = sorted(set(re.findall(r"MY-\d{6}", initialized.stderr)))
    write_json(LOG / ("course-m1-initialize-retry.json" if recover else "course-m1-initialize.json"), safe_summary)
    need(initialized.returncode == 0 and temporary, "MySQL initialization failed, see sanitized evidence")
    passwords = {role: secrets.token_hex(24) for role in ("root", *ACCOUNTS)}
    VAULT.write_text(dpapi(json.dumps(passwords | {"initialRoot": temporary[1]}), True), encoding="ascii")
    start_server()
    finish_bootstrap()


def finish_bootstrap():
    pid, identity = owned_instance()
    verify_process(pid)
    passwords = vault()
    need("initialRoot" in passwords, "Course initial credential is no longer active")
    pin = ROOT / "run/instance.json"
    expected = {"serverUuid": identity, "jdbcUrl": JDBC}
    if pin.exists():
        need(json.loads(pin.read_text(encoding="utf-8")) == expected, "Course bootstrap UUID changed")
    else:
        write_json(pin, expected)
    mysql("root", passwords.pop("initialRoot"), identity, f"ALTER USER USER() IDENTIFIED BY '{passwords['root']}';\n",
          schema=False, expired=True)
    pending = ROOT / "run/credentials.next.dpapi"
    pending.write_text(dpapi(json.dumps(passwords), True), encoding="ascii")
    pending.replace(VAULT)
    provision_schema()
    print("Course schema and roles verified")


def start_server(prefix="course-m1-mysqld"):
    config = ROOT / "course-m1.ini"
    need(config.resolve() == config and config.read_text(encoding="ascii") == course_config(),
         "Course option file differs from the approved configuration")
    proc = start_process([MYSQL / "bin/mysqld.exe", f"--defaults-file={config}"],
                         ROOT, prefix)
    wait_for(lambda: (ROOT / "run/course-m1.pid").exists() and listeners(PORT),
             "Course mysqld did not become ready")
    verify_process(owned_instance()[0], proc.pid)
    need(proc.poll() is None, "Course launcher stopped")


def start_existing():
    root_dir_check()
    state = json.loads((ROOT / "run/instance.json").read_text(encoding="utf-8"))
    schema = json.loads((LOG / "course-m1-schema.json").read_text(encoding="utf-8"))
    need(state == {"serverUuid": schema["serverUuid"], "jdbcUrl": JDBC}
         and schema["jdbcUrl"] == JDBC and schema["status"] == "verified",
         "Existing course identity evidence does not match")
    need(not listeners(PORT) and not listeners(33070), "Course port is occupied")
    start_server(f"course-m1-mysqld-{time.time_ns()}")
    identity, passwords = current()
    for role in ("auth", "practice", "observe"):
        verify(role, passwords[role], identity)
    print("Verified existing course MySQL is ready")


def restore_bootstrap_login():
    pid, identity = owned_instance()
    parent = verify_process(pid)
    verify_process(parent)
    pinned, passwords = current()
    need(identity == pinned and "initialRoot" in passwords, "No unfinished course bootstrap")
    config = ROOT / "course-m1.ini"
    old = config.read_text(encoding="ascii")
    archived = ROOT / "course-m1-initial.ini"
    need("skip-name-resolve" in old.splitlines() and not archived.exists(),
         "Unexpected course bootstrap configuration")
    result = run(["taskkill.exe", "/PID", parent, "/T", "/F"])
    need(result.returncode == 0, "Could not stop the verified course bootstrap process")
    wait_for(lambda: not listeners(PORT), "Course bootstrap process still owns the port")
    with archived.open("x", encoding="ascii") as backup:
        backup.write(old)
    config.write_text(old.replace("skip-name-resolve\n", ""), encoding="ascii")
    start_server("course-m1-mysqld-restart")
    finish_bootstrap()


def current():
    state = json.loads((ROOT / "run/instance.json").read_text(encoding="utf-8"))
    pid, actual_uuid = owned_instance()
    need(state["jdbcUrl"] == JDBC and actual_uuid == state["serverUuid"], "Pinned course identity differs")
    verify_process(pid)
    return state["serverUuid"], vault()


def provision_schema():
    identity, passwords = current()
    verify("root", passwords["root"], identity, schema=False)
    mysql("root", passwords["root"], identity,
          f"CREATE DATABASE {SCHEMA} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;\n", schema=False)
    verify("root", passwords["root"], identity)
    migration = PROJECT / "backend/src/main/resources/db/migration/V1__baseline.sql"
    raw = migration.read_bytes()
    mysql("root", passwords["root"], identity, raw.decode("utf-8-sig"))
    grants = {
        "auth": {"users": "SELECT(id,account_code,password_hash,role,status),INSERT(account_code,password_hash,role,status,created_at,updated_at)"},
        "practice": POLICY,
        "seed": {"knowledge_points": "SELECT,INSERT(code,name,sort_order,enabled,created_at,updated_at)",
                 "questions": "SELECT,INSERT(code,knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,explanation,review_status,source_ref,review_ref,revision,created_at,updated_at)"},
        "observe": {table: f"SELECT({columns})" for table, columns in OBSERVATION_COLUMNS.items()},
    }
    sql = []
    for role, tables in grants.items():
        user = f"'{ACCOUNTS[role]}'@'127.0.0.1'"
        sql.append(f"CREATE USER {user} IDENTIFIED BY '{passwords[role]}' REQUIRE SSL;")
        sql.extend(f"GRANT {privileges} ON {SCHEMA}.{table} TO {user};" for table, privileges in tables.items())
    verify("root", passwords["root"], identity)
    mysql("root", passwords["root"], identity, "\n".join(sql) + "\n")
    result = {role: verify(role, passwords[role], identity) for role in grants}
    write_json(LOG / "course-m1-schema.json", {"status": "verified", "jdbcUrl": JDBC, "serverUuid": identity,
                                               "schemaSha256": hashlib.sha256(raw).hexdigest(), "roles": result})


def restrict_observer():
    identity, passwords = current()
    verify("root", passwords["root"], identity)
    user = f"'{ACCOUNTS['observe']}'@'127.0.0.1'"
    grants = mysql("root", passwords["root"], identity, f"SHOW GRANTS FOR {user};")
    sql = []
    for table, columns in OBSERVATION_COLUMNS.items():
        if f"GRANT SELECT ON `{SCHEMA}`.`{table}` TO " in grants:
            sql.append(f"REVOKE SELECT ON {SCHEMA}.{table} FROM {user};")
        sql.append(f"GRANT SELECT({columns}) ON {SCHEMA}.{table} TO {user};")
    mysql("root", passwords["root"], identity, "\n".join(sql))
    verify("observe", passwords["observe"], identity)
    sql = "\n".join(f"SELECT {columns} FROM {table} LIMIT 0;" for table, columns in OBSERVATION_COLUMNS.items())
    mysql("observe", passwords["observe"], identity, sql)
    grants = mysql("root", passwords["root"], identity, f"SHOW GRANTS FOR {user};")
    need(not re.search(r"^GRANT SELECT ON ", grants, re.M), "Course observer still has a whole-table grant")
    write_json(LOG / f"course-m1-observer-grants-{time.time_ns()}.json",
               {"status": "verified", "serverUuid": identity, "selectedColumns": OBSERVATION_COLUMNS})
    print("Course observer is restricted to the required columns")


def app_env(identity):
    return env() | {"QUIZ_DB_PROFILE": "course-m1", "QUIZ_COURSE_DB_EXPECTED_UUID": identity}


def import_seed():
    identity, passwords = current()
    account = verify("seed", passwords["seed"], identity)
    payload = LOG / "course-m1-import-approved.json"
    payload_sha = hashlib.sha256(payload.read_bytes()).hexdigest()
    need(payload_sha == "9d597a97322a228023b6fe06c14bc1d4cda79b1be1a83398bea8e59811bb772c",
         "Course payload differs from the approved four-question export")
    child_env = app_env(identity) | {
        "QUIZ_DEMO_SEED_DB_URL": JDBC, "QUIZ_DEMO_SEED_WRITE_ALLOWED": "true",
        "QUIZ_DEMO_SEED_USER": ACCOUNTS["seed"], "QUIZ_DEMO_SEED_PASSWORD": passwords["seed"],
        "QUIZ_DEMO_SEED_EXPECTED_DATADIR": str(ROOT / "data"), "QUIZ_DEMO_SEED_EXPECTED_VERSION": "8.0.42",
        "QUIZ_DEMO_SEED_EXPECTED_ACCOUNT": account, "QUIZ_DEMO_SEED_PAYLOAD_SHA256": payload_sha,
    }
    result = run(["java.exe", "-Dloader.main=app.quiz.question.DemoSeedImport", "-cp", JAR,
                  "org.springframework.boot.loader.launch.PropertiesLauncher", payload], child_env=child_env)
    if result.returncode:
        name = re.search(r"(?:Exception in thread.*? )?((?:java|com|app)\.[.\w]+(?:Exception|Error))", result.stderr)
        message = re.search(r"SQL state.*", result.stderr, re.I)
        raise RuntimeError(f"Course seed importer failed ({name[1] if name else 'unknown'}; SQL detail present={bool(message)})")
    verify("observe", passwords["observe"], identity)
    readback = mysql("observe", passwords["observe"], identity,
        """SELECT k.code, COUNT(*), GROUP_CONCAT(q.code ORDER BY q.code)
           FROM questions q JOIN knowledge_points k ON k.id=q.knowledge_point_id
           WHERE q.review_status='APPROVED' GROUP BY k.code ORDER BY k.code;""")
    need(readback.splitlines() == ["DS01\t2\tDEMO_DS01_01,DEMO_DS01_02", "DS02\t2\tDEMO_DS02_01,DEMO_DS02_02"], "Course question readback differs")
    write_json(LOG / "course-m1-seed-import.json", {"status": "committed-and-read-back", "serverUuid": identity,
                                                    "payloadSha256": payload_sha, "chapters": readback.splitlines()})
    print("Four approved course questions committed and read back")


def serve():
    identity, passwords = current()
    need(not listeners(8080) and not listeners(5173), "Course application port is occupied")
    child_env = app_env(identity) | {"QUIZ_ADMIN_INIT_ENABLED": "false"}
    for role in ("auth", "practice"):
        verify(role, passwords[role], identity)
        prefix = "QUIZ_" + role.upper() + "_DB_"
        child_env |= {prefix + "ENABLED": "true", prefix + "URL": JDBC,
                      prefix + "USER": ACCOUNTS[role], prefix + "PASSWORD": passwords[role]}
    launch = time.time_ns()
    backend = start_process(["java.exe", "-jar", JAR], PROJECT / "backend", f"course-m1-java-{launch}", child_env)
    frontend = start_process(["node.exe", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1", "--port", "5173", "--strictPort"],
                             PROJECT / "frontend", f"course-m1-vue-{launch}")
    write_preflight(identity, backend.pid, frontend.pid, f"course-m1-verified-preflight-{launch}.json")


def write_preflight(identity, backend_pid, frontend_pid, name):
    backend_origin = "http://127.0.0.1:8080"
    frontend_origin = "http://127.0.0.1:5173"
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def ready():
        try:
            for origin in (backend_origin, frontend_origin):
                with http.open(origin + "/api/v1/health", timeout=2) as response:
                    if json.load(response)["data"]["status"] != "UP":
                        return False
            return True
        except (OSError, ValueError, KeyError):
            return False

    wait_for(ready, "Course app readiness failed", 35)
    need(listeners(8080) == [("127.0.0.1:8080", backend_pid)]
         and listeners(5173) == [("127.0.0.1:5173", frontend_pid)], "Course application listener changed")
    write_json(LOG / name, {"status": "verified", "mode": "course-m1",
        "jdbcUrl": JDBC, "serverUuid": identity, "frontendOrigin": frontend_origin,
        "backendOrigin": backend_origin, "backendPid": backend_pid, "frontendPid": frontend_pid})
    print(LOG / name)


def check_preflight(path):
    evidence = Path(path).resolve()
    need(evidence.parent == LOG and evidence.name.startswith("course-m1-verified-preflight"),
         "Course preflight must come from the local course launcher")
    state = json.loads(evidence.read_text(encoding="utf-8"))
    identity, passwords = current()
    need(state["serverUuid"] == identity and state["jdbcUrl"] == JDBC
         and listeners(8080) == [("127.0.0.1:8080", state["backendPid"])]
         and listeners(5173) == [("127.0.0.1:5173", state["frontendPid"])],
         "Course runtime no longer matches deployment evidence")
    verify("observe", passwords["observe"], identity)
    print("Course runtime is verified")


def observe(learner, session, item):
    need(all(re.fullmatch(r"[1-9][0-9]{0,18}", value) for value in (learner, session, item)), "Invalid observer ID")
    identity, passwords = current()
    verify("observe", passwords["observe"], identity)
    sql = f"""
    SELECT JSON_OBJECT(
       'attempts',(SELECT COUNT(*) FROM answer_attempts a JOIN session_items x ON a.item_id=x.id WHERE x.session_id=s.id),
       'items',(SELECT COUNT(*) FROM session_items x WHERE x.session_id=s.id),
       'submitCommands',(SELECT COUNT(*) FROM command_idempotency c JOIN session_items x ON c.resource_id=x.id
                         WHERE x.session_id=s.id AND c.command_type='SUBMIT' AND c.user_id=s.user_id),
       'sessionVersion',s.version,'completedCount',s.completed_count,'sessionStatus',s.status,
       'item', JSON_OBJECT('questionCode',q.code,'chapterCode',k.code,'status',i.status,
          'policyVersion', JSON_UNQUOTE(JSON_EXTRACT(i.recommendation_snapshot,'$.policyVersion')),
          'issuedModelVersion', JSON_EXTRACT(i.recommendation_snapshot,'$.modelVersion'),
          'chosenChapter', JSON_UNQUOTE(JSON_EXTRACT(i.recommendation_snapshot,'$.chosenChapter'))),
       'attempt', (SELECT JSON_OBJECT('attemptId', CAST(a.id AS CHAR), 'isCorrect', a.is_correct,
          'modelVersionBefore',a.model_version_before,'modelVersionAfter',a.model_version_after)
          FROM answer_attempts a WHERE a.item_id=i.id),
       'models', JSON_OBJECT(
          'DS01',(SELECT JSON_OBJECT('version',m.version,'effectiveUpdates',m.effective_updates,
                    'a00',JSON_EXTRACT(m.a_matrix_json,'$[0][0]'),'b',m.b_vector_json)
                  FROM linucb_model_states m JOIN knowledge_points cp ON cp.id=m.knowledge_point_id
                  WHERE cp.code='DS01' AND m.user_id=s.user_id),
          'DS02',(SELECT JSON_OBJECT('version',m.version,'effectiveUpdates',m.effective_updates,
                    'a00',JSON_EXTRACT(m.a_matrix_json,'$[0][0]'),'b',m.b_vector_json)
                  FROM linucb_model_states m JOIN knowledge_points cp ON cp.id=m.knowledge_point_id
                  WHERE cp.code='DS02' AND m.user_id=s.user_id)))
    FROM practice_sessions s JOIN session_items i ON i.session_id=s.id
    JOIN questions q ON q.id=i.question_id JOIN knowledge_points k ON k.id=i.knowledge_point_id
    WHERE s.id={session} AND s.user_id={learner} AND i.id={item};
    """
    raw = mysql("observe", passwords["observe"], identity, sql)
    need(raw, "Course observer found no corresponding item")
    result = json.loads(raw)
    if result["attempt"] is not None:
        result["attempt"]["isCorrect"] = bool(result["attempt"]["isCorrect"])
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    try:
        action, *args = sys.argv[1:]
        {"provision": provision, "recover-initialization": lambda: provision(recover=True),
         "finish-bootstrap": finish_bootstrap, "restore-bootstrap-login": restore_bootstrap_login,
         "provision-schema": provision_schema,
         "import-seed": import_seed, "start": start_existing, "serve": serve,
         "check-preflight": check_preflight, "restrict-observer": restrict_observer,
         "observe": observe}[action](*args)
    except (RuntimeError, OSError, KeyError, ValueError, subprocess.TimeoutExpired) as error:
        print(str(error) if isinstance(error, RuntimeError) else type(error).__name__, file=sys.stderr)
        raise SystemExit(1)
