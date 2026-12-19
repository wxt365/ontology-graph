#!/usr/bin/env python3
"""逐页导出已成功WCC作业，不提交、不重试、不聚集全量结果；仅完整验证后原子交付JSONL。"""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import tempfile
import urllib.error
import urllib.parse
import urllib.request

PAGE_BYTES = 4 * 1024 * 1024
MAX_ROWS = 10000000


def endpoint(base, graph, node, job):
    url = urllib.parse.urlsplit(base)
    if url.scheme not in {"http", "https"} or not url.hostname or url.username or url.password or url.query or url.fragment or url.path not in {"", "/"}:
        raise ValueError("base-url须为无凭据、查询串和路径的HTTP(S)根地址")
    for name in (graph, node):
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,63}", name):
            raise ValueError("graph/node不合法")
    if not re.fullmatch(r"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}", job):
        raise ValueError("job须为规范小写UUID")
    return base.rstrip("/") + f"/workbench/api/graphs/{graph}/analysis/{node}/{job}"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError("导出接口不允许重定向")


def client(user, password, timeout):
    auth = "Basic " + base64.b64encode((user + ":" + password).encode()).decode()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def read(url):
        request = urllib.request.Request(url, headers={"Authorization": auth, "Accept": "application/json"})
        with opener.open(request, timeout=timeout) as response:
            data = response.read(PAGE_BYTES + 1)
            if len(data) > PAGE_BYTES:
                raise ValueError("服务端响应超过导出页上限")
            return json.loads(data)
    return read


def export_job(read, path, output):
    """read替身用于验证缺页/错摘要/循环游标和中断；临时文件不作为完成结果。"""
    if output.exists():
        raise ValueError("输出文件已存在，请另选路径")
    job = read(path)
    if job.get("state") != "SUCCEEDED" or not isinstance(job.get("resultRows"), int) or isinstance(job.get("resultRows"), bool) or not 0 <= job["resultRows"] <= MAX_ROWS:
        raise ValueError("作业尚未成功或结果行数无效")
    digest, version = job.get("inputDigest"), job.get("projection", {}).get("mappingVersion")
    if not isinstance(digest, str) or not re.fullmatch(r"v1:[0-9a-f]{64}", digest) or job.get("consistency") != "MATERIALIZED_OBSERVATION":
        raise ValueError("作业缺少完整输入依据")
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=output.parent, prefix=".wcc-export-", delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(json.dumps({"format": "org.ontograph.wcc.jsonl.v1", "job": job}, ensure_ascii=False, separators=(",", ":")) + "\n")
            after, seen, rows = None, set(), 0
            while True:
                page = read(path + "/results?limit=1000" + ("&after=" + urllib.parse.quote(after, safe="") if after else ""))
                if page.get("columns") != ["elementId", "componentId", "componentSize"] or page.get("inputDigest") != digest or page.get("mappingVersion") != version or not isinstance(page.get("rows"), list):
                    raise ValueError("WCC结果页与原作业不一致")
                for row in page["rows"]:
                    if not isinstance(row, list) or len(row) != 3 or not all(isinstance(value, str) for value in row[:2]) or not isinstance(row[2], int) or isinstance(row[2], bool) or row[2] < 1:
                        raise ValueError("WCC结果行格式无效")
                    rows += 1
                    if rows > job["resultRows"]:
                        raise ValueError("WCC结果行数超过声明")
                    stream.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
                after = page.get("nextAfter")
                if after is None:
                    break
                if not isinstance(after, str) or not after or after in seen or not page["rows"]:
                    raise ValueError("WCC结果游标没有前进")
                seen.add(after)
            if rows != job["resultRows"]:
                raise ValueError("WCC结果行数不完整")
            stream.write(json.dumps({"completed": True, "rows": rows, "inputDigest": digest}, separators=(",", ":")) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        # 使用硬链接实现“仅新建目标”的原子交付，防止检查后并发覆盖已有文件。
        os.link(temporary, output)
        temporary.unlink()
        temporary = None
        return rows
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--graph", required=True)
    parser.add_argument("--node", required=True)
    parser.add_argument("--job", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=30)
    args = parser.parse_args()
    if not 1 <= args.timeout <= 3600:
        parser.error("timeout须为1..3600秒")
    user, password = os.environ.get("GRAPH_HTTP_USER"), os.environ.get("GRAPH_HTTP_PASSWORD")
    if not user or password is None:
        parser.error("通过GRAPH_HTTP_USER/GRAPH_HTTP_PASSWORD注入服务账号，不写入命令行")
    try:
        path = endpoint(args.base_url, args.graph, args.node, args.job)
        rows = export_job(client(user, password, args.timeout), path, args.output)
        print(json.dumps({"completed": True, "rows": rows}, ensure_ascii=False))
    except urllib.error.HTTPError as error:
        raise SystemExit("WCC读取失败，HTTP状态=" + str(error.code)) from None
    except (OSError, ValueError) as error:
        raise SystemExit(type(error).__name__ + ": WCC导出未完成，未生成目标结果文件") from None


if __name__ == "__main__":
    main()
