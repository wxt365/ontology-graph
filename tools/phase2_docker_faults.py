"""本机追加故障场景：A仅失联元数据库，以及持有未消费Bolt结果的节点退出。"""
import os
from pathlib import Path
import re
import subprocess
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
NODES = ("a", "b", "c")


def read_metrics(lab, node, names):
    result = lab.docker("exec", lab.prefix + "-" + node, "java", "-cp", "/app",
                        "ClusterContainerProbe", "GET", "/actuator/prometheus", "")
    status, body = result.stdout.decode().split("\n", 1)
    if status != "200":
        raise AssertionError("节点指标不可用")
    values = {}
    for line in body.splitlines():
        match = re.match(r"^(\w+)(?:\{[^}]*\})?\s+(\S+)", line)
        if match and match[1] in names:
            if match[1] in values:
                raise AssertionError("期望无标签唯一计数器，不能折叠多个序列")
            values[match[1]] = float(match[2])
    if set(values) != set(names):
        raise AssertionError("缺少故障证据指标")
    return values


class AdditionalFaults:
    def __init__(self, lab):
        self.lab = lab
        self.proxy = None

    def entry_configuration(self, config):
        return config

    def metadata_host(self, node):
        lab = self.lab
        if node != "a":
            return lab.pg
        if self.proxy is None:
            # 只有A通过专用TCP代理访问元数据库；隔离代理不会断开A的HTTP/Bolt、同伴或Doris网络。
            self.proxy = lab.prefix + "-metadata-link"
            config = lab.output / "metadata-link.cfg"
            config.write_text("global\n    maxconn 32\ndefaults\n    mode tcp\n    retries 0\n"
                              "    timeout connect 3s\n    timeout client 360s\n    timeout server 360s\n"
                              "listen metadata_link\n    bind 0.0.0.0:5432\n    server primary "
                              + str(lab.subnet[2]) + ":5432\n")
            lab.run_container(self.proxy, lab.args.haproxy_image, 4,
                              "-v", str(config) + ":/usr/local/etc/haproxy/haproxy.cfg:ro")
        return self.proxy

    def metrics(self, node, names):
        return read_metrics(self.lab, node, names)

    def metadata_partition(self, state):
        lab, scenario = self.lab, self.lab.scenario
        graph = state["graph"]
        path = "/graphs/" + graph + "/query"
        before_schema = scenario.request("a", "/graphs/" + graph + "/schema")
        before_dashboard = scenario.request("a", scenario.base(graph) + "/dashboards/default")
        old = scenario.request("a", "/cluster/ready")["instanceId"]
        identifier, _ = scenario.reserve("a", graph, path)
        lab.docker("network", "disconnect", lab.network, self.proxy)
        lab.record("metadata-link-disconnected", target="node-a", peerAndDorisLinksRetained=True)
        started = time.monotonic()
        try:
            lab.wait(lambda: scenario.request("a", "/cluster/ready", expected=503)["state"] == "UNAVAILABLE",
                     seconds=25)
            scenario.request("a", "/cluster/live")
            assert scenario.request("b", "/cluster/ready")["state"] == "READY"
            rejected = scenario.request("a", path, "POST", {
                "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, expected=503)
            assert rejected["code"] == "CLUSTER_NOT_ACCEPTING"
            # 租约失效后同伴可保守报告未知；可达原节点仍须允许本地状态读取与取消。
            assert scenario.status("a", graph, identifier, old)["state"] == "RESERVED"
            scenario.request("a", scenario.base(graph) + "/executions/" + identifier + "/cancel", "POST", {},
                             {"X-Ontograph-Execution-Instance": old})
            assert scenario.status("a", graph, identifier, old)["state"] == "CANCELLED"
            assert scenario.request("b", "/graphs/" + graph + "/schema") == before_schema
            assert scenario.request("b", scenario.base(graph) + "/dashboards/default") == before_dashboard
            assert scenario.request("b", path, "POST", {
                "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}})["rows"] == [[4]]
            lab.record("metadata-partition-controls-passed", observedUnavailableSeconds=time.monotonic() - started,
                       reservedCancellationConfirmed=True)
        finally:
            lab.docker("network", "connect", "--ip", str(lab.subnet[4]), lab.network, self.proxy)
        lab.wait(lambda: scenario.request("a", "/cluster/ready")["instanceId"] == old)
        assert scenario.request("a", "/graphs/" + graph + "/schema") == before_schema
        assert scenario.request("a", scenario.base(graph) + "/dashboards/default") == before_dashboard
        lab.wait(lambda: lab.backend_state("a", True), seconds=10)
        lab.record("metadata-link-restored", sameInstance=True, committedMetadataUnchanged=True)

    def bolt_owner(self):
        rows = [row for row in self.lab.stats() if row.get("pxname") == "graph_bolt_nodes"
                and row.get("svname") in {"node-" + node for node in NODES} and int(row["scur"]) > 0]
        if len(rows) != 1 or int(rows[0]["scur"]) != 1:
            raise AssertionError("须由入口连接计数唯一定位本轮Bolt连接原节点")
        return rows[0]["svname"][-1]

    def wait_old_lease(self, owner, identity):
        lab = self.lab
        if (owner not in NODES or str(uuid.UUID(identity)) != identity
                or lab.pg != lab.prefix + '-metadata' or lab.pg not in lab.containers
                or lab.prefix + '-' + owner not in lab.containers):
            raise ValueError('只允许观察本轮已退出节点的原租约')
        if lab.docker('inspect', lab.prefix + '-' + owner, '--format', '{{.State.Running}}').stdout.decode().strip() != 'false':
            raise ValueError('原节点尚在运行，不能开始同名代次恢复')
        # 摘流或转发失败不代表旧租约已到期；只读权威库确认，不改变原15秒租约。
        sql = ("SELECT lease_until<=CURRENT_TIMESTAMP(3) FROM og_cluster_node WHERE node_name='node-"
               + owner + "' AND instance_id='" + identity + "';")
        def expired():
            result = lab.docker('exec', lab.pg, 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1', '-U', 'graph_test',
                                '-d', 'graph_meta_test_phase2', '-c', sql, timeout=10).stdout.decode().strip()
            if result not in ('t', 'f'):
                raise RuntimeError('原节点租约记录不可确认')
            return result == 't'
        started = time.monotonic()
        lab.wait(expired, seconds=25)
        lab.record('old-node-lease-expired', owner=owner, originalInstance=identity,
                   observedSeconds=time.monotonic() - started)

    def bolt_exit(self, state):
        lab, scenario = self.lab, self.lab.scenario
        marker, release = lab.private / "bolt-first-pull", lab.private / "bolt-owner-exited"
        counter = "ontograph_doris_executions_total"
        baseline = {node: self.metrics(node, {counter})[counter] for node in NODES}
        command = [lab.java, "--class-path", str(lab.driver_libs / "*") + os.pathsep + str(lab.probe_classes),
                   "Phase2DockerBoltFailureProbe", state["graph"], str(marker), str(release)]
        with (lab.private / "bolt-exit.log").open("wb") as log:
            process = subprocess.Popen(command, env=lab.env, stdout=log, stderr=subprocess.STDOUT)
            try:
                lab.wait(marker.exists, seconds=15)
                assert marker.read_text() == "READY"
                owner = self.bolt_owner()
                held = self.metrics(owner, {"ontograph_bolt_results_buffered", "ontograph_bolt_rows_buffered"})
                assert held["ontograph_bolt_results_buffered"] == 1 and held["ontograph_bolt_rows_buffered"] > 0
                assert self.metrics(owner, {counter})[counter] - baseline[owner] == 1
                graph, path = state["graph"], "/graphs/" + state["graph"] + "/query"
                identity = scenario.request(owner, "/cluster/ready")["instanceId"]
                identifier, _ = scenario.reserve(owner, graph, path)
                lab.record("bolt-unconsumed-result-observed", owner=owner, instanceId=identity, metrics=held)
                lab.docker("kill", lab.prefix + "-" + owner)
                lab.record("bolt-owner-killed", owner=owner)
                lab.wait(lambda: lab.backend_state(owner, False), seconds=10)
                survivors = [node for node in NODES if node != owner]
                for node in survivors:
                    lab.wait(lambda node=node: lab.backend_state(node, True), seconds=10)
                release.write_text("EXITED")
                if process.wait(timeout=20):
                    raise AssertionError("旧Bolt结果失败/新连接恢复探针未通过，原始日志保留")
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)
        outcome = (lab.private / "bolt-exit.log").read_text().strip()
        match = re.fullmatch(r"PASSED (ServiceUnavailableException|SessionExpiredException)", outcome)
        if not match:
            raise AssertionError("Bolt故障探针未给出明确旧结果失败证据")
        # 旧节点上的SQL已计数一次；健康节点只能执行显式新连接的一条count，不能透明重放旧RUN。
        delta = sum(self.metrics(node, {counter})[counter] - baseline[node] for node in survivors)
        assert delta == 1, "健康节点出现额外SQL执行，不能宣称旧RUN未被重放"
        peer = survivors[0]
        assert scenario.status(peer, graph, identifier, identity, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        lab.record("bolt-old-result-failed-new-connection-passed", failure=match[1], survivorSqlExecutions=delta)
        self.wait_old_lease(owner, identity)
        lab.docker("start", lab.prefix + "-" + owner)
        lab.wait(lambda: scenario.request(owner, "/cluster/ready")["instanceId"] != identity)
        new_identity = scenario.request(owner, '/cluster/ready')['instanceId']
        assert scenario.status(peer, graph, identifier, identity, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        scenario.reserve(peer, graph, path, identity, identifier, expected=503)
        fresh, reservation = scenario.reserve(owner, graph, path)
        assert reservation["instanceId"] == new_identity and new_identity != identity
        assert scenario.execute("entry", graph, path, {
            "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, fresh)["rows"] == [[4]]
        lab.record("bolt-owner-new-generation-passed", owner=owner)

    def execute(self):
        lab = self.lab
        lab.report["scenario"] = "additional-faults"
        lab.prepare()
        compilation = lab.command([lab.javac, "--class-path", str(lab.driver_libs / "*"), "-d", str(lab.probe_classes),
                                   str(ROOT / "tools/Phase2DockerBoltFailureProbe.java")], check=False)
        (lab.private / "bolt-failure-compile.log").write_bytes(compilation.stdout + compilation.stderr)
        if compilation.returncode:
            raise RuntimeError("Bolt故障探针编译失败")
        state = lab.scenario.base_phase()
        lab.start_node("c")
        for node in NODES:
            lab.wait(lambda node=node: lab.backend_state(node, True), seconds=10)
        self.metadata_partition(state)
        self.bolt_exit(state)
        lab.bolt_probe("additional-faults-restored", state)
        lab.resource_check()
        lab.report["status"] = "PASSED_LOCAL_SIMULATION"
