"""真实O/N构建包的同机混跑、排空替换与格式回退边界，不把同包代次更换冒充版本升级。"""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import urllib.error
import urllib.request
import uuid

from phase2_docker_faults import NODES, read_metrics
from phase2_metadata_cases import PublicationCases, read_business_manifest
from phase2_upgrade_expiration import EXPIRATION_CAPABILITY, UpgradeExpiration, migration_result


ROOT = Path(__file__).resolve().parents[1]
CAPABILITY = "reachability-assets-v1"


def preserves_fields(expected, actual):
    """新响应可增加字段，但旧响应的每个已知字段、列表项和类型必须保留。"""
    if isinstance(expected, dict):
        return isinstance(actual, dict) and expected.keys() <= actual.keys() and all(
            preserves_fields(value, actual[key]) for key, value in expected.items())
    if isinstance(expected, list):
        return isinstance(actual, list) and len(expected) == len(actual) and all(
            preserves_fields(a, b) for a, b in zip(expected, actual))
    if isinstance(expected, bool) or isinstance(actual, bool):
        return type(expected) is type(actual) and expected == actual
    return expected == actual


class RollingUpgrade:
    def __init__(self, lab):
        self.lab = lab
        self.old_image = None
        self.cases = PublicationCases(lab)
        self.sequence = 0

    def entry_configuration(self, config):
        return config

    def metadata_host(self, node):
        if self.old_image is None:
            self.prepare_old_image()
        return self.lab.pg

    def prepare_old_image(self):
        lab = self.lab
        old_sha = hashlib.sha256(lab.args.old_jar.read_bytes()).hexdigest()
        if old_sha == lab.report["jarSha256"]:
            raise ValueError("O/N必须为字节不同的构建包，不能只改变进程代次")
        directory = lab.output / "old-image"
        directory.mkdir()
        shutil.copy2(lab.args.old_jar, directory / "application.jar")
        shutil.copy2(lab.output / "image/ClusterContainerProbe.class", directory / "ClusterContainerProbe.class")
        shutil.copy2(lab.output / "image/Dockerfile", directory / "Dockerfile")
        self.old_image = lab.prefix + ":old"
        result = lab.docker("build", "--pull=false", "-t", self.old_image, str(directory), check=False, timeout=180)
        (lab.output / "old-image-build.log").write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("旧包镜像构建失败")
        self.images = {"O": self.old_image, "N": lab.image}
        self.image_ids = {version: lab.docker("image", "inspect", image, "--format", "{{.Id}}").stdout.decode().strip()
                          for version, image in self.images.items()}
        lab.node_images.update(a=self.old_image, b=self.old_image, c=lab.image)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            lab.direct_bolt_ports["a"] = sock.getsockname()[1]
        lab.report["artifacts"] = {"O": {"jarSha256": old_sha, "imageId": self.image_ids["O"]},
                                   "N": {"jarSha256": lab.report["jarSha256"], "imageId": self.image_ids["N"]}}
        lab.record("distinct-version-artifacts-ready")

    def sql(self, statement):
        self.sequence += 1
        result = self.lab.docker("exec", "-i", "-e", "PGOPTIONS=-c statement_timeout=5000", self.lab.pg,
                                 "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "graph_test",
                                 "-d", "graph_meta_test_phase2", input=statement.encode(), check=False)
        (self.lab.private / ("upgrade-sql-" + str(self.sequence) + ".log")).write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("本轮元数据库检查失败，私有日志保留")
        return result.stdout.decode().strip()

    def manifest(self, label, floor=False):
        value = read_business_manifest(self.sql)
        if floor:
            value["readerCapabilities"] = json.loads(self.sql(
                "SELECT coalesce(json_agg(capability ORDER BY capability),'[]'::json) FROM og_metadata_reader_floor;"))
        (self.lab.output / (label + ".json")).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
        return value

    def assert_image(self, node, version):
        actual = self.lab.docker("inspect", self.lab.prefix + "-" + node, "--format", "{{.Image}}")
        assert actual.stdout.decode().strip() == self.image_ids[version]

    def assert_assets(self, state, expected):
        scenario = self.lab.scenario
        for node in NODES:
            for path, value in expected.items():
                assert preserves_fields(value, scenario.request(node, path)), (node, path)
            result = scenario.request(node, state["base"] + "/dashboards/" + state["board"]
                                      + "/cards/people/execute", "POST", {"expectedRevision": 1})
            assert result["rows"] == [[4]] and result["version"] == 1

    def save_revision(self, node, path, revision, content):
        request = urllib.request.Request(self.lab.scenario.urls[node] + path, method="PUT",
            data=json.dumps({"expectedRevision": revision, "mappingVersion": 1, "content": content}).encode(),
            headers={"Authorization": self.lab.scenario.auth, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                assert response.status == 200
                json.load(response)
                return response.status
        except urllib.error.HTTPError as error:
            assert error.code == 409
            return error.code

    def replace_node(self, node, version, *, expect_ready=True):
        lab = self.lab
        name = lab.prefix + "-" + node
        if name not in lab.containers:
            raise AssertionError("只允许替换本轮已创建的节点")
        self.sequence += 1
        state = json.loads(lab.docker("inspect", name, "--format", "{{json .State}}").stdout)
        if state["Running"]:
            lab.docker("stop", "--time", "30", name)
            state = json.loads(lab.docker("inspect", name, "--format", "{{json .State}}").stdout)
            assert not state["OOMKilled"] and state["ExitCode"] in (0, 143), "替换时未正常终止原节点"
        logs = lab.docker("logs", name, check=False)
        log_path = lab.private / ("generation-" + str(self.sequence) + "-" + node + ".log")
        log_path.write_bytes(logs.stdout + logs.stderr)
        lab.docker("rm", "-v", name)
        lab.containers.remove(name)
        lab.node_images[node] = self.images[version]
        lab.start_node(node, expect_ready=expect_ready)
        self.assert_image(node, version)

    def drain_replace(self, node, version, state):
        lab, scenario = self.lab, self.lab.scenario
        graph, path = state["graph"], "/graphs/" + state["graph"] + "/query"
        old = scenario.request(node, "/cluster/ready")["instanceId"]
        identifier, _ = scenario.reserve(node, graph, path)
        scenario.request("manage_" + node, "/actuator/graphcluster", "POST", {"action": "DRAIN"})
        scenario.request(node, "/cluster/ready", expected=503)
        scenario.request("c", scenario.base(graph) + "/executions/" + identifier + "/cancel", "POST", {},
                         {"X-Ontograph-Execution-Instance": old})
        assert scenario.status("c", graph, identifier, old)["state"] == "CANCELLED"
        lab.wait(lambda: not any(row.get("svname") == "node-" + node and row.get("status") == "UP"
                                for row in lab.stats()
                                if row.get("pxname") in {"graph_http_nodes", "graph_bolt_nodes"}),
                 seconds=10)
        self.replace_node(node, version)
        identity = scenario.request(node, "/cluster/ready")["instanceId"]
        assert identity != old
        assert scenario.status("c", graph, identifier, old, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        fresh, reservation = scenario.reserve(node, graph, path)
        assert reservation["instanceId"] == identity
        assert scenario.execute("entry", graph, path, {
            "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, fresh)["rows"] == [[4]]
        lab.record("node-replaced", node=node, targetVersion=version, oldInstance=old, newInstance=identity)

    def old_bolt_drain(self, state):
        lab, scenario = self.lab, self.lab.scenario
        marker, release = lab.private / "old-bolt-held", lab.private / "old-bolt-draining"
        env = lab.env.copy()
        env["GRAPH_PHASE2_BOLT_URI"] = "bolt://127.0.0.1:" + str(lab.direct_bolt_ports["a"])
        command = [lab.java, "--class-path", str(lab.driver_libs / "*") + os.pathsep + str(lab.probe_classes),
                   "Phase2DockerRollingBoltProbe", state["graph"], str(marker), str(release)]
        with (lab.private / "old-bolt-drain.log").open("wb") as log:
            process = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
            try:
                lab.wait(marker.exists, seconds=15)
                held = read_metrics(lab, "a", {"ontograph_bolt_results_buffered", "ontograph_bolt_rows_buffered"})
                assert held["ontograph_bolt_results_buffered"] == 1 and held["ontograph_bolt_rows_buffered"] > 0
                old = scenario.request("a", "/cluster/ready")["instanceId"]
                graph, path = state["graph"], "/graphs/" + state["graph"] + "/query"
                identifier, _ = scenario.reserve("a", graph, path)
                scenario.request("manage_a", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
                scenario.request("c", scenario.base(graph) + "/executions/" + identifier + "/cancel", "POST", {},
                                 {"X-Ontograph-Execution-Instance": old})
                assert scenario.status("c", graph, identifier, old)["state"] == "CANCELLED"
                release.write_text("DRAINING")
                assert process.wait(timeout=15) == 0
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)
        assert (lab.private / "old-bolt-drain.log").read_text().strip() == "PASSED"
        lab.record("old-version-bolt-pull-and-http-control-passed", bufferedRows=held["ontograph_bolt_rows_buffered"])
        self.replace_node("a", "N")
        assert scenario.request("a", "/cluster/ready")["instanceId"] != old
        assert scenario.status("c", graph, identifier, old, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"

    def migration(self, *arguments):
        self.sequence += 1
        result = self.lab.docker("exec", self.lab.prefix + "-a", "java",
            "-Dloader.main=org.ontograph.metadata.storage.MetadataMigration", "-cp", "/app/application.jar",
            "org.springframework.boot.loader.launch.PropertiesLauncher", *arguments, check=False)
        (self.lab.private / ("migration-" + str(self.sequence) + ".log")).write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("本轮读取门槛维护失败，私有输出保留")
        return migration_result(result.stdout.decode())

    def new_format_and_refused_rollback(self, route, ordinary):
        lab, scenario = self.lab, self.lab.scenario
        for node in NODES:
            self.assert_image(node, "N")
            capabilities = scenario.request(node, "/runtime/capabilities")
            assert {CAPABILITY, EXPIRATION_CAPABILITY} <= set(capabilities["readerCapabilities"])
            assert capabilities["state"] == "READY"
        self.sql((ROOT / "src/main/resources/metadata/postgresql/V004__reader_floor.sql").read_text())
        token = str(uuid.uuid4())
        self.migration("db-freeze", token)
        self.migration("db-reader-floor-enable", token, CAPABILITY)
        self.migration("db-thaw", token)
        assert self.sql("SELECT version FROM og_metadata_version WHERE singleton_id=1;") == "3"
        assert self.sql("SELECT capability FROM og_metadata_reader_floor;") == CAPABILITY
        graph = route["graph"]
        vertex = scenario.request("a", "/graphs/" + graph + "/query", "POST", {
            "cypher": "MATCH (p:person {name:'marko'}) RETURN p", "parameters": {}})["rows"][0][0]
        options = dict(mappingVersion=1, sources=[{"elementId": vertex["elementId"]}],
                       direction="OUT", relationshipTypes=["knows", "created"], maxHops=0)
        content = {"name": "新格式影响范围", "description": "旧包拒绝回退验收",
                   "cypher": "CALL algo.reachability($options)", "parameters": {
                       "options": {"type": "REACHABILITY_OPTIONS", "required": True,
                                   "defaultJson": json.dumps(options)}}}
        path = scenario.base(graph) + "/queries/" + str(uuid.uuid4())
        saved = scenario.request("a", path, "PUT", {"expectedRevision": 0, "mappingVersion": 1, "content": content})
        assert saved["content"]["parameters"]["options"]["type"] == "REACHABILITY_OPTIONS"
        request = {"revision": 1, "mappingVersion": 1, "parameters": "{}"}
        result = scenario.request("a", path + "/execute", "POST", request)
        assert len(result["rows"]) == 1 and result["truncated"] is False
        expiration = UpgradeExpiration(self, ordinary)
        expiration.apply()
        before = self.manifest("before-incompatible-rollback", floor=True)
        scenario.request("manage_b", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
        self.replace_node("b", "O", expect_ready=False)
        name = lab.prefix + "-b"
        lab.wait(lambda: json.loads(lab.docker(
            "inspect", name, "--format", "{{json .State}}").stdout)["Status"] == "exited",
                 seconds=30)
        logs = lab.docker("logs", name, check=False)
        raw = logs.stdout + logs.stderr
        (lab.private / "old-version-refused.log").write_bytes(raw)
        stopped = json.loads(lab.docker("inspect", name, "--format", "{{json .State}}").stdout)
        assert not stopped["OOMKilled"] and stopped["ExitCode"] == 1
        assert "元数据结构版本不兼容" in raw.decode(errors="replace"), "旧包退出原因并非预期版本门槛"
        assert self.manifest("after-incompatible-rollback", floor=True) == before
        assert scenario.request("a", path + "/execute", "POST", request)["rows"] == result["rows"]
        lab.report["version3Rollback"] = "REJECTED_INCOMPATIBLE_VERSION"
        lab.record("old-version-rollback-refused", oldSchemaVersionSupported=2, currentSchemaVersion=3)
        self.replace_node("b", "N")
        assert scenario.request("b", path + "/execute", "POST", request)["rows"] == result["rows"]
        assert self.cases.snapshots(ordinary) == self.cases.snapshots(ordinary, reader="a")
        expiration.assert_expired()
        lab.record("new-version-recovery-with-new-format-passed",
                   requiredCapabilities=[CAPABILITY, EXPIRATION_CAPABILITY])

    def execute(self):
        lab = self.lab
        lab.report.update(scenario="rolling-upgrade", productionVersionCompatibilityAccepted=False)
        lab.prepare()
        self.assert_image("a", "O")
        self.assert_image("b", "O")
        lab.scenario.request("a", "/runtime/capabilities", expected=404)
        route = lab.scenario.base_phase()
        ordinary = self.cases.seed_confirmed()
        lab.start_node("c")
        self.assert_image("c", "N")
        self.assert_assets(ordinary, ordinary["snapshots"])
        query = ordinary["base"] + "/queries/" + ordinary["query"]
        assert self.save_revision("c", query, 2, dict(ordinary["firstContent"], name="N写入")) == 200
        assert lab.scenario.request("b", query)["revision"] == 3
        assert self.save_revision("b", query, 3, dict(ordinary["secondContent"], name="O写入")) == 200
        assert lab.scenario.request("c", query)["revision"] == 4
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(
                lambda node: self.save_revision(node, query, 4, ordinary["firstContent"]), ("b", "c")))
        assert sorted(outcomes) == [200, 409]
        published = self.cases.prepare_publication(writer="c", reviewer="b")
        lab.scenario.request("c", published["path"], "POST", published["submission"])
        assert lab.scenario.request("b", published["path"])["status"] == "COMMITTED"
        expected = self.cases.snapshots(ordinary)
        self.assert_assets(ordinary, expected)
        before = self.manifest("before-version-transitions")
        lab.record("mixed-version-publication-assets-and-cas-passed", casWinnerCount=1)
        compilation = lab.command([lab.javac, "--class-path", str(lab.driver_libs / "*"), "-d", str(lab.probe_classes),
                                   str(ROOT / "tools/Phase2DockerRollingBoltProbe.java")], check=False)
        (lab.private / "rolling-bolt-compile.log").write_bytes(compilation.stdout + compilation.stderr)
        if compilation.returncode:
            raise RuntimeError("滚动升级Bolt探针编译失败")
        self.old_bolt_drain(route)
        self.drain_replace("b", "N", route)
        self.assert_assets(ordinary, expected)
        assert self.manifest("after-upgrade") == before
        self.drain_replace("b", "O", route)
        self.assert_assets(ordinary, expected)
        assert self.manifest("after-compatible-rollback") == before
        lab.report["version2Rollback"] = "PASSED"
        lab.record("version2-rollback-passed", noBusinessDocumentRewrites=True)
        self.drain_replace("b", "N", route)
        self.new_format_and_refused_rollback(route, ordinary)
        lab.bolt_probe("rolling-upgrade-completed", route)
        lab.resource_check()
        lab.report["status"] = "PASSED_LOCAL_SIMULATION"
