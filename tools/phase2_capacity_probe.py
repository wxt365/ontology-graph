"""阶段2有界只读采样；不会自动停节点或操作Doris FE。输出吞吐、P95、错误分类和连接池观测。"""
import argparse
import base64
from collections import Counter
import concurrent.futures
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import re
import threading
import time
import urllib.error
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, new_url):
        return None


def percentile(values, proportion):
    return sorted(values)[max(0, math.ceil(len(values) * proportion) - 1)] if values else None


def summarize(samples, elapsed, stable_count, event_at=None):
    ordered = sorted(samples, key=lambda value: value["finishedAt"])
    successes = [value for value in ordered if value["status"] == 200]
    failures = [value for value in ordered if value["status"] != 200]
    relevant = [value for value in ordered if event_at is not None and value["finishedAt"] >= event_at]
    run = []
    first_stable = None
    for value in relevant:
        if value["status"] == 200:
            run.append(value)
            if len(run) == stable_count and first_stable is None:
                first_stable = run[0]["finishedAt"]
        else:
            run = []
            # 后续失败使之前的短暂成功失效，最终稳定段仍须满足连续成功数。
            first_stable = None
    last_failure = max((value["finishedAt"] for value in relevant if value["status"] != 200), default=None)
    return {
        "attempts": len(ordered), "successes": len(successes), "failures": len(failures),
        "elapsedSeconds": elapsed, "successfulRequestsPerSecond": len(successes) / elapsed if elapsed else 0,
        "p95AllMs": percentile([value["elapsedMs"] for value in ordered], .95),
        "p95SuccessMs": percentile([value["elapsedMs"] for value in successes], .95),
        "errorCategories": dict(Counter(str(value["status"]) + ":" + value["code"] for value in failures)),
        "recovery": {"eventObservedAt": event_at, "lastFailureAt": last_failure,
                     "firstSustainedSuccessAt": first_stable, "requiredConsecutiveSuccesses": stable_count,
                     "lastFailureToSustainedSuccessSeconds": None if first_stable is None or last_failure is None else first_stable - last_failure},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--label", required=True, help="例如single-baseline、n-minus-one或overload")
    parser.add_argument("--graph", required=True)
    parser.add_argument("--request", required=True, type=Path, help="只读查询请求JSON；内容不写入报告")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--samples", type=int, default=1000)
    parser.add_argument("--concurrency", type=int, default=2)
    parser.add_argument("--stable-count", type=int, default=5)
    parser.add_argument("--event-marker", type=Path, help="外层演练在摘除或排空时创建的新文件，记录探针观察时间")
    args = parser.parse_args()
    if os.environ.get("GRAPH_PHASE2_DISPOSABLE") != "true":
        parser.error("必须显式配置可丢弃环境GRAPH_PHASE2_DISPOSABLE=true")
    if not (1 <= args.seconds <= 3600 and 1 <= args.samples <= 100000 and 1 <= args.concurrency <= 128 and 1 <= args.stable_count <= 1000):
        parser.error("时间、样本、并发或连续成功数超出范围")
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,63}", args.graph) or args.output.exists() or args.event_marker and args.event_marker.exists():
        parser.error("图名不合法，或输出/事件标记已经存在")
    origin = os.environ["GRAPH_PHASE2_ENTRY_URL"].rstrip("/")
    auth = "Basic " + base64.b64encode((os.environ["GRAPH_PHASE2_HTTP_USER"] + ":" + os.environ["GRAPH_PHASE2_HTTP_PASSWORD"]).encode()).decode()
    opener = urllib.request.build_opener(NoRedirect())
    payload = args.request.read_bytes()
    if len(payload) > 1024 * 1024 or not isinstance(json.loads(payload), dict):
        parser.error("请求必须为不超过1MiB的JSON对象")
    # 运维端点由外层显式指定，可跨主机经受控隧道访问；缺少指标时保持未采集。
    management = [value.rstrip("/") for value in os.environ.get("GRAPH_PHASE2_MANAGEMENT_URLS", "").split(",") if value]
    lock = threading.Lock()
    samples, metrics = [], []
    next_sample = 0
    event_at = None
    started = time.monotonic()
    stop = threading.Event()

    def worker():
        nonlocal next_sample, event_at
        while True:
            with lock:
                if next_sample >= args.samples or time.monotonic() - started >= args.seconds:
                    return
                next_sample += 1
                if event_at is None and args.event_marker and args.event_marker.exists():
                    event_at = time.time()
            request = urllib.request.Request(origin + "/graphs/" + args.graph + "/query", data=payload,
                                             headers={"Authorization": auth, "Content-Type": "application/json"})
            begin = time.monotonic()
            try:
                with opener.open(request, timeout=70) as response:
                    value = json.loads(response.read(16 * 1024 * 1024 + 1))
                    if not isinstance(value, dict):
                        raise ValueError("查询响应必须为对象")
                    status, code = response.status, "OK"
                    version = value.get("version")
            except urllib.error.HTTPError as error:
                try:
                    value = json.loads(error.read(16384))
                    if not isinstance(value, dict):
                        raise ValueError("错误响应必须为对象")
                    code = str(value.get("code", "HTTP_ERROR"))[:128]
                except (ValueError, OSError):
                    code = "HTTP_ERROR"
                status, version = error.code, None
            except (OSError, ValueError):
                status, code, version = 0, "TRANSPORT_OR_RESPONSE_UNKNOWN", None
            sample = {"finishedAt": time.time(), "elapsedMs": (time.monotonic() - begin) * 1000,
                      "status": status, "code": code, "mappingVersion": version}
            with lock:
                samples.append(sample)

    def observe_metrics():
        while not stop.is_set():
            for index, url in enumerate(management):
                record = {"nodeIndex": index, "observedAt": time.time(), "activeDorisConnections": None}
                try:
                    with urllib.request.urlopen(url + "/actuator/prometheus", timeout=3) as response:
                        source = response.read(2 * 1024 * 1024 + 1).decode()
                    values = re.findall(r'^hikaricp_connections_active\{[^\n}]*pool="ontograph-doris"[^\n}]*\}\s+([0-9.]+)', source, re.MULTILINE)
                    if values:
                        record["activeDorisConnections"] = sum(float(value) for value in values)
                except (OSError, ValueError, UnicodeError):
                    pass
                metrics.append(record)
            stop.wait(.5)

    observer = threading.Thread(target=observe_metrics, daemon=True)
    observer.start()
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
            for result in [pool.submit(worker) for _ in range(args.concurrency)]:
                result.result()
    finally:
        stop.set()
        observer.join(timeout=4 * len(management) + 1)
    elapsed = time.monotonic() - started
    report = summarize(samples, elapsed, args.stable_count, event_at)
    per_node = {}
    for index in range(len(management)):
        values = [record["activeDorisConnections"] for record in metrics if record["nodeIndex"] == index and record["activeDorisConnections"] is not None]
        per_node[str(index)] = max(values, default=None)
    report.update(label=args.label, createdAt=datetime.now(timezone.utc).isoformat(), concurrency=args.concurrency,
                  configuredSeconds=args.seconds, configuredMaximumSamples=args.samples, observedDorisConnectionPeaks=per_node,
                  metricMeaning="每查询实例连接池活跃连接采样峰值，不是Doris全局连接峰值", samples=samples, metrics=metrics)
    with args.output.open("x") as output:
        json.dump(report, output, ensure_ascii=False, indent=2)
    print(json.dumps({key: value for key, value in report.items() if key not in ["samples", "metrics"]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
