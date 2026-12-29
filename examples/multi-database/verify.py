"""创建演示图并检查三段位置、发布版本与唯一结果。重复执行只核对同一图。"""
import base64
import json
import os
import re
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def request(path, body=None, method="GET"):
    base = os.getenv("ONTOGRAPH_URL", "http://127.0.0.1:8080").rstrip("/")
    headers = {"Content-Type": "application/json"}
    if user := os.getenv("GRAPH_HTTP_USER"):
        auth = f"{user}:{os.environ['GRAPH_HTTP_PASSWORD']}".encode()
        headers["Authorization"] = "Basic " + base64.b64encode(auth).decode()
    data = None if body is None else json.dumps(body).encode()
    with urlopen(Request(base + path, data, headers, method=method), timeout=45) as result:
        return json.load(result)


def verify():
    graph = os.getenv("GRAPH_NAME", "three-databases")
    if not re.fullmatch("[a-z][a-z0-9-]{0,63}", graph):
        raise ValueError("图名不合法")
    schema = json.loads(Path(__file__).with_name("schema.json").read_text(encoding="utf-8"))
    names = {"db_a": "DB_A", "db_b": "DB_B", "db_c": "DB_C"}
    for group in ("vertices", "edges"):
        for item in schema[group].values():
            item["database"] = os.getenv(names[item["database"]], item["database"])
    if catalog := os.getenv("TARGET_CATALOG"):
        schema["vertices"]["Target"]["catalog"] = catalog
    caps = request("/runtime/capabilities?format=2")
    needed = {"qualifiedTable", "crossDatabase"}
    if catalog and catalog != "internal":
        needed.add("crossCatalog")
    if caps.get("format") != 2 or not needed.issubset(caps.get("mappingCapabilities", [])):
        raise RuntimeError("服务未声明所需映射能力，停止同步")
    path = f"/graphs/{graph}"
    try:
        request(path + "/schema?expectedVersion=0", schema, "PUT")
    except HTTPError as error:
        if error.code != 409 or json.load(error).get("code") != "VERSION_CONFLICT":
            raise
    saved = request(path + "/schema")
    # 回读会补齐不适用的旧版单键和端点字段。保留位置表达和所有其他字段。
    for group in ("vertices", "edges"):
        for item in saved["schema"][group].values():
            for field in ("id", "from", "to", "src", "dst"):
                if item.get(field) is None:
                    item.pop(field, None)
    if saved != {"version": 1, "schema": schema}:
        raise RuntimeError("已发布版本或映射与预期不符，未覆盖现有图")
    query = "MATCH (a:Origin)-[r:LINKS]->(b:Target) RETURN a.name AS originName, b.name AS targetName"
    result = request(path + "/query", {"cypher": query}, "POST")
    expected = {"version": 1, "columns": ["originName", "targetName"],
                "rows": [["A", "B"]], "truncated": False}
    if result != expected:
        raise RuntimeError("查询版本、列、内容或截断标记不符")
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    verify()
