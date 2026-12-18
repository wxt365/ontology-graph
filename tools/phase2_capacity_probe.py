"""阶段2有界只读采样；不自动停节点或操作Doris FE。输出吞吐、P95/P99及采样完整性，不自动验收容量。"""
import argparse
import base64
from collections import Counter
import concurrent.futures
from datetime import datetime, timezone
from decimal import Decimal
import hashlib
import json
import math
import os
from pathlib import Path
import re
import threading
import time
import urllib.error
import urllib.request


# 仅限制采样器读取及保留规模，不改变服务端查询预算。
MAX_RESPONSE_BYTES = 16 * 1024 * 1024
RESULT_FIELDS = {"version", "columns", "rows", "truncated"}


def unique_object(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ValueError("JSON含重复字段")
        value[key] = item
    return value


def reject_constant(value):
    raise ValueError("JSON不接受非有限数")


def decode_json(source):
    return json.loads(source, parse_float=Decimal, parse_constant=reject_constant, object_pairs_hook=unique_object)


def validate_result(value):
    """HTTP成功不能代替查询成功；普通结果必须有完整列、行、版本及截断声明。"""
    if not isinstance(value, dict) or not RESULT_FIELDS.issubset(value):
        raise ValueError("缺少查询结果字段")
    if type(value["version"]) is not int or not 1 <= value["version"] <= 9223372036854775807:
        raise ValueError("映射版本不合法")
    if value["truncated"] is not False:
        raise ValueError("容量对照必须使用完整预期结果")
    columns, rows = value["columns"], value["rows"]
    if not isinstance(columns, list) or not all(isinstance(column, str) for column in columns):
        raise ValueError("返回列不合法")
    if not isinstance(rows, list) or any(not isinstance(row, list) or len(row) != len(columns) for row in rows):
        raise ValueError("结果行宽不合法")


def same_value(left, right):
    # JSON布尔不能与整数相等；大整数与DECIMAL不经过float舍入。
    if isinstance(left, bool) or isinstance(right, bool):
        return type(left) is type(right) and left == right
    if isinstance(left, dict) and isinstance(right, dict):
        return left.keys() == right.keys() and all(same_value(left[key], right[key]) for key in left)
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(same_value(a, b) for a, b in zip(left, right))
    return left == right


def check_response(value, expected=None):
    validate_result(value)
    return expected is None or all(same_value(value[field], expected[field]) for field in RESULT_FIELDS)


def sampling_assessment(report, configured_seconds, window_seconds, sample_limit_reached,
                        has_expected, event_required=False):
    """只判采样资格，不把采集完成伪称容量SLO或真实故障演练通过。"""
    reasons = []
    if not has_expected:
        reasons.append("EXPECTED_RESULT_NOT_CONFIGURED")
    if sample_limit_reached or window_seconds < configured_seconds:
        reasons.append("SAMPLING_WINDOW_INCOMPLETE")
    if not report["successes"]:
        reasons.append("NO_SUCCESSFUL_QUERIES")
    if event_required and report["recovery"]["eventObservedAt"] is None:
        reasons.append("FAULT_EVENT_NOT_OBSERVED")
    if any(key != "503:QUERY_BUSY" for key in report["errorCategories"]):
        reasons.append("UNEXPECTED_QUERY_FAILURES")
    return {"eligibleForCapacityReview": not reasons, "reasons": reasons,
            "capacityAccepted": False,
            "meaning": "完整且结果正确的采样仅供容量评审；目标负载/SLO、拓扑和故障证据须另行核对"}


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
        "p99AllMs": percentile([value["elapsedMs"] for value in ordered], .99),
        "p99SuccessMs": percentile([value["elapsedMs"] for value in successes], .99),
        "queryBusyFraction": sum(value["code"] == "QUERY_BUSY" and value["status"] == 503 for value in failures) / len(ordered) if ordered else None,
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
    parser.add_argument("--expected-result", type=Path, help="独立预期的完整Result JSON，精确比较版本/列/有序行；正文不进报告")
    parser.add_argument("--require-complete", action="store_true", help="采样不具备容量评审资格时返回非零；不代表容量SLO通过")
    parser.add_argument("--event-marker", type=Path, help="外层演练在摘除或排空时创建的新文件，记录探针观察时间")
    args = parser.parse_args()
    if args.require_complete and args.expected_result is None:
        parser.error("--require-complete必须同时配置--expected-result")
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
    expected, expected_sha = None, None
    if args.expected_result is not None:
        with args.expected_result.open("rb") as source:
            encoded = source.read(MAX_RESPONSE_BYTES + 1)
        if len(encoded) > MAX_RESPONSE_BYTES:
            parser.error("预期结果超过16MiB")
        try:
            expected = decode_json(encoded)
            validate_result(expected)
        except (ValueError, UnicodeError, RecursionError):
            parser.error("预期结果必须是完整、无重复字段的合法Result JSON")
        expected_sha = hashlib.sha256(encoded).hexdigest()
    # 运维端点由外层显式指定，可跨主机经受控隧道访问；缺少指标时保持未采集。
    management = [value.rstrip("/") for value in os.environ.get("GRAPH_PHASE2_MANAGEMENT_URLS", "").split(",") if value]
    lock = threading.Lock()
    samples, metrics = [], []
    next_sample = 0
    event_at = None
    sample_limit_reached = False
    sampling_window = None
    started = time.monotonic()
    stop = threading.Event()

    def worker():
        nonlocal next_sample, event_at, sample_limit_reached, sampling_window
        while True:
            with lock:
                if next_sample >= args.samples or time.monotonic() - started >= args.seconds:
                    return
                next_sample += 1
                if next_sample == args.samples:
                    # 达到请求数上限的时刻就结束发压窗口，不能用最后一个慢请求的收尾耗时补足时长。
                    sample_limit_reached = True
                    sampling_window = time.monotonic() - started
                if event_at is None and args.event_marker and args.event_marker.exists():
                    event_at = time.time()
            request = urllib.request.Request(origin + "/graphs/" + args.graph + "/query", data=payload,
                                             headers={"Authorization": auth, "Content-Type": "application/json"})
            begin = time.monotonic()
            try:
                with opener.open(request, timeout=70) as response:
                    encoded = response.read(MAX_RESPONSE_BYTES + 1)
                    if len(encoded) > MAX_RESPONSE_BYTES:
                        raise ValueError("查询响应超过读取上限")
                    value = decode_json(encoded)
                    matched = check_response(value, expected)
                    status, code = (response.status, "OK") if matched else (0, "RESULT_MISMATCH")
                    version = value["version"]
            except urllib.error.HTTPError as error:
                try:
                    value = json.loads(error.read(16384))
                    if not isinstance(value, dict):
                        raise ValueError("错误响应必须为对象")
                    code = str(value.get("code", "HTTP_ERROR"))[:128]
                except (ValueError, OSError):
                    code = "HTTP_ERROR"
                status, version = error.code, None
            except (OSError, ValueError, RecursionError):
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
    if sampling_window is None:
        sampling_window = min(elapsed, args.seconds)
    report = summarize(samples, elapsed, args.stable_count, event_at)
    assessment = sampling_assessment(report, args.seconds, sampling_window, sample_limit_reached,
                                     expected is not None, args.event_marker is not None)
    per_node = {}
    for index in range(len(management)):
        values = [record["activeDorisConnections"] for record in metrics if record["nodeIndex"] == index and record["activeDorisConnections"] is not None]
        per_node[str(index)] = max(values, default=None)
    report.update(label=args.label, createdAt=datetime.now(timezone.utc).isoformat(), concurrency=args.concurrency,
                  configuredSeconds=args.seconds, configuredMaximumSamples=args.samples, observedDorisConnectionPeaks=per_node,
                  samplingWindowSeconds=sampling_window, sampleLimitReached=sample_limit_reached,
                  expectedResultSha256=expected_sha, samplingAssessment=assessment,
                  metricMeaning="每查询实例连接池活跃连接采样峰值，不是Doris全局连接峰值", samples=samples, metrics=metrics)
    with args.output.open("x") as output:
        json.dump(report, output, ensure_ascii=False, indent=2)
    print(json.dumps({key: value for key, value in report.items() if key not in ["samples", "metrics"]}, ensure_ascii=False))
    if args.require_complete and not assessment["eligibleForCapacityReview"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
