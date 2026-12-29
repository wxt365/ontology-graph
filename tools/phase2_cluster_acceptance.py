"""隔离集群的阶段2路由验收；只创建随机测试图，不清理或改写业务图。"""
import argparse
import base64
import concurrent.futures
import json
import os
from pathlib import Path
import time
import urllib.error
import urllib.request
import uuid


class Scenario:
    def __init__(self):
        if os.environ.get("GRAPH_PHASE2_DISPOSABLE") != "true":
            raise RuntimeError("必须显式配置可丢弃集群 GRAPH_PHASE2_DISPOSABLE=true")
        self.database = os.environ.get("GRAPH_PHASE2_DATABASE", "graph_demo")
        self.urls = {key: os.environ["GRAPH_PHASE2_" + key.upper() + "_URL"].rstrip("/") for key in ["a", "b", "c", "entry", "manage_a", "manage_b", "manage_c"]}
        self.auth = "Basic " + base64.b64encode((os.environ["GRAPH_PHASE2_HTTP_USER"] + ":" + os.environ["GRAPH_PHASE2_HTTP_PASSWORD"]).encode()).decode()

    def request(self, node, path, method="GET", body=None, headers=None, expected=200, authenticated=True):
        supplied = {"Content-Type": "application/json"}
        if authenticated:
            supplied["Authorization"] = self.auth
        supplied.update(headers or {})
        request = urllib.request.Request(self.urls[node] + path, method=method, headers=supplied,
                                         data=None if body is None else json.dumps(body, ensure_ascii=False).encode())
        try:
            with urllib.request.urlopen(request, timeout=70) as response:
                assert response.status == expected, (node, path, response.status)
                return json.load(response)
        except urllib.error.HTTPError as error:
            value = json.load(error)
            assert error.code == expected, (node, path, error.code, value)
            return value

    @staticmethod
    def base(graph):
        return "/workbench/api/graphs/" + graph

    def reserve(self, node, graph, path, instance=None, execution=None, expected=200):
        identifier = execution or str(uuid.uuid4())
        headers = {"X-Ontograph-Execution-Instance": instance} if instance else {}
        value = self.request(node, self.base(graph) + "/executions/" + identifier, "PUT", {"path": path}, headers, expected)
        return identifier, value

    def execute(self, node, graph, path, body, execution, instance=None, expected=200):
        headers = {"X-Ontograph-Execution-Id": execution}
        if instance:
            headers["X-Ontograph-Execution-Instance"] = instance
        return self.request(node, path, "POST", body, headers, expected)

    def status(self, node, graph, execution, instance=None, expected=200):
        headers = {"X-Ontograph-Execution-Instance": instance} if instance else {}
        return self.request(node, self.base(graph) + "/executions/" + execution, headers=headers, expected=expected)

    def until(self, read, predicate, seconds=8):
        deadline = time.monotonic() + seconds
        while True:
            value = read()
            if predicate(value):
                return value
            if time.monotonic() >= deadline:
                raise AssertionError(("观察期限内未达到要求", value))
            time.sleep(0.1)

    def base_phase(self):
        identities = {node: self.request(node, "/cluster/ready")["instanceId"] for node in ["a", "b"]}
        self.request("entry", "/cluster/ready", expected=401, authenticated=False)
        self.request("a", "/actuator/graphcluster", "POST", {"action": "DRAIN"}, expected=404)
        assert self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "INVALID"}, expected=400)["code"] == "INVALID_CLUSTER_ACTION"
        graph = "route-" + uuid.uuid4().hex
        schema = json.loads((Path(__file__).resolve().parents[1] / "examples/modern/schema.json").read_text())
        for group in ("vertices", "edges"):
            for mapping in schema[group].values():
                mapping["database"] = self.database
        self.request("a", "/graphs/" + graph + "/schema?expectedVersion=0", "PUT", schema)
        path = "/graphs/" + graph + "/query"
        identifier, reserved = self.reserve("a", graph, path)
        assert reserved["instanceId"] == identities["a"]
        _, retried = self.reserve("b", graph, path, execution=identifier)
        assert retried == reserved
        body = {"cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}
        value = self.execute("b", graph, path, body, identifier)
        assert value["rows"] == [[4]], value
        status = self.status("entry", graph, identifier)
        assert status["instanceId"] == identities["a"] and status["state"] == "SUCCEEDED"
        assert self.execute("b", graph, path, body, identifier, expected=409)["code"] == "EXECUTION_CONFLICT"
        assert self.status("b", graph, identifier, str(uuid.uuid4()), expected=409)["code"] == "EXECUTION_INSTANCE_CHANGED"
        summary = self.request("b", self.base(graph) + "/executions/" + identifier + "/summary")
        assert summary["execution"]["instanceId"] == identities["a"]
        other = graph + "-scope"
        self.request("a", "/graphs/" + other + "/schema?expectedVersion=0", "PUT", schema)
        self.reserve("a", other, "/graphs/" + other + "/query", execution=identifier)
        assert self.execute("b", other, "/graphs/" + other + "/query", body, identifier)["rows"] == [[4]]
        assert self.status("entry", graph, identifier)["graph"] == graph
        assert self.status("entry", other, identifier)["graph"] == other
        print("通过：统一入口认证、跨节点预留回读、原实例执行/状态/摘要、重复执行拒绝及代次核验", flush=True)

        query = str(uuid.uuid4())
        self.request("entry", self.base(graph) + "/queries/" + query, "PUT", {
            "expectedRevision": 0, "mappingVersion": 1,
            "content": {"name": "人员数量", "description": "路由验收", "cypher": body["cypher"], "parameters": {}}})
        card = {"id": "people", "title": "人员", "graph": graph, "parameters": "{}", "view": "text", "span": 6, "height": 160, "queryId": query, "queryRevision": 1}
        self.request("entry", self.base(graph) + "/dashboards/default", "PUT", {"expectedRevision": 0, "content": {"title": "共享看板", "cards": [card]}})
        card_path = self.base(graph) + "/dashboards/default/cards/people/execute"
        card_id, _ = self.reserve("a", graph, card_path)
        assert self.execute("entry", graph, card_path, {"expectedRevision": 1}, card_id)["rows"] == [[4]]
        print("通过：统一入口保存查询和卡片，固定修订执行仍定向原实例", flush=True)

        lookup, _ = self.reserve("a", graph, path)
        vertex = self.execute("b", graph, path, {"cypher": "MATCH (p:person {name:'marko'}) RETURN p", "parameters": {}}, lookup)["rows"][0][0]
        request = {"mappingVersion": 1, "elementId": vertex["elementId"], "label": "person", "direction": "BOTH", "relationshipTypes": [], "limit": 1}
        neighbors_path = self.base(graph) + "/exploration/neighbors"
        first_id, _ = self.reserve("a", graph, neighbors_path)
        first = self.execute("b", graph, neighbors_path, request, first_id)
        assert first["instanceId"] == identities["a"] and first["nextCursor"]
        continuation, _ = self.reserve("b", graph, neighbors_path, identities["a"])
        return {"graph": graph, "schema": schema, "identities": identities, "neighbors": request, "page": first, "continuation": continuation, "completed": identifier}

    def drain_phase(self, state):
        graph, identity = state["graph"], state["identities"]["a"]
        neighbors_path = self.base(graph) + "/exploration/neighbors"
        continuation, _ = self.reserve("b", graph, neighbors_path, identity)
        state["continuation"] = continuation
        slow = graph + "-slow"
        self.request("a", "/graphs/" + slow + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": self.database, "table": "cancel_slow", "id": "id", "properties": {"id": "id", "delayed": "delayed"}}}, "edges": {}})
        slow_path = "/graphs/" + slow + "/query"
        identifier, _ = self.reserve("a", slow, slow_path)
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(self.execute, "b", slow, slow_path,
                                  {"cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}}, identifier, identity, 409)
            self.until(lambda: self.status("b", slow, identifier), lambda value: value["state"] == "RUNNING")
            assert self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "DRAIN"})["state"] == "DRAINING"
            self.request("a", "/cluster/ready", expected=503)
            self.request("entry", self.base(slow) + "/executions/" + identifier + "/cancel", "POST", {}, {"X-Ontograph-Execution-Instance": identity})
            self.until(lambda: self.status("entry", slow, identifier, identity), lambda value: value["state"] == "CANCELLED")
            assert pending.result(timeout=10)["code"] == "QUERY_CANCELLED"
        print("通过：A排空后在途执行的状态和取消仍经统一入口命中A并确认结束", flush=True)

        following = dict(state["neighbors"], cursor=state["page"]["nextCursor"])
        page = self.execute("entry", graph, neighbors_path, following, state["continuation"], identity)
        assert page["instanceId"] == identity and page["result"]["rows"] != state["page"]["result"]["rows"]
        _, rejected = self.reserve("b", graph, neighbors_path, identity, expected=409)
        assert rejected["code"] == "CURSOR_RESTART_REQUIRED"
        _, relocated = self.reserve("a", graph, "/graphs/" + graph + "/query")
        assert relocated["instanceId"] == state["identities"]["b"]
        active, reserved = self.reserve("b", graph, neighbors_path)
        fresh = self.execute("entry", graph, neighbors_path, state["neighbors"], active)
        assert fresh["instanceId"] == state["identities"]["b"] == reserved["instanceId"]
        self.request("b", self.base(graph) + "/dashboards/default")
        self.until(self.ready_observation,
                   lambda value: value.get("instanceId") == state["identities"]["b"] and value.get("httpStatus") == 200)
        self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "RESUME"})
        print("通过：排空前已预留续页继续运行，新续页拒绝并可在B从首页展开，原看板在B回读", flush=True)

    def ready_observation(self):
        request = urllib.request.Request(self.urls["entry"] + "/cluster/ready", headers={"Authorization": self.auth})
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return dict(json.load(response), httpStatus=response.status)
        except urllib.error.HTTPError as error:
            return {"httpStatus": error.code}

    def all_drain_phase(self, state):
        graph, path = state["graph"], "/graphs/" + state["graph"] + "/query"
        identifier, _ = self.reserve("a", graph, path)
        cancelled, _ = self.reserve("a", graph, path)
        self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
        try:
            self.request("manage_b", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
            try:
                for node in ["a", "b"]:
                    self.request(node, "/cluster/ready", expected=503)
                    self.request(node, "/cluster/live")
                assert self.execute("entry", graph, path, {"cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, identifier)["rows"] == [[4]]
                self.request("entry", self.base(graph) + "/executions/" + cancelled + "/cancel", "POST", {})
                assert self.status("entry", graph, cancelled)["state"] == "CANCELLED"
                _, rejected = self.reserve("entry", graph, path, expected=503)
                assert rejected["code"] == "CLUSTER_NOT_ACCEPTING"
            finally:
                self.request("manage_b", "/actuator/graphcluster", "POST", {"action": "RESUME"})
        finally:
            self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "RESUME"})
        print("通过：所有节点readiness失败时，独立活跃通道仍能执行旧预留及取消，新的预留被拒绝", flush=True)

    def control_phase(self, state):
        graph = state["graph"] + "-control"
        self.request("a", "/graphs/" + graph + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": self.database, "table": "cancel_slow", "id": "id", "properties": {"id": "id", "delayed": "delayed"}}}, "edges": {}})
        path = "/graphs/" + graph + "/query"
        identifiers = [self.reserve("a", graph, path)[0] for _ in range(2)]
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            pending = [pool.submit(self.execute, "b", graph, path, {"cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}}, identifier, None, 409) for identifier in identifiers]
            for identifier in identifiers:
                self.until(lambda identifier=identifier: self.status("a", graph, identifier), lambda value: value["state"] == "RUNNING")
            for identifier in identifiers:
                assert self.status("b", graph, identifier)["state"] == "RUNNING"
                self.request("b", self.base(graph) + "/executions/" + identifier + "/cancel", "POST", {})
            for identifier in identifiers:
                self.until(lambda identifier=identifier: self.status("b", graph, identifier), lambda value: value["state"] == "CANCELLED")
            assert all(work.result(timeout=10)["code"] == "QUERY_CANCELLED" for work in pending)
        print("通过：两个数据转发额度占满时，独立状态/取消通道仍能转发并确认结束", flush=True)

    def third_phase(self, state):
        graph = state["graph"]
        identity = self.request("c", "/cluster/ready")["instanceId"]
        assert self.request("c", "/graphs/" + graph + "/schema")["version"] == 1
        original, _ = self.reserve("a", graph, "/graphs/" + graph + "/query")
        self.execute("c", graph, "/graphs/" + graph + "/query", {"cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, original)
        state["completed"] = original
        path = self.base(graph) + "/exploration/neighbors"
        identifier, _ = self.reserve("c", graph, path)
        page = self.execute("entry", graph, path, state["neighbors"], identifier)
        assert page["instanceId"] == identity and page["nextCursor"]
        following, _ = self.reserve("a", graph, path, identity)
        self.request("manage_b", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
        try:
            second = self.execute("entry", graph, path, dict(state["neighbors"], cursor=page["nextCursor"]), following, identity)
            assert second["instanceId"] == identity
            self.status("c", graph, original, state["identities"]["a"])
        finally:
            self.request("manage_b", "/actuator/graphcluster", "POST", {"action": "RESUME"})
        state["identities"]["c"] = identity
        print("通过：C加入后读取当前映射，C签发续页在B排空时仍由C验证，原A执行状态仍归A", flush=True)

    def restart_phase(self, state):
        old = state["identities"]["a"]
        new = self.request("a", "/cluster/ready")["instanceId"]
        assert old != new
        graph, path = state["graph"], "/graphs/" + state["graph"] + "/query"
        assert self.status("entry", graph, state["completed"], old, expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        self.reserve("b", graph, path, old, state["completed"], expected=503)
        identifier, reserved = self.reserve("a", graph, path)
        assert reserved["instanceId"] == new
        assert self.execute("entry", graph, path, {"cypher": "MATCH (p:person) RETURN count(*) AS total", "parameters": {}}, identifier)["rows"] == [[4]]
        state["identities"]["a_new"] = new
        print("通过：A同地址重启产生新代次，旧执行保持未知且不转交，新标识可在新A执行", flush=True)

    def crash_phase(self, state):
        graph = state["graph"] + "-crash"
        self.request("a", "/graphs/" + graph + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": self.database, "table": "cancel_slow", "id": "id", "properties": {"id": "id", "delayed": "delayed"}}}, "edges": {}})
        path = "/graphs/" + graph + "/query"
        identifier, _ = self.reserve("a", graph, path)
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(self.execute, "b", graph, path, {"cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}}, identifier, None, 503)
            self.until(lambda: self.status("b", graph, identifier), lambda value: value["state"] == "RUNNING")
            marker = Path(os.environ["GRAPH_PHASE2_FAULT_MARKER"])
            marker.write_text(json.dumps({"instanceId": state["identities"]["a"], "id": identifier, "graph": graph}))
            assert pending.result(timeout=15)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        assert self.status("b", graph, identifier, state["identities"]["a"], expected=503)["code"] == "EXECUTION_OWNER_UNAVAILABLE"
        state["crashedExecution"] = {"id": identifier, "graph": graph}
        print("通过：强制退出A时在途响应及状态为不可确认，没有宣称取消或转交执行", flush=True)

    def force_phase(self, state):
        graph = state["graph"] + "-force"
        self.request("a", "/graphs/" + graph + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": self.database, "table": "cancel_slow", "id": "id", "properties": {"id": "id", "delayed": "delayed"}}}, "edges": {}})
        path = "/graphs/" + graph + "/query"
        identifier, _ = self.reserve("a", graph, path)
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(self.execute, "b", graph, path, {"cypher": "MATCH (n:slow) WHERE n.delayed >= 0 RETURN n.id", "parameters": {}}, identifier, None, 409)
            self.until(lambda: self.status("b", graph, identifier), lambda value: value["state"] == "RUNNING")
            self.request("manage_a", "/actuator/graphcluster", "POST", {"action": "DRAIN"})
            assert pending.result(timeout=15)["code"] == "QUERY_CANCELLED"
        print("通过：短排空期限结束后关闭上下文，原执行收到QUERY_CANCELLED并进入资源回收", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=["base", "drain", "third", "restart", "control", "crash", "force", "all_drain"])
    parser.add_argument("state", type=Path)
    args = parser.parse_args()
    scenario = Scenario()
    if args.phase == "base":
        state = scenario.base_phase()
    else:
        state = json.loads(args.state.read_text())
        getattr(scenario, args.phase + "_phase")(state)
    args.state.write_text(json.dumps(state, ensure_ascii=False))


if __name__ == "__main__":
    main()
