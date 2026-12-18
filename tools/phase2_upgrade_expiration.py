"""版本演练中的真实到期维护；只处理本轮已隔离的元数据库及容器路径。"""
from datetime import datetime, timezone
import json
import uuid

from phase2_docker_faults import read_metrics


EXPIRATION_CAPABILITY = "query-history-expiration-v1"
NODES = ("a", "b", "c")


def migration_result(output):
    """维护日志可以包含启动信息，但必须恰有一份可识别的结构化结果。"""
    values = [line.removeprefix("METADATA_MIGRATION ") for line in output.splitlines()
              if line.startswith("METADATA_MIGRATION ")]
    if len(values) != 1:
        raise AssertionError("维护命令缺少唯一结果，不能仅据退出码认定通过")
    result = json.loads(values[0])
    if not isinstance(result, dict):
        raise AssertionError("维护命令结果必须为对象")
    return result


def assert_expiration_changes(before, after, replacements):
    """用独立SQL重算的摘要核对计划替换；其他正文及全部非文档状态保持不变。"""
    original = {row[0]: row[1:] for row in before["documents"]}
    current = {row[0]: row[1:] for row in after["documents"]}
    if len(original) != len(before["documents"]) or len(current) != len(after["documents"]):
        raise AssertionError("业务文档清单含重复键")
    expected = dict(original)
    seen = set()
    for item in replacements:
        key = item["key"]
        if key in seen or original.get(key) != [item["sourceSha256"], item["beforeBytes"]]:
            raise AssertionError("计划重复或不对应原正文")
        seen.add(key)
        expected[key] = [item["replacementSha256"], item["afterBytes"]]
    assert seen, "本次必须实际产生到期凭据，不能用空计划冒充验证"
    assert current == expected, "存在未按计划的正文改写、缺失或新增"
    assert {key: value for key, value in before.items() if key != "documents"} == {
        key: value for key, value in after.items() if key != "documents"}


class UpgradeExpiration:
    def __init__(self, upgrade, ordinary):
        self.upgrade, self.lab, self.ordinary = upgrade, upgrade.lab, ordinary
        self.query = ordinary["base"] + "/queries/" + ordinary["query"]

    def apply(self):
        upgrade, lab = self.upgrade, self.lab
        expected = upgrade.cases.snapshots(self.ordinary)
        token, retention = str(uuid.uuid4()), str(uuid.uuid4())
        source = "/tmp/phase2-expiration-source-" + lab.run_id
        plan_path = "/tmp/phase2-expiration-plan-" + lab.run_id + ".json"
        upgrade.migration("db-freeze", token)
        upgrade.migration("db-reader-floor-enable", token, EXPIRATION_CAPABILITY)
        before = upgrade.manifest("before-query-expiration", floor=True)
        upgrade.migration("db-export", source, token)
        plan = upgrade.migration("query-expiration-plan", source, plan_path, "1", retention,
                                 datetime.now(timezone.utc).isoformat())
        replacements = plan["specification"]["replacements"]
        own = [item for item in replacements if item["graph"] == self.ordinary["graph"]
               and item["queryId"] == self.ordinary["query"]]
        assert {item["revision"] for item in own} == {2, 3, 4}
        assert plan["specification"]["protectedByCards"] >= 1
        capabilities = ",".join(before["readerCapabilities"])
        arguments = ("db-query-expiration-apply", source, plan_path, token, plan["digest"], capabilities)
        applied = upgrade.migration(*arguments)
        assert applied["planDigest"] == plan["digest"] and applied["reused"] is False
        after = upgrade.manifest("after-query-expiration", floor=True)
        assert_expiration_changes(before, after, replacements)
        assert upgrade.migration(*arguments)["reused"] is True
        assert upgrade.manifest("after-query-expiration-reused", floor=True) == after
        upgrade.migration("db-thaw", token)
        upgrade.assert_assets(self.ordinary, expected)
        self.assert_expired()
        lab.report["queryExpiration"] = dict(status="PASSED", expiredRevisions=[2, 3, 4],
                                             pinnedRevision=1, currentRevision=5,
                                             requiredCapability=EXPIRATION_CAPABILITY)
        lab.record("query-expiration-and-fixed-card-passed", expiredRevisions=[2, 3, 4])

    def assert_expired(self):
        """所有节点及恢复后的新代次都须返回410，不能把旧修订替换为当前查询执行。"""
        metric = {"ontograph_doris_executions_total"}
        for node in NODES:
            before = read_metrics(self.lab, node, metric)
            responses = [self.lab.scenario.request(node, self.query + "?revision=2", expected=410)]
            for action in ("inspect", "execute"):
                responses.append(self.lab.scenario.request(node, self.query + "/" + action, "POST",
                    {"revision": 2, "mappingVersion": 1, "parameters": "{}"}, expected=410))
            assert all(value["code"] == "QUERY_REVISION_EXPIRED" for value in responses)
            assert read_metrics(self.lab, node, metric) == before, "到期请求不应进入Doris业务执行"
