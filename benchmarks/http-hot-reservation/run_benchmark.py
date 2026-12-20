"""Portable orchestrator for the 50/100/200-concurrency HTTP hot-reservation benchmark.

Clones an isolated benchmark MySQL schema via `scripts/prepare-hot-reservation-baseline.py`,
starts an isolated 3-master Redis Cluster (7401-7403, appendfsync=always) and 3-node RabbitMQ
Stream cluster (15552-15554, replicas=3), launches the packaged Spring Boot jar on port 18080
with Load.java as an independent HTTP/1.1 Keep-Alive + JMX load client, reconciles every round,
and tears down all temporary processes, containers, and databases on exit.
"""

from __future__ import annotations

import base64
import csv
import hashlib
import hmac
import json
import math
import os
import random
import re
import secrets
import shutil
import socket
import statistics
import subprocess as sp
import sys
import tempfile
import threading
import time
import zipfile
from pathlib import Path

import psutil
import pymysql
import redis
import requests
import yaml

BENCH_DIR = Path(__file__).resolve().parent
REPO_ROOT = BENCH_DIR.parents[1]
COMPOSE_FILE = REPO_ROOT / "scripts" / "hot-reservation-test" / "compose.yml"
PORTS = [7401, 7402, 7403, 17401, 17402, 17403, 15552, 15553, 15554, 15682, 18080]


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def sign_hs256_jwt(secret: bytes, user_id: int, role: str, auth_version: int) -> str:
    now_s = int(time.time())
    header = b64url(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
    payload = b64url(
        json.dumps(
            {
                "iss": "https://localhub.local",
                "sub": str(user_id),
                "jti": secrets.token_hex(16),
                "iat": now_s,
                "exp": now_s + 900,
                "role": role,
                "auth_version": auth_version,
            },
            separators=(",", ":"),
        ).encode()
    )
    signing_input = f"{header}.{payload}".encode("ascii")
    sig = b64url(hmac.new(secret, signing_input, hashlib.sha256).digest())
    return f"{header}.{payload}.{sig}"


def load_db_vars() -> dict[str, str]:
    user = os.environ.get("LOCALHUB_DB_USERNAME")
    pwd = os.environ.get("LOCALHUB_DB_PASSWORD")
    secret_yml = REPO_ROOT / "application-secret.yml"
    if (not user or not pwd) and secret_yml.is_file():
        raw = yaml.safe_load(secret_yml.read_text(encoding="utf-8")) or {}
        user = user or str(raw.get("LOCALHUB_DB_USERNAME", "root"))
        if "LOCALHUB_DB_PASSWORD" in raw and not pwd:
            pwd = str(raw["LOCALHUB_DB_PASSWORD"])
    if not pwd:
        raise SystemExit("Missing LOCALHUB_DB_PASSWORD (set env var or application-secret.yml).")
    return {"LOCALHUB_DB_USERNAME": user or "root", "LOCALHUB_DB_PASSWORD": pwd}


def percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = max(0, min(len(sorted_vals) - 1, math.ceil(p * len(sorted_vals)) - 1))
    return sorted_vals[idx]


def main() -> None:
    jars = sorted((REPO_ROOT / "target").glob("*.jar"))
    jars = [j for j in jars if not j.name.endswith(("-sources.jar", "-javadoc.jar", ".original"))]
    if not jars:
        raise SystemExit("No packaged Spring Boot jar found in target/. Run `mvn package -DskipTests` first.")
    jar_path = jars[0]
    dbvars = load_db_vars()
    mq_env = yaml.safe_load(COMPOSE_FILE.read_text(encoding="utf-8"))["services"]["rabbit1"]["environment"]
    compose_cmd = ["docker", "compose", "-p", "localhub-hot-it", "-f", str(COMPOSE_FILE)]
    clean_env = {
        k: v
        for k, v in os.environ.items()
        if not k.startswith(("LOCALHUB", "SPRING_", "JAVA_TOOL", "JDK_JAVA", "_JAVA", "REDIS_", "MYSQL_PWD"))
    }

    busy = {
        x.laddr.port
        for x in psutil.net_connections(kind="tcp")
        if x.status == "LISTEN" and x.laddr.port in PORTS
    }
    if busy:
        raise SystemExit(f"Benchmark ports already in use: {sorted(busy)}")

    work_dir = Path(tempfile.mkdtemp(prefix="localhub-http-bench-"))
    schema: str | None = None
    compose_up = False
    redis_up = False
    app_proc: sp.Popen | None = None
    client_proc: sp.Popen | None = None

    def db_conn(db_name: str | None = None):
        return pymysql.connect(
            host="127.0.0.1",
            user=dbvars["LOCALHUB_DB_USERNAME"],
            password=dbvars["LOCALHUB_DB_PASSWORD"],
            database=db_name,
            autocommit=True,
            charset="utf8mb4",
            read_timeout=12,
        )

    def q(conn, sql: str, params=None):
        with conn.cursor() as cur:
            cur.execute(sql, params)
            return list(cur.fetchall())

    try:
        prep = sp.run(
            [sys.executable, "-B", str(REPO_ROOT / "scripts" / "prepare-hot-reservation-baseline.py"), "--refresh-test-hotspots"],
            env=clean_env | dbvars,
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=True,
        )
        m_schema = re.search(r"^BENCH_SCHEMA=(localhub_bench_[0-9a-f]{12})$", prep.stdout, re.M)
        if not m_schema:
            raise RuntimeError("Failed to obtain BENCH_SCHEMA from prepare-hot-reservation-baseline.py")
        schema = m_schema.group(1)
        print(f"[bench] isolated schema = {schema}", flush=True)

        with db_conn(schema) as cn:
            for tbl in ("hot_command_result", "hot_session_control"):
                q(cn, f"DELETE FROM {tbl}")
            users = q(
                cn,
                """
SELECT u.id, u.auth_version FROM app_user u
WHERE u.status = 'ENABLED' AND u.system_role = 'USER' AND u.auth_version = 0
  AND NOT EXISTS (SELECT 1 FROM reservation_order r WHERE r.user_id = u.id AND r.session_id IN (5371, 5375))
  AND NOT EXISTS (SELECT 1 FROM waitlist_entry w WHERE w.user_id = u.id AND w.session_id IN (5371, 5375))
ORDER BY u.id
""",
            )
            admins = q(cn, "SELECT id, auth_version FROM app_user WHERE status = 'ENABLED' AND system_role = 'ADMIN' ORDER BY id LIMIT 1")
            if len(users) < 2000 or not admins:
                raise RuntimeError(f"Need >=2000 clean ENABLED users and 1 ADMIN (found users={len(users)}). Run scripts/seed-baseline-data.py.")
            random.Random(8715).shuffle(users)
            users = users[:2000]
            admin_id, admin_ver = admins[0]

            compose_up = True
            sp.run([*compose_cmd, "up", "-d", "--wait"], env=clean_env, check=True)
            redis_up = True
            sp.run(
                [
                    "powershell.exe",
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File",
                    str(REPO_ROOT / "scripts" / "start-local-redis-cluster.ps1"),
                    "-FirstPort",
                    "7401",
                    "-DataDirectory",
                    str(work_dir / "redis"),
                ],
                env=clean_env,
                check=True,
            )
            sp.run(
                ["redis-cli", "-c", "-p", "7401"],
                input="SET localhub:auth:{auth-revocation}:ready 1 NX\n",
                text=True,
                env=clean_env,
                check=True,
                capture_output=True,
            )

            app_unpack = work_dir / "app"
            with zipfile.ZipFile(jar_path) as zf:
                zf.extractall(app_unpack)
            shutil.copy2(BENCH_DIR / "Load.java", work_dir / "Load.java")
            cp_sep = ";" if os.name == "nt" else ":"
            cp = f".{cp_sep}{app_unpack / 'BOOT-INF' / 'classes'}{cp_sep}{app_unpack / 'BOOT-INF' / 'lib' / '*'}"
            sp.run(["javac", "-encoding", "UTF-8", "-cp", cp, str(work_dir / "Load.java")], cwd=work_dir, check=True)

            jwt_key = secrets.token_bytes(32)
            jwt_b64 = base64.b64encode(jwt_key).decode("ascii")
            settings = {
                "spring.profiles.active": "local",
                "server.address": "127.0.0.1",
                "server.port": "18080",
                "server.tomcat.threads.max": "200",
                "server.tomcat.mbeanregistry.enabled": "true",
                "spring.threads.virtual.enabled": "false",
                "spring.jmx.enabled": "true",
                "management.endpoints.jmx.exposure.include": "metrics",
                "management.health.rabbit.enabled": "false",
                "spring.datasource.url": f"jdbc:mysql://127.0.0.1:3306/{schema}",
                "spring.datasource.hikari.maximum-pool-size": "10",
                "spring.datasource.hikari.register-mbeans": "true",
                "spring.datasource.hikari.connection-timeout": "3000",
                "spring.rabbitmq.host": "127.0.0.1",
                "spring.rabbitmq.port": "15552",
                "spring.data.redis.cluster.nodes": "127.0.0.1:7401,127.0.0.1:7402,127.0.0.1:7403",
                "localhub.hot-reservation.enabled": "true",
                "localhub.hot-reservation.session-ids": "",
                "localhub.hot-reservation.stream-host": "127.0.0.1",
                "localhub.hot-reservation.stream-port": "15552",
                "localhub.hot-reservation.stream-nodes": "127.0.0.1:15552,127.0.0.1:15553,127.0.0.1:15554",
                "localhub.hot-reservation.stream-prefix": f"{schema}.hot.",
                "localhub.hot-reservation.replicas": "3",
                "localhub.hot-reservation.maintenance-interval-ms": "150",
            }
            for off in (
                "waitlist.maintenance",
                "waitlist.allocation",
                "waitlist.capacity-events",
                "outbox.processing",
                "outbox.publication",
                "messaging.rabbitmq",
                "messaging.rabbitmq.allocation-consumer",
                "activity.detail-warmup",
                "rule-sync.scheduling",
            ):
                settings[f"localhub.{off}.enabled"] = "false"

            app_env = clean_env | dbvars | {
                "LOCALHUB_RABBITMQ_PASSWORD": str(mq_env["RABBITMQ_DEFAULT_PASS"]),
                "SPRING_RABBITMQ_USERNAME": str(mq_env["RABBITMQ_DEFAULT_USER"]),
                "LOCALHUB_INTERNAL_TOKEN": secrets.token_hex(32),
                "LOCALHUB_JWT_SECRETBASE64": jwt_b64,
            }
            app_cmd = ["java", "-Dfile.encoding=UTF-8", "-jar", str(jar_path)] + [f"--{k}={v}" for k, v in settings.items()]
            app_proc = sp.Popen(app_cmd, env=app_env, stdout=sp.DEVNULL, stderr=sp.DEVNULL, cwd=work_dir)
            for _ in range(180):
                if app_proc.poll() is not None:
                    raise RuntimeError("Spring Boot benchmark instance exited prematurely.")
                try:
                    with socket.create_connection(("127.0.0.1", 18080), timeout=0.5):
                        break
                except OSError:
                    time.sleep(0.5)
            else:
                raise RuntimeError("Timed out waiting for Spring Boot benchmark instance on 18080.")

            client_proc = sp.Popen(
                ["java", "-Dfile.encoding=UTF-8", "-cp", cp, "Load", str(app_proc.pid)],
                stdin=sp.PIPE,
                stdout=sp.PIPE,
                stderr=sp.PIPE,
                env=clean_env | {"SIGN": jwt_b64},
                text=True,
                encoding="utf-8",
                cwd=work_dir,
            )

            def send_client(line: str) -> None:
                assert client_proc and client_proc.stdin
                client_proc.stdin.write(line + "\n")
                client_proc.stdin.flush()

            def recv_json():
                assert client_proc and client_proc.stdout
                while True:
                    s = client_proc.stdout.readline()
                    if not s:
                        raise RuntimeError("Load client exited unexpectedly.")
                    if s[0] in "[{" or s[0].isdigit():
                        return json.loads(s)

            jmx_info = recv_json()
            print(f"[bench] attached JMX (hikari/timeout/tomcat) = {jmx_info[:3]}", flush=True)
            out_rows: list[dict[str, object]] = []
            admin_headers = {"Authorization": "Bearer " + sign_hs256_jwt(jwt_key, admin_id, "ADMIN", admin_ver)}

            def new_session(cap: int, hot: bool) -> tuple[int, int]:
                with cn.cursor() as cur:
                    cur.execute(
                        """INSERT INTO activity_session(activity_id, start_time, end_time, booking_start_time, booking_end_time, location_detail, capacity, remaining_capacity, status)
                           SELECT activity_id, NOW()+INTERVAL 24 HOUR, NOW()+INTERVAL 26 HOUR, NOW()-INTERVAL 1 HOUR, NOW()+INTERVAL 12 HOUR, location_detail, %s, %s, 'SCHEDULED'
                           FROM activity_session WHERE id = 5371""",
                        (cap, cap),
                    )
                    sid = int(cur.lastrowid)
                if not hot:
                    return sid, 0
                requests.put(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=10).raise_for_status()
                for _ in range(120):
                    st = requests.get(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=5).json()["data"]
                    if st["phase"] == "READY":
                        return sid, int(st["generation"])
                    time.sleep(0.5)
                raise RuntimeError(f"Hot session {sid} did not become READY.")

            def run_round(label: str, c: int, hot: bool) -> None:
                special = label.startswith("C")
                n, cap, target = (50, 10, 1) if special else (2000, 400, 400)
                sid, gen = new_session(cap, hot)
                batch_users = users[: 1 if n == 50 else n]
                send_client(f"{c} {n} {'B' if hot else 'A'} {sid} {label}\n" + "\n".join(f"{u} {v}" for u, v in batch_users))
                recv_json()
                w0 = int(dict(q(cn, "SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'"))["Innodb_row_lock_waits"])
                t_wall0 = time.perf_counter()
                send_client("go")
                t0, t1 = recv_json()
                while True:
                    orders = int(q(cn, "SELECT COUNT(*) FROM reservation_order WHERE session_id=%s AND status='CONFIRMED'", (sid,))[0][0])
                    if orders == target:
                        if not hot:
                            break
                        unsynced = int(
                            q(
                                cn,
                                "SELECT COUNT(*) FROM hot_command_result WHERE session_id=%s AND generation=%s AND redis_synced=0",
                                (sid, gen),
                            )[0][0]
                        )
                        if unsynced == 0:
                            break
                    if time.perf_counter() - t_wall0 > 60:
                        raise RuntimeError(f"Timed out waiting for settlement on {label}")
                    time.sleep(0.03)
                settle_ms = (time.perf_counter() - t_wall0) * 1000.0
                w1 = int(dict(q(cn, "SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'"))["Innodb_row_lock_waits"])
                send_client("stop")
                recv_json()
                reqs = [recv_json() for _ in range(n)]
                lat = sorted((r["end"] - r["start"]) / 1e6 for r in reqs)
                http_ms = (t1 - t0) / 1e6
                rps = n / (http_ms / 1000.0)
                rem = int(q(cn, "SELECT remaining_capacity FROM activity_session WHERE id=%s", (sid,))[0][0])
                dup = int(
                    q(
                        cn,
                        "SELECT COUNT(*) - COUNT(DISTINCT user_id) FROM reservation_order WHERE session_id=%s AND status='CONFIRMED'",
                        (sid,),
                    )[0][0]
                )
                if hot:
                    requests.delete(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=10).raise_for_status()
                    for _ in range(120):
                        st = requests.get(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=5).json()["data"]
                        if st["phase"] == "DISABLED":
                            break
                        time.sleep(0.3)
                row = {
                    "label": label,
                    "concurrency": c,
                    "hot": int(hot),
                    "requests": n,
                    "http_ms": round(http_ms, 2),
                    "rps": round(rps, 2),
                    "p50_ms": round(percentile(lat, 0.50), 2),
                    "p95_ms": round(percentile(lat, 0.95), 2),
                    "p99_ms": round(percentile(lat, 0.99), 2),
                    "settle_ms": round(settle_ms, 2),
                    "row_lock_waits": w1 - w0,
                    "orders": target,
                    "remaining": rem,
                    "duplicates": dup,
                }
                out_rows.append(row)
                print(f"[round] {row}", flush=True)
                if rem != cap - target or dup != 0:
                    raise RuntimeError(f"Reconciliation failed on {label}: {row}")

            for idx_r, cs in enumerate([[50, 100, 200], [50, 100, 200], [100, 200, 50], [200, 50, 100]]):
                for c in cs:
                    seq = "BA" if (c == 100) == (idx_r % 2 == 1) else "AB"
                    for side in seq:
                        run_round(f"{side}{c}-{'W' if idx_r == 0 else idx_r}", c, side == "B")
            for sp_name in ("C1-A", "C1-B", "C2-B"):
                run_round(sp_name, 50, sp_name.endswith("B"))

            out_csv = work_dir / "reproduced_rounds.csv"
            with out_csv.open("w", newline="", encoding="utf-8") as f:
                writer = csv.DictWriter(f, fieldnames=list(out_rows[0].keys()))
                writer.writeheader()
                writer.writerows(out_rows)
            shutil.copy2(out_csv, BENCH_DIR / "results" / "last_reproduced_rounds.csv")
            print(f"[bench] complete -> {BENCH_DIR / 'results' / 'last_reproduced_rounds.csv'}", flush=True)
    finally:
        for p in (client_proc, app_proc):
            if p and p.poll() is None:
                p.kill()
        if redis_up:
            for port in (7401, 7402, 7403):
                sp.run(["redis-cli", "-p", str(port), "SHUTDOWN", "NOSAVE"], env=clean_env, capture_output=True)
        if compose_up:
            sp.run([*compose_cmd, "down", "-v", "--remove-orphans"], env=clean_env, capture_output=True)
        if schema:
            try:
                with db_conn() as root_cn:
                    q(root_cn, f"DROP DATABASE IF EXISTS `{schema}`")
            except Exception:
                pass
        shutil.rmtree(work_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
