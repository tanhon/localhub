# /// script
# requires-python = ">=3.10"
# dependencies = ["pymysql", "redis", "requests", "pyyaml", "psutil"]
# ///
"""Portable orchestrator for the 50/100/200-concurrency HTTP hot-reservation benchmark.

Clones an isolated benchmark MySQL schema via `scripts/prepare-hot-reservation-baseline.py`,
starts an isolated 3-master Redis Cluster (7401-7403, appendfsync=always) and 3-node RabbitMQ
Stream cluster (15552-15554, replicas=3), launches the packaged Spring Boot jar on port 18080
with Load.java as an independent HTTP/1.1 Keep-Alive + JMX load client, samples HTTP completion,
MySQL order completion, Redis write-back settlement, and InnoDB lock waits in parallel, and
tears down all temporary processes, containers, and databases on exit.
"""

from __future__ import annotations

import argparse
import base64
import collections
import csv
import itertools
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


def pct(values: list[float], rank_pct: int) -> float | None:
    if not values:
        return None
    s = sorted(values)
    return round(s[max(0, min(len(s) - 1, math.ceil(len(s) * rank_pct / 100) - 1))], 4)


def classify_reply(r: dict) -> str:
    code_http = int(r.get("http", 0))
    if code_http <= 0:
        return "TRANSPORT"
    st = str(r.get("status", ""))
    reason = str(r.get("reason", ""))
    msg = str(r.get("msg", ""))
    hot_raw = msg.split("热点申请未受理：", 1)[1].strip() if "热点申请未受理：" in msg else ""
    if code_http == 202 and st == "ACCEPTED":
        return "ACCEPTED"
    if code_http == 200 and st == "CONFIRMED":
        return "CONFIRMED"
    if code_http == 200 and st == "SUCCEEDED":
        return "SUCCEEDED"
    if code_http == 503 and st == "UNKNOWN":
        return "UNKNOWN"
    if code_http == 409:
        if reason == "FULL" or hot_raw == "FULL" or "名额不足" in msg or "已满" in msg:
            return "FULL"
        if reason == "USER_PENDING" or hot_raw == "USER_PENDING":
            return "USER_PENDING"
        if (
            reason == "DUPLICATE"
            or "已经预约过该场次" in msg
            or "重复预约" in msg
            or "数据已存在，请勿重复提交" in msg
        ):
            return "DUPLICATE"
        if "与其他请求冲突" in msg or "锁" in msg or "繁忙" in msg:
            return "LOCK"
        return "OTHER409"
    if code_http >= 500:
        return "OTHER5XX"
    return "OTHER"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--source-schema",
        default=None,
        help="Seeded MySQL schema to clone (defaults to localhub_seed if present, else localhub)",
    )
    parser.add_argument(
        "--smoke-only",
        action="store_true",
        help="Verify ADMIN JWT hotspot registration (READY) and 1 mini sync + 1 mini hot round, then exit",
    )
    args = parser.parse_args()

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

    busy = {x.laddr.port for x in psutil.net_connections(kind="tcp") if x.status == "LISTEN" and x.laddr.port in PORTS}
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
        prep_cmd = [sys.executable, "-B", str(REPO_ROOT / "scripts" / "prepare-hot-reservation-baseline.py"), "--refresh-test-hotspots"]
        if args.source_schema:
            prep_cmd.extend(["--source-schema", args.source_schema])
        prep = sp.run(prep_cmd, env=clean_env | dbvars, capture_output=True, text=True, encoding="utf-8", check=True)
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
            for node_idx in range(1, 4):
                sp.run([*compose_cmd, "up", "-d", f"rabbit{node_idx}"], env=clean_env, check=True)
                for _ in range(90):
                    chk = sp.run(
                        [*compose_cmd, "exec", "-T", "--user", "rabbitmq", "rabbit1", "rabbitmqctl", "cluster_status", "--formatter", "json"],
                        env=clean_env,
                        capture_output=True,
                        text=True,
                    )
                    if chk.returncode == 0 and set(json.loads(chk.stdout).get("running_nodes", [])) == {
                        f"rabbit@hot-rmq-{n}" for n in range(1, node_idx + 1)
                    }:
                        break
                    time.sleep(1.0)
                else:
                    raise RuntimeError(f"RabbitMQ cluster node {node_idx} did not join in time.")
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
            rd = {p: redis.Redis(host="127.0.0.1", port=p, decode_responses=True, socket_timeout=3) for p in (7401, 7402, 7403)}
            slots = [(int(x[0]), int(x[1]), int(x[2][1])) for x in rd[7401].execute_command("CLUSTER SLOTS")]

            def redis_node(key: str):
                slot = redis.crc.key_slot(key.encode("utf-8"))
                return rd[next(port for a, b, port in slots if a <= slot <= b)]

            def redis_state(sid: int) -> dict:
                prefix = f"localhub:reservation:{{{sid}}}:"
                pipe = redis_node(prefix + "state").pipeline(transaction=False)
                pipe.hmget(prefix + "state", ["generation", "phase", "dbRemaining", "pendingCount", "waiting"])
                for k in ("requests", "users"):
                    pipe.hget(prefix + k, "_generation")
                pipe.hlen(prefix + "users")
                for k in ("publish-pending", "inflight"):
                    pipe.zcard(prefix + k)
                    pipe.zscore(prefix + k, "_")
                a, rg, ug, n_u, p_c, px, f_c, fx = pipe.execute()
                valid = a[0] is not None and a[0] == rg == ug and px == fx == 0 and all(v is not None for v in a)
                return {
                    "valid": valid,
                    "generation": int(a[0]) if a[0] else None,
                    "phase": a[1],
                    "remaining": a[2],
                    "pending": a[3],
                    "waiting": a[4],
                    "users": n_u - 1,
                    "publish": p_c - int(px is not None),
                    "inflight": f_c - int(fx is not None),
                }

            def redis_clear(s: dict, gen: int, rem: int) -> bool:
                return (
                    s["valid"]
                    and s["generation"] == gen
                    and s["phase"] == "READY"
                    and s["remaining"] == str(rem)
                    and s["pending"] == s["waiting"] == "0"
                    and s["users"] == s["publish"] == s["inflight"] == 0
                )

            app_unpack = work_dir / "app"
            with zipfile.ZipFile(jar_path) as zf:
                zf.extractall(app_unpack)
            shutil.copy2(BENCH_DIR / "Load.java", work_dir / "Load.java")
            cp_sep = ";" if os.name == "nt" else ":"
            cp = f".{cp_sep}{app_unpack / 'BOOT-INF' / 'classes'}{cp_sep}{app_unpack / 'BOOT-INF' / 'lib' / '*'}"
            sp.run(["javac", "-encoding", "UTF-8", "-cp", cp, str(work_dir / "Load.java")], cwd=work_dir, check=True)

            jwt_b64 = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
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
            jvm_tmp_flags = ["-Djava.io.tmpdir=.", "-Djdk.net.unixdomain.tmpdir=.", "-Dfile.encoding=UTF-8"]
            app_proc = sp.Popen(
                ["java", *jvm_tmp_flags, "-jar", str(jar_path), *(f"--{k}={v}" for k, v in settings.items())],
                env=app_env,
                stdout=sp.DEVNULL,
                stderr=sp.DEVNULL,
                cwd=work_dir,
            )
            for _ in range(180):
                if app_proc.poll() is not None:
                    raise RuntimeError("Spring Boot benchmark instance exited prematurely.")
                try:
                    r_h = requests.get("http://127.0.0.1:18080/actuator/health", timeout=1.0)
                    r_c = requests.get("http://127.0.0.1:18080/api/categories", timeout=1.0)
                    if r_h.status_code == 200 and r_c.status_code == 200:
                        break
                except requests.RequestException:
                    pass
                time.sleep(0.5)
            else:
                raise RuntimeError("Timed out waiting for Spring Boot benchmark instance on 18080.")

            client_proc = sp.Popen(
                [
                    "java",
                    *jvm_tmp_flags,
                    "-Djdk.httpclient.disableRetryConnect=true",
                    "-Djdk.httpclient.enableAllMethodRetry=false",
                    "-cp",
                    cp,
                    "Load",
                    str(app_proc.pid),
                ],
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
                        err_txt = client_proc.stderr.read() if client_proc.stderr else ""
                        raise RuntimeError(f"Load client exited unexpectedly: {err_txt.strip()}")
                    if s[0] in '[{' or s[0].isdigit() or s[0] == '"':
                        return json.loads(s)

            jmx_info = recv_json()
            print(f"[bench] attached JMX (hikari/timeout/tomcat) = {jmx_info[:3]}", flush=True)

            # Issue ADMIN token via real Java JwtTokenIssuer inside Load.java
            send_client(f"token {admin_id} ADMIN {admin_ver}")
            admin_jwt = recv_json()
            admin_headers = {"Authorization": f"Bearer {admin_jwt}"}
            init_chk = requests.get("http://127.0.0.1:18080/api/admin/hot-sessions", headers=admin_headers, timeout=5)
            init_chk.raise_for_status()
            print(f"[bench] verified ADMIN JWT auth -> HTTP {init_chk.status_code}", flush=True)

            def clock_offset_ns() -> int:
                samples = []
                for _ in range(5):
                    ta = time.perf_counter_ns()
                    send_client("clock")
                    jc = int(recv_json())
                    tb = time.perf_counter_ns()
                    samples.append((tb - ta, (ta + tb) // 2 - jc))
                return min(samples)[1]

            def global_counters(conn) -> dict[str, int]:
                return {
                    k.lower(): int(v)
                    for k, v in q(conn, "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time')")
                }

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
                for _ in range(160):
                    st = requests.get(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=5).json()["data"]
                    if st["phase"] == "READY":
                        diag = requests.get(
                            f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}/publish-backlog", headers=admin_headers, timeout=5
                        ).json()["data"]
                        gen = int(st["generation"])
                        if diag["stream"]["localConsumerActive"] and redis_clear(redis_state(sid), gen, cap):
                            return sid, gen
                    time.sleep(0.4)
                raise RuntimeError(f"Hot session {sid} did not become READY.")

            out_rows: list[dict[str, object]] = []

            def run_round(label: str, c: int, hot: bool, *, custom_load: tuple[int, int, int] | None = None) -> None:
                special = label.startswith("C")
                n, cap, target = custom_load if custom_load else ((50, 10, 1) if special else (2000, 400, 400))
                sid, gen = new_session(cap, hot)
                offset = clock_offset_ns()
                batch_users = users[: 1 if special else n]
                send_client(f"{c} {n} {'B' if hot else 'A'} {sid} {label}\n" + "\n".join(f"{u} {v}" for u, v in batch_users))
                _, tout_before = recv_json()

                # Launch independent parallel background samplers BEFORE HTTP burst starts
                stop_evt = threading.Event()
                http_done_evt = threading.Event()
                settled_evt = threading.Event()
                lock_samples: list[tuple[int, dict[str, int]]] = []
                prog_samples: list[dict[str, object]] = []
                sampler_errors: list[tuple[str, BaseException]] = []

                def lock_loop() -> None:
                    try:
                        with db_conn(schema) as lcn:
                            while not stop_evt.is_set():
                                rows_l = q(
                                    lcn,
                                    """SELECT l.OBJECT_NAME, COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
                                       FROM performance_schema.data_lock_waits w
                                       JOIN performance_schema.data_locks l ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                                       WHERE l.OBJECT_SCHEMA = DATABASE() GROUP BY l.OBJECT_NAME""",
                                )
                                lock_samples.append((time.perf_counter_ns(), {str(k): int(v) for k, v in rows_l}))
                                stop_evt.wait(0.010)
                    except BaseException as exc:
                        sampler_errors.append(("lock_loop", exc))
                        stop_evt.set()
                        settled_evt.set()

                def progress_loop() -> None:
                    try:
                        with db_conn(schema) as pcn:
                            while not stop_evt.is_set():
                                orders_cnt, res_cnt, unsynced_cnt, succ_cnt = q(
                                    pcn,
                                    """SELECT (SELECT COUNT(*) FROM reservation_order WHERE session_id=%s AND status='CONFIRMED'),
                                              COUNT(*), COUNT(IF(redis_synced=0,1,NULL)), COUNT(IF(status='SUCCEEDED',1,NULL))
                                       FROM hot_command_result WHERE session_id=%s AND generation=%s AND command_type='RESERVE'""",
                                    (sid, sid, gen),
                                )[0]
                                db_ts = time.perf_counter_ns()
                                r_st = redis_state(sid) if hot else None
                                end_ts = time.perf_counter_ns()
                                snap = {
                                    "orders": int(orders_cnt),
                                    "results": int(res_cnt),
                                    "unsynced": int(unsynced_cnt),
                                    "success": int(succ_cnt),
                                    "db_ns": db_ts,
                                    "redis": r_st,
                                    "ns": end_ts,
                                }
                                prog_samples.append(snap)
                                if (
                                    http_done_evt.is_set()
                                    and snap["orders"] == target
                                    and (not hot or (snap["success"] == target and snap["unsynced"] == 0 and redis_clear(r_st, gen, cap - target)))
                                ):
                                    settled_evt.set()
                                stop_evt.wait(0.025)
                    except BaseException as exc:
                        sampler_errors.append(("progress_loop", exc))
                        stop_evt.set()
                        settled_evt.set()

                t_lock = threading.Thread(target=lock_loop, name=f"lock-sampler-{label}", daemon=True)
                t_prog = threading.Thread(target=progress_loop, name=f"prog-sampler-{label}", daemon=True)
                t_lock.start()
                t_prog.start()
                startup_deadline = time.monotonic() + 5.0
                while not (lock_samples and prog_samples):
                    if sampler_errors:
                        stop_evt.set()
                        src_name, err = sampler_errors[0]
                        raise RuntimeError(f"Background sampler {src_name} failed during startup on {label}: {err}") from err
                    if not t_lock.is_alive() or not t_prog.is_alive():
                        stop_evt.set()
                        raise RuntimeError(
                            f"Background sampler exited before initial sample on {label} "
                            f"(lock_alive={t_lock.is_alive()}, prog_alive={t_prog.is_alive()})"
                        )
                    if time.monotonic() >= startup_deadline:
                        stop_evt.set()
                        raise TimeoutError(
                            f"Timed out waiting 5.0s for background samplers on {label} "
                            f"(lock_samples={len(lock_samples)}, prog_samples={len(prog_samples)})"
                        )
                    time.sleep(0.005)

                c_pre = global_counters(cn)
                send_client("go")
                t0, t1 = recv_json()
                http_done_evt.set()
                c_http = global_counters(cn)
                if not settled_evt.wait(60.0):
                    stop_evt.set()
                    if sampler_errors:
                        src_name, err = sampler_errors[0]
                        raise RuntimeError(f"Background sampler {src_name} failed during {label}: {err}") from err
                    raise RuntimeError(f"Timed out waiting for DB/Redis settlement on {label}")
                if sampler_errors:
                    stop_evt.set()
                    src_name, err = sampler_errors[0]
                    raise RuntimeError(f"Background sampler {src_name} failed during {label}: {err}") from err
                c_end = global_counters(cn)
                stop_evt.set()
                send_client("stop")
                jmx_samples, tout_after = recv_json()
                t_lock.join(timeout=2.0)
                t_prog.join(timeout=2.0)
                reqs = [recv_json() for _ in range(n)]

                def to_ms(py_ns: int) -> float:
                    return round((py_ns - offset - t0) / 1e6, 4)

                http_ms = round((t1 - t0) / 1e6, 4)
                rps = round(n * 1e9 / (t1 - t0), 4)
                all_lat = [(r["end"] - r["start"]) / 1e6 for r in reqs]
                cats = collections.Counter(classify_reply(r) for r in reqs)
                pos_lat = [(r["end"] - r["start"]) / 1e6 for r in reqs if classify_reply(r) in ("CONFIRMED", "ACCEPTED", "SUCCEEDED")]
                full_lat = [(r["end"] - r["start"]) / 1e6 for r in reqs if classify_reply(r) == "FULL"]

                db_ms = next((to_ms(int(x["db_ns"])) for x in prog_samples if int(x["orders"]) == target), None)
                sync_ms = (
                    next(
                        (
                            to_ms(int(x["ns"]))
                            for x in prog_samples
                            if int(x["orders"]) == target
                            and int(x["success"]) == target
                            and int(x["unsynced"]) == 0
                            and redis_clear(x["redis"], gen, cap - target)
                        ),
                        None,
                    )
                    if hot
                    else None
                )
                tail_ms = round(sync_ms - db_ms, 4) if (hot and sync_ms is not None and db_ms is not None) else None
                done_ms = max(http_ms, db_ms) if db_ms is not None else http_ms
                complete_ms = max(done_ms, sync_ms) if (hot and sync_ms is not None) else done_ms
                events = sorted((r[k], v) for r in reqs for k, v in (("start", 1), ("end", -1)))
                peak_conc = max(itertools.accumulate(v for _, v in events))

                rem = int(q(cn, "SELECT remaining_capacity FROM activity_session WHERE id=%s", (sid,))[0][0])
                orders_final = int(q(cn, "SELECT COUNT(*) FROM reservation_order WHERE session_id=%s AND status='CONFIRMED'", (sid,))[0][0])
                dup = int(
                    q(
                        cn,
                        "SELECT COUNT(*) - COUNT(DISTINCT user_id) FROM reservation_order WHERE session_id=%s AND status='CONFIRMED'",
                        (sid,),
                    )[0][0]
                )
                outbox_final = int(
                    q(
                        cn,
                        """SELECT COUNT(*)
                           FROM outbox_event e
                           JOIN reservation_order o ON e.dedup_key = CONCAT('RESERVATION_CONFIRMED:', o.id)
                           WHERE o.session_id=%s""",
                        (sid,),
                    )[0][0]
                )
                cmd_row = q(
                    cn,
                    """SELECT COUNT(*),
                              COALESCE(SUM(CASE WHEN status='SUCCEEDED' THEN 1 ELSE 0 END), 0),
                              COALESCE(SUM(CASE WHEN status<>'SUCCEEDED' THEN 1 ELSE 0 END), 0)
                       FROM hot_command_result
                       WHERE session_id=%s AND generation=%s AND command_type='RESERVE'""",
                    (sid, gen),
                )[0]
                cmd_total, cmd_succ, cmd_fail = int(cmd_row[0]), int(cmd_row[1]), int(cmd_row[2])
                active_locks = [(to_ms(ts), mp) for ts, mp in lock_samples if ts >= t0 + offset]
                sess_lock_peak = max((mp.get("activity_session", 0) for _, mp in active_locks), default=0)
                hk_peak = max((int(s[1]) for s in jmx_samples), default=0)
                busy_peak = max((int(s[3]) for s in jmx_samples), default=0)
                gc_n = int(jmx_samples[-1][4]) - int(jmx_samples[0][4])
                gc_ms = int(jmx_samples[-1][5]) - int(jmx_samples[0][5])
                tout_delta = 0
                if tout_before != "na" and tout_after != "na":
                    tout_delta = int(json.loads(tout_after)["measurements"][0]["value"] - json.loads(tout_before)["measurements"][0]["value"])

                if hot:
                    requests.delete(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=10).raise_for_status()
                    for _ in range(120):
                        st = requests.get(f"http://127.0.0.1:18080/api/admin/hot-sessions/{sid}", headers=admin_headers, timeout=5).json()["data"]
                        if st["phase"] == "DISABLED":
                            break
                        time.sleep(0.3)

                base_ok = (
                    sum(cats.values()) == n
                    and orders_final == target
                    and rem == cap - target
                    and dup == 0
                    and cats["OTHER409"] == 0
                    and cats["OTHER5XX"] == 0
                    and cats["TRANSPORT"] == 0
                    and cats["OTHER"] == 0
                )
                if not hot:
                    if label == "C1-A":
                        scenario_ok = (
                            cats["CONFIRMED"] == target
                            and cats["DUPLICATE"] + cats["LOCK"] == n - target
                            and cmd_total == 0
                            and outbox_final == 0
                        )
                    else:
                        scenario_ok = (
                            cats["CONFIRMED"] == target
                            and cats["FULL"] == n - target
                            and cmd_total == 0
                            and outbox_final == 0
                        )
                else:
                    if label == "C1-B":
                        scenario_ok = (
                            cats["ACCEPTED"] >= 1
                            and cats["ACCEPTED"] + cats["UNKNOWN"] + cats["USER_PENDING"] == n
                            and cmd_succ == target
                            and cmd_total == cmd_succ + cmd_fail
                            and cmd_total >= 1
                            and outbox_final == target
                        )
                    elif label == "C2-B":
                        scenario_ok = (
                            cats["ACCEPTED"] + cats["SUCCEEDED"] >= 1
                            and cats["ACCEPTED"] + cats["SUCCEEDED"] + cats["UNKNOWN"] == n
                            and cmd_total == 1
                            and cmd_succ == target
                            and cmd_fail == 0
                            and outbox_final == target
                        )
                    else:
                        scenario_ok = (
                            cats["ACCEPTED"] + cats["UNKNOWN"] == target
                            and cats["FULL"] == n - target
                            and cmd_total == target
                            and cmd_succ == target
                            and cmd_fail == 0
                            and outbox_final == target
                        )
                passed = int(base_ok and scenario_ok)
                row = {
                    "label": label,
                    "sid": sid,
                    "c": c,
                    "hot": int(hot),
                    "n": n,
                    "http": http_ms,
                    "rps": rps,
                    "p50": pct(all_lat, 50),
                    "p95": pct(all_lat, 95),
                    "p99": pct(all_lat, 99),
                    "yes50": pct(pos_lat, 50),
                    "yes95": pct(pos_lat, 95),
                    "yes99": pct(pos_lat, 99),
                    "full50": pct(full_lat, 50),
                    "full95": pct(full_lat, 95),
                    "full99": pct(full_lat, 99),
                    "peak": peak_conc,
                    "ACCEPTED": cats["ACCEPTED"],
                    "CONFIRMED": cats["CONFIRMED"],
                    "SUCCEEDED": cats["SUCCEEDED"],
                    "FULL": cats["FULL"],
                    "DUPLICATE": cats["DUPLICATE"],
                    "USER_PENDING": cats["USER_PENDING"],
                    "LOCK": cats["LOCK"],
                    "OTHER409": cats["OTHER409"],
                    "UNKNOWN": cats["UNKNOWN"],
                    "OTHER5XX": cats["OTHER5XX"],
                    "TRANSPORT": cats["TRANSPORT"],
                    "OTHER": cats["OTHER"],
                    "orders": orders_final,
                    "remaining": rem,
                    "outbox": outbox_final,
                    "commands": cmd_total,
                    "success": cmd_succ,
                    "failed": cmd_fail,
                    "duplicates": dup,
                    "over": max(0, orders_final - cap),
                    "db": db_ms,
                    "ordersSec": round(target * 1000.0 / db_ms, 4) if db_ms and db_ms > 0 else None,
                    "sync": sync_ms,
                    "tail": tail_ms,
                    "complete": complete_ms,
                    "writeback": max((int(x["unsynced"]) for x in prog_samples), default=0) if hot else None,
                    "activity_session": sess_lock_peak,
                    "waits": c_end["innodb_row_lock_waits"] - c_pre["innodb_row_lock_waits"],
                    "waitsHTTP": c_http["innodb_row_lock_waits"] - c_pre["innodb_row_lock_waits"],
                    "waitMs": c_end["innodb_row_lock_time"] - c_pre["innodb_row_lock_time"],
                    "hk": hk_peak,
                    "busy": busy_peak,
                    "gcN": gc_n,
                    "gcMs": gc_ms,
                    "timeout": tout_delta,
                    "pass": passed,
                }
                out_rows.append(row)
                print(
                    f"[round] {label}: rps={rps:.1f} p95={row['p95']} yes95={row['yes95']} full95={row['full95']} "
                    f"http={http_ms} db={db_ms} sync={sync_ms} orders={orders_final} outbox={outbox_final} "
                    f"FULL={cats['FULL']} DUP={cats['DUPLICATE']} PEND={cats['USER_PENDING']} OTHER409={cats['OTHER409']} pass={passed}",
                    flush=True,
                )
                if not passed:
                    raise RuntimeError(f"Reconciliation check failed on {label}: {row}")

            if args.smoke_only:
                run_round("SMOKE-A", 10, False, custom_load=(20, 10, 10))
                run_round("SMOKE-B", 10, True, custom_load=(20, 10, 10))
                run_round("C1-A", 50, False)
                run_round("C1-B", 50, True)
                run_round("C2-B", 50, True)
                send_client("exit")
                print("[bench] smoke verification passed.", flush=True)
                return

            for idx_r, cs in enumerate([[50, 100, 200], [50, 100, 200], [100, 200, 50], [200, 50, 100]]):
                for c in cs:
                    seq = "BA" if (c == 100) == (idx_r % 2 == 1) else "AB"
                    for side in seq:
                        run_round(f"{side}{c}-{'W' if idx_r == 0 else idx_r}", c, side == "B")
            for sp_name in ("C1-A", "C1-B", "C2-B"):
                run_round(sp_name, 50, sp_name.endswith("B"))

            send_client("exit")
            rounds_out = BENCH_DIR / "results" / "reproduced_rounds.csv"
            with rounds_out.open("w", newline="", encoding="utf-8") as f:
                writer = csv.DictWriter(f, fieldnames=list(out_rows[0].keys()))
                writer.writeheader()
                writer.writerows(out_rows)

            summary_out = BENCH_DIR / "results" / "reproduced_summary.csv"
            metric_keys = [k for k in out_rows[0].keys() if k not in ("label", "sid", "c", "hot", "n")]
            sum_rows: list[dict[str, object]] = []
            for grp in ("A50", "B50", "A100", "B100", "A200", "B200"):
                grp_rounds = [r for r in out_rows if str(r["label"]) in (f"{grp}-1", f"{grp}-2", f"{grp}-3")]
                for mk in metric_keys:
                    vals = [float(r[mk]) for r in grp_rounds if r[mk] is not None]
                    if len(vals) == 3:
                        sum_rows.append(
                            {
                                "group": grp,
                                "metric": mk,
                                "median": statistics.median(vals),
                                "min": min(vals),
                                "max": max(vals),
                                "r1": vals[0],
                                "r2": vals[1],
                                "r3": vals[2],
                            }
                        )
            with summary_out.open("w", newline="", encoding="utf-8") as f:
                writer = csv.DictWriter(f, fieldnames=["group", "metric", "median", "min", "max", "r1", "r2", "r3"])
                writer.writeheader()
                writer.writerows(sum_rows)
            print(f"[bench] complete -> {rounds_out} & {summary_out}", flush=True)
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
