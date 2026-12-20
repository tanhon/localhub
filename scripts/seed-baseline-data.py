"""Initialize a clean MySQL schema with schema.sql and deterministic baseline/benchmark seed data.

Supports zero-dependency clean-room setup using the standard `mysql` CLI (reads credentials from
environment variables LOCALHUB_DB_USERNAME / LOCALHUB_DB_PASSWORD, --login-path, or local
application-secret.yml if present). Also supports --drop-schema to clean up isolated test schemas.
"""

from __future__ import annotations

import argparse
import os
import random
import re
import subprocess
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SCHEMA_SQL = REPO_ROOT / "src" / "main" / "resources" / "db" / "mysql" / "schema.sql"
SECRET_YML = REPO_ROOT / "application-secret.yml"

# Standard BCrypt hash for demo password "LocalHub#2026" (cost=10, test/seed accounts only)
DEMO_BCRYPT_HASH = "$2a$10$7EqJtq98hPqEX7fNZaFWoOHi6M1ws6.R9fS3hG5p8vH1R8p2O5K2e"
SCHEMA_NAME_RE = re.compile(r"^[A-Za-z0-9_]{1,64}$")


def load_local_db_defaults() -> tuple[str | None, str | None]:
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


def build_seed_sql(*, contender_users: int, seed: int) -> str:
    rng = random.Random(seed)
    cities = [("长春", "朝阳区"), ("上海", "徐汇区"), ("杭州", "西湖区")]
    lines: list[str] = [
        "SET autocommit = 0;",
        "SET unique_checks = 0;",
        "SET foreign_key_checks = 0;",
    ]

    # 1. Admin & Organizer accounts + deterministic users:
    #    1: ADMIN (admin@localhub.example)
    #    2: ORGANIZER (organizer@localhub.example)
    #    101..130 (30): CONFIRMED on session 5371
    #    201..440 (240): CONFIRMED on session 5375
    #    501..530 (30): CONFIRMED on quickstart sessions 6179 (10) & 8243 (20)
    #    531..535 (5): WAITING on quickstart session 8243
    #    1001..3000 (2000): WAITING on session 5375
    #    3001..(3000 + contender_users): clean ENABLED contenders for 50/100/200-concurrency benchmarks
    user_rows: list[str] = [
        f"(1, 'admin@localhub.example', '{DEMO_BCRYPT_HASH}', 0, 'LocalHub管理员', 'ADMIN', 'ENABLED')",
        f"(2, 'organizer@localhub.example', '{DEMO_BCRYPT_HASH}', 0, '城市活动主办方', 'ORGANIZER', 'ENABLED')",
    ]
    all_uids = (
        list(range(101, 131))
        + list(range(201, 441))
        + list(range(501, 536))
        + list(range(1001, 3001))
        + list(range(3001, 3001 + contender_users))
    )
    for uid in all_uids:
        tag = f"{rng.getrandbits(24):06x}"
        user_rows.append(
            f"({uid}, 'bench_u{uid}_{tag}@localhub.example', '{DEMO_BCRYPT_HASH}', 0, '测试用户_{uid}', 'USER', 'ENABLED')"
        )

    for start in range(0, len(user_rows), 500):
        chunk = ",\n".join(user_rows[start : start + 500])
        lines.append(
            "INSERT INTO app_user (id, email, password_hash, auth_version, display_name, system_role, status) VALUES\n"
            + chunk
            + "\nON DUPLICATE KEY UPDATE status = VALUES(status);"
        )

    # 2. Categories & Venues
    lines.append(
        """INSERT INTO activity_category (id, name, sort_order, status) VALUES
(1, '技术沙龙', 1, 'ENABLED'),
(2, '音乐演出', 2, 'ENABLED'),
(3, '户外运动', 3, 'ENABLED'),
(4, '展览市集', 4, 'ENABLED')
ON DUPLICATE KEY UPDATE status = 'ENABLED';"""
    )
    venue_rows = [
        f"({idx}, '城市活动中心_{idx}号馆', '{city}', '{dist}', '{dist}创意园{idx * 10}号', '0431-8000000{idx}', 'ENABLED')"
        for idx, (city, dist) in enumerate(cities, start=1)
    ]
    lines.append(
        "INSERT INTO venue (id, name, city, district, address, contact_phone, status) VALUES\n"
        + ",\n".join(venue_rows)
        + "\nON DUPLICATE KEY UPDATE status = 'ENABLED';"
    )

    # 3. Activities (1606 for hotspot benchmarks & cache ITs; 1808 & 2324 for quickstart examples)
    lines.append(
        """INSERT INTO activity (id, category_id, venue_id, creator_id, title, summary, description, status, published_at) VALUES
(1606, 2, 1, 2, '城市周末音乐节热点专场', '高并发抢票与候补转正压测基线活动', '用于验证普通同步预约与热点异步预约、候补补位及详情快照缓存。', 'PUBLISHED', NOW(3) - INTERVAL 2 DAY),
(1808, 1, 2, 2, '后端高并发架构线下沙龙', '直接预约快速验证样例活动', '提供充足剩余名额，用于本地启动后快速体验普通预约与待确认操作。', 'PUBLISHED', NOW(3) - INTERVAL 2 DAY),
(2324, 3, 3, 2, '城市夜跑限额体验营', '满额候补与转正快速验证样例活动', '初始名额已满并带有候补队列，用于体验候补排队与退票自动顺延转正。', 'PUBLISHED', NOW(3) - INTERVAL 2 DAY)
ON DUPLICATE KEY UPDATE status = 'PUBLISHED', published_at = VALUES(published_at);"""
    )

    # 4. Sessions:
    #    5371: capacity=130, remaining=100 (30 CONFIRMED, 0 WAITING)
    #    5373: capacity=80,  remaining=80  (0 CONFIRMED, 0 WAITING)
    #    5375: capacity=240, remaining=0   (240 CONFIRMED, 2000 WAITING)
    #    6179: capacity=60,  remaining=50  (10 CONFIRMED, 0 WAITING)
    #    8243: capacity=20,  remaining=0   (20 CONFIRMED, 5 WAITING)
    lines.append(
        """DELETE FROM waitlist_entry WHERE session_id IN (5371, 5373, 5375, 6179, 8243);
DELETE FROM reservation_order WHERE session_id IN (5371, 5373, 5375, 6179, 8243);
INSERT INTO activity_session (id, activity_id, start_time, end_time, booking_start_time, booking_end_time, location_detail, capacity, remaining_capacity, status) VALUES
(5371, 1606, NOW(3) + INTERVAL 2 DAY, NOW(3) + INTERVAL 50 HOUR, NOW(3) - INTERVAL 2 HOUR, NOW(3) + INTERVAL 24 HOUR, '主舞台 A 区', 130, 100, 'SCHEDULED'),
(5373, 1606, NOW(3) + INTERVAL 3 DAY, NOW(3) + INTERVAL 74 HOUR, NOW(3) - INTERVAL 2 HOUR, NOW(3) + INTERVAL 24 HOUR, '主舞台 B 区', 80, 80, 'SCHEDULED'),
(5375, 1606, NOW(3) + INTERVAL 2 DAY, NOW(3) + INTERVAL 50 HOUR, NOW(3) - INTERVAL 2 HOUR, NOW(3) + INTERVAL 24 HOUR, '内场 VIP 区', 240, 0, 'SCHEDULED'),
(6179, 1808, NOW(3) + INTERVAL 4 DAY, NOW(3) + INTERVAL 98 HOUR, NOW(3) - INTERVAL 2 HOUR, NOW(3) + INTERVAL 48 HOUR, '二层报告厅', 60, 50, 'SCHEDULED'),
(8243, 2324, NOW(3) + INTERVAL 5 DAY, NOW(3) + INTERVAL 122 HOUR, NOW(3) - INTERVAL 2 HOUR, NOW(3) + INTERVAL 48 HOUR, '沿江集合点', 20, 0, 'SCHEDULED')
ON DUPLICATE KEY UPDATE
  start_time = VALUES(start_time),
  end_time = VALUES(end_time),
  booking_start_time = VALUES(booking_start_time),
  booking_end_time = VALUES(booking_end_time),
  capacity = VALUES(capacity),
  remaining_capacity = VALUES(remaining_capacity),
  status = 'SCHEDULED';"""
    )

    orders = (
        [(uid, 5371) for uid in range(101, 131)]
        + [(uid, 5375) for uid in range(201, 441)]
        + [(uid, 6179) for uid in range(501, 511)]
        + [(uid, 8243) for uid in range(511, 531)]
    )
    order_vals = ",\n".join(f"({u}, {sid}, 'CONFIRMED')" for u, sid in orders)
    lines.append(f"INSERT INTO reservation_order (user_id, session_id, status) VALUES\n{order_vals};")

    waiters = [(uid, 5375, idx) for idx, uid in enumerate(range(1001, 3001))] + [
        (uid, 8243, idx) for idx, uid in enumerate(range(531, 536))
    ]
    for start in range(0, len(waiters), 500):
        w_vals = ",\n".join(
            f"({u}, {sid}, 'WAITING', NOW(3) - INTERVAL {3000 - off} SECOND)"
            for u, sid, off in waiters[start : start + 500]
        )
        lines.append(
            f"INSERT INTO waitlist_entry (user_id, session_id, status, joined_at) VALUES\n{w_vals};"
        )

    lines.extend(["SET foreign_key_checks = 1;", "SET unique_checks = 1;", "COMMIT;"])
    return "\n".join(lines) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--schema",
        default="localhub_seed",
        help="Target MySQL database name (default: localhub_seed, isolated from dev 'localhub')",
    )
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default=None, help="MySQL user (defaults to LOCALHUB_DB_USERNAME or root)")
    parser.add_argument("--login-path", default=None, help="MySQL login-path saved via mysql_config_editor")
    parser.add_argument("--contender-users", type=int, default=2200, help="Clean contender users to generate (>=2000)")
    parser.add_argument("--seed", type=int, default=42, help="Deterministic random seed")
    parser.add_argument("--skip-ddl", action="store_true", help="Skip applying schema.sql before seeding rows")
    parser.add_argument(
        "--reset",
        action="store_true",
        help="Explicitly allow overwriting existing baseline rows in a test schema",
    )
    parser.add_argument(
        "--force-main",
        action="store_true",
        help="Required alongside --reset or --drop-schema when operating on the 'localhub' schema",
    )
    parser.add_argument(
        "--drop-schema",
        action="store_true",
        help="Drop the target test schema instead of seeding",
    )
    args = parser.parse_args()

    if not SCHEMA_NAME_RE.fullmatch(args.schema):
        raise SystemExit(f"Invalid schema name: {args.schema}")
    if args.contender_users < 2000:
        raise SystemExit("--contender-users must be at least 2000 for 200-concurrency HTTP benchmarks.")

    default_user, default_pwd = load_local_db_defaults()
    db_user = args.user or default_user or "root"

    conn_args: list[str] = []
    if args.login_path:
        conn_args.append(f"--login-path={args.login_path}")
    conn_args.extend(["--host=127.0.0.1", f"--port={args.port}", "--default-character-set=utf8mb4"])
    if not args.login_path and db_user:
        conn_args.append(f"--user={db_user}")

    env = os.environ.copy()
    if default_pwd and not args.login_path and "MYSQL_PWD" not in env:
        env["MYSQL_PWD"] = default_pwd

    def run_mysql(sql: str, *, database: str | None = None) -> str:
        cmd = ["mysql", *conn_args, "--batch", "--skip-column-names"]
        if database:
            cmd.append(f"--database={database}")
        res = subprocess.run(cmd, input=sql, capture_output=True, text=True, encoding="utf-8", env=env, check=True)
        return res.stdout.strip()

    if args.drop_schema:
        if args.schema == "localhub" and not args.force_main:
            raise SystemExit("Refusing to drop 'localhub' schema without --force-main.")
        run_mysql(f"DROP DATABASE IF EXISTS `{args.schema}`;")
        print(f"Dropped schema `{args.schema}`.")
        return

    run_mysql(f"CREATE DATABASE IF NOT EXISTS `{args.schema}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;")
    existing_tables = int(
        run_mysql(
            f"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '{args.schema}' AND table_name IN ('app_user', 'activity', 'reservation_order');"
        )
        or "0"
    )
    if existing_tables == 3:
        existing_rows = int(
            run_mysql(
                "SELECT (SELECT COUNT(*) FROM app_user) + (SELECT COUNT(*) FROM activity) + (SELECT COUNT(*) FROM reservation_order);",
                database=args.schema,
            )
            or "0"
        )
        if existing_rows > 0:
            if not args.reset:
                raise SystemExit(
                    f"Refusing to overwrite non-empty schema `{args.schema}` ({existing_rows} rows). "
                    "Pass --reset for a dedicated test schema, or specify a fresh --schema."
                )
            if args.schema == "localhub" and not args.force_main:
                raise SystemExit(
                    "Refusing to reset dev schema `localhub` without explicit --reset --force-main."
                )

    if not args.skip_ddl:
        ddl = SCHEMA_SQL.read_text(encoding="utf-8")
        run_mysql(ddl, database=args.schema)

    seed_sql = build_seed_sql(contender_users=args.contender_users, seed=args.seed)
    run_mysql(seed_sql, database=args.schema)

    summary = run_mysql(
        """
SELECT s.id, s.capacity, s.remaining_capacity,
       (SELECT COUNT(*) FROM reservation_order r WHERE r.session_id = s.id AND r.status = 'CONFIRMED'),
       (SELECT COUNT(*) FROM waitlist_entry w WHERE w.session_id = s.id AND w.status = 'WAITING')
FROM activity_session s
WHERE s.id IN (5371, 5375, 6179, 8243)
ORDER BY s.id;
""",
        database=args.schema,
    )
    total_users = run_mysql("SELECT COUNT(*) FROM app_user WHERE status = 'ENABLED' AND system_role = 'USER';", database=args.schema)
    print(f"SEEDED_SCHEMA={args.schema} ENABLED_USERS={total_users}")
    print(summary)


if __name__ == "__main__":
    main()
