"""Clone the local seeded schema into a fresh database for HotReservationBaselineIT."""

import argparse
import os
import re
import subprocess
import tempfile
import uuid
from pathlib import Path


SOURCE = "localhub"
SECRET_YML = Path(__file__).resolve().parent.parent / "application-secret.yml"


def load_local_db_defaults():
    user = os.environ.get("LOCALHUB_DB_USERNAME")
    pwd = os.environ.get("LOCALHUB_DB_PASSWORD")
    if (not user or not pwd) and SECRET_YML.is_file():
        for raw in SECRET_YML.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw.strip()
            if line.startswith("LOCALHUB_DB_USERNAME:") and not user:
                user = line.split(":", 1)[1].strip().strip("\"'")
            elif line.startswith("LOCALHUB_DB_PASSWORD:") and not pwd:
                pwd = line.split(":", 1)[1].strip().strip("\"'")
    return user, pwd
HOTSPOTS = """
SELECT s.id, s.capacity, s.remaining_capacity,
       (SELECT COUNT(*) FROM reservation_order r
        WHERE r.session_id=s.id AND r.status='CONFIRMED'),
       (SELECT COUNT(*) FROM waitlist_entry w
        WHERE w.session_id=s.id AND w.status='WAITING')
FROM activity_session s WHERE s.id IN (5371, 5375) ORDER BY s.id;
"""
EXPECTED = "5371\t130\t100\t30\t0\n5375\t240\t0\t240\t2000"
REFRESH_HOTSPOTS = """
UPDATE activity_session
SET booking_start_time=NOW() - INTERVAL 1 HOUR, booking_end_time=NOW() + INTERVAL 1 HOUR,
    start_time=NOW() + INTERVAL 2 HOUR, end_time=NOW() + INTERVAL 3 HOUR
WHERE (id IN (5371, 5375) AND booking_end_time <= NOW())
   OR (id=5373 AND end_time <= NOW());
UPDATE waitlist_entry
SET status='WAITING', processed_at=NULL
WHERE session_id=5375 AND status='EXPIRED';
"""


def main():
    default_user, default_pwd = load_local_db_defaults()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-schema", default=None,
                        help="Source seeded database to clone (auto-selects localhub_seed if present, else localhub)")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default=default_user)
    parser.add_argument("--login-path", help="MySQL credentials saved with mysql_config_editor")
    parser.add_argument("--refresh-test-hotspots", action="store_true",
                        help="Restore test waiters and refresh expired test windows in the clone")
    args = parser.parse_args()

    connection = []
    if args.login_path:
        connection.append(f"--login-path={args.login_path}")
    connection.extend(("--host=127.0.0.1", f"--port={args.port}", "--default-character-set=utf8mb4"))
    if args.user and not args.login_path:
        connection.append(f"--user={args.user}")
    env = os.environ.copy()
    if default_pwd and not args.login_path and "MYSQL_PWD" not in env:
        env["MYSQL_PWD"] = default_pwd

    def mysql(sql, schema=None):
        command = ["mysql", *connection, "--batch", "--skip-column-names"]
        if schema:
            command.append(f"--database={schema}")
        return subprocess.run(command, input=sql, capture_output=True, text=True, encoding="utf-8",
                              env=env, check=True).stdout.strip()

    source_schema = args.source_schema
    if not source_schema:
        has_seed = mysql("SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='localhub_seed'")
        source_schema = "localhub_seed" if has_seed == "1" else SOURCE

    source_check = HOTSPOTS
    if args.refresh_test_hotspots:
        source_check = HOTSPOTS.replace("w.status='WAITING'", "w.status IN ('WAITING', 'EXPIRED')")
    if mysql(source_check, source_schema) != EXPECTED:
        raise SystemExit(
            f"The source hotspots in `{source_schema}` do not match expected seed data. "
            "Run `python scripts/seed-baseline-data.py` first (creates isolated `localhub_seed`)."
        )

    target = "localhub_bench_" + uuid.uuid4().hex[:12]
    with tempfile.TemporaryDirectory(prefix="localhub-bench-dump-") as directory:
        dump = Path(directory, "snapshot.sql")
        subprocess.run(["mysqldump", *connection, "--single-transaction", "--quick",
                        "--skip-lock-tables", "--no-tablespaces", "--set-gtid-purged=OFF",
                        f"--result-file={dump}", source_schema], env=env, check=True)
        with dump.open("rb") as stream:
            if any(re.match(rb"\s*(USE|CREATE\s+DATABASE|DROP\s+DATABASE)\b", line, re.IGNORECASE)
                   for line in stream):
                raise SystemExit("The dump contains a schema switch.")
        mysql(f"CREATE DATABASE `{target}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
        print(f"BENCH_SCHEMA={target}", flush=True)
        with dump.open("rb") as stream:
            subprocess.run(["mysql", *connection, f"--database={target}"], stdin=stream, env=env, check=True)

    if args.refresh_test_hotspots:
        mysql(REFRESH_HOTSPOTS, target)
    if mysql(HOTSPOTS, target) != EXPECTED:
        raise SystemExit("The clone does not match the expected seed data.")
    print("Verified both hotspots in the isolated schema.")


if __name__ == "__main__":
    main()
