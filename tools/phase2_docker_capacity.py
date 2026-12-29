"""同宿主SF1三拓扑短窗对照；只给出实测，不签发生产容量结论。"""
import http.client
import json
from pathlib import Path
import time
from urllib.parse import urlsplit

from ldbc_acceptance import equal_rows, execute, execute_bolt, mixed_load, stream_load
from ldbc_dataset import build_cases, prepare
from phase2_docker_faults import read_metrics
from phase2_resource_samples import ResourceSamples


ROOT = Path(__file__).resolve().parents[1]
NODES = ("a", "b", "c")
PROTOCOLS = ("rest", "bolt")


def doris_pool_budget(content):
    """保留业务/健康池实际最大值；指标缺失时不把未知伪装成零。"""
    import re
    pools = {}
    for line in content.splitlines():
        match = re.fullmatch(r'hikaricp_connections_max\{([^}]*)\}\s+(\S+)', line)
        if not match:
            continue
        label = re.search(r'(?:^|,)pool="(ontograph-doris(?:-health)?)"(?:,|$)', match[1])
        if not label:
            continue
        name = label[1]
        value = float(match[2])
        if name in pools or not value.is_integer() or value < 1:
            raise ValueError("Doris连接池预算指标无效或重复")
        pools[name] = int(value)
    business = pools.get("ontograph-doris")
    health = pools.get("ontograph-doris-health")
    if business is None:
        raise ValueError("缺少Doris业务连接池预算指标")
    return {"business": business, "health": health,
            "total": None if health is None else business + health}


def validate_stream_url(value):
    uri = urlsplit(value)
    if (uri.scheme not in ("http", "https") or not uri.hostname or uri.username is not None
            or uri.password is not None or uri.path not in ("", "/") or uri.query or uri.fragment):
        raise ValueError("必须显式提供不含凭据的BE HTTP根地址，不跟随重定向")
    _ = uri.port
    return uri


class EntryService:
    """适配既有独立预期判定；每轮重新建驱动，旧连接不跨拓扑复用。"""
    def __init__(self, lab, output):
        from neo4j import GraphDatabase
        self.lab, self.output, self.api = lab, output, lab.ports["entry"]
        self.output.mkdir()
        self.request_headers = {"Authorization": lab.scenario.auth}
        self.bolt_driver = GraphDatabase.driver(
            lab.env["GRAPH_PHASE2_BOLT_URI"],
            auth=("phase2", lab.env["GRAPH_PHASE2_HTTP_PASSWORD"]), max_connection_pool_size=32,
            max_connection_lifetime=45, connection_timeout=3, connection_acquisition_timeout=5,
            max_transaction_retry_time=0)

    def request(self, port, method, path, body=None, headers=None):
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=40)
        try:
            connection.request(method, path, None if body is None else json.dumps(body),
                               {"Content-Type": "application/json"} | self.request_headers | (headers or {}))
            response = connection.getresponse()
            return response.status, response.read()
        finally:
            connection.close()

    def sample(self):
        # 秒级采样只读入口状态，避免在计时窗口为每节点反复启动探针JVM。
        keys = ("pxname", "svname", "status", "scur", "qcur", "stot", "econ", "eresp", "hrsp_5xx")
        try:
            rows = self.lab.stats()
        except (OSError, ValueError, RuntimeError) as error:
            # 辅助观测不可用不重放或中断业务查询；缺口显式保留，最终不能判完整证据通过。
            return {"entry": None, "entrySamplingError": type(error).__name__, "nodeResourcePeaksMeasured": False}
        return {"entry": [{key: row.get(key) for key in keys} for row in rows
                          if row.get("svname") in {"node-" + node for node in NODES}],
                "nodeResourcePeaksMeasured": False}

    def close(self):
        self.bolt_driver.close()


def require_correct_complete(result):
    """繁忙可继续测量，未知错误、结果错误或窗口不完整必须立即停止。"""
    if (result["status"] not in ("PASS", "FAIL") or not result["durationComplete"] or result["sampleLimitReached"]
            or not result["operationCoverageComplete"] or result["failedRequests"]):
        raise AssertionError("SF1窗口未通过，保留原结果且不提高预算")


def require_window(result):
    """测量完整不等于通过原10%繁忙保护线。"""
    require_correct_complete(result)
    if result["status"] != "PASS" or not result["busyWithinLimit"]:
        raise AssertionError("SF1窗口超过原繁忙保护线，不能判通过")


class Sf1Capacity:
    def __init__(self, lab):
        self.lab = lab

    def metadata_host(self, node):
        return self.lab.pg

    def entry_configuration(self, config):
        return config

    def data(self, action, *args):
        lab = self.lab
        result = lab.command([lab.java, "--class-path", str(lab.driver_libs / "*"),
                              str(ROOT / "tools/LdbcDorisData.java"), action, lab.database,
                              *map(str, args), str(lab.owner_marker)], timeout=240, check=False)
        (lab.private / ("ldbc-" + action + ".log")).write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("SF1数据辅助操作失败，原始私有日志已保留")
        return json.loads(result.stdout)

    def install(self):
        lab = self.lab
        self.data("install-owned")
        uri = validate_stream_url(lab.env["DORIS_STREAM_LOAD_URL"])
        lab.report["sf1Loads"] = {}
        for table, expected in lab.report["source"]["tables"].items():
            loads = stream_load(lab, table, lab.output / "prepared" / (table + ".jsonl"), uri)
            lab.report["sf1Loads"][table] = loads
            lab.record("sf1-table-loaded", table=table, rows=sum(value["NumberLoadedRows"] for value in loads))
            if sum(value["NumberLoadedRows"] for value in loads) != expected["rows"]:
                raise AssertionError("SF1导入行数不一致")
        def visible():
            counts = self.data("check")
            lab.report["doris"] = counts
            return (all(counts[table] == expected["rows"] for table, expected in lab.report["source"]["tables"].items())
                    and counts["snb_message"] == counts["snb_post"] + counts["snb_comment"])
        lab.wait(visible, seconds=30)
        lab.report["statistics"] = self.data("analyze")
        jdbc = self.data("query", lab.output / "cases.json")
        for case in self.cases:
            if case["sql"] is not None:
                actual = jdbc[case["id"]]
                if actual["columns"] != case["columns"] or not equal_rows(actual["rows"], case):
                    raise AssertionError("JDBC与独立预期不符")
        lab.report["jdbcCases"] = len(jdbc)
        schema = json.loads((ROOT / "examples/ldbc/schema.json").read_text())
        for group in ("vertices", "edges"):
            for mapping in schema[group].values():
                mapping["database"] = lab.database
        lab.scenario.request("a", "/graphs/snb/schema?expectedVersion=0", "PUT", schema)
        lab.record("sf1-jdbc-and-mapping-passed", cases=len(self.cases))

    def counters(self, nodes):
        return {node: read_metrics(self.lab, node, {"ontograph_doris_executions_total"}) for node in nodes}

    def pool_budgets(self, nodes):
        result = {}
        for node in nodes:
            response = self.lab.docker("exec", self.lab.prefix + "-" + node, "java", "-cp", "/app",
                                       "ClusterContainerProbe", "GET", "/actuator/prometheus", "")
            status, content = response.stdout.decode().split("\n", 1)
            if status != "200":
                raise AssertionError("不能确认本轮Doris连接池预算")
            result[node] = doris_pool_budget(content)
            if result[node]["business"] != getattr(self.lab.args, "capacity_business_pool_size", 8):
                raise AssertionError("实测Doris业务连接上限与本轮配置不符，不能按声明预算验收")
        return result

    def window(self, label, nodes):
        lab = self.lab
        service = EntryService(lab, lab.output / label)
        try:
            lab.record(label + "-validation-started", nodes=list(nodes))
            # 每种拓扑先完整串行验证，再执行相同混合预热，均不计入正式吞吐。
            for case in self.cases:
                execute(service, case)
                with service.bolt_driver.session(database="snb", default_access_mode="READ") as session:
                    execute_bolt(session, case)
            lab.record(label + "-warmup-started", nodes=list(nodes))
            warmup = mixed_load(service, self.cases, lab.args.clients, 10, sustained=True, protocols=PROTOCOLS)
            (service.output / "warmup.json").write_text(json.dumps(warmup, ensure_ascii=False, indent=2) + "\n")
            require_correct_complete(warmup)
            pools = self.pool_budgets(nodes)
            before = self.counters(nodes)
            before_entry = service.sample()
            sampling = ResourceSamples(lab, nodes, label, lab.args.seconds)
            sampling.start()
            try:
                lab.record(label + "-started", nodes=list(nodes), clients=lab.args.clients)
                started = time.monotonic()
                result = mixed_load(service, self.cases, lab.args.clients, lab.args.seconds,
                                    sustained=True, protocols=PROTOCOLS)
            finally:
                ended = time.monotonic()
                sampling.stop()
            resources = sampling.results(started, ended)
            result.update(label=label, nodes=list(nodes), countersBefore=before, countersAfter=self.counters(nodes),
                          entryBefore=before_entry, entryAfter=service.sample(), connectionPoolsBefore=pools,
                          nodeResourceSamples=resources, nodeResourceSamplesComplete=all(value['coverageComplete'] for value in resources.values()),
                          productionCapacityAccepted=False)
            result["entrySamplesComplete"] = not any(sample.get("entrySamplingError") for sample in
                [result["entryBefore"], *result["samples"], result["entryAfter"]])
            (service.output / "report.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
            lab.report["windows"].append(result)
            lab.record(label + "-completed", status=result["status"], qps=result["successfulRequestsPerSecond"])
            require_correct_complete(result)
            if not result['nodeResourceSamplesComplete']:
                raise AssertionError('节点资源采样有缺口，不能判完整证据通过')
            for node in nodes:
                if result["countersAfter"][node]["ontograph_doris_executions_total"] <= before[node]["ontograph_doris_executions_total"]:
                    raise AssertionError("参测节点没有真实SQL流量")
        finally:
            service.close()

    def execute(self):
        lab = self.lab
        selected = getattr(lab.args, "capacity_topologies", ["single", "three", "n-minus-one"])
        lab.report.update(scenario="sf1-capacity", scaleFactor="1", windows=[], productionCapacityAccepted=False,
                          selectedTopologies=selected, fullTopologyMatrix=selected == ["single", "three", "n-minus-one"],
                          workload={"clients": lab.args.clients, "protocols": list(PROTOCOLS), "seconds": lab.args.seconds,
                                    "warmupSecondsPerTopology": 10,
                                    "querySlotsPerNode": getattr(lab.args, "capacity_query_slots", 8),
                                    "querySlotsEvidence": "JVM system property; not a measured concurrency peak",
                                    "poolSizePerNode": getattr(lab.args, "capacity_business_pool_size", 8),
                                    "poolSizeScope": "business-only; actual health/total in windows.connectionPoolsBefore",
                                    "maxForwardedPerNode": 2, "busyProtectionPercent": 10,
                                    "nodeResourceSampleIntervalSeconds": 1,
                                    "nodeResourcePeakMethod": "1s point samples; maxima are lower bounds, not exact instantaneous peaks",
                                    "nodeResourcePeaksMeasured": False, "oneHourTest": False})
        lab.report["source"] = prepare(lab.args.ldbc_data, lab.output / "prepared")
        if lab.report["source"]["tables"]["snb_person"]["rows"] != 9892:
            raise AssertionError("输入不是预期的SNB v1 SF1，拒绝误标规模")
        self.cases = build_cases(lab.output / "prepared", lab.args.ldbc_reference)
        if len(self.cases) != 28 or {case["operation"] for case in self.cases} != {"IS1", "IS3", "IS5", "IC8", "IC13"}:
            raise AssertionError("SF1分层查询集不完整")
        (lab.output / "cases.json").write_text(json.dumps({"cases": self.cases}, ensure_ascii=False, indent=2) + "\n")
        lab.record("sf1-prepared", cases=len(self.cases))
        lab.prepare()
        self.install()
        # 单实例也经过同一入口/共享元数据库；仅停止本轮拥有的节点，不操作Doris。
        if "single" in selected:
            lab.docker("stop", "--time", "20", lab.prefix + "-b", timeout=40)
            lab.wait(lambda: lab.backend_state("b", False) and lab.backend_state("c", False), seconds=15)
            lab.wait(lambda: lab.backend_state("a", True), seconds=15)
            self.window("single", ("a",))
            lab.docker("start", lab.prefix + "-b")
        lab.start_node("c")
        lab.wait(lambda: all(lab.backend_state(node, True) for node in NODES), seconds=20)
        if "three" in selected:
            self.window("three", NODES)
        # 退出发生在两个负载窗口之间；本轮不声称覆盖在途故障或故障期零错误。
        if "n-minus-one" in selected:
            started = time.monotonic()
            lab.docker("kill", lab.prefix + "-a")
            lab.wait(lambda: lab.backend_state("a", False), seconds=15)
            lab.wait(lambda: all(lab.backend_state(node, True) for node in ("b", "c")), seconds=15)
            lab.record("capacity-exit-converged", observedSeconds=time.monotonic() - started, loadDuringFault=False)
            self.window("n-minus-one", ("b", "c"))
            lab.docker("start", lab.prefix + "-a")
            lab.wait(lambda: lab.backend_state("a", True), seconds=20)
        lab.resource_check()
        lab.report["measurementComplete"] = True
        lab.report["busyProtectionPassed"] = all(window["busyWithinLimit"] for window in lab.report["windows"])
        lab.report["entrySamplesComplete"] = all(window["entrySamplesComplete"] for window in lab.report["windows"])
        lab.record("sf1-measurement-completed", productionCapacityAccepted=False)
        for window in lab.report["windows"]:
            require_window(window)
        if not lab.report["entrySamplesComplete"]:
            raise AssertionError("入口观测有缺口，不能判完整证据通过")
        lab.report["status"] = "PASSED_LOCAL_SIMULATION"
        lab.record("sf1-capacity-local-passed", productionCapacityAccepted=False)
