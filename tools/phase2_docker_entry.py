"""双HAProxy入口的本机故障模拟；固定地址的前置转发器仍是单点，不签发生产HA结论。"""
import concurrent.futures
import http.client
import ipaddress
import os
from pathlib import Path
import re
import socket
import subprocess
import time
import urllib.request

from phase2_docker_faults import NODES, read_metrics


ROOT = Path(__file__).resolve().parents[1]
ENTRY_HEADER = "X-Ontograph-Lab-Entry"


def relay_configuration(primary, backup):
    primary, backup = str(ipaddress.IPv4Address(primary)), str(ipaddress.IPv4Address(backup))
    if primary == backup:
        raise ValueError("主备入口地址必须不同")
    lines = ["global", "    maxconn 64", "    stats socket ipv4@0.0.0.0:9999 level user", "defaults",
             "    mode tcp", "    retries 0", "    no option redispatch", "    timeout connect 3s",
             "    timeout client 360s", "    timeout server 360s"]
    for name, port in (("http", 8080), ("bolt", 7687)):
        lines += ["frontend relay_" + name, "    bind 0.0.0.0:" + str(port),
                  "    default_backend entries_" + name, "backend entries_" + name,
                  "    option httpchk",
                  '    http-check send meth GET uri /cluster/ready ver HTTP/1.1 hdr Host ontograph '
                  'hdr Authorization "${GRAPH_CLUSTER_CHECK_AUTH}"',
                  "    http-check expect status 200",
                  "    default-server init-state fully-down inter 1s fall 2 rise 1",
                  f"    server primary {primary}:{port} check port 8080",
                  f"    server backup {backup}:{port} check port 8080 backup"]
    return "\n".join(lines) + "\n"


class EntryFailover:
    def __init__(self, lab):
        self.lab = lab

    def metadata_host(self, node):
        return self.lab.pg

    def entry_configuration(self, config):
        old = "frontend graph_http\n    mode http\n"
        if config.count(old) != 1:
            raise ValueError("入口模板缺少唯一HTTP前端")
        return config.replace(old, old + "    http-response set-header " + ENTRY_HEADER + " primary\n", 1)

    def start_entries(self):
        lab = self.lab
        extra_ports = {}
        for name in ("http", "bolt", "stats", "backup_stats"):
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                extra_ports[name] = sock.getsockname()[1]
        self.ports = extra_ports
        config = lab.output / "entry-backup.cfg"
        config.write_text(lab.proxy_config.read_text().replace(ENTRY_HEADER + " primary", ENTRY_HEADER + " backup"))
        env = lab.private / "entry.env"
        lab.run_container(lab.prefix + "-entry-backup", lab.args.haproxy_image, 5,
                          "--env-file", str(env), "-p", "127.0.0.1:" + str(extra_ports["backup_stats"]) + ":9999",
                          "-v", str(config) + ":/usr/local/etc/haproxy/haproxy.cfg:ro")
        relay = lab.output / "entry-relay.cfg"
        relay.write_text(relay_configuration(str(lab.subnet[3]), str(lab.subnet[5])))
        lab.run_container(lab.prefix + "-entry-relay", lab.args.haproxy_image, 6, "--env-file", str(env),
                          "-p", "127.0.0.1:" + str(extra_ports["http"]) + ":8080",
                          "-p", "127.0.0.1:" + str(extra_ports["bolt"]) + ":7687",
                          "-p", "127.0.0.1:" + str(extra_ports["stats"]) + ":9999",
                          "-v", str(relay) + ":/usr/local/etc/haproxy/haproxy.cfg:ro")
        lab.env["GRAPH_PHASE2_ENTRY_URL"] = "http://127.0.0.1:" + str(extra_ports["http"])
        lab.env["GRAPH_PHASE2_BOLT_URI"] = "bolt://127.0.0.1:" + str(extra_ports["bolt"])
        lab.scenario.urls["entry"] = lab.env["GRAPH_PHASE2_ENTRY_URL"]
        lab.wait(lambda: self.relay_state(True), seconds=15)
        lab.wait(lambda: self.entry_role() == "primary", seconds=15)
        lab.record("dual-entries-ready", fixedRelayIsSinglePoint=True)

    def relay_state(self, primary_up):
        rows = {(row["pxname"], row["svname"]): row["status"] for row in self.lab.stats(self.ports["stats"])
                if row.get("pxname") in {"entries_http", "entries_bolt"}
                and row.get("svname") in {"primary", "backup"}}
        return all(rows.get((name, "backup")) == "UP"
                   and rows.get((name, "primary")) == ("UP" if primary_up else "DOWN")
                   for name in ("entries_http", "entries_bolt"))

    def entry_role(self):
        request = urllib.request.Request(self.lab.env["GRAPH_PHASE2_ENTRY_URL"] + "/cluster/ready",
                                         headers={"Authorization": self.lab.scenario.auth})
        with urllib.request.urlopen(request, timeout=3) as response:
            assert response.status == 200
            return response.headers.get(ENTRY_HEADER)

    def execute(self):
        lab = self.lab
        lab.report.update(scenario="entry-failover", fixedRelayIsSinglePoint=True)
        lab.prepare()
        lab.start_node("c")
        for node in NODES:
            lab.wait(lambda node=node: lab.backend_state(node, True), seconds=10)
        self.start_entries()
        compilation = lab.command([lab.javac, "--class-path", str(lab.driver_libs / "*"), "-d", str(lab.probe_classes),
                                   str(ROOT / "tools/Phase2DockerBoltFailureProbe.java")], check=False)
        (lab.private / "entry-bolt-compile.log").write_bytes(compilation.stdout + compilation.stderr)
        if compilation.returncode:
            raise RuntimeError("入口Bolt故障探针编译失败")
        state = lab.scenario.base_phase()
        self.switch_with_active_work(state)
        lab.resource_check()
        lab.report["status"] = "PASSED_LOCAL_SIMULATION"

    def switch_with_active_work(self, state):
        lab, scenario = self.lab, self.lab.scenario
        identities = {node: scenario.request(node, "/cluster/ready")["instanceId"] for node in NODES}
        graph = state["graph"]
        dashboard = scenario.request("entry", scenario.base(graph) + "/dashboards/default")
        slow = graph + "-entry-slow"
        scenario.request("a", "/graphs/" + slow + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": lab.database, "table": "cancel_slow", "id": "id",
                                   "properties": {"id": "id", "delayed": "delayed"}}},
            "edges": {}})
        path = "/graphs/" + slow + "/query"
        identifier, _ = scenario.reserve("a", slow, path)
        counter = "ontograph_doris_executions_total"
        before = sum(read_metrics(lab, node, {counter})[counter] for node in NODES)
        marker, release = lab.private / "entry-bolt-first-pull", lab.private / "entry-primary-exited"
        command = [lab.java, "--class-path", str(lab.driver_libs / "*") + os.pathsep + str(lab.probe_classes),
                   "Phase2DockerBoltFailureProbe", graph, str(marker), str(release)]
        with (lab.private / "entry-bolt-exit.log").open("wb") as log:
            process = subprocess.Popen(command, env=lab.env, stdout=log, stderr=subprocess.STDOUT)
            try:
                lab.wait(marker.exists, seconds=15)
                primary_bolt = [row for row in lab.stats() if row.get("pxname") == "graph_bolt_nodes"
                                and row.get("svname") in {"node-" + node for node in NODES}]
                assert sum(int(row["scur"]) for row in primary_bolt) == 1
                owner = next(row["svname"][-1] for row in primary_bolt if int(row["scur"]) == 1)
                held = read_metrics(lab, owner, {"ontograph_bolt_results_buffered", "ontograph_bolt_rows_buffered"})
                assert held["ontograph_bolt_results_buffered"] == 1 and held["ontograph_bolt_rows_buffered"] > 0
                lab.record("primary-entry-bolt-result-held", queryOwner=owner, metrics=held)
                with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                    pending = pool.submit(self.old_http_request, slow, path, identifier)
                    scenario.until(lambda: scenario.status("a", slow, identifier),
                                   lambda value: value["state"] == "RUNNING")
                    lab.docker("kill", lab.prefix + "-entry")
                    failed_at = time.monotonic()
                    lab.record("primary-entry-killed", queryInstancesRetained=True)
                    lab.wait(lambda: self.relay_state(False), seconds=10)
                    lab.wait(lambda: self.entry_role() == "backup", seconds=10)
                    lab.record("backup-entry-selected", observedSeconds=time.monotonic() - failed_at)
                    outcome = pending.result(timeout=10)
                    assert outcome["outcome"] == "transport-error", outcome
                    lab.record("old-http-response-unconfirmed", exception=outcome["exception"])
                    original = scenario.status("entry", slow, identifier, identities["a"])
                    assert original["instanceId"] == identities["a"] and original["state"] == "RUNNING"
                    scenario.request("entry", scenario.base(slow) + "/executions/" + identifier + "/cancel",
                                     "POST", {}, {"X-Ontograph-Execution-Instance": identities["a"]})
                    scenario.until(lambda: scenario.status("entry", slow, identifier, identities["a"]),
                                   lambda value: value["state"] == "CANCELLED")
                    rejected = scenario.execute("entry", slow, path, {
                        "cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}},
                        identifier, identities["a"], expected=409)
                    assert rejected["code"] == "EXECUTION_NOT_RUNNABLE"
                release.write_text("EXITED")
                if process.wait(timeout=20):
                    raise AssertionError("入口退出后的Bolt旧结果/新连接检查失败，私有日志保留")
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)
        outcome = (lab.private / "entry-bolt-exit.log").read_text().strip()
        match = re.fullmatch(r"PASSED (ServiceUnavailableException|SessionExpiredException)", outcome)
        assert match is not None, "缺少旧Bolt结果失败证据"
        assert scenario.request("entry", "/graphs/" + graph + "/query", "POST", {
            "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}})["rows"] == [[4]]
        assert scenario.request("entry", scenario.base(graph) + "/dashboards/default") == dashboard
        after = sum(read_metrics(lab, node, {counter})[counter] for node in NODES)
        assert after - before == 4, "在途HTTP、旧Bolt及两个显式新查询之外出现额外SQL，不能证明未重放"
        for node in NODES:
            assert scenario.request(node, "/cluster/ready")["instanceId"] == identities[node]
        lab.record("backup-http-bolt-and-control-passed", oldBoltFailure=match[1], sqlExecutions=after - before)
        lab.docker("start", lab.prefix + "-entry")
        lab.wait(lambda: self.relay_state(True), seconds=15)
        lab.wait(lambda: self.entry_role() == "primary", seconds=15)
        assert scenario.status("entry", slow, identifier, identities["a"])["state"] == "CANCELLED"
        lab.bolt_probe("entry-primary-restored", state)
        lab.record("primary-entry-restored", queryInstanceGenerationsUnchanged=True)

    def old_http_request(self, graph, path, identifier):
        try:
            self.lab.scenario.execute("entry", graph, path, {
                "cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}}, identifier)
            return {"outcome": "response"}
        except (OSError, http.client.HTTPException, ValueError) as error:
            return {"outcome": "transport-error", "exception": type(error).__name__}
