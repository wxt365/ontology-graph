"""共享元数据的发布、资产与逐字节对照夹具；不创建、停止或切换数据库。"""
import hashlib
import json
from pathlib import Path
import uuid

ROOT = Path(__file__).resolve().parents[1]


def business_manifest(snapshot):
    """正文从独立SQL连接读取后重新计算SHA-256，不能只比较应用自己保存的content_hash。"""
    documents = []
    for key, expected_hash, encoded in snapshot["documents"]:
        payload = bytes.fromhex(encoded)
        actual = hashlib.sha256(payload).hexdigest()
        if actual != expected_hash:
            raise AssertionError("元数据正文摘要与持久化声明不一致")
        documents.append([key, actual, len(payload)])
    return dict(documents=documents, graphs=snapshot["graphs"],
                version=snapshot["version"], frozenToken=snapshot["frozenToken"])


def read_business_manifest(execute_sql):
    source = execute_sql("""SELECT json_build_object(
        'documents', (SELECT coalesce(json_agg(json_build_array(document_key,content_hash,encode(payload,'hex'))
                      ORDER BY document_key), '[]'::json) FROM og_metadata_document),
        'graphs', (SELECT coalesce(json_agg(graph_name ORDER BY graph_name),'[]'::json) FROM og_metadata_graph),
        'version', (SELECT version FROM og_metadata_version WHERE singleton_id=1),
        'frozenToken', (SELECT frozen_token FROM og_metadata_maintenance WHERE singleton_id=1));""")
    return business_manifest(json.loads(source))


class PublicationCases:
    def __init__(self, lab):
        self.lab = lab

    def prepare_publication(self, writer="a", reviewer="b"):
        scenario = self.lab.scenario
        graph = "ha-" + uuid.uuid4().hex
        base = scenario.base(graph)
        schema = json.loads((ROOT / "examples/modern/schema.json").read_text())
        for group in ("vertices", "edges"):
            for mapping in schema[group].values():
                mapping["database"] = self.lab.database
        scenario.request(writer, base + "/draft", "PUT", {"expectedRevision": 0, "content": {
            "baseVersion": 0, "schema": schema, "editor": {"vertices": {}, "edges": {}}}})
        publication = str(uuid.uuid4())
        intent = scenario.request(writer, base + "/publications/" + publication + "/prepare", "POST",
                                  {"draftRevision": 1})
        review = scenario.request(reviewer, base + "/publications/" + publication + "/review", "POST",
                                  {"modelRevision": intent["modelRevision"]})
        assert review["report"]["canCommit"]
        return dict(graph=graph, base=base, publication=publication, modelRevision=intent["modelRevision"],
                    path=base + "/publications/" + publication,
                    submission={"modelRevision": intent["modelRevision"], "reviewDigest": review["digest"],
                                "acknowledgeImpact": True})

    def seed_confirmed(self, writer="a", reviewer="b"):
        scenario = self.lab.scenario
        state = self.prepare_publication(writer, reviewer)
        scenario.request(writer, state["path"], "POST", state["submission"])
        assert scenario.request(reviewer, state["path"])["status"] == "COMMITTED"
        query, board = str(uuid.uuid4()), str(uuid.uuid4())
        content = {"name": "人员计数", "description": "主备验收", "cypher": "MATCH (p:person) RETURN count(*) AS total",
                   "parameters": {}}
        other = dict(content, name="软件计数", cypher="MATCH (s:software) RETURN count(*) AS total")
        scenario.request(writer, state["base"] + "/queries/" + query, "PUT",
                         {"expectedRevision": 0, "mappingVersion": 1, "content": content})
        scenario.request(writer, state["base"] + "/queries/" + query, "PUT",
                         {"expectedRevision": 1, "mappingVersion": 1, "content": other})
        card = {"id": "people", "title": "固定人员计数", "graph": state["graph"], "parameters": "{}",
                "view": "text", "span": 6, "height": 160, "queryId": query, "queryRevision": 1}
        scenario.request(reviewer, state["base"] + "/dashboards/" + board, "PUT", {
            "expectedRevision": 0, "content": {"title": "主备验收", "cards": [card]}})
        state.update(query=query, board=board, firstContent=content, secondContent=other)
        state["snapshots"] = self.snapshots(state)
        return state

    def snapshots(self, state, reader="b"):
        scenario = self.lab.scenario
        paths = ["/graphs/" + state["graph"] + "/schema", state["path"],
                 state["base"] + "/versions/1/model", state["base"] + "/queries/" + state["query"],
                 state["base"] + "/queries/" + state["query"] + "?revision=1",
                 state["base"] + "/dashboards/" + state["board"]]
        return {path: scenario.request(reader, path) for path in paths}

