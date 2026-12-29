"""本机隔离Docker节点模拟；复用现有Doris，不操作共享FE/BE或非本轮容器。"""
import argparse
import base64
import concurrent.futures
import csv
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.request
import uuid
import zipfile

from phase2_cluster_acceptance import Scenario
from phase2_haproxy import configuration


ROOT = Path(__file__).resolve().parents[1]
NODE_HOSTS = {'a': 10, 'b': 11, 'c': 12}


def node_peers(subnet):
    # 离线名称可能解析到本轮网络之外；可信同伴始终使用已固定的专用网络地址。
    return {'node-' + node: 'http://' + str(subnet[host]) + ':8080' for node, host in NODE_HOSTS.items()}


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Lab:
    def __init__(self, args):
        self.args = args
        self.run_id = uuid.uuid4().hex[:12]
        self.prefix = "og-phase2-" + self.run_id
        self.output = args.output.resolve()
        self.output.mkdir(parents=True, exist_ok=False)
        self.private = self.output / "private"
        self.private.mkdir(mode=0o700)
        self.containers = []
        self.additional = None
        self.node_images = {}
        self.direct_bolt_ports = {}
        self.network = None
        self.owner_marker = self.private / "doris-database-owner"
        self.database = "graph_ui_" + uuid.uuid4().hex
        self.events = []
        self.env = os.environ.copy()
        self.env.update(GRAPH_PHASE2_DISPOSABLE="true", GRAPH_PHASE2_HTTP_USER="phase2",
                        GRAPH_PHASE2_HTTP_PASSWORD=secrets.token_urlsafe(24))
        self.java = str(Path(os.environ["JAVA_HOME"]) / "bin/java")
        self.javac = str(Path(os.environ["JAVA_HOME"]) / "bin/javac")
        self.ports = {node: port() for node in ("a", "b", "c", "entry", "bolt", "stats")}
        self.report = {"scope": "同一宿主机Docker容器模拟，不是跨物理主机验收", "events": self.events,
                       "runId": self.run_id, "status": "RUNNING", "productionHaAccepted": False}

    def command(self, args, *, input=None, timeout=120, check=True):
        result = subprocess.run(args, input=input, capture_output=True, timeout=timeout)
        if check and result.returncode:
            # 不把Docker或JDBC可能回显的配置/凭据带入公开报告。
            evidence = self.private / ("command-failure-" + uuid.uuid4().hex + ".log")
            evidence.write_bytes(b"STDOUT\n" + result.stdout + b"\nSTDERR\n" + result.stderr)
            evidence.chmod(0o600)
            raise RuntimeError("子命令失败：" + Path(args[0]).name + "（退出码" + str(result.returncode) + "）")
        return result

    def docker(self, *args, **kwargs):
        return self.command(["docker", *args], **kwargs)

    def record(self, name, **values):
        self.events.append(dict(name=name, at=time.time(), **values))
        (self.output / "report.json").write_text(json.dumps(self.report, ensure_ascii=False, indent=2) + "\n")

    def wait(self, callback, seconds=90):
        deadline = time.monotonic() + seconds
        while True:
            try:
                if callback():
                    return
            except (OSError, ValueError, AssertionError, RuntimeError):
                pass
            if time.monotonic() >= deadline:
                raise TimeoutError("测试依赖未在观察期限内就绪")
            time.sleep(.5)

    def environment(self, name, values):
        path = self.private / (name + ".env")
        for value in values.values():
            if "\n" in str(value) or "\r" in str(value):
                raise ValueError("环境值不能包含换行")
        path.write_text("".join(str(key) + "=" + str(value) + "\n" for key, value in values.items()))
        path.chmod(0o600)
        return path

    def prepare(self):
        # 只使用已存在的镜像，不由演练脚本隐式拉取或升级依赖。
        images = {}
        for kind, image in [("java", self.args.java_image), ("haproxy", self.args.haproxy_image), ("postgres", "postgres:16.15")]:
            images[kind] = self.docker("image", "inspect", image, "--format", "{{.Id}}").stdout.decode().strip()
        context = self.output / "image"
        context.mkdir()
        shutil.copy2(self.args.jar, context / "application.jar")
        self.command([self.javac, "-d", str(context), str(ROOT / "tools/ClusterContainerProbe.java")])
        (context / "Dockerfile").write_text("FROM " + self.args.java_image + "\nWORKDIR /app\n"
            "COPY application.jar /app/application.jar\nCOPY ClusterContainerProbe.class /app/ClusterContainerProbe.class\n"
            "ENTRYPOINT [\"java\",\"-Xmx384m\",\"-jar\",\"/app/application.jar\"]\n")
        self.image = self.prefix + ":test"
        build = self.docker("build", "--pull=false", "-t", self.image, str(context), timeout=180, check=False)
        (self.output / "image-build.log").write_bytes(build.stdout + build.stderr)
        if build.returncode:
            raise RuntimeError("测试镜像构建失败，原始构建日志已保留")
        self.report.update(images=images, jarSha256=hashlib.sha256((context / "application.jar").read_bytes()).hexdigest())
        # 提取同一被测包中的驱动，避免夹具另选版本。
        with zipfile.ZipFile(context / "application.jar") as archive:
            connector = next(name for name in archive.namelist() if "/mysql-connector-j-" in name and name.endswith(".jar"))
            self.connector = self.private / "mysql-connector.jar"
            self.connector.write_bytes(archive.read(connector))
            self.driver_libs = self.private / "driver-libs"
            self.driver_libs.mkdir()
        # Neo4j客户端及其传递依赖是测试依赖，不在服务端Boot包中；使用Maven解析的完整依赖集。
        dependencies = []
        for value in self.args.bolt_classpath_file.read_text().strip().split(os.pathsep):
            path = Path(value)
            if not path.is_file() or path.suffix != ".jar" or (self.driver_libs / path.name).exists():
                raise ValueError("Bolt测试依赖必须为存在且文件名唯一的JAR")
            shutil.copy2(path, self.driver_libs / path.name)
            dependencies.append({"name": path.name, "sha256": hashlib.sha256(path.read_bytes()).hexdigest()})
        if not any(item["name"].startswith("neo4j-java-driver-") for item in dependencies):
            raise ValueError("测试依赖缺少Neo4j客户端驱动")
        self.report["boltClientDependencies"] = dependencies
        self.probe_classes = self.private / "probe-classes"
        compile_probe = self.command([self.javac, "--class-path", str(self.driver_libs / "*"),
                                     "-d", str(self.probe_classes), str(ROOT / "tools/Phase2DockerBoltProbe.java")], check=False)
        (self.private / "bolt-compile.log").write_bytes(compile_probe.stdout + compile_probe.stderr)
        if compile_probe.returncode:
            raise RuntimeError("Bolt探针编译失败；尚未创建演练数据")
        preflight = self.command([self.java, "--class-path", str(self.driver_libs / "*") + os.pathsep + str(self.probe_classes),
                                  "Phase2DockerBoltProbe", "--check"], check=False)
        (self.private / "bolt-preflight.log").write_bytes(preflight.stdout + preflight.stderr)
        if preflight.returncode or preflight.stdout.decode().strip() != "READY":
            raise RuntimeError("Bolt探针运行依赖不完整；尚未创建演练数据")
        self.fixture("create")
        existing = []
        for network in self.docker("network", "ls", "-q").stdout.decode().split():
            for item in json.loads(self.docker("network", "inspect", network, "--format", "{{json .IPAM.Config}}").stdout):
                if item.get("Subnet"):
                    existing.append(ipaddress.ip_network(item["Subnet"]))
        self.subnet = next(ipaddress.ip_network(f"172.29.{number}.0/24") for number in range(64, 240)
                           if not any(ipaddress.ip_network(f"172.29.{number}.0/24").overlaps(other)
                                      for other in existing if other.version == 4))
        network = self.prefix
        self.docker("network", "create", "--subnet", str(self.subnet), "--label", "ontograph.phase2.run=" + self.run_id, network)
        self.network = network
        pg_env = self.environment("postgres", {"POSTGRES_USER": "graph_test", "POSTGRES_PASSWORD": secrets.token_urlsafe(24),
                                               "POSTGRES_DB": "graph_meta_test_phase2"})
        self.pg_password = dict(line.split("=", 1) for line in pg_env.read_text().splitlines())["POSTGRES_PASSWORD"]
        self.pg = self.prefix + "-metadata"
        self.run_container(self.pg, "postgres:16.15", 2, "--env-file", str(pg_env))
        self.wait(self.metadata_ready)
        for path in sorted((ROOT / "src/main/resources/metadata/postgresql").glob("V00[123]__*.sql")):
            result = self.docker("exec", "-i", self.pg, "psql", "-v", "ON_ERROR_STOP=1", "-U", "graph_test",
                                 "-d", "graph_meta_test_phase2", input=path.read_bytes(), check=False)
            (self.private / (path.name + ".log")).write_bytes(result.stdout + result.stderr)
            if result.returncode:
                raise RuntimeError("测试元数据库DDL安装失败，原始日志已保留")
        peers = node_peers(self.subnet)
        self.config = self.output / "application-test.properties"
        self.config.write_text("server.address=0.0.0.0\ngraph.cluster.max-forwarded=2\n" +
                               "".join("graph.cluster.peers." + name + "=" + url + "\n" for name, url in peers.items()))
        self.config.chmod(0o644)
        for node in ("a", "b", "c"):
            self.env["GRAPH_PHASE2_" + node.upper() + "_URL"] = "http://127.0.0.1:" + str(self.ports[node])
            self.env["GRAPH_PHASE2_MANAGE_" + node.upper() + "_URL"] = "http://127.0.0.1:1"
        self.env["GRAPH_PHASE2_ENTRY_URL"] = "http://127.0.0.1:" + str(self.ports["entry"])
        self.env["GRAPH_PHASE2_BOLT_URI"] = "bolt://127.0.0.1:" + str(self.ports["bolt"])
        self.start_node("a")
        self.start_node("b")
        proxy = configuration([{"name": "node-" + node, "http": url, "boltPort": 7687} for node, url in zip(("a", "b", "c"), peers.values())],
                              address="0.0.0.0", http_port=8080, bolt_port=7687)
        # C尚未启动；上述固定IP配置不要求所有节点同时具有有效名称解析。
        # 本轮专用只读状态口，用实际backend状态划分故障窗口与稳定N−1窗口。
        proxy = proxy.replace("global\n", "global\n    stats socket ipv4@0.0.0.0:9999 level user\n", 1)
        if self.additional is not None:
            proxy = self.additional.entry_configuration(proxy)
        self.proxy_config = self.output / "haproxy.cfg"
        self.proxy_config.write_text(proxy)
        check_auth = "Basic " + base64.b64encode((self.env["GRAPH_PHASE2_HTTP_USER"] + ":" + self.env["GRAPH_PHASE2_HTTP_PASSWORD"]).encode()).decode()
        proxy_env = self.environment("entry", {"GRAPH_CLUSTER_CHECK_AUTH": check_auth})
        self.run_container(self.prefix + "-entry", self.args.haproxy_image, 3, "--env-file", str(proxy_env),
                           "-p", "127.0.0.1:" + str(self.ports["entry"]) + ":8080",
                           "-p", "127.0.0.1:" + str(self.ports["bolt"]) + ":7687",
                           "-p", "127.0.0.1:" + str(self.ports["stats"]) + ":9999",
                           "-v", str(self.proxy_config) + ":/usr/local/etc/haproxy/haproxy.cfg:ro")
        self.scenario = ContainerScenario(self)
        self.wait(lambda: self.scenario.request("entry", "/cluster/ready")["state"] == "READY")
        self.record("environment-ready", nodes=2, metadata="postgres:16.15",
                    queryBudget="查询与健康池预算以被测构建配置为准；转发额度降为2用于控制饱和场景")

    def metadata_ready(self):
        # 官方镜像初始化阶段只开放临时Unix socket；TCP查询成功才证明目标库已建立且正式服务接流。
        # 密码只在容器内部从已有环境传给psql，不放入宿主命令参数。
        return self.docker("exec", self.pg, "sh", "-c", 'export PGPASSWORD="$POSTGRES_PASSWORD"; exec "$@"',
                           "probe", "psql", "-h", "127.0.0.1", "-v", "ON_ERROR_STOP=1",
                           "-U", "graph_test", "-d", "graph_meta_test_phase2", "-tAc", "SELECT 1",
                           check=False).returncode == 0

    def fixture(self, action):
        result = subprocess.run([self.java, "--class-path", str(self.connector), str(ROOT / "tools/Phase2DockerDatabase.java"),
                                 action, self.database, str(self.owner_marker)], cwd=ROOT, env=self.env, capture_output=True, timeout=90)
        (self.private / ("fixture-" + action + ".log")).write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("随机Doris夹具" + action + "失败；私有日志保留")

    def run_container(self, name, image, ip, *options, command=()):
        # 创建成功即登记所有权；启动失败也必须由finally回收，不能漏掉已创建的容器/卷。
        self.docker("create", "--name", name, "--label", "ontograph.phase2.run=" + self.run_id,
                    "--network", self.network, "--ip", str(self.subnet[ip]), *options, image, *command)
        self.containers.append(name)
        self.docker("start", name)

    def start_node(self, node, *, expect_ready=True):
        metadata_host = self.pg if self.additional is None else self.additional.metadata_host(node)
        options = "-Dlogging.level.root=WARN"
        if getattr(self.args, "scenario", None) == "sf1-capacity":
            # 只覆盖本轮容量实例；元数据库与其他故障场景保持原配置。
            options += " -Dgraph.max-concurrent-queries=" + str(self.args.capacity_query_slots)
            options += " -Dspring.datasource.hikari.maximum-pool-size=" + str(self.args.capacity_business_pool_size)
        env = self.environment(node, {"GRAPH_HTTP_USER": self.env["GRAPH_PHASE2_HTTP_USER"],
            "GRAPH_HTTP_PASSWORD": self.env["GRAPH_PHASE2_HTTP_PASSWORD"], "GRAPH_BOLT_USER": "phase2",
            "GRAPH_BOLT_PASSWORD": self.env["GRAPH_PHASE2_HTTP_PASSWORD"], "GRAPH_BOLT_ADDRESS": "0.0.0.0",
            "GRAPH_CLUSTER_ENABLED": "true", "GRAPH_CLUSTER_NODE": "node-" + node, "GRAPH_METADATA_MODE": "POSTGRESQL",
            "GRAPH_METADATA_JDBC_URL": "jdbc:postgresql://" + metadata_host + ":5432/graph_meta_test_phase2",
            "GRAPH_METADATA_USER": "graph_test", "GRAPH_METADATA_PASSWORD": self.pg_password,
            "GRAPH_USER": self.env["GRAPH_USER"], "GRAPH_PASSWORD": self.env["GRAPH_PASSWORD"],
            "GRAPH_JDBC_URL": self.args.container_doris_url.replace("{database}", self.database),
            "SPRING_CONFIG_ADDITIONAL_LOCATION": "file:/app/application-test.properties",
            "GRAPH_STATE_DIR": "/tmp/phase2-state", "JAVA_TOOL_OPTIONS": options})
        ports = []
        if node in self.direct_bolt_ports:
            ports = ["-p", "127.0.0.1:" + str(self.direct_bolt_ports[node]) + ":7687"]
        # C延迟到负载之后加入。预选但未绑定的端口可能已被客户端占用，交给Docker原子分配。
        http_port = "" if node == "c" else str(self.ports[node])
        self.run_container(self.prefix + "-" + node, self.node_images.get(node, self.image),
                           NODE_HOSTS[node], *ports,
                           "--env-file", str(env), "-p", "127.0.0.1:" + http_port + ":8080",
                           "-v", str(self.config) + ":/app/application-test.properties:ro")
        if node == "c":
            published = self.docker("port", self.prefix + "-c", "8080/tcp").stdout.decode().strip()
            match = re.fullmatch(r"127\.0\.0\.1:(\d+)", published)
            if match is None or not 1 <= int(match[1]) <= 65535:
                raise ValueError("第三节点必须只发布有效的回环端口")
            self.ports[node] = int(match[1])
            url = "http://" + published
            self.env["GRAPH_PHASE2_C_URL"] = url
            if hasattr(self, "scenario"):
                self.scenario.urls[node] = url
        if not expect_ready:
            return
        def ready():
            request = urllib.request.Request(self.env["GRAPH_PHASE2_" + node.upper() + "_URL"] + "/cluster/ready",
                headers={"Authorization": "Basic " + base64.b64encode((self.env["GRAPH_PHASE2_HTTP_USER"] + ":" + self.env["GRAPH_PHASE2_HTTP_PASSWORD"]).encode()).decode()})
            with urllib.request.urlopen(request, timeout=3) as response:
                return response.status == 200
        self.wait(ready)

    def sample(self, label, state):
        request, expected = self.private / "read.json", self.private / "expected.json"
        request.write_text(json.dumps({"cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}))
        expected.write_text(json.dumps({"version": 1, "columns": ["total"], "rows": [[4]], "truncated": False}))
        args = ["python3", str(ROOT / "tools/phase2_capacity_probe.py"), "--label", label, "--graph", state["graph"],
                "--request", str(request), "--expected-result", str(expected), "--require-complete", "--output",
                str(self.output / (label + ".json")), "--seconds", str(self.args.seconds), "--samples", "100000",
                "--concurrency", str(self.args.clients)]
        with (self.output / (label + ".log")).open("w") as log:
            code = subprocess.run(args, env=self.env, stdout=log, stderr=subprocess.STDOUT, timeout=self.args.seconds + 90).returncode
        if code:
            raise RuntimeError(label + "采样不具备评审资格，原报告保留")
        self.record(label, samplingComplete=True, productionCapacityAccepted=False)

    def bolt_probe(self, label, state):
        result = subprocess.run([self.java, "--class-path", str(self.driver_libs / "*") + os.pathsep + str(self.probe_classes),
                                 "Phase2DockerBoltProbe", state["graph"]],
                                env=self.env, capture_output=True, timeout=30)
        (self.private / (label + "-bolt.log")).write_bytes(result.stdout + result.stderr)
        if result.returncode or result.stdout.decode().strip() != "PASSED":
            raise RuntimeError("Bolt入口查询失败，私有日志已保留")
        self.record(label + "-bolt-passed", expectedPersonCount=4)

    def resource_check(self):
        # 请求完成后只观察回收，不放大查询期限；历史结果/游标保留不属于活跃查询资源。
        required = {"ontograph_query_inflight", "ontograph_doris_statements_active",
                    "ontograph_doris_cancellations_active", "hikaricp_connections_active",
                    "hikaricp_connections_pending", "ontograph_bolt_connections_active",
                    "ontograph_bolt_connections_unauthenticated", "ontograph_bolt_results_reserved",
                    "ontograph_bolt_results_buffered", "ontograph_bolt_rows_buffered"}
        for node in ("a", "b", "c"):
            def recovered():
                result = self.docker("exec", self.prefix + "-" + node, "java", "-cp", "/app",
                                     "ClusterContainerProbe", "GET", "/actuator/prometheus", "")
                status, content = result.stdout.decode().split("\n", 1)
                if status != "200":
                    return False
                values = {}
                for line in content.splitlines():
                    match = re.match(r"^(\w+)(?:\{[^}]*\})?\s+(\S+)", line)
                    if match and match[1] in required:
                        values.setdefault(match[1], []).append(float(match[2]))
                (self.output / ("resources-" + node + ".json")).write_text(json.dumps(values, indent=2) + "\n")
                return set(values) == required and all(value == 0 for group in values.values() for value in group)
            self.wait(recovered, seconds=20)
        self.record("resources-released", nodes=3)

    def stats(self, port=None):
        with socket.create_connection(("127.0.0.1", self.ports["stats"] if port is None else port), timeout=3) as connection:
            connection.sendall(b"show stat\n")
            connection.shutdown(socket.SHUT_WR)
            chunks = []
            while data := connection.recv(65536):
                chunks.append(data)
                if sum(map(len, chunks)) > 1024 * 1024:
                    raise ValueError("入口状态响应超限")
        lines = b"".join(chunks).decode().strip().removeprefix("# ").splitlines()
        return list(csv.DictReader(lines))

    def backend_state(self, node, ready):
        backends = {"graph_http_nodes", "graph_control_nodes", "graph_accepted_nodes", "graph_bolt_nodes"}
        rows = {row["pxname"]: row["status"] for row in self.stats()
                if row.get("svname") == "node-" + node and row.get("pxname") in backends}
        return set(rows) == backends and all(status == ("UP" if ready else "DOWN") for status in rows.values())

    def execute(self):
        self.prepare()
        state = self.scenario.base_phase()
        self.record("base-passed")
        for phase in ("drain", "control", "all_drain"):
            getattr(self.scenario, phase + "_phase")(state)
            self.record(phase + "-passed")
        self.start_node("c")
        self.scenario.third_phase(state)
        self.record("third-node-passed")
        for node in ("a", "b", "c"):
            self.wait(lambda node=node: self.backend_state(node, True), seconds=10)
        self.bolt_probe("n-three", state)
        self.sample("n-three", state)
        old = self.scenario.request("a", "/cluster/ready")["instanceId"]
        identifier, _ = self.scenario.reserve("a", state["graph"], "/graphs/" + state["graph"] + "/query")
        self.docker("network", "disconnect", self.network, self.prefix + "-a")
        self.record("network-disconnected", target="node-a")
        try:
            self.wait(lambda: self.backend_state("a", False), seconds=10)
            self.record("partition-entry-converged")
            # 等待既有15秒租约及入口探测收敛，不改变应用查询或租约预算。
            self.wait(lambda: self.scenario.status("b", state["graph"], identifier, old, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE", seconds=25)
            self.sample("n-minus-one-partition", state)
            self.bolt_probe("n-minus-one-partition", state)
        finally:
            self.docker("network", "connect", "--ip", str(self.subnet[10]), self.network, self.prefix + "-a")
        self.wait(lambda: self.scenario.request("a", "/cluster/ready")["instanceId"] == old)
        self.wait(lambda: self.backend_state("a", True), seconds=10)
        self.record("network-restored", sameInstance=True)
        # 使用新base场景避免耗时采样让原终态自然到期，原保留期限保持不变。
        state = self.scenario.base_phase()
        marker = self.private / "crash-marker.json"
        original_marker = os.environ.get("GRAPH_PHASE2_FAULT_MARKER")
        os.environ["GRAPH_PHASE2_FAULT_MARKER"] = str(marker)
        try:
            with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                pending = pool.submit(self.scenario.crash_phase, state)
                self.wait(marker.exists, seconds=15)
                self.docker("kill", self.prefix + "-a")
                self.record("node-killed", target="node-a")
                pending.result(timeout=20)
        finally:
            if original_marker is None:
                os.environ.pop("GRAPH_PHASE2_FAULT_MARKER", None)
            else:
                os.environ["GRAPH_PHASE2_FAULT_MARKER"] = original_marker
        self.wait(lambda: self.backend_state("a", False), seconds=10)
        for node in ("b", "c"):
            self.wait(lambda node=node: self.backend_state(node, True), seconds=10)
        self.record("exit-entry-converged")
        self.sample("n-minus-one-exit", state)
        self.bolt_probe("n-minus-one-exit", state)
        self.docker("start", self.prefix + "-a")
        self.wait(lambda: self.scenario.request("a", "/cluster/ready")["instanceId"] != state["identities"]["a"])
        self.scenario.restart_phase(state)
        self.record("same-address-new-generation-passed")
        self.bolt_probe("restored", state)
        self.resource_check()
        self.report["status"] = "PASSED_LOCAL_SIMULATION"

    def cleanup(self):
        failures = []
        for name in reversed(self.containers):
            try:
                result = self.docker("logs", name, check=False)
                # 服务原始日志可能包含源端信息，仅保留私有本地产物。
                (self.private / (name + ".log")).write_bytes(result.stdout + result.stderr)
            except Exception:
                failures.append("container-log-collection")
            try:
                if self.docker("rm", "-f", "-v", name, check=False).returncode:
                    failures.append("container-removal")
            except Exception:
                failures.append("container-removal")
        if self.network:
            try:
                if self.docker("network", "rm", self.network, check=False).returncode:
                    failures.append("network-removal")
            except Exception:
                failures.append("network-removal")
        if self.owner_marker.exists():
            try:
                self.fixture("drop")
            except Exception:
                failures.append("owned-doris-database-removal")
        self.report["cleanup"] = "PASSED" if not failures else failures
        if failures:
            self.report["status"] = "FAILED_CLEANUP"
        self.record("cleanup-completed")


class ContainerScenario(Scenario):
    def __init__(self, lab):
        self.lab = lab
        self.database = lab.database
        self.urls = {key: lab.env["GRAPH_PHASE2_" + key.upper() + "_URL"].rstrip("/")
                     for key in ("a", "b", "c", "entry", "manage_a", "manage_b", "manage_c")}
        self.auth = "Basic " + base64.b64encode((lab.env["GRAPH_PHASE2_HTTP_USER"] + ":" + lab.env["GRAPH_PHASE2_HTTP_PASSWORD"]).encode()).decode()

    def request(self, node, path, method="GET", body=None, headers=None, expected=200, authenticated=True):
        if node.startswith("manage_"):
            value = self.lab.docker("exec", self.lab.prefix + "-" + node[-1], "java", "-cp", "/app",
                                    "ClusterContainerProbe", method, path, "" if body is None else json.dumps(body))
            status, content = value.stdout.decode().split("\n", 1)
            assert int(status) == expected, (node, path, status)
            return json.loads(content)
        return super().request(node, path, method, body, headers, expected, authenticated)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--java-image", required=True)
    parser.add_argument("--haproxy-image", required=True)
    parser.add_argument("--bolt-classpath-file", type=Path, required=True, help="Maven dependency:build-classpath生成的完整测试依赖文件")
    parser.add_argument("--container-doris-url", required=True, help="容器可达的现有Doris JDBC根地址，库名位置使用{database}，不含凭据")
    parser.add_argument("--seconds", type=int, default=10, help="每个有界采样窗口，非生产SLO")
    parser.add_argument("--clients", type=int, default=4)
    parser.add_argument("--old-jar", type=Path, help="rolling-upgrade模式的真实旧包，不能与--jar内容相同")
    parser.add_argument("--ldbc-data", type=Path, help="SF1原始CSV目录，含dynamic/static")
    parser.add_argument("--ldbc-reference", type=Path, help="固定提交的SNB v1查询参考目录")
    parser.add_argument("--capacity-topologies", nargs="+", choices=("single", "three", "n-minus-one"),
                        default=["single", "three", "n-minus-one"], help="显式选择容量诊断拓扑；子集不代表完整矩阵")
    parser.add_argument("--capacity-query-slots", type=int, default=8, help="SF1每实例查询额度，默认8；改变后独立验收")
    parser.add_argument("--capacity-business-pool-size", type=int, default=8,
                        help="SF1每实例业务连接上限，默认8；独立健康池另行实测记录")
    parser.add_argument("--scenario", choices=("baseline", "additional-faults", "entry-failover", "metadata-failover",
                                               "rolling-upgrade", "sf1-capacity"),
                        default="baseline", help="选择节点/入口/元数据库故障、构建包升级回退或SF1短窗的同机模拟")
    args = parser.parse_args()
    if not 1 <= args.capacity_query_slots <= 1024 or not 1 <= args.capacity_business_pool_size <= 1024:
        parser.error("容量查询额度与业务连接上限必须在1到1024之间")
    if args.scenario != "sf1-capacity" and (args.capacity_query_slots != 8 or args.capacity_business_pool_size != 8):
        parser.error("容量资源参数只用于sf1-capacity场景")
    if os.environ.get("GRAPH_PHASE2_DISPOSABLE") != "true":
        parser.error("须明确设置GRAPH_PHASE2_DISPOSABLE=true，仅创建本轮独占资源")
    if not args.jar.is_file() or not args.bolt_classpath_file.is_file() or args.output.exists() or not 1 <= args.seconds <= 60 or not 1 <= args.clients <= 16:
        parser.error("产物/输出/短窗口/并发参数不合法")
    if args.scenario == "rolling-upgrade" and (args.old_jar is None or not args.old_jar.is_file()):
        parser.error("rolling-upgrade必须显式提供存在的--old-jar")
    if args.scenario == "sf1-capacity":
        if len(set(args.capacity_topologies)) != len(args.capacity_topologies):
            parser.error("容量拓扑不能重复")
        if (args.ldbc_data is None or not args.ldbc_data.is_dir() or args.ldbc_reference is None
                or not args.ldbc_reference.is_dir() or args.clients < 2 or args.seconds < 10):
            parser.error("sf1-capacity需要CSV/查询参考目录、至少2客户端及10秒窗口")
        from phase2_docker_capacity import validate_stream_url
        validate_stream_url(os.environ.get("DORIS_STREAM_LOAD_URL", ""))
        import neo4j
    for name in ("JAVA_HOME", "DORIS_TEST_URL", "GRAPH_USER", "GRAPH_PASSWORD"):
        if not os.environ.get(name):
            parser.error("缺少" + name)
    if args.container_doris_url.count("{database}") != 1 or re_credentials(args.container_doris_url):
        parser.error("容器Doris地址须有唯一{database}位置且不携带凭据")
    lab = Lab(args)
    if args.scenario == "additional-faults":
        from phase2_docker_faults import AdditionalFaults
        lab.additional = AdditionalFaults(lab)
    elif args.scenario == "entry-failover":
        from phase2_docker_entry import EntryFailover
        lab.additional = EntryFailover(lab)
    elif args.scenario == "metadata-failover":
        from phase2_docker_metadata import MetadataFailover
        lab.additional = MetadataFailover(lab)
    elif args.scenario == "rolling-upgrade":
        from phase2_docker_upgrade import RollingUpgrade
        lab.additional = RollingUpgrade(lab)
    elif args.scenario == "sf1-capacity":
        from phase2_docker_capacity import Sf1Capacity
        lab.additional = Sf1Capacity(lab)
    try:
        if lab.additional is None:
            lab.execute()
        else:
            lab.additional.execute()
    except BaseException as error:
        lab.report.update(status="FAILED", failureType=type(error).__name__)
        lab.record("scenario-failed")
        raise
    finally:
        lab.cleanup()
    if lab.report["cleanup"] != "PASSED":
        raise SystemExit(1)
    print(json.dumps({"status": lab.report["status"], "report": str(lab.output / "report.json"),
                      "productionHaAccepted": False}, ensure_ascii=False))


def re_credentials(value):
    return any(token in value.lower() for token in ("password", "user=", "@", "\n", "\r"))


if __name__ == "__main__":
    main()
