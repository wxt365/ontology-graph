"""单机 Doris 规模与并发采样，创建随机库和独立服务，校验每次成功查询后统计性能。"""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, wait
from datetime import datetime, timezone
import hashlib
import http.client
import json
import math
import os
import platform
from pathlib import Path
import re
import shutil
import subprocess
import threading
import time
import uuid
from urllib.parse import urlsplit
import zipfile


QUERIES = {
    "point": "MATCH (n:person {id:$seed}) RETURN n.id,n.name",
    "one-hop": "MATCH (:person {id:$seed})-[:links]->(n:person) RETURN n.id ORDER BY n.id",
    "two-hop-count": "MATCH (:person {id:$seed})-[:links]->(:person)-[:links]->(n:person) RETURN count(*) AS total",
    "five-hop": "MATCH (:person {id:$seed})-[:next]->(:person)-[:next]->(:person)-[:next]->(:person)-[:next]->(:person)-[:next]->(n:person) RETURN n.id",
    "variable": "MATCH (:person {id:$seed})-[:next*1..5]->(n:person) RETURN n.id ORDER BY n.id",
    "shortest": "MATCH (a:person {id:$seed}),(b:person {id:$target}),p=shortestPath((a)-[:next*..5]->(b)) RETURN length(p) AS distance",
}


def expected_rows(name, seed, fanout):
    # 种子仅为 0..31，工具要求至少 1000 点，所选查询不会越过环形图的边界。
    if name == "point":
        return [[seed, "person-" + str(seed)]]
    if name == "one-hop":
        return [[seed + offset] for offset in range(1, fanout + 1)]
    if name == "two-hop-count":
        return [[fanout * fanout]]
    if name == "five-hop":
        return [[seed + 5]]
    if name == "variable":
        return [[seed + offset] for offset in range(1, 6)]
    if name == "shortest":
        return [[5]]
    raise ValueError("未知查询场景")


def percentile(values, quantile):
    return sorted(values)[max(0, math.ceil(len(values) * quantile) - 1)] if values else None


def checked_response(status, value, name, seed, fanout):
    if status == 503 and value.get("code") == "QUERY_BUSY":
        return "busy"
    if status != 200:
        return str(status) + ":" + str(value.get("code", "UNKNOWN"))[:80]
    if value.get("version") != 1 or value.get("truncated") is not False:
        return "INVALID_VERSION_OR_TRUNCATION"
    if value.get("rows") != expected_rows(name, seed, fanout):
        return "RESULT_MISMATCH"
    return "success"


def metric(text, name, label=""):
    values = [float(match.group(2)) for match in re.finditer(
        r"^" + re.escape(name) + r"(?:\{([^\n]*)\})? ([^ \n]+)", text, re.MULTILINE)
        if label in (match.group(1) or "")]
    return sum(values) if values else None


class Service:
    data_helper = "tools/DorisPerformanceData.java"
    server_arguments = ()

    def __init__(self, jar, output):
        self.output = output
        self.process = None
        self.log = None
        self.api = self.management = None
        self.jar = output / "service.jar"
        shutil.copyfile(jar, self.jar)
        self.jar.chmod(0o444)
        self.database = "graph_perf_" + uuid.uuid4().hex
        self.java = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
        self.libs = output / "libs"
        self.libs.mkdir()
        with zipfile.ZipFile(jar) as archive:
            for name in archive.namelist():
                if name.startswith("BOOT-INF/lib/") and Path(name).name.startswith(
                        ("mysql-connector-j-", "jackson-core-", "jackson-databind-", "jackson-annotations-")):
                    (self.libs / Path(name).name).write_bytes(archive.read(name))

    def data(self, action, *args):
        result = subprocess.run([self.java, "-cp", str(self.libs / "*"),
                                 self.data_helper, action, self.database, *map(str, args)],
                                capture_output=True, text=True, timeout=240)
        if result.returncode:
            # 不把含连接信息的 JDBC 异常原文写进可分享报告。
            detail = result.stderr
            for private in (os.environ.get("GRAPH_PASSWORD"), os.environ.get("DORIS_TEST_URL")):
                if private:
                    detail = detail.replace(private, "<redacted>")
            (self.output / ("helper-" + action + ".log")).write_text(detail[:16384])
            raise RuntimeError("数据准备/对照/清理失败，操作=" + action)
        return json.loads(result.stdout)

    def start(self):
        env = {key: value for key, value in os.environ.items() if not key.startswith("GRAPH_")}
        uri = urlsplit(os.environ["DORIS_TEST_URL"].removeprefix("jdbc:"))
        env.update(GRAPH_JDBC_URL="jdbc:mysql://" + uri.netloc + "/" + self.database + ("?" + uri.query if uri.query else ""),
                   GRAPH_USER=os.environ["GRAPH_USER"], GRAPH_PASSWORD=os.environ["GRAPH_PASSWORD"],
                   GRAPH_HTTP_PORT="0", GRAPH_MANAGEMENT_PORT="0", GRAPH_BOLT_ENABLED="false",
                   GRAPH_STATE_DIR=str(self.output / "schemas"))
        self.log = (self.output / "server.log").open("w")
        self.process = subprocess.Popen([self.java, "-Xms128m", "-Xmx512m", "-XX:MaxDirectMemorySize=128m",
                                        "-Xlog:gc:file=" + str(self.output / "gc.log"),
                                        "-jar", str(self.jar), *self.server_arguments], env=env, stdout=self.log, stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline and self.process.poll() is None:
            ports = re.findall(r"Tomcat started on port (\d+)", (self.output / "server.log").read_text())
            if len(ports) == 2:
                self.api, self.management = map(int, ports)
                return
            time.sleep(.1)
        raise RuntimeError("独立服务未能启动")

    def request(self, port, method, path, body=None, headers=None):
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=40)
        try:
            connection.request(method, path, json.dumps(body) if body is not None else None,
                               {"Content-Type": "application/json"} | (headers or {}))
            response = connection.getresponse()
            raw = response.read()
            return response.status, raw
        finally:
            connection.close()

    def profile(self, name, fanout):
        # 在计时负载之外执行一次受跟踪查询，保留真实计划与 SQL 调用数量。
        identifier = uuid.uuid4().hex
        identifier = str(uuid.UUID(identifier))
        path = "/workbench/api/graphs/performance/executions/" + identifier
        status, body = self.request(self.api, "PUT", path, {"path": "/graphs/performance/query"})
        if status != 200:
            raise RuntimeError("无法预留诊断查询")
        instance = json.loads(body)["instanceId"]
        headers = {"X-Ontograph-Execution-Id": identifier, "X-Ontograph-Execution-Instance": instance}
        parameters = {"seed": 0, **({"target": 5} if name == "shortest" else {})}
        status, body = self.request(self.api, "POST", "/graphs/performance/query",
                                    {"cypher": QUERIES[name], "parameters": parameters}, headers)
        if checked_response(status, json.loads(body), name, 0, fanout) != "success":
            raise RuntimeError("诊断查询结果不正确")
        status, body = self.request(self.api, "GET", path + "/summary", headers=headers)
        value = json.loads(body)
        if status != 200 or value.get("execution", {}).get("state") != "SUCCEEDED" or value.get("query") is None:
            raise RuntimeError("未获得终态查询摘要")
        return {key: value["query"].get(key) for key in (
            "mode", "reason", "elapsedMs", "stageMs", "backfillMs", "sqlAttempts", "sqlExecutions", "jdbcRows",
            "work", "profileStatus", "dorisScannedRows", "returnedRows")}

    def sample(self):
        status, body = self.request(self.management, "GET", "/actuator/prometheus")
        if status != 200:
            raise RuntimeError("指标采集失败")
        text = body.decode()
        values = {key: metric(text, name, label) for key, name, label in [
            ("heapBytes", "jvm_memory_used_bytes", 'area="heap"'),
            ("directBufferBytes", "jvm_buffer_memory_used_bytes", 'id="direct"'),
            ("cpuSeconds", "process_cpu_time_ns_total", ""),
            ("poolActive", "hikaricp_connections_active", ""),
            ("poolPending", "hikaricp_connections_pending", ""),
            ("poolCreated", "hikaricp_connections_creation_seconds_count", ""),
            ("queryInflight", "ontograph_query_inflight", ""),
            ("boltConnectionsActive", "ontograph_bolt_connections_active", ""),
            ("boltConnectionsUnauthenticated", "ontograph_bolt_connections_unauthenticated", ""),
            ("boltResultsReserved", "ontograph_bolt_results_reserved", ""),
            ("boltResultsBuffered", "ontograph_bolt_results_buffered", ""),
            ("boltRowsBuffered", "ontograph_bolt_rows_buffered", ""),
            ("querySuccessCount", "ontograph_query_duration_seconds_count", 'outcome="success"'),
            ("querySuccessSeconds", "ontograph_query_duration_seconds_sum", 'outcome="success"'),
            ("queryBusyCount", "ontograph_query_duration_seconds_count", 'outcome="busy"'),
            ("queryBusySeconds", "ontograph_query_duration_seconds_sum", 'outcome="busy"'),
            ("threads", "jvm_threads_live_threads", ""),
            ("openFiles", "process_files_open_files", ""),
        ]}
        # Micrometer 的该计数器以纳秒发布，报告统一换算为 CPU 秒。
        if values["cpuSeconds"] is not None:
            values["cpuSeconds"] /= 1e9
        rss = subprocess.run(["ps", "-p", str(self.process.pid), "-o", "rss="], capture_output=True, text=True, check=True)
        values.update(rssBytes=int(rss.stdout.strip()) * 1024, observedAt=time.time())
        return values

    def close(self):
        try:
            if self.process is not None and self.process.poll() is None:
                self.process.terminate()
                try:
                    self.process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
                    raise RuntimeError("独立服务未能优雅退出")
        finally:
            if self.log is not None:
                self.log.close()
            try:
                self.data("drop")
            finally:
                shutil.rmtree(self.output / "schemas", ignore_errors=True)
        if self.process is not None:
            text = (self.output / "server.log").read_text()
            for forbidden in ("OutOfMemoryError", "AssertionError", "LEAK:", "reached at the tail of the pipeline",
                              "failed to terminate within acceptable duration", "Failed to mark a promise"):
                if forbidden in text:
                    raise RuntimeError("服务日志出现异常标记=" + forbidden)
            if re.search(r"Failed to publish [^\n]+ event to listener", text):
                raise RuntimeError("Bolt连接监听器回调失败")
            if "ontograph-doris - Shutdown completed" not in text:
                raise RuntimeError("缺少连接池完成关闭的日志")


def run_case(service, name, clients, seconds, fanout):
    lock = threading.Lock()
    stop = threading.Event()
    latencies, successes, outcomes, samples = [], [], Counter(), []
    started = time.monotonic()
    deadline = started + seconds

    def worker(index):
        connection = http.client.HTTPConnection("127.0.0.1", service.api, timeout=40)
        iteration = index
        try:
            while time.monotonic() < deadline and not stop.is_set():
                seed = iteration % 32
                parameters = {"seed": seed}
                if name == "shortest":
                    parameters["target"] = seed + 5
                payload = json.dumps({"cypher": QUERIES[name], "parameters": parameters})
                begin = time.monotonic()
                try:
                    connection.request("POST", "/graphs/performance/query", payload, {"Content-Type": "application/json"})
                    response = connection.getresponse()
                    outcome = checked_response(response.status, json.loads(response.read()), name, seed, fanout)
                except (OSError, ValueError, http.client.HTTPException) as error:
                    outcome = type(error).__name__
                    connection.close()
                    connection = http.client.HTTPConnection("127.0.0.1", service.api, timeout=40)
                elapsed = (time.monotonic() - begin) * 1000
                with lock:
                    outcomes[outcome] += 1
                    latencies.append(elapsed)
                    if outcome == "success":
                        successes.append(elapsed)
                    elif outcome != "busy":
                        stop.set()
                    if len(latencies) >= 100000:
                        stop.set()
                iteration += 1
        finally:
            connection.close()

    samples.append(service.sample())
    with ThreadPoolExecutor(max_workers=clients) as executor:
        futures = [executor.submit(worker, i) for i in range(clients)]
        pending = set(futures)
        while pending:
            _, pending = wait(pending, timeout=1)
            samples.append(service.sample())
        for future in futures:
            future.result()
    elapsed = time.monotonic() - started
    failures = sum(count for key, count in outcomes.items() if key not in ("success", "busy"))
    result = {"query": name, "clients": clients, "configuredSeconds": seconds, "elapsedSeconds": elapsed,
              "attempts": len(latencies), "successfulRequestsPerSecond": len(successes) / elapsed,
              "outcomes": dict(outcomes), "p50SuccessMs": percentile(successes, .5),
              "p95SuccessMs": percentile(successes, .95), "p99SuccessMs": percentile(successes, .99),
              "p95AllMs": percentile(latencies, .95), "samples": samples,
              "sampleLimitReached": len(latencies) >= 100000,
              "status": "PASS" if not failures and successes else "FAIL"}
    print(json.dumps({key: value for key, value in result.items() if key != "samples"}), flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--nodes", type=int, default=100000)
    parser.add_argument("--fanout", type=int, default=10)
    parser.add_argument("--seconds", type=int, default=10)
    parser.add_argument("--concurrency", type=int, nargs="+", default=[1, 4, 8, 16])
    parser.add_argument("--queries", nargs="+", choices=QUERIES, default=list(QUERIES))
    args = parser.parse_args()
    if os.environ.get("GRAPH_PERFORMANCE_TESTS") != "true":
        parser.error("需显式设置 GRAPH_PERFORMANCE_TESTS=true")
    if not 1000 <= args.nodes <= 1000000 or not 1 <= args.fanout <= 10 or not 2 <= args.seconds <= 300:
        parser.error("数据规模或采样时间超出工具边界")
    if not all(1 <= clients <= 32 for clients in args.concurrency):
        parser.error("并发数范围为 1..32")
    if not re.fullmatch(r"jdbc:mysql://[^/?#]+/(?:\?[^#]*)?", os.environ.get("DORIS_TEST_URL", "")):
        parser.error("DORIS_TEST_URL 必须为现有 Doris 的根连接")
    jar = Path("target/doris-graph-0.1.0-SNAPSHOT.jar")
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    report = {"status": "RUNNING", "startedAt": datetime.now(timezone.utc).isoformat(),
              "host": {"os": platform.system(), "architecture": platform.machine(), "logicalCpus": os.cpu_count()},
              "configuration": {"nodes": args.nodes, "fanout": args.fanout, "secondsPerCase": args.seconds,
                                "concurrency": args.concurrency, "heapMaxMiB": 512, "querySlots": 8, "poolSize": 8},
              "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(), "cases": []}
    service = None
    try:
        service = Service(jar, args.output)
        report["environment"] = service.data("create", args.nodes, args.fanout)
        assert report["environment"]["peopleRows"] == args.nodes
        assert report["environment"]["linksRows"] == args.nodes * args.fanout
        assert report["environment"]["chainRows"] == args.nodes
        baseline = service.data("baseline")
        for name, samples in baseline.items():
            for sample in samples:
                assert sample["rows"] == expected_rows(name, sample["seed"], args.fanout), "JDBC 对照结果不一致"
        report["jdbcBaseline"] = {name: {"warmup": 8, "measured": len(samples) - 8,
                                          "p50Ms": percentile([s["elapsedMs"] for s in samples[8:]], .5),
                                          "p95Ms": percentile([s["elapsedMs"] for s in samples[8:]], .95)}
                                  for name, samples in baseline.items()}
        service.start()
        vertex = {"catalog": "internal", "database": service.database, "table": "people", "id": "id", "properties": {"id": "id", "name": "name"}}
        edges = {label: {"catalog": "internal", "database": service.database, "table": table, "id": "id", "from": "person", "to": "person", "src": "src", "dst": "dst", "properties": {}}
                 for label, table in [("links", "links"), ("next", "chain")]}
        status, _ = service.request(service.api, "PUT", "/graphs/performance/schema?expectedVersion=0",
                                    {"vertices": {"person": vertex}, "edges": edges})
        assert status == 200, "发布性能映射失败"
        for name in args.queries:
            # 每个场景先校验与预热，预热请求不计入采样结果。
            for seed in range(8):
                parameters = {"seed": seed, **({"target": seed + 5} if name == "shortest" else {})}
                status, body = service.request(service.api, "POST", "/graphs/performance/query",
                                               {"cypher": QUERIES[name], "parameters": parameters})
                assert checked_response(status, json.loads(body), name, seed, args.fanout) == "success", "预热失败，场景=" + name
            for clients in args.concurrency:
                result = run_case(service, name, clients, args.seconds, args.fanout)
                report["cases"].append(result)
                assert result["status"] == "PASS", "采样失败，场景=" + name
        report["queryProfiles"] = {name: service.profile(name, args.fanout) for name in args.queries}
        time.sleep(1)
        report["drained"] = service.sample()
        for key in ("queryInflight", "poolActive", "poolPending"):
            assert report["drained"][key] == 0, "停止负载后资源未回收，指标=" + key
        report["status"] = "PASS"
    except BaseException as error:
        report.update(status="FAIL", failureType=type(error).__name__)
        raise
    finally:
        try:
            if service is not None:
                service.close()
                report["cleanup"] = "PASS"
        except BaseException:
            report.update(status="FAIL", cleanup="FAIL")
            raise
        finally:
            report["finishedAt"] = datetime.now(timezone.utc).isoformat()
            (args.output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
