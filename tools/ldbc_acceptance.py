"""在独立 Doris 库运行 SNB v1 只读子集，完整导入所需分片并核对 SQLite/JDBC/API 结果。"""
import argparse
from array import array
import base64
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor, wait
from datetime import datetime, timezone
import http.client
import json
import math
import os
from pathlib import Path
import random
import re
import time
import threading
from urllib.parse import urlsplit
import uuid

from doris_performance import Service, percentile
from ldbc_dataset import build_cases, digest, normal_rows, prepare


# 长稳沿用Modern专项的10%繁忙保护条件；不是业务SLO或SQL执行预算。
MAX_SUSTAINED_BUSY_RATIO = .10


class QueryBusy(Exception):
    def __init__(self, elapsed, reason="query-admission"):
        self.elapsed = elapsed
        self.reason = reason


class QueryValidationFailure(AssertionError):
    def __init__(self, case, status, value, elapsed, summary):
        super().__init__("只读查询未通过，操作=" + case["id"])
        self.record = {"id": case["id"], "operation": case["operation"], "group": case["group"],
                       "status": "FAIL", "httpStatus": status, "errorCode": value.get("code"),
                       "validationMs": elapsed, "summary": summary}


class LdbcService(Service):
    data_helper = "tools/LdbcDorisData.java"
    protocols = ("rest",)
    bolt_driver = None

    def start(self):
        if "bolt" in self.protocols:
            self.server_arguments += ("--graph.bolt.enabled=true", "--graph.bolt.port=0")
        super().start()
        if "bolt" in self.protocols:
            from neo4j import GraphDatabase
            ports = re.findall(r"官方 Bolt 5\.0 监听 127\.0\.0\.1:(\d+)", (self.output / "server.log").read_text())
            if len(ports) != 1:
                raise RuntimeError("无法确认本轮独立Bolt端口")
            self.bolt_driver = GraphDatabase.driver(
                "bolt://127.0.0.1:" + ports[0], auth=None, max_connection_pool_size=32,
                max_connection_lifetime=45, connection_timeout=3, connection_acquisition_timeout=5,
                max_transaction_retry_time=0)
            self.bolt_driver.verify_connectivity()

    def close_clients(self):
        # 先关闭客户端，再在运行中的服务上确认连接额度归零；finally重复调用也安全。
        if self.bolt_driver is not None:
            self.bolt_driver.close()
            self.bolt_driver = None

    def close(self):
        try:
            self.close_clients()
        finally:
            super().close()
        if self.process is not None and "bolt" in self.protocols and "Bolt server has been shut down" not in (self.output / "server.log").read_text():
            raise RuntimeError("缺少Bolt完成关闭的日志")


class LatencyHistogram:
    """长时负载使用固定1毫秒桶，避免按请求保存浮点样本而持续增加客户端内存。"""
    MAX_MS = 60000

    def __init__(self):
        self.buckets = array("Q", [0]) * (self.MAX_MS + 2)
        self.count = 0
        self.total = 0.0

    def add(self, elapsed):
        self.buckets[min(self.MAX_MS + 1, math.ceil(elapsed))] += 1
        self.count += 1
        self.total += elapsed

    def percentile(self, quantile):
        position = math.ceil(self.count * quantile)
        accumulated = 0
        for upper, count in enumerate(self.buckets):
            accumulated += count
            if accumulated >= position:
                # 溢出桶没有有限上界，不能把60秒伪称为实际分位数。
                return upper if upper <= self.MAX_MS else None
        return None

    def summary(self):
        return {"count": self.count, "p50Ms": self.percentile(.5), "p95Ms": self.percentile(.95),
                "p99Ms": self.percentile(.99), "meanMs": self.total / self.count,
                "bucketWidthMs": 1, "overflowAboveMs": self.MAX_MS, "overflowCount": self.buckets[-1]}


def check_load(status, response, expected):
    if status != 200 or response.get("Status") not in ("Success", "Publish Timeout"):
        raise RuntimeError("Stream Load 未确认提交，禁止自动重试写入")
    if any(response.get(key) != value for key, value in {
        "NumberTotalRows": expected, "NumberLoadedRows": expected,
        "NumberFilteredRows": 0, "NumberUnselectedRows": 0,
    }.items()):
        raise RuntimeError("Stream Load 行数不一致或存在过滤行")
    return {key: response.get(key) for key in (
        "Status", "NumberTotalRows", "NumberLoadedRows", "NumberFilteredRows", "NumberUnselectedRows", "LoadTimeMs")}


def stream_load(service, table, path, uri):
    # 直连显式配置的 BE，不携带凭据跟随 HTTP 重定向。
    connection_type = http.client.HTTPSConnection if uri.scheme == "https" else http.client.HTTPConnection
    token = base64.b64encode((os.environ["GRAPH_USER"] + ":" + os.environ["GRAPH_PASSWORD"]).encode()).decode()
    reports = []
    with path.open("rb") as source:
        while True:
            data, count = bytearray(), 0
            while len(data) < 16 * 1024 * 1024:
                line = source.readline()
                if not line:
                    break
                data.extend(line)
                count += 1
            if not count:
                break
            connection = connection_type(uri.hostname, uri.port, timeout=150)
            try:
                connection.request("PUT", "/api/" + service.database + "/" + table + "/_stream_load", data,
                                   {"Authorization": "Basic " + token, "Content-Type": "application/json",
                                    "format": "json", "read_json_by_line": "true", "strip_outer_array": "false",
                                    "strict_mode": "true", "max_filter_ratio": "0", "timeout": "120",
                                    "label": "ontograph_" + uuid.uuid4().hex})
                response = connection.getresponse()
                result = json.loads(response.read())
                reports.append(check_load(response.status, result, count))
            finally:
                connection.close()
    return reports


def verify_response(status, value, case):
    if status != 200 or type(value.get("version")) is not int or value.get("version") != 1 or value.get("truncated") is not False:
        raise AssertionError("API 状态、映射版本或截断标记不正确，操作=" + case["id"])
    if value.get("columns") != case["columns"] or not equal_rows(value.get("rows", []), case):
        raise AssertionError("API 列或结果与独立对照不一致，操作=" + case["id"])


def equal_rows(rows, case):
    # JSON 序列化使 true 与 1 等不同类型的值不会被 Python 的宽松相等规则混同。
    normalized = normal_rows(rows, case["columns"])
    return json.dumps(normalized, ensure_ascii=False, allow_nan=False) == json.dumps(case["rows"], ensure_ascii=False, allow_nan=False)


def execute(service, case, tracked=False, connection=None):
    headers = None
    if tracked:
        identifier = str(uuid.uuid4())
        path = "/workbench/api/graphs/snb/executions/" + identifier
        status, value = service.request(service.api, "PUT", path, {"path": "/graphs/snb/query"})
        if status != 200:
            raise RuntimeError("无法预留执行摘要")
        headers = {"X-Ontograph-Execution-Id": identifier,
                   "X-Ontograph-Execution-Instance": json.loads(value)["instanceId"]}
    started = time.monotonic()
    payload = {"cypher": case["cypher"], "parameters": case["parameters"]}
    if connection is None:
        status, body = service.request(service.api, "POST", "/graphs/snb/query", payload, headers)
    else:
        connection.request("POST", "/graphs/snb/query", json.dumps(payload),
                           {"Content-Type": "application/json"} | getattr(service, "request_headers", {}) | (headers or {}))
        response = connection.getresponse()
        status, body = response.status, response.read()
    elapsed = (time.monotonic() - started) * 1000
    try:
        value = json.loads(body)
    except (ValueError, UnicodeError):
        # 入口可能返回HTML或空正文；保留原HTTP状态，不让解码异常掩盖上游失败，也不回显正文。
        value = {"code": "NON_JSON_RESPONSE"}
    if not isinstance(value, dict):
        value = {"code": "INVALID_RESPONSE"}
    if status == 503 and value.get("code") == "QUERY_BUSY":
        raise QueryBusy(elapsed)
    summary = None
    failure = None
    try:
        verify_response(status, value, case)
    except AssertionError:
        failure = QueryValidationFailure(case, status, value, elapsed, None)
    if tracked:
        try:
            observed, body = service.request(service.api, "GET", path + "/summary", headers=headers)
            envelope = json.loads(body)
            if observed != 200 or envelope.get("execution", {}).get("state") not in ("SUCCEEDED", "FAILED") or envelope.get("query") is None:
                raise AssertionError("无法确认原查询的终态摘要")
            summary = envelope["query"]
        except Exception:
            # 请求可能在认领前已被拒绝，预留仍为RESERVED；辅助采集不能覆盖原HTTP错误或结果差异。
            if failure is not None:
                raise failure from None
            raise
    if failure is not None:
        failure.record["summary"] = summary
        raise failure from None
    return elapsed, summary


def execute_bolt(session, case):
    """自动提交并完整消费一条查询；不使用会自动重试的托管事务API。"""
    from neo4j.exceptions import Neo4jError
    started = time.monotonic()
    try:
        result = session.run(case["cypher"], case["parameters"])
        columns = list(result.keys())
        rows = [[value.iso_format() if hasattr(value, "iso_format") else value for value in record.values()]
                for record in result]
        result.consume()
    except Neo4jError as error:
        elapsed = (time.monotonic() - started) * 1000
        if error.code == "Neo.TransientError.General.DatabaseUnavailable":
            raise QueryBusy(elapsed) from None
        if error.code == "Neo.TransientError.Request.NoThreadsAvailable":
            # 官方Bolt执行器拒绝调度，与查询额度繁忙分别计数；不重试当前RUN或PULL。
            raise QueryBusy(elapsed, "bolt-worker") from None
        code = error.code if re.fullmatch(r"[A-Za-z0-9_.]+", error.code or "") else "BOLT_ERROR"
        raise QueryValidationFailure(case, None, {"code": code}, elapsed, None) from None
    elapsed = (time.monotonic() - started) * 1000
    # Bolt不返回REST映射版本/截断字段；直接核对完整列序、行集和类型，不伪造这些字段。
    if columns != case["columns"] or not equal_rows(rows, case):
        raise QueryValidationFailure(case, None, {"code": "RESULT_MISMATCH"}, elapsed, None)
    return elapsed, None


def mixed_load(service, cases, clients, seconds, busy_pause_ms=0, *, sustained=False, protocols=("rest",)):
    """对同一初始快照轮换分层参数；繁忙单列，任一未知错误都会使本轮失败。"""
    stop, lock = threading.Event(), threading.Lock()
    counts, latencies, samples, failures_detail = Counter(), defaultdict(list), [], []
    protocol_counts, protocol_latencies = Counter(), defaultdict(list)
    busy_reasons = Counter()
    histograms, protocol_histograms = {}, {}
    started = time.monotonic()

    def worker(index):
        iteration = index
        protocol = protocols[index % len(protocols)]
        # 每个工作线程独占并复用连接，避免把每请求新建 TCP 的客户端开销作为服务容量。
        connection = (http.client.HTTPConnection("127.0.0.1", service.api, timeout=40) if protocol == "rest"
                      else service.bolt_driver.session(database="snb", default_access_mode="READ", fetch_size=1000))
        try:
            while time.monotonic() - started < seconds and not stop.is_set():
                case = cases[iteration % len(cases)]
                detail = None
                busy_reason = None
                try:
                    elapsed, _ = (execute(service, case, connection=connection) if protocol == "rest"
                                  else execute_bolt(connection, case))
                    outcome = "success"
                except QueryBusy as busy:
                    elapsed, outcome = busy.elapsed, "busy"
                    busy_reason = busy.reason
                    if busy_pause_ms:
                        time.sleep(busy_pause_ms / 1000)
                except Exception as error:
                    elapsed, outcome = None, type(error).__name__
                    # 只保留用例标识和结构化错误，不记录可能含连接信息的异常原文。
                    detail = error.record if isinstance(error, QueryValidationFailure) else {"id": case.get("id"), "failureType": outcome}
                    stop.set()
                with lock:
                    counts[case["operation"] + "." + outcome] += 1
                    protocol_counts[protocol + "." + case["operation"] + "." + outcome] += 1
                    if busy_reason is not None:
                        busy_reasons[protocol + "." + busy_reason] += 1
                    if detail is not None and len(failures_detail) < 10:
                        failures_detail.append(detail)
                    if outcome == "success":
                        key = protocol + "." + case["operation"]
                        if sustained:
                            for target, name in ((histograms, case["operation"]), (protocol_histograms, key)):
                                if name not in target:
                                    target[name] = LatencyHistogram()
                                target[name].add(elapsed)
                        else:
                            latencies[case["operation"]].append(elapsed)
                            protocol_latencies[key].append(elapsed)
                    if not sustained and sum(counts.values()) >= 100000:
                        stop.set()
                iteration += 1
        finally:
            connection.close()

    samples.append(service.sample())
    with ThreadPoolExecutor(max_workers=clients) as pool:
        futures = [pool.submit(worker, index) for index in range(clients)]
        pending = set(futures)
        try:
            while pending:
                completed, pending = wait(pending, timeout=1)
                for future in completed:
                    future.result()
                sample = service.sample()
                sample["elapsedSeconds"] = time.monotonic() - started
                samples.append(sample)
                if sustained:
                    # 每次原子替换，只保留累计计数和资源；中断后也能看到在途进度。
                    progress = service.output / "load-progress.json"
                    with lock:
                        sample["outcomes"] = dict(counts)
                        sample["protocolOutcomes"] = dict(protocol_counts)
                        current = {"status": "RUNNING", "elapsedSeconds": sample["elapsedSeconds"],
                                   "configuredSeconds": seconds, "outcomes": dict(counts),
                                   "protocolOutcomes": dict(protocol_counts), "busyReasons": dict(busy_reasons),
                                   "resource": sample}
                    temporary = progress.with_suffix(".tmp")
                    temporary.write_text(json.dumps(current, ensure_ascii=False) + "\n")
                    temporary.replace(progress)
        finally:
            # 指标采集或客户端初始化失败时也停止其他线程，避免继续运行整个长时窗口。
            stop.set()
    elapsed = time.monotonic() - started
    successes = sum(count for key, count in counts.items() if key.endswith(".success"))
    failures = sum(count for key, count in counts.items() if not key.endswith((".success", ".busy")))
    busy = sum(count for key, count in counts.items() if key.endswith(".busy"))
    busy_ratio = busy / sum(counts.values()) if counts else 0
    coverage = set(protocol_histograms if sustained else protocol_latencies)
    covered = coverage == {protocol + "." + case["operation"] for protocol in protocols for case in cases}
    sample_limit_reached = not sustained and sum(counts.values()) >= 100000
    duration_complete = elapsed >= seconds and not sample_limit_reached
    def summary(values):
        return {"count": len(values), "p50Ms": percentile(values, .5), "p95Ms": percentile(values, .95),
                "p99Ms": percentile(values, .99), "meanMs": sum(values) / len(values)}
    busy_acceptable = not sustained or busy_ratio <= MAX_SUSTAINED_BUSY_RATIO
    result = {"status": "PASS" if successes and not failures and covered and duration_complete and busy_acceptable else "FAIL", "clients": clients,
            "busyPercent": busy_ratio * 100, "busyWithinLimit": busy_acceptable,
            "busyLimitPercent": MAX_SUSTAINED_BUSY_RATIO * 100 if sustained else None,
            "protocols": list(protocols), "protocolOutcomes": dict(protocol_counts),
            "busyReasons": dict(busy_reasons),
            "httpConnectionMode": "per-worker-keepalive",
            "sustainedMode": sustained, "durationComplete": duration_complete,
            "busyPauseMs": busy_pause_ms,
            "configuredSeconds": seconds, "elapsedSeconds": elapsed, "outcomes": dict(counts),
            "failureDetails": failures_detail,
            "operationCoverageComplete": covered, "failedRequests": failures,
            "successfulRequestsPerSecond": successes / elapsed if elapsed > 0 else 0, "samples": samples,
            "sampleLimitReached": sample_limit_reached,
            "latencyMethod": "1ms-bucket-upper-bound" if sustained else "exact-nearest-rank",
            "latencies": ({key: value.summary() for key, value in histograms.items()} if sustained
                          else {key: summary(value) for key, value in latencies.items()}),
            "protocolLatencies": ({key: value.summary() for key, value in protocol_histograms.items()} if sustained
                                  else {key: summary(value) for key, value in protocol_latencies.items()})}
    if sustained:
        progress = service.output / "load-progress.json"
        temporary = progress.with_suffix(".tmp")
        temporary.write_text(json.dumps({key: value for key, value in result.items() if key != "samples"},
                                        ensure_ascii=False) + "\n")
        temporary.replace(progress)
    return result


def drain_samples(service):
    service.close_clients()
    before = service.sample()
    # 实际 HikariCP 6.3.3 的 PoolStats 缓存为 1 秒，跨过刷新周期后独立读取。
    # 不增加查询或取消期限，也不把旧的非零值抹掉；报告同时保留两次采样。
    time.sleep(1.1)
    return [before, service.sample()]


def check_drained(service, sample):
    keys = ["queryInflight", "poolActive", "poolPending"]
    if "bolt" in service.protocols:
        keys += ["boltConnectionsActive", "boltConnectionsUnauthenticated", "boltResultsReserved",
                 "boltResultsBuffered", "boltRowsBuffered"]
    for key in keys:
        # 缺失或None不是零；指标未发布也不能宣称回收通过。
        if sample.get(key) != 0:
            raise AssertionError("查询结束后资源未回收或指标缺失，指标=" + key)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, required=True, help="含 dynamic/static 的 MergeForeign 数据目录")
    parser.add_argument("--reference", type=Path, required=True, help="固定提交的 Interactive v1 实现目录")
    parser.add_argument("--archive", type=Path, help="原始压缩包，记录本地 SHA-256")
    parser.add_argument("--scale-factor", choices=("small", "0.1", "1"), required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--rounds", type=int, default=3, help="正确性通过后的随机顺序串行采样轮数")
    parser.add_argument("--operations", nargs="+", choices=("IS1", "IS3", "IS5", "IC8", "IC13"),
                        default=["IS1", "IS3", "IS5", "IC8", "IC13"], help="明确选择本轮操作范围，默认全部五类")
    parser.add_argument("--load-seconds", type=int, default=0, help="正确性通过后每档并发的混合负载秒数，0 不执行")
    parser.add_argument("--sustained", action="store_true", help="使用有界直方图连续运行，不因请求数达到10万提前停止")
    parser.add_argument("--analyze", action="store_true", help="仅对本轮随机库的五张表同步收集统计信息")
    parser.add_argument("--protocols", nargs="+", choices=("rest", "bolt"), default=["rest"],
                        help="工作线程交替使用指定协议；Bolt需安装tools/requirements-ldbc.txt")
    parser.add_argument("--concurrency", type=int, nargs="+", default=[1, 4, 8, 16])
    parser.add_argument("--warmup-seconds", type=int, default=0, help="混合负载前的8客户端预热秒数，不计入正式采样")
    parser.add_argument("--admission-max-queued", type=int, default=8, help="服务执行额度外的最大等待请求数")
    parser.add_argument("--admission-wait-ms", type=int, default=50, help="有界准入等待毫秒数，0用于立即拒绝对照")
    args = parser.parse_args()
    if os.environ.get("GRAPH_LDBC_TESTS") != "true":
        parser.error("需显式设置 GRAPH_LDBC_TESTS=true")
    if not 1 <= args.rounds <= 100:
        parser.error("采样轮数范围为 1..100")
    if not 0 <= args.load_seconds <= 86400 or not all(len(args.protocols) <= clients <= 32 for clients in args.concurrency):
        parser.error("负载时长范围为 0..86400，并发数不得小于协议数且最多32")
    if len(set(args.protocols)) != len(args.protocols):
        parser.error("协议不能重复")
    sustained = args.sustained or args.load_seconds > 600
    if "bolt" in args.protocols:
        try:
            import neo4j
        except ImportError:
            parser.error("Bolt负载需先安装tools/requirements-ldbc.txt")
    if not 0 <= args.warmup_seconds <= 600 or not 0 <= args.admission_max_queued <= 1024 or not 0 <= args.admission_wait_ms <= 1000:
        parser.error("预热秒数0..600、准入排队数0..1024、等待毫秒数0..1000")
    if not re.fullmatch(r"jdbc:mysql://[^/?#]+/(?:\?[^#]*)?", os.environ.get("DORIS_TEST_URL", "")):
        parser.error("DORIS_TEST_URL 必须为现有 Doris 的根连接")
    uri = urlsplit(os.environ.get("DORIS_STREAM_LOAD_URL", ""))
    if uri.scheme not in ("http", "https") or not uri.hostname or uri.path not in ("", "/") or uri.query or uri.username:
        parser.error("DORIS_STREAM_LOAD_URL 必须为显式指定的 BE HTTP(S) 根地址")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    jar = Path("target/doris-graph-0.1.0-SNAPSHOT.jar")
    report = {"status": "RUNNING", "startedAt": datetime.now(timezone.utc).isoformat(),
              "scope": "LDBC SNB Interactive v1 read-only subset", "scaleFactor": args.scale_factor,
              "referenceCommit": "11db98cc2ba14c33492f6c0c34e68c8be7e22e5f",
              "jarSha256": digest(jar), "rounds": args.rounds, "cases": []}
    report["operations"] = args.operations
    report["workload"] = {"loadSeconds": args.load_seconds, "concurrency": args.concurrency,
                          "protocols": args.protocols, "sustainedMode": sustained,
                          "synchronousTableStatistics": args.analyze,
                          "warmupSeconds": args.warmup_seconds, "querySlots": 8, "poolSize": 8,
                          "admissionMaxQueued": args.admission_max_queued, "admissionWaitMs": args.admission_wait_ms,
                          "selection": "degree strata and distance classes from initial snapshot"}
    def checkpoint(stage):
        report["stage"] = stage
        temporary = output / "report.tmp"
        temporary.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        temporary.replace(output / "report.json")

    service = None
    try:
        checkpoint("PREPARING")
        report["source"] = prepare(args.data, output / "prepared")
        if args.archive:
            report["archive"] = {"name": args.archive.name, "bytes": args.archive.stat().st_size,
                                 "sha256": digest(args.archive)}
        cases = [case for case in build_cases(output / "prepared", args.reference) if case["operation"] in args.operations]
        case_file = output / "cases.json"
        case_file.write_text(json.dumps({"cases": cases}, ensure_ascii=False, indent=2) + "\n")
        service = LdbcService(jar, output)
        report["database"] = service.database
        service.protocols = tuple(args.protocols)
        service.server_arguments = ("--graph.query-admission.max-queued=" + str(args.admission_max_queued),
                                    "--graph.query-admission.wait-timeout-ms=" + str(args.admission_wait_ms))
        service.data("create")
        checkpoint("IMPORTING")
        report["loads"] = {}
        for table, expected in report["source"]["tables"].items():
            loads = stream_load(service, table, output / "prepared" / (table + ".jsonl"), uri)
            if sum(load["NumberLoadedRows"] for load in loads) != expected["rows"]:
                raise AssertionError("导入批次数量与文件不一致")
            report["loads"][table] = loads
        deadline = time.monotonic() + 30
        while True:
            counts = service.data("check")
            if all(counts[table] == expected["rows"] for table, expected in report["source"]["tables"].items()):
                break
            if time.monotonic() >= deadline:
                raise AssertionError("Doris 可见行数与输入不一致")
            time.sleep(1)
        if counts["snb_message"] != counts["snb_post"] + counts["snb_comment"]:
            raise AssertionError("Message 身份域数量不一致")
        report["doris"] = counts
        if args.analyze:
            report["fixtureStatistics"] = service.data("analyze")
        checkpoint("JDBC_VALIDATION")
        jdbc = service.data("query", case_file)
        for case in cases:
            if case["sql"] is None:
                continue
            actual = jdbc[case["id"]]
            if actual["columns"] != case["columns"] or not equal_rows(actual["rows"], case):
                raise AssertionError("JDBC 对照不一致，操作=" + case["id"])
        report["jdbcCases"] = len(jdbc)
        service.start()
        report["servicePid"] = service.process.pid
        checkpoint("PROTOCOL_VALIDATION")
        if "bolt" in args.protocols:
            report["boltDriverVersion"] = neo4j.__version__
        schema = json.loads(Path("examples/ldbc/schema.json").read_text())
        for group in ("vertices", "edges"):
            for mapping in schema[group].values():
                mapping["database"] = service.database
        status, _ = service.request(service.api, "PUT", "/graphs/snb/schema?expectedVersion=0", schema)
        if status != 200:
            raise AssertionError("LDBC 映射发布失败")
        # 第一次验证带跟踪摘要，后续轮次不混入预留和摘要读取时间。
        for case in cases:
            try:
                elapsed, summary = execute(service, case, tracked=True)
            except QueryValidationFailure as error:
                report["cases"].append(error.record)
                print("LDBC FAIL", case["id"], error.record["httpStatus"], error.record["errorCode"], flush=True)
                continue
            report["cases"].append({"id": case["id"], "operation": case["operation"], "group": case["group"],
                                    "rows": len(case["rows"]), "validationMs": elapsed,
                                    "summary": summary, "status": "PASS"})
            if "bolt" in args.protocols:
                with service.bolt_driver.session(database="snb", default_access_mode="READ") as session:
                    report["cases"][-1]["boltValidationMs"] = execute_bolt(session, case)[0]
            print("LDBC PASS", case["id"], "rows=" + str(len(case["rows"])), flush=True)
        if any(case["status"] != "PASS" for case in report["cases"]):
            report["loadStatus"] = "NOT_RUN_CORRECTNESS_FAILED"
            report["drainSamples"] = drain_samples(service)
            report["drained"] = report["drainSamples"][-1]
            check_drained(service, report["drained"])
            raise AssertionError("部分只读查询未通过，已保留全部可执行用例结果，未启动压测")
        samples = {case["id"]: [] for case in cases}
        randomizer = random.Random(20261214)
        for _ in range(args.rounds):
            ordered = list(cases)
            randomizer.shuffle(ordered)
            for case in ordered:
                elapsed, _ = execute(service, case)
                samples[case["id"]].append(elapsed)
        report["latencies"] = {name: {"count": len(values), "p50Ms": percentile(values, .5),
                                      "p95Ms": percentile(values, .95), "samplesMs": values}
                               for name, values in samples.items()}
        report["loadsByConcurrency"] = []
        if args.load_seconds:
            if args.warmup_seconds:
                checkpoint("WARMUP")
                report["loadWarmup"] = mixed_load(service, cases, 8, args.warmup_seconds,
                                                  sustained=sustained, protocols=tuple(args.protocols))
                if report["loadWarmup"]["status"] != "PASS":
                    raise AssertionError("混合预热出现错误或未覆盖全部操作")
            for clients in args.concurrency:
                checkpoint("LOAD_" + str(clients))
                result = mixed_load(service, cases, clients, args.load_seconds,
                                    sustained=sustained, protocols=tuple(args.protocols))
                report["loadsByConcurrency"].append(result)
                print("LDBC LOAD", clients, result["status"], result["successfulRequestsPerSecond"], flush=True)
                if result["status"] != "PASS":
                    raise AssertionError("混合负载出现未知错误")
        checkpoint("DRAINING")
        report["drainSamples"] = drain_samples(service)
        report["drained"] = report["drainSamples"][-1]
        check_drained(service, report["drained"])
        if sustained and args.load_seconds >= 90:
            samples = report["loadsByConcurrency"][-1]["samples"]
            baseline = next((sample for sample in samples if sample.get("elapsedSeconds", 0) >= 60), samples[0])
            report["sustainedBaseline"] = baseline
            for key in ("threads", "openFiles"):
                if report["drained"][key] is None or baseline[key] is None or report["drained"][key] > baseline[key] + 16:
                    raise AssertionError("长时负载停止后资源未收敛，指标=" + key)
            if args.load_seconds >= 3600:
                if report["drained"]["poolCreated"] is None or baseline["poolCreated"] is None or report["drained"]["poolCreated"] <= baseline["poolCreated"]:
                    raise AssertionError("一小时负载未观察到默认连接寿命下的轮换")
        report["status"] = "PASS"
    except BaseException as error:
        report.update(status="FAIL", failureType=type(error).__name__)
        if isinstance(error, QueryValidationFailure):
            report["failure"] = error.record
        raise
    finally:
        try:
            if service is not None:
                try:
                    # 未知错误提前终止负载时，同样保留关闭前的资源检查，不让进程退出掩盖泄漏。
                    if "drained" not in report and service.management is not None and service.process.poll() is None:
                        checkpoint("DRAINING")
                        report["drainSamples"] = drain_samples(service)
                        report["drained"] = report["drainSamples"][-1]
                    if "drained" in report:
                        check_drained(service, report["drained"])
                finally:
                    service.close()
                report["cleanup"] = "PASS"
        except BaseException:
            report.update(status="FAIL", cleanup="FAIL")
            raise
        finally:
            report["stage"] = "FINISHED"
            report["finishedAt"] = datetime.now(timezone.utc).isoformat()
            (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
