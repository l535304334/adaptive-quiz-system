"""Check and launch the Java backend against the independently verified formal course schema."""
import argparse
from contextlib import contextmanager
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

import course_m1 as course

SCHEMA = "quiz_course_formal"
URL = f"jdbc:mysql://127.0.0.1:3307/{SCHEMA}"
PORT = 18083
ROLE_GRANTS = {
    "auth": {
        "users": "SELECT(id,account_code,password_hash,role,status),"
                 "INSERT(account_code,password_hash,role,status,created_at,updated_at)",
    },
    "practice": course.POLICY,
    "question": {
        "knowledge_points": "SELECT(id,code,name,sort_order,enabled)",
        "questions": "SELECT,INSERT(code,knowledge_point_id,question_type,difficulty,stem,options_json,"
                     "answer_keys_json,explanation,source_ref,review_ref,review_status,created_at,updated_at),"
                     "UPDATE(knowledge_point_id,question_type,difficulty,stem,options_json,answer_keys_json,"
                     "explanation,source_ref,review_ref,review_status,revision,updated_at)",
    },
}
READ_PROBE = {
    "auth": "SELECT COUNT(id) FROM users;",
    "practice": "SELECT COUNT(id) FROM questions WHERE review_status='APPROVED';",
    "question": "SELECT COUNT(id) FROM questions WHERE review_status='APPROVED';",
}


def read_pinned(path: Path, expected: str) -> bytes:
    course.need(path.is_absolute() and path.resolve() == path and not str(path).startswith("\\\\"),
                "Expected an absolute local artifact path without redirects")
    course.need(re.fullmatch(r"[0-9a-fA-F]{64}", expected), "Expected a SHA-256 digest")
    data = path.read_bytes()
    course.need(hashlib.sha256(data).hexdigest() == expected.lower(), "Artifact SHA-256 mismatch")
    return data


def read_target(path: Path, expected: str) -> dict:
    target = json.loads(read_pinned(path, expected))
    course.need(isinstance(target, dict) and set(target) == {
        "jdbcUrl", "serverUuid", "dataDirectory", "serverVersion", "account"
    } and all(isinstance(value, str) and value for value in target.values()),
        "Expected the five fields from the formal schema identity record")
    course.need(target["jdbcUrl"] == URL and target["account"] == "quiz_formal_seed@127.0.0.1"
                and target["serverVersion"] == "8.0.42"
                and Path(target["dataDirectory"]).resolve() == course.ROOT / "data",
                "The approved record does not identify the formal course schema")
    return target


def assert_instance(target: dict) -> None:
    pid, uuid = course.owned_instance()
    course.need(uuid == target["serverUuid"], "Course listener instance UUID differs")
    course.verify_process(pid)
    config = course.ROOT / "course-m1.ini"
    course.need(config.resolve() == config and config.read_text(encoding="ascii") == course.course_config(),
                "Course listener configuration differs")


def verify_role(role: str, password: str, target: dict) -> None:
    assert_instance(target)
    account = f"quiz_formal_{role}"
    command = [
        course.MYSQL / "bin/mysql.exe", "--no-defaults", "--host=127.0.0.1", "--port=3307",
        "--protocol=TCP", "--ssl-mode=REQUIRED", "--default-character-set=utf8mb4",
        "--batch", "--raw", "--skip-column-names", "--skip-reconnect", "--connect-timeout=5",
        "--database=" + SCHEMA, "--user=" + account,
    ]
    env = course.env() | {
        "MYSQL_PWD": password, "MYSQL_TEST_LOGIN_FILE": str(course.ROOT / "run/unused-login-path")
    }
    query = course.IDENTITY_QUERY + "SELECT CURRENT_ROLE();\nSHOW GRANTS;\n" + READ_PROBE[role]
    completed = course.run(command, query, env, timeout=25)
    if completed.returncode:
        error = re.search(r"ERROR (\d{4}) \(([A-Z0-9]{5})\)", completed.stderr)
        detail = f" {error[1]} ({error[2]})" if error else ""
        raise RuntimeError(f"Formal application role {role} failed the read-only preflight{detail}")

    identity, active_role, *grants, count = completed.stdout.strip().splitlines()
    fields = identity.split("\t")
    course.need(len(fields) == 6 and fields[:3] == [target["serverUuid"], "3307", SCHEMA]
                and Path(fields[3]).resolve() == course.ROOT / "data"
                and fields[4:] == [target["serverVersion"], account + "@127.0.0.1"]
                and active_role == "NONE", f"Formal application role {role} identity differs")

    verify_grants(role, grants)
    course.need(count.isdecimal() and (role == "auth" or int(count) == 120),
                f"Formal application role {role} read probe differs")


def grant_permissions(value: str) -> dict:
    permissions = {}
    for item in re.split(r",\s*(?![^()]*\))", value):
        entry = re.fullmatch(r"([A-Z]+)(?:\s*\(([^()]+)\))?", item)
        course.need(entry is not None, "Unexpected formal grant syntax")
        permission, columns = entry.groups()
        course.need(permission not in permissions, "Duplicate permission in formal grant")
        permissions[permission] = None if columns is None else frozenset(
            name.strip().strip("`") for name in columns.split(","))
    return permissions


def verify_grants(role: str, grants: list[str]) -> None:
    grantee = f"`quiz_formal_{role}`@`127.0.0.1`"
    expected = ROLE_GRANTS[role]
    course.need(len(grants) == len(expected) + 1 and grants[0] == f"GRANT USAGE ON *.* TO {grantee}",
                f"Unexpected global grant for formal application role {role}")
    remaining = set(expected)
    for grant in grants[1:]:
        match = re.fullmatch(r"GRANT (.+) ON `quiz_course_formal`\.`([a-z_]+)` TO " + re.escape(grantee), grant)
        course.need(match is not None and match[2] in remaining,
                    f"Formal application role {role} has unauthorized grant scope")
        permissions, table = match.groups()
        course.need(grant_permissions(permissions) == grant_permissions(expected[table]),
                    f"Formal application role {role} permissions differ for {table}")
        remaining.remove(table)


def runtime_environment(target: dict, passwords: dict[str, str]) -> dict[str, str]:
    config = course.env() | {
        "QUIZ_DB_PROFILE": "course-formal", "QUIZ_COURSE_DB_EXPECTED_UUID": target["serverUuid"],
        "QUIZ_BACKEND_PORT": str(PORT), "QUIZ_ADMIN_INIT_ENABLED": "false",
        "QUIZ_QUESTION_DB_WRITE_ENABLED": "false",
    }
    for role in ROLE_GRANTS:
        prefix = f"QUIZ_{role.upper()}_DB_"
        config.update({
            prefix + "ENABLED": "true", prefix + "URL": URL,
            prefix + "USER": f"quiz_formal_{role}", prefix + "PASSWORD": passwords[role],
        })
    return config


@contextmanager
def locked_jar(path: Path, expected: str):
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    create = kernel.CreateFileW
    create.argtypes = [
        wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
        wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE,
    ]
    create.restype = wintypes.HANDLE
    close = kernel.CloseHandle
    close.argtypes = [wintypes.HANDLE]
    close.restype = wintypes.BOOL
    generic_read, file_share_read, open_existing = 0x80000000, 1, 3
    handle = create(str(path), generic_read, file_share_read, None, open_existing, 0, None)
    if handle == wintypes.HANDLE(-1).value:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        read_pinned(path, expected)
        yield
    finally:
        close(handle)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "serve"))
    parser.add_argument("--identity", required=True, type=Path)
    parser.add_argument("--identity-sha256", required=True)
    parser.add_argument("--java", type=Path)
    parser.add_argument("--jar", type=Path)
    parser.add_argument("--jar-sha256")
    args = parser.parse_args()
    if args.action == "serve" and (args.java is None or args.jar is None or args.jar_sha256 is None):
        parser.error("serve requires --java, --jar and --jar-sha256")
    target = read_target(args.identity, args.identity_sha256)
    if args.action == "serve":
        course.need(args.java.is_absolute() and args.java.resolve() == args.java
                    and args.java.is_file() and args.java.name.lower() == "java.exe"
                    and not str(args.java).startswith("\\\\"), "Expected an explicit local Java executable path")
        read_pinned(args.jar, args.jar_sha256)
        course.need(not course.listeners(PORT), f"Backend port {PORT} is already occupied")

    passwords = {role: os.environ.get(f"QUIZ_FORMAL_APP_{role.upper()}_PASSWORD", "") for role in ROLE_GRANTS}
    course.need(all(passwords.values()), "Supply three dedicated formal application passwords in the process environment")
    for role, password in passwords.items():
        verify_role(role, password, target)
    print("Verified the formal instance and three dedicated running accounts.", flush=True)
    if args.action == "serve":
        assert_instance(target)
        with locked_jar(args.jar, args.jar_sha256):
            raise SystemExit(subprocess.call(
                [str(args.java), "-jar", str(args.jar), "--server.address=127.0.0.1", f"--server.port={PORT}"],
                cwd=course.PROJECT / "backend", env=runtime_environment(target, passwords)))


if __name__ == "__main__":
    main()

