"""阶段2共享元数据HTTP验收。只连接显式提供的两个隔离测试服务，不删除业务数据。"""
import base64
import concurrent.futures
import json
import os
from pathlib import Path
import urllib.error
import urllib.request
import uuid


def main():
    if os.environ.get("GRAPH_PHASE2_DISPOSABLE") != "true":
        raise RuntimeError("必须显式配置独立可丢弃测试服务 GRAPH_PHASE2_DISPOSABLE=true")
    origins = [os.environ["GRAPH_PHASE2_A_URL"].rstrip("/"), os.environ["GRAPH_PHASE2_B_URL"].rstrip("/")]
    if origins[0] == origins[1]:
        raise RuntimeError("需要两个不同服务进程的入口")
    user, password = os.environ["GRAPH_PHASE2_HTTP_USER"], os.environ["GRAPH_PHASE2_HTTP_PASSWORD"]
    authorization = "Basic " + base64.b64encode((user + ":" + password).encode()).decode()

    def request(node, path, method="GET", body=None, expected=200, discard=False):
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode()
        req = urllib.request.Request(origins[node] + path, data=data, method=method,
                                     headers={"Authorization": authorization, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=15) as response:
                assert response.status == expected, (response.status, path)
                # 已取得成功状态但不读取正文，随后在另一实例按原标识恢复提交结果。
                if discard:
                    return None
                return json.load(response)
        except urllib.error.HTTPError as error:
            value = json.load(error)
            assert error.code == expected, (error.code, path, value)
            return value

    graph = "ha-" + uuid.uuid4().hex
    base = "/workbench/api/graphs/" + graph
    schema = json.loads((Path(__file__).resolve().parents[1] / "examples/modern/schema.json").read_text())
    for group in ("vertices", "edges"):
        for mapping in schema[group].values():
            mapping["database"] = os.environ.get("GRAPH_PHASE2_DATABASE", "graph_demo")
    draft = {"baseVersion": 0, "schema": schema, "editor": {"vertices": {}, "edges": {}}}
    request(0, base + "/draft", "PUT", {"expectedRevision": 0, "content": draft})
    publication = str(uuid.uuid4())
    intent = request(0, base + "/publications/" + publication + "/prepare", "POST", {"draftRevision": 1})
    review = request(1, base + "/publications/" + publication + "/review", "POST", {"modelRevision": intent["modelRevision"]})
    assert review["report"]["canCommit"]
    submission = {"modelRevision": intent["modelRevision"], "reviewDigest": review["digest"], "acknowledgeImpact": True}
    request(0, base + "/publications/" + publication, "POST", submission, discard=True)
    committed = request(1, base + "/publications/" + publication)
    assert committed["version"] == 1 and committed["status"] == "COMMITTED"
    assert request(1, "/graphs/" + graph + "/schema")["version"] == 1
    assert request(1, base + "/versions/1/model")["modelRevision"] == intent["modelRevision"]
    print("通过：A发布并丢弃响应正文，B按原publicationId恢复version 1及不可变完整模型", flush=True)

    query = str(uuid.uuid4())
    content = {"name": "人员计数", "description": "跨实例读取", "cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}
    request(0, base + "/queries/" + query, "PUT", {"expectedRevision": 0, "mappingVersion": 1, "content": content})
    content2 = dict(content, name="软件计数", cypher="MATCH (s:software) RETURN count(*) AS total")
    request(0, base + "/queries/" + query, "PUT", {"expectedRevision": 1, "mappingVersion": 1, "content": content2})
    board = str(uuid.uuid4())
    card = {"id": "people", "title": "固定人员计数", "graph": graph, "parameters": "{}", "view": "text", "span": 6, "height": 160,
            "queryId": query, "queryRevision": 1}
    request(0, base + "/dashboards/" + board, "PUT", {"expectedRevision": 0, "content": {"title": "共享看板", "cards": [card]}})
    assert request(1, base + "/queries/" + query + "?revision=1")["content"] == content
    assert request(1, base + "/queries/" + query)["revision"] == 2
    result = request(1, base + "/dashboards/" + board + "/cards/people/execute", "POST", {"expectedRevision": 1})
    assert result["version"] == 1 and result["rows"] == [[4]], result
    print("通过：A保存两条查询修订与固定旧修订卡片，B读取并在Doris执行返回4人", flush=True)

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        def compete(node):
            req = urllib.request.Request(origins[node] + "/graphs/" + graph + "/schema?expectedVersion=1",
                                         data=json.dumps(schema).encode(), method="PUT",
                                         headers={"Authorization": authorization, "Content-Type": "application/json"})
            try:
                with urllib.request.urlopen(req, timeout=15) as response:
                    return response.status, json.load(response)
            except urllib.error.HTTPError as error:
                return error.code, json.load(error)
        outcomes = list(executor.map(compete, [0, 1]))
    assert sorted(item[0] for item in outcomes) == [200, 409], outcomes
    assert request(0, "/graphs/" + graph + "/schema")["version"] == 2
    assert request(1, base + "/publications/" + publication, "POST", submission)["version"] == 1
    assert request(1, "/graphs/" + graph + "/schema")["version"] == 2
    print("通过：同基准条件发布只有一方成功；后续发布后旧意向重试仍返回原version 1", flush=True)
    print(json.dumps({"graph": graph, "publication": publication, "query": query, "board": board}, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
