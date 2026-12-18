"""同步副本重建/回切前写入版本3格式，确认新正文及读取要求随数据库一起恢复。"""
import json
from pathlib import Path
import uuid

from phase2_metadata_cases import PublicationCases
from phase2_upgrade_expiration import EXPIRATION_CAPABILITY, UpgradeExpiration, migration_result


ROOT = Path(__file__).resolve().parents[1]
REACHABILITY_CAPABILITY = "reachability-assets-v1"
NODES = ("a", "b", "c")


class MetadataFormats:
    def __init__(self, failover):
        self.failover, self.lab = failover, failover.lab
        self.cases = PublicationCases(self.lab)
        self.sequence = 0

    def writer(self):
        return self.lab.pg if self.failover.restored_primary else self.failover.standby

    def manifest(self, label, floor=False):
        # 主库位置随本轮切换变化，不能从被隔离的旧主取得看似一致的清单。
        value = self.failover.manifest(self.writer())
        (self.lab.output / (label + ".json")).write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
        return value

    def migration(self, *arguments):
        self.sequence += 1
        result = self.lab.docker("exec", self.lab.prefix + "-a", "java",
            "-Dloader.main=org.ontograph.metadata.storage.MetadataMigration", "-cp", "/app/application.jar",
            "org.springframework.boot.loader.launch.PropertiesLauncher", *arguments, check=False)
        (self.lab.private / ("format-migration-" + str(self.sequence) + ".log")).write_bytes(
            result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("本轮新格式维护失败，原始私有日志保留")
        return migration_result(result.stdout.decode())

    def assert_assets(self, state, expected):
        scenario = self.lab.scenario
        for node in NODES:
            assert self.cases.snapshots(state, reader=node) == expected
            result = scenario.request(node, state["base"] + "/dashboards/" + state["board"]
                                      + "/cards/people/execute", "POST", {"expectedRevision": 1})
            assert result["rows"] == [[4]] and result["version"] == 1

    def prepare(self):
        lab, scenario = self.lab, self.lab.scenario
        if self.failover.standby not in lab.containers or self.failover.restored_primary:
            raise AssertionError("须在本轮已提升主库上准备格式，不能操作其他数据库")
        for node in NODES:
            value = scenario.request(node, "/runtime/capabilities")
            assert {REACHABILITY_CAPABILITY, EXPIRATION_CAPABILITY} <= set(value["readerCapabilities"])
            assert value["state"] == "READY"
        if self.failover.sql(self.writer(), "SELECT pg_is_in_recovery();") != "f":
            raise AssertionError("格式准备的目标尚未确认为可写主库")
        self.failover.sql(self.writer(),
                          (ROOT / "src/main/resources/metadata/postgresql/V004__reader_floor.sql").read_text())
        token = str(uuid.uuid4())
        self.migration("db-freeze", token)
        self.migration("db-reader-floor-enable", token, REACHABILITY_CAPABILITY)
        self.migration("db-thaw", token)
        self.state = self.cases.seed_confirmed()
        query = self.state["base"] + "/queries/" + self.state["query"]
        for revision in (2, 3, 4):
            saved = scenario.request("a", query, "PUT", {"expectedRevision": revision, "mappingVersion": 1,
                "content": dict(self.state["firstContent"], name="回切格式修订" + str(revision + 1))})
            assert saved["revision"] == revision + 1
        graph = self.state["graph"]
        vertex = scenario.request("a", "/graphs/" + graph + "/query", "POST", {
            "cypher": "MATCH (p:person {name:'marko'}) RETURN p", "parameters": {}})["rows"][0][0]
        options = dict(mappingVersion=1, sources=[{"elementId": vertex["elementId"]}],
                       direction="OUT", relationshipTypes=["knows", "created"], maxHops=0)
        self.algorithm = self.state["base"] + "/queries/" + str(uuid.uuid4())
        scenario.request("a", self.algorithm, "PUT", {"expectedRevision": 0, "mappingVersion": 1, "content": {
            "name": "回切后的影响范围", "description": "版本3主备恢复验收", "cypher": "CALL algo.reachability($options)",
            "parameters": {"options": {"type": "REACHABILITY_OPTIONS", "required": True,
                                        "defaultJson": json.dumps(options)}}}})
        self.algorithm_request = {"revision": 1, "mappingVersion": 1, "parameters": "{}"}
        self.algorithm_result = scenario.request("a", self.algorithm + "/execute", "POST", self.algorithm_request)
        assert len(self.algorithm_result["rows"]) == 1 and not self.algorithm_result["truncated"]
        self.expiration = UpgradeExpiration(self, self.state)
        self.expiration.apply()
        self.expected = self.cases.snapshots(self.state)
        lab.record("metadata-version3-formats-confirmed", requiredCapabilities=[
            REACHABILITY_CAPABILITY, EXPIRATION_CAPABILITY])

    def verify(self):
        self.assert_assets(self.state, self.expected)
        self.expiration.assert_expired()
        for node in NODES:
            result = self.lab.scenario.request(node, self.algorithm + "/execute", "POST", self.algorithm_request)
            assert result["rows"] == self.algorithm_result["rows"] and not result["truncated"]
        self.lab.report["metadataVersion3Failback"] = "PASSED"
        self.lab.record("metadata-version3-formats-after-failback-passed",
                        receiptsPreserved=True, fixedCardPreserved=True, algorithmAssetExecutable=True)
