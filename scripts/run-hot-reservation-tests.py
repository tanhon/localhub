"""在独立种子副本、Redis Cluster 和三节点 RabbitMQ 中验证热点写侧，结束后清理本次资源。

需要 Python/PyYAML、Java 21、Maven、MySQL CLI、Windows Redis CLI、PowerShell 和 Docker。
私有数据库连接从 application-secret.yml 或环境读取，不打印密码。不会切换正式热点模式。
"""
from pathlib import Path
import argparse
from contextlib import ExitStack
import json
import os
import re
import shutil
import socket
import subprocess
import tempfile
import time
import yaml

ROOT = Path(__file__).resolve().parent.parent
COMPOSE = ROOT / "scripts/hot-reservation-test/compose.yml"
PROJECT = "localhub-hot-it"


def run(args, **kwargs):
    return subprocess.run([str(a) for a in args], cwd=ROOT, check=True, **kwargs)


def start_cluster(compose):
    # 让种子节点先完成初始化，再逐个加入，避免冷启动时各节点抢先形成单节点集群。
    for index in (1, 2, 3):
        run([*compose, "up", "-d", f"rabbit{index}"])
        expected = {f"rabbit@hot-rmq-{n}" for n in range(1, index + 1)}
        deadline = time.monotonic() + 60
        while True:
            try:
                with socket.create_connection(("127.0.0.1", 15551 + index), timeout=1):
                    pass
                result = subprocess.run(
                    [str(a) for a in [*compose, "exec", "-T", "--user", "rabbitmq", "rabbit1", "rabbitmqctl", "cluster_status", "--formatter", "json"]],
                    capture_output=True, text=True, encoding="utf-8", timeout=10,
                )
                if result.returncode == 0 and set(json.loads(result.stdout)["running_nodes"]) == expected:
                    break
            except (OSError, subprocess.TimeoutExpired, json.JSONDecodeError):
                pass
            if time.monotonic() > deadline:
                run([*compose, "logs", "--tail", "15"])
                raise RuntimeError(f"RabbitMQ 第 {index} 个节点未在 60 秒内就绪。")
            time.sleep(2)


def stop_redis():
    for port in (7401, 7402, 7403):
        subprocess.run(["redis-cli", "-p", str(port), "SHUTDOWN", "NOSAVE"], capture_output=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--benchmark", choices=("before", "after"), help="按同一负载测量调整前后")
    modes.add_argument("--barrier-probe", action="store_true", help="测量发布确认延迟与暂停屏障的影响")
    modes.add_argument("--retry-tuning", choices=("baseline", "tuned"), help="对照当前配置的并发与补发性能")
    args = parser.parse_args()
    env = os.environ.copy()
    secret = ROOT / "application-secret.yml"
    if secret.exists():
        for key, value in yaml.safe_load(secret.read_text(encoding="utf-8")).items():
            if key.startswith("LOCALHUB_DB_"):
                env.setdefault(key, str(value))
    if not env.get("LOCALHUB_DB_PASSWORD"):
        raise SystemExit("请先配置 LOCALHUB_DB_PASSWORD。")
    compose = ["docker", "compose", "-p", PROJECT, "-f", COMPOSE]
    existing = run([*compose, "ps", "-a", "-q"], capture_output=True, text=True).stdout.strip()
    if existing:
        raise SystemExit("localhub-hot-it 已有容器；请先检查并清理旧的测试资源。")
    for port in (7401, 7402, 7403, 17401, 17402, 17403, 15552, 15553, 15554, 15682):
        with socket.socket() as connection:
            if connection.connect_ex(("127.0.0.1", port)) == 0:
                raise SystemExit(f"测试端口 {port} 已占用，未启动测试。")
    env["MYSQL_PWD"] = env["LOCALHUB_DB_PASSWORD"]
    mysql = ["mysql", "-h127.0.0.1", "-u" + env.get("LOCALHUB_DB_USERNAME", "root")]
    with ExitStack() as cleanup:
        clone = subprocess.run(
            ["python", "scripts/prepare-hot-reservation-baseline.py", "--refresh-test-hotspots"],
            cwd=ROOT, env=env, stdout=subprocess.PIPE, text=True, encoding="utf-8",
        )
        schema_match = re.search(r"^BENCH_SCHEMA=(localhub_bench_[0-9a-f]{12})$", clone.stdout, re.MULTILINE)
        if schema_match:
            schema = schema_match.group(1)
            cleanup.callback(run, [*mysql, "-e", f"DROP DATABASE `{schema}`"], env=env)
        clone.check_returncode()
        if not schema_match:
            raise RuntimeError("未找到隔离数据库名。")
        print("使用隔离数据库：", schema, flush=True)
        with (ROOT / "src/main/resources/db/mysql/schema.sql").open("rb") as stream:
            run([*mysql, schema], stdin=stream, env=env)
        cleanup.callback(run, [*compose, "down", "-v"])
        start_cluster(compose)
        powershell = shutil.which("pwsh") or shutil.which("powershell")
        if not powershell:
            raise SystemExit("未找到 PowerShell（pwsh 或 powershell）。")
        target = ROOT / "target"
        target.mkdir(exist_ok=True)
        data = cleanup.enter_context(tempfile.TemporaryDirectory(prefix="hot-it-redis-", dir=target))
        run([powershell, "-NoProfile", "-File", "scripts/start-local-redis-cluster.ps1", "-FirstPort", "7401", "-DataDirectory", data])
        cleanup.callback(stop_redis)
        # Windows Redis CLI 从标准输入读取命令时才会保留哈希标签的花括号。
        run(["redis-cli", "-e", "-c", "-p", "7401"],
            input="SET localhub:auth:{auth-revocation}:ready 1 NX\n", text=True)
        # 本机 Windows AF_UNIX 临时路径兼容设置，只作用于测试 JVM。
        env["JAVA_TOOL_OPTIONS"] = env.get("JAVA_TOOL_OPTIONS", "") + " -Djdk.net.unixdomain.tmpdir=" + (ROOT / "target").as_posix()
        mvn = shutil.which("mvn")
        log_name = "hot-reservation-verification.log"
        test_args = [
            "-Dtest=AgentActionHotIT,HotReservationIT,HotReservationControllerTest,HotReservationServiceImplTest,"
            "HotSessionMaintenanceServiceImplTest,HotReservationProcessorImplTest,"
            "HotStreamConsumerLoopTest,HotSessionPhaseTest,HotRedisCacheTest,PublicActivityDetailCacheIT"
        ]
        if args.benchmark:
            log_name = f"hot-benchmark-{args.benchmark}.log"
            test_args = ["-Dtest=HotReservationIT#measureHotReservationLoad",
                         f"-Dlocalhub.hot.benchmark.output={args.benchmark}"]
        if args.barrier_probe:
            log_name = "hot-reservation-barrier-probe.log"
            test_args = ["-Dtest=HotReservationIT#measurePublishBacklogAcrossPause",
                         "-Dlocalhub.hot.barrier.probe=true"]
        if args.retry_tuning:
            label = f"retry-{args.retry_tuning}"
            log_name = f"hot-benchmark-{label}.log"
            test_args = ["-Dtest=HotReservationIT#measureHotReservationLoad+measurePublishBacklogAcrossPause",
                         f"-Dlocalhub.hot.benchmark.output={label}",
                         "-Dlocalhub.hot.barrier.probe=true",
                         f"-Dlocalhub.hot.barrier.output={label}"]
        with (ROOT / "target" / log_name).open("w", encoding="utf-8") as output:
            # 热点集成测试显式启用隔离 Stream，其余测试禁止从 local 配置连接日常集群。
            run([mvn, f"-Dlocalhub.benchmark.schema={schema}", "-Dlocalhub.hot-reservation.enabled=false",
                 *test_args, "test"],
                env=env, stdout=output, stderr=subprocess.STDOUT)
    print("热点测试通过，隔离资源已清理；日志与测量结果位于 target/。", flush=True)


if __name__ == "__main__":
    main()
