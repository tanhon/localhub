"""Clone the local seeded schema into a fresh database for HotReservationBaselineIT."""

import argparse
import os
import re
import subprocess
import tempfile
import uuid
from pathlib import Path


SOURCE = "localhub"
HOTSPOTS = """
SELECT s.id, s.capacity, s.remaining_capacity,
       (SELECT COUNT(*) FROM reservation_order r
        WHERE r.session_id=s.id AND r.status='CONFIRMED'),
       (SELECT COUNT(*) FROM waitlist_entry w
        WHERE w.session_id=s.id AND w.status='WAITING')
FROM activity_session s WHERE s.id IN (5371, 5375) ORDER BY s.id;
"""
EXPECTED = "5371\t130\t100\t30\t0\n5375\t240\t0\t240\t2000"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default=os.environ.get("LOCALHUB_DB_USERNAME"))
    parser.add_argument("--login-path", help="MySQL credentials saved with mysql_config_editor")
    args = parser.parse_args()

    connection = []
    if args.login_path:
        connection.append(f"--login-path={args.login_path}")
    connection.extend(("--host=127.0.0.1", f"--port={args.port}", "--default-character-set=utf8mb4"))
    if args.user:
        connection.append(f"--user={args.user}")
    env = os.environ.copy()
    if "LOCALHUB_DB_PASSWORD" in env and not args.login_path:
        env["MYSQL_PWD"] = env["LOCALHUB_DB_PASSWORD"]

    def mysql(sql, schema=None):
        command = ["mysql", *connection, "--batch", "--skip-column-names"]
        if schema:
            command.append(f"--database={schema}")
        return subprocess.run(command, input=sql, capture_output=True, text=True, encoding="utf-8",
                              env=env, check=True).stdout.strip()

    if mysql(HOTSPOTS, SOURCE) != EXPECTED:
        raise SystemExit("The source hotspots do not match the expected seed data.")

    target = "localhub_bench_" + uuid.uuid4().hex[:12]
    with tempfile.TemporaryDirectory(prefix="localhub-bench-dump-") as directory:
        dump = Path(directory, "snapshot.sql")
        subprocess.run(["mysqldump", *connection, "--single-transaction", "--quick",
                        "--skip-lock-tables", "--no-tablespaces", "--set-gtid-purged=OFF",
                        f"--result-file={dump}", SOURCE], env=env, check=True)
        with dump.open("rb") as stream:
            if any(re.match(rb"\s*(USE|CREATE\s+DATABASE|DROP\s+DATABASE)\b", line, re.IGNORECASE)
                   for line in stream):
                raise SystemExit("The dump contains a schema switch.")
        mysql(f"CREATE DATABASE `{target}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
        print(f"BENCH_SCHEMA={target}", flush=True)
        with dump.open("rb") as stream:
            subprocess.run(["mysql", *connection, f"--database={target}"], stdin=stream, env=env, check=True)

    if mysql(HOTSPOTS, target) != EXPECTED:
        raise SystemExit("The clone does not match the expected seed data.")
    print("Verified both hotspots in the isolated schema.")


if __name__ == "__main__":
    main()
