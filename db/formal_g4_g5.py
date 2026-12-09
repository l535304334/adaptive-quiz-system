"""Authorized 3307 quiz_course_formal live G4 (row replay) and G5 (real Edge) acceptance orchestrator."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import time
import urllib.request

import course_m1 as host
import course_formal as formal

SCHEMA = formal.SCHEMA
JDBC = formal.URL
BACK_PORT = 18083
FRONT_PORT = 18084
FRONT_ORIGIN = f"http://127.0.0.1:{FRONT_PORT}"
BACK_ORIGIN = f"http://127.0.0.1:{BACK_PORT}"
RELEASE_JSON = host.PROJECT / ".local-evidence/2026-12-05-p06-release/P06-正式离线发布-2026-12-05.json"
RELEASE_SHA = "430822e7df9dd9773be76ef8d7fbe8ff71a000ca0fb1e04f045ac435391c32d0"
IDENTITY_JSON = host.PROJECT / ".local-evidence/2026-12-05-p06-formal-mysql/target-identity.json"
IDENTITY_SHA = "7190fdec8659a9d7e82a3e89cf72f2a1753376b3e90280a38d777b46f4e4f3e7"
PLAYWRIGHT_ENTRY = host.PROJECT / ".local-evidence/2026-11-29/edge-tools/node_modules/playwright-core/index.mjs"
EDGE_EXE = Path("C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe")
JAR_PATH = host.PROJECT / "backend/target/quiz-backend-0.1.0-SNAPSHOT.jar"
VENV_PYTHON = host.PROJECT / "experiments/.venv/Scripts/python.exe"


def ps_exe() -> str:
    return shutil.which("pwsh.exe") or "powershell.exe"


def decrypt_dpapi(path: Path) -> dict:
    cmd = (
        "$ErrorActionPreference='Stop'; "
        "$s=ConvertTo-SecureString ([Console]::In.ReadToEnd()); "
        "$p=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($s); "
        "try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($p) } "
        "finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($p) }"
    )
    res = host.run([ps_exe(), "-NoProfile", "-NonInteractive", "-Command", cmd],
                   path.read_text(encoding="ascii"))
    host.need(res.returncode == 0 and res.stdout.strip(), f"DPAPI decrypt failed for {path.name}")
    return json.loads(res.stdout.strip())


def verify_course_process_ps(pid: int) -> None:
    cmd = (f"Get-CimInstance Win32_Process -Filter 'ProcessId={pid}' | "
           "Select-Object ParentProcessId,ExecutablePath,CommandLine | ConvertTo-Json -Compress")
    res = host.run([ps_exe(), "-NoProfile", "-NonInteractive", "-Command", cmd])
    host.need(res.returncode == 0 and res.stdout.strip(), "Course listener process cannot be inspected")
    proc = json.loads(res.stdout)
    exact_args = f"--defaults-file={host.ROOT / 'course-m1.ini'}"
    host.need(Path(proc["ExecutablePath"]).resolve() == host.MYSQL / "bin/mysqld.exe"
              and proc["CommandLine"].endswith(" " + exact_args),
              "Course listener binary/config mismatch")


def assert_3306_untouched() -> None:
    host.need(not host.listeners(3306) and not host.listeners(33060),
              "Refusing to run while 3306/33060 (G3 scope) has active listeners")


def run_root_readonly_sql(root_pw: str, expected_uuid: str, sql_body: str, *, with_schema: bool = True) -> str:
    pid, actual_uuid = host.owned_instance()
    host.need(actual_uuid == expected_uuid, "Course UUID mismatch before SQL")
    verify_course_process_ps(pid)
    cmd = [
        host.MYSQL / "bin/mysql.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
        "--protocol=TCP", "--ssl-mode=REQUIRED", "--default-character-set=utf8mb4",
        "--batch", "--raw", "--skip-column-names", "--skip-reconnect", "--connect-timeout=5",
        "--user=root",
    ]
    if with_schema:
        cmd.append("--database=" + SCHEMA)
    env = host.env() | {"MYSQL_PWD": root_pw, "MYSQL_TEST_LOGIN_FILE": str(host.ROOT / "run/unused-login-path")}
    full_sql = "SET SESSION TRANSACTION READ ONLY;\n" + sql_body
    res = host.run(cmd, full_sql, env, timeout=30)
    if res.returncode:
        m = re.search(r"ERROR (\d{4}) \(([A-Z0-9]{5})\)", res.stderr)
        detail = f" {m[1]} ({m[2]})" if m else ""
        raise RuntimeError(f"Read-only formal SQL failed{detail}")
    return res.stdout.strip()


def snapshot_120_questions_sha(root_pw: str, expected_uuid: str) -> tuple[int, str]:
    raw = run_root_readonly_sql(
        root_pw, expected_uuid,
        "SELECT id,code,knowledge_point_id,question_type,difficulty,revision,review_status,"
        "SHA2(stem,256),SHA2(options_json,256),SHA2(answer_keys_json,256),SHA2(explanation,256) "
        "FROM questions WHERE review_status='APPROVED' ORDER BY id;"
    )
    lines = [ln for ln in raw.splitlines() if ln.strip()]
    digest = hashlib.sha256("\n".join(lines).encode("utf-8")).hexdigest()
    return len(lines), digest


def observe_cli(learner_id: str, session_id: str, item_id: str) -> None:
    host.need(all(re.fullmatch(r"[1-9][0-9]{0,18}", v) for v in (learner_id, session_id, item_id)),
              "Invalid numeric ID for formal observer")
    target = formal.read_target(IDENTITY_JSON, IDENTITY_SHA)
    root_pw = decrypt_dpapi(host.VAULT)["root"]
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
WHERE s.id={session_id} AND s.user_id={learner_id} AND i.id={item_id};
SELECT COALESCE(JSON_OBJECTAGG(cp.code, JSON_OBJECT('version',m.version,'effectiveUpdates',m.effective_updates,
      'a00',JSON_EXTRACT(m.a_matrix_json,'$[0][0]'),'b',m.b_vector_json,'a',m.a_matrix_json)),JSON_OBJECT())
FROM linucb_model_states m JOIN knowledge_points cp ON cp.id=m.knowledge_point_id WHERE m.user_id={learner_id};
"""
    raw = run_root_readonly_sql(root_pw, target["serverUuid"], query).splitlines()
    host.need(len(raw) == 2, "Formal observation did not return exact 2 JSON rows")
    result, models = map(json.loads, raw)
    result["models"] = {f"DS{i:02d}": models.get(f"DS{i:02d}") for i in range(1, 9)}
    if result["attempt"] is not None:
        result["attempt"]["isCorrect"] = bool(result["attempt"]["isCorrect"])
    print(json.dumps(result))


def start_3307_if_needed(out_dir: Path) -> bool:
    host.root_dir_check()
    if host.listeners(3307):
        pid, _ = host.owned_instance()
        verify_course_process_ps(pid)
        return False
    config = host.ROOT / "course-m1.ini"
    host.need(config.resolve() == config and config.read_text(encoding="ascii") == host.course_config(),
              "Course option file differs from approved configuration")
    with (out_dir / "mysqld-3307.stdout.log").open("wb") as out, (out_dir / "mysqld-3307.stderr.log").open("wb") as err:
        proc = subprocess.Popen(
            [str(host.MYSQL / "bin/mysqld.exe"), f"--defaults-file={config}"],
            cwd=host.ROOT, env=host.env(), stdin=subprocess.DEVNULL, stdout=out, stderr=err,
            creationflags=host.HIDE | subprocess.CREATE_NEW_PROCESS_GROUP,
        )
    host.wait_for(lambda: (host.ROOT / "run/course-m1.pid").exists() and bool(host.listeners(3307)),
                  "3307 course mysqld did not become ready", 35)
    pid, _ = host.owned_instance()
    verify_course_process_ps(pid)
    host.need(proc.poll() is None, "Course mysqld stopped prematurely")
    return True


def shutdown_3307(root_pw: str, expected_uuid: str) -> None:
    if not host.listeners(3307):
        return
    pid, actual_uuid = host.owned_instance()
    host.need(actual_uuid == expected_uuid, "UUID mismatch before shutdown")
    verify_course_process_ps(pid)
    env = host.env() | {"MYSQL_PWD": root_pw, "MYSQL_TEST_LOGIN_FILE": str(host.ROOT / "run/unused-login-path")}
    res = host.run([
        host.MYSQL / "bin/mysqladmin.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
        "--protocol=TCP", "--ssl-mode=REQUIRED", "--user=root", "shutdown",
    ], child_env=env, timeout=30)
    host.need(res.returncode == 0, "Graceful mysqladmin shutdown failed")
    host.wait_for(lambda: not host.listeners(3307), "3307 port did not release after shutdown", 30)


def check_health() -> bool:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        for url in (BACK_ORIGIN + "/api/v1/health", FRONT_ORIGIN + "/api/v1/health"):
            with opener.open(url, timeout=2) as resp:
                if json.load(resp)["data"] != {"status": "UP"}:
                    return False
        return True
    except (OSError, ValueError, KeyError):
        return False


def verify_formal_roles(target: dict, role_passwords: dict[str, str]) -> None:
    for role, password in role_passwords.items():
        account = f"quiz_formal_{role}"
        cmd = [
            host.MYSQL / "bin/mysql.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
            "--protocol=TCP", "--ssl-mode=REQUIRED", "--default-character-set=utf8mb4",
            "--batch", "--raw", "--skip-column-names", "--skip-reconnect", "--connect-timeout=5",
            "--database=" + SCHEMA, "--user=" + account,
        ]
        env = host.env() | {"MYSQL_PWD": password, "MYSQL_TEST_LOGIN_FILE": str(host.ROOT / "run/unused-login-path")}
        query = host.IDENTITY_QUERY + "SELECT CURRENT_ROLE();\nSHOW GRANTS;\n" + formal.READ_PROBE[role]
        res = host.run(cmd, query, env, timeout=25)
        host.need(res.returncode == 0, f"Formal role {role} preflight failed")
        identity, active_role, *grants, count = res.stdout.strip().splitlines()
        fields = identity.split("\t")
        host.need(len(fields) == 6 and fields[:3] == [target["serverUuid"], "3307", SCHEMA]
                  and Path(fields[3]).resolve() == host.ROOT / "data"
                  and fields[4:] == [target["serverVersion"], account + "@127.0.0.1"]
                  and active_role == "NONE", f"Formal role {role} identity mismatch")
        formal.verify_grants(role, grants)
        host.need(count.isdecimal() and (role == "auth" or int(count) == 120), f"Formal role {role} read probe mismatch")


def run_all(out_dir: Path) -> None:
    assert_3306_untouched()
    host.need(not host.listeners(BACK_PORT) and not host.listeners(FRONT_PORT), "18083 or 18084 already occupied")
    host.need(JAR_PATH.is_file() and PLAYWRIGHT_ENTRY.is_file() and EDGE_EXE.is_file() and VENV_PYTHON.is_file(),
              "Required binary/artifact missing")
    formal.read_pinned(RELEASE_JSON, RELEASE_SHA)
    target = formal.read_target(IDENTITY_JSON, IDENTITY_SHA)
    jar_sha = hashlib.sha256(JAR_PATH.read_bytes()).hexdigest()

    out_dir.mkdir(parents=True, exist_ok=True)
    formal_vault = decrypt_dpapi(host.ROOT / "run/course-formal-app.dpapi")
    root_pw = decrypt_dpapi(host.VAULT)["root"]
    role_passwords = formal_vault["databaseRoles"]
    admin_password = formal_vault["syntheticActors"]["admin"]

    started_mysql = False
    java_proc = None
    vite_proc = None
    summary = {
        "status": "FAIL",
        "scope": "FORMAL_120_LIVE_G4_ROW_REPLAY_AND_G5_REAL_EDGE",
        "jdbcUrl": JDBC,
        "serverUuid": target["serverUuid"],
        "jarSha256": jar_sha,
        "releasePayloadSha256": RELEASE_SHA,
        "targetIdentitySha256": IDENTITY_SHA,
        "protected3306G3": "UNTOUCHED",
    }

    try:
        started_mysql = start_3307_if_needed(out_dir)
        verify_formal_roles(target, role_passwords)
        summary["databaseRolePreflight"] = "PASS"

        count_before, sha_before = snapshot_120_questions_sha(root_pw, target["serverUuid"])
        host.need(count_before == 120, f"Expected 120 APPROVED questions, found {count_before}")
        summary["formalQuestionsBefore"] = count_before
        summary["formalQuestionsSnapshotSha256Before"] = sha_before

        admin_rows = run_root_readonly_sql(
            root_pw, target["serverUuid"],
            "SELECT account_code FROM users WHERE role='ADMIN' AND status='ENABLED' ORDER BY id LIMIT 1;"
        ).splitlines()
        host.need(len(admin_rows) == 1 and admin_rows[0], "Missing active formal ADMIN account")
        admin_code = admin_rows[0].strip()

        java_env = formal.runtime_environment(target, role_passwords)
        with (out_dir / "java-formal-g4g5.log").open("wb") as jlog:
            java_proc = subprocess.Popen(
                ["java.exe", "-jar", str(JAR_PATH), "--server.address=127.0.0.1", f"--server.port={BACK_PORT}"],
                cwd=host.PROJECT / "backend", env=java_env,
                stdin=subprocess.DEVNULL, stdout=jlog, stderr=jlog,
                creationflags=host.HIDE | subprocess.CREATE_NEW_PROCESS_GROUP,
            )
        vite_env = host.env() | {"QUIZ_BACKEND_PORT": str(BACK_PORT)}
        with (out_dir / "vite-formal-g4g5.log").open("wb") as vlog:
            vite_proc = subprocess.Popen(
                ["node.exe", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1",
                 "--port", str(FRONT_PORT), "--strictPort"],
                cwd=host.PROJECT / "frontend", env=vite_env,
                stdin=subprocess.DEVNULL, stdout=vlog, stderr=vlog,
                creationflags=host.HIDE | subprocess.CREATE_NEW_PROCESS_GROUP,
            )
        host.wait_for(check_health, "Formal Java/Vite health check timed out", 45)
        summary["serviceStartup"] = "PASS"

        # 1) Live G4 driver + independent Python row replay verifier
        ts = time.strftime("%m%d%H%M%S")
        g4_receipt = out_dir / "g4-formal-live-receipt.json"
        g4_env = host.env() | {
            "FORMAL_PYTHON_EXE": sys.executable,
            "G4_LEARNER_01_CODE": f"g4_f1_{ts}",
            "G4_LEARNER_01_PASSWORD": "G4Formal#1-" + secrets.token_hex(8),
            "G4_LEARNER_02_CODE": f"g4_f2_{ts}",
            "G4_LEARNER_02_PASSWORD": "G4Formal#2-" + secrets.token_hex(8),
        }
        g4_run = host.run(
            ["node.exe", host.PROJECT / "frontend/test/formal-g4-driver.mjs",
             FRONT_ORIGIN, RELEASE_JSON, Path(__file__).resolve(), g4_receipt],
            child_env=g4_env, timeout=180,
        )
        host.need(g4_run.returncode == 0, f"G4 live driver failed: {g4_run.stderr.strip()}")
        summary["g4LiveCollection"] = json.loads(g4_run.stdout.strip())

        g4_verify = host.run(
            [VENV_PYTHON, "-B", host.PROJECT / "experiments/fixtures/check_g4_rows.py",
             g4_receipt, "--formal-release", RELEASE_JSON],
            timeout=60,
        )
        host.need(g4_verify.returncode == 0, f"G4 independent Python verifier failed: {g4_verify.stderr.strip()}")
        g4_verify_json = json.loads(g4_verify.stdout.strip())
        (out_dir / "g4-independent-replay.json").write_text(
            json.dumps(g4_verify_json, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )
        summary["g4IndependentPythonReplay"] = g4_verify_json

        # 2) Live G5 Real Edge Browser E2E (375px mobile + 1180px desktop + admin read-only)
        g5_shots = out_dir / "screenshots"
        g5_receipt = out_dir / "g5-formal-edge-receipt.json"
        g5_env = host.env() | {
            "G5_LEARNER_CODE": f"g5_e1_{ts}",
            "G5_LEARNER_PASSWORD": "G5Edge#1-" + secrets.token_hex(8),
            "G5_ADMIN_CODE": admin_code,
            "G5_ADMIN_PASSWORD": admin_password,
        }
        g5_run = host.run(
            ["node.exe", host.PROJECT / "frontend/test/formal-g5-edge.mjs",
             FRONT_ORIGIN, PLAYWRIGHT_ENTRY, EDGE_EXE, RELEASE_JSON, g5_shots, g5_receipt],
            child_env=g5_env, timeout=180,
        )
        host.need(g5_run.returncode == 0, f"G5 real Edge driver failed: {g5_run.stderr.strip()}")
        summary["g5RealEdgeAcceptance"] = json.loads(g5_run.stdout.strip())

        # 3) Verify 120 approved questions untouched bit-for-bit
        count_after, sha_after = snapshot_120_questions_sha(root_pw, target["serverUuid"])
        host.need(count_after == 120 and sha_after == sha_before, "Formal 120 questions changed during run!")
        summary["formalQuestionsUnchanged"] = True
        summary["status"] = "PASS"
    finally:
        for proc in (vite_proc, java_proc):
            if proc and proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()
        if started_mysql:
            try:
                shutdown_3307(root_pw, target["serverUuid"])
                summary["courseInstanceStopped"] = "PASS_GRACEFUL"
            except Exception as exc:
                summary["courseInstanceStopped"] = f"FAILED: {exc}"
        summary["portsAfterRun"] = {
            "3306": host.listeners(3306),
            "3307": host.listeners(3307),
            "18083": host.listeners(BACK_PORT),
            "18084": host.listeners(FRONT_PORT),
        }
        (out_dir / "verify.json").write_text(
            json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )

    # Write SHA-256 manifest of all evidence files in out_dir
    files = {}
    for p in sorted(out_dir.rglob("*")):
        if p.is_file() and p.name != "SHA256.json":
            rel = p.relative_to(out_dir).as_posix()
            files[rel] = hashlib.sha256(p.read_bytes()).hexdigest()
    (out_dir / "SHA256.json").write_text(
        json.dumps({"scope": summary["scope"], "files": files}, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(summary, ensure_ascii=False))
    if summary["status"] != "PASS":
        raise SystemExit(1)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_run = sub.add_parser("run-all")
    p_run.add_argument("--out", required=True, type=Path)
    p_obs = sub.add_parser("observe")
    p_obs.add_argument("learner_id")
    p_obs.add_argument("session_id")
    p_obs.add_argument("item_id")
    args = parser.parse_args()
    if args.cmd == "observe":
        observe_cli(args.learner_id, args.session_id, args.item_id)
    else:
        run_all(args.out.resolve())


if __name__ == "__main__":
    main()
