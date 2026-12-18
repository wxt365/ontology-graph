"""验证全分片导入、时间精度、身份和独立结果判定，不访问外部数据库。"""
import hashlib
from collections import Counter
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from ldbc_acceptance import LdbcService, LatencyHistogram, QueryBusy, QueryValidationFailure, check_drained, check_load, drain_samples, execute, execute_bolt, mixed_load, verify_response
from ldbc_dataset import HEADERS, build_cases, normal_rows, prepare, timestamp, transform


class LdbcAcceptanceTest(unittest.TestCase):
    def test_tracked_rejection_keeps_original_error_when_summary_is_reserved_or_unavailable(self):
        case = dict(id='diagnostic', operation='IC13', group='fixture', cypher='RETURN 1',
                    parameters={}, columns=['n'], rows=[[1]])
        for response in ((200, b'{"execution":{"state":"RESERVED"},"query":null}'), OSError('private-detail')):
            service = SimpleNamespace(api=12345, request=Mock(side_effect=[
                (200, b'{"instanceId":"fixture"}'),
                (503, b'{"code":"CLUSTER_PROXY_BUSY"}'), response]))
            with self.subTest(response=type(response).__name__):
                with self.assertRaises(QueryValidationFailure) as failed:
                    execute(service, case, tracked=True)
                self.assertEqual(failed.exception.record['httpStatus'], 503)
                self.assertEqual(failed.exception.record['errorCode'], 'CLUSTER_PROXY_BUSY')
                self.assertIsNone(failed.exception.record['summary'])
                self.assertNotIn('private-detail', str(failed.exception.record))
                self.assertEqual(sum(call.args[1] == 'POST' for call in service.request.call_args_list), 1)

    def test_non_json_and_non_object_responses_keep_http_status_without_replay(self):
        case = dict(id='entry-failure', operation='IS1', group='test', cypher='query', parameters={})
        for status, body, code in [(503, b'<html>private-detail</html>', 'NON_JSON_RESPONSE'),
                                   (502, b'', 'NON_JSON_RESPONSE'), (504, b'\xff', 'NON_JSON_RESPONSE'),
                                   (200, b'null', 'INVALID_RESPONSE'), (200, b'[]', 'INVALID_RESPONSE')]:
            with self.subTest(status=status, body=body):
                service = SimpleNamespace(api=1234, request=Mock(return_value=(status, body)))
                with self.assertRaises(QueryValidationFailure) as failed:
                    execute(service, case)
                self.assertEqual(failed.exception.record['httpStatus'], status)
                self.assertEqual(failed.exception.record['errorCode'], code)
                self.assertNotIn('private-detail', str(failed.exception.record))
                service.request.assert_called_once()

    def fixture(self, root):
        for folder in ("dynamic", "static"):
            (root / folder).mkdir()
        stamp = "2010-01-02T03:04:05.123+0000"
        rows = {
            "person_0_0.csv": ("person", f"1|one|alpha|male|1980-01-01|{stamp}|ip|browser|30"),
            "person_1_0.csv": ("person", f"2|two|beta|female|1981-01-01|{stamp}|ip|browser|30"),
            "post_0_0.csv": ("post", f"10||{stamp}|ip|browser|en|text|4|1|100|30"),
            "comment_0_0.csv": ("comment", f"20|{stamp}|ip|browser|reply|5|2|30|10|"),
            "person_knows_person_0_0.csv": ("person_knows_person", f"1|2|{stamp}"),
            "person_knows_person_1_0.csv": ("person_knows_person", f"2|1|{stamp}"),
            "place_0_0.csv": ("place", "30|city|url|city|\n31|country|url|country|"),
        }
        for name, (kind, row) in rows.items():
            folder = "static" if kind == "place" else "dynamic"
            (root / folder / name).write_text(HEADERS[kind] + "\n" + row + "\n")

    def test_all_shards_keep_stable_distinct_edge_ids(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            self.fixture(root)
            manifest = prepare(root, root / "prepared")
            again = prepare(root, root / "again")
            self.assertEqual(manifest, again)
            self.assertEqual(manifest["tables"]["snb_person"]["rows"], 2)
            self.assertEqual(manifest["tables"]["snb_knows"]["rows"], 2)
            self.assertEqual(manifest["tables"]["snb_city"]["rows"], 1)
            with closing(sqlite3.connect(root / "prepared/oracle.sqlite")) as db:
                identities = [r[0] for r in db.execute("SELECT id FROM snb_knows ORDER BY id")]
            self.assertEqual(identities, ["dynamic/person_knows_person_0_0.csv:1", "dynamic/person_knows_person_1_0.csv:1"])

    def test_duplicate_node_id_and_dangling_endpoint_fail_before_ready_manifest(self):
        for replacement, error in [("1|one|alpha|male|1980-01-01|2010-01-02T03:04:05.123+0000|ip|browser|30", sqlite3.IntegrityError),
                                   ("2|two|beta|female|1981-01-01|2010-01-02T03:04:05.123+0000|ip|browser|999", ValueError)]:
            with self.subTest(error=error), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                self.fixture(root)
                (root / "dynamic/person_1_0.csv").write_text(HEADERS["person"] + "\n" + replacement + "\n")
                with self.assertRaises(error):
                    prepare(root, root / "prepared")
                self.assertFalse((root / "prepared/manifest.json").exists())

    def test_dataset_connections_close_on_success_and_failure(self):
        original_connect = sqlite3.connect
        for invalid in (False, True):
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                self.fixture(root)
                if invalid:
                    (root / "dynamic/post_0_0.csv").write_text("wrong\n")
                connections = []

                def connect(*args, **kwargs):
                    db = original_connect(*args, **kwargs)
                    connections.append(db)
                    return db

                with patch("ldbc_dataset.sqlite3.connect", side_effect=connect):
                    if invalid:
                        with self.assertRaisesRegex(ValueError, "表头"):
                            prepare(root, root / "prepared")
                    else:
                        prepare(root, root / "prepared")
                        # 缺失参考查询模板时也必须关闭已经打开的独立对照库。
                        with self.assertRaises(FileNotFoundError):
                            build_cases(root / "prepared", root / "absent-reference")
                self.assertEqual(len(connections), 1 if invalid else 2)
                for db in connections:
                    with self.assertRaises(sqlite3.ProgrammingError):
                        db.execute("SELECT 1")

    def test_header_and_row_width_are_strict(self):
        for text in ["wrong\n", HEADERS["post"] + "\n10|too-few\n"]:
            with tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                self.fixture(root)
                (root / "dynamic/post_0_0.csv").write_text(text)
                with self.assertRaisesRegex(ValueError, "表头|列数"):
                    prepare(root, root / "prepared")

    def test_datetime_conversion_and_reply_endpoint_validation(self):
        self.assertEqual(timestamp("2010-01-02T11:04:05.123+0800"), "2010-01-02 03:04:05.123")
        for invalid in ("2010-01-02T03:04:05.123", "2010-01-02T03:04:05.123456Z"):
            with self.assertRaises(ValueError):
                timestamp(invalid)
        for endpoints in [("", ""), ("10", "20")]:
            with self.assertRaisesRegex(ValueError, "恰好"):
                transform("comment", ["20", "2010-01-02T03:04:05Z", "ip", "browser", "text", "4", "2", "30", *endpoints], "unused")

    def test_oracle_covers_parallel_friendships_and_message_identity(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            self.fixture(root)
            prepare(root, root / "prepared")
            queries = root / "reference/cypher/queries"
            queries.mkdir(parents=True)
            query = "MATCH (n) RETURN n\n"
            for name in ("short-1", "short-3", "short-5", "complex-8", "complex-13"):
                (queries / ("interactive-" + name + ".cypher")).write_text(query)
            hashes = {key: hashlib.sha256(query.encode()).hexdigest() for key in ("IS1", "IS3", "IS5", "IC8", "IC13")}
            db = sqlite3.connect(root / "prepared/oracle.sqlite")
            try:
                with (patch.dict("ldbc_dataset.QUERY_HASHES", hashes),
                      patch("ldbc_dataset.sqlite3.connect", return_value=db)):
                    cases = build_cases(root / "prepared", root / "reference")
                with self.assertRaises(sqlite3.ProgrammingError):
                    db.execute("SELECT 1")
            finally:
                db.close()
            friends = [c for c in cases if c["operation"] == "IS3"]
            self.assertTrue(all(len(c["rows"]) == 2 for c in friends))
            self.assertEqual({c["group"] for c in cases if c["operation"] == "IS5"}, {"snb_post", "snb_comment"})
            self.assertEqual({c["rows"][0][0] for c in cases if c["operation"] == "IC13"}, {0, 1})

    def test_commit_status_and_exact_load_counts_are_required(self):
        value = {"Status": "Success", "NumberTotalRows": 2, "NumberLoadedRows": 2,
                 "NumberFilteredRows": 0, "NumberUnselectedRows": 0}
        self.assertEqual(check_load(200, value, 2)["NumberLoadedRows"], 2)
        self.assertEqual(check_load(200, value | {"Status": "Publish Timeout"}, 2)["Status"], "Publish Timeout")
        for changes in ({"Status": "Fail"}, {"NumberFilteredRows": 1}, {"NumberLoadedRows": 1}):
            with self.assertRaises(RuntimeError):
                check_load(200, value | changes, 2)

    def test_result_comparison_preserves_types_and_non_date_text(self):
        case = {"id": "test", "columns": ["personId"], "rows": [[1]]}
        value = {"version": 1, "truncated": False, "columns": ["personId"], "rows": [[1]]}
        verify_response(200, value, case)
        for changes in ({"rows": [[True]]}, {"rows": [[1.0]]}, {"truncated": True}, {"columns": ["other"]}):
            with self.assertRaises(AssertionError):
                verify_response(200, value | changes, case)
        text = "2010-01-02T03:04:05.123Z"
        normalized = normal_rows([[text, text]], ["commentContent", "commentCreationDate"])
        self.assertEqual(normalized, [[text, "2010-01-02T03:04:05.123+00:00"]])

    def test_mixed_load_keeps_busy_separate_and_propagates_errors(self):
        service = type("Fixture", (), {"api": 1234, "sample": lambda self: {}})()
        calls = []

        def request(*args, **kwargs):
            calls.append(kwargs["connection"])
            if len(calls) == 1:
                raise QueryBusy(2)
            return 3, None

        # 测的是繁忙分类与连接复用，由完成请求数推进时钟，不依赖20毫秒内线程能否启动。
        clock = SimpleNamespace(monotonic=lambda: 0 if len(calls) < 4 else 1)
        with patch("ldbc_acceptance.time", clock), patch("ldbc_acceptance.execute", side_effect=request):
            result = mixed_load(service, [{"operation": "IS1"}], 1, .02)
            self.assertEqual(result["status"], "PASS")
            self.assertEqual(result["outcomes"]["IS1.busy"], 1)
            self.assertEqual(result["latencies"]["IS1"]["count"], len(calls) - 1)
            self.assertEqual(len({id(connection) for connection in calls}), 1)
        failed = threading.Event()
        clock = SimpleNamespace(monotonic=lambda: 1 if failed.is_set() else 0)

        def fail(error):
            def execute(*args, **kwargs):
                failed.set()
                raise error
            return execute

        with (patch("ldbc_acceptance.time", clock),
              patch("ldbc_acceptance.execute", side_effect=fail(AssertionError("wrong result")))):
            result = mixed_load(service, [{"operation": "IS1"}], 2, .02)
            self.assertEqual(result["status"], "FAIL")
            self.assertGreater(result["outcomes"]["IS1.AssertionError"], 0)
            self.assertEqual(result["failureDetails"][0]["failureType"], "AssertionError")
        failed_case = {"id": "failed", "operation": "IS1", "group": "test"}
        failure = QueryValidationFailure(failed_case, 504, {"code": "QUERY_TIMEOUT"}, 5000, None)
        failed.clear()
        with patch("ldbc_acceptance.time", clock), patch("ldbc_acceptance.execute", side_effect=fail(failure)):
            result = mixed_load(service, [failed_case], 1, .02)
            self.assertEqual(result["status"], "FAIL")
            self.assertEqual(result["failureDetails"][0]["errorCode"], "QUERY_TIMEOUT")
            self.assertFalse(result["operationCoverageComplete"])
            self.assertGreater(result["failedRequests"], 0)

    def test_expired_sampling_window_does_not_invent_success_or_send_late_requests(self):
        expired = threading.Event()
        clock = SimpleNamespace(monotonic=lambda: 1 if expired.is_set() else 0)

        def sample():
            # 确定性模拟首次采集/线程准备已耗尽100毫秒窗口；原压测仍必须明确失败。
            expired.set()
            return {}

        fixture = SimpleNamespace(api=1234, sample=sample)
        with patch("ldbc_acceptance.time", clock), patch("ldbc_acceptance.execute") as execute:
            report = mixed_load(fixture, [{"id": "test", "operation": "IS1"}], 2, .1)
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(report["outcomes"], {})
        self.assertEqual(report["successfulRequestsPerSecond"], 0)
        self.assertFalse(report["operationCoverageComplete"])
        execute.assert_not_called()

    def test_sustained_histogram_is_bounded_and_reports_overflow_without_a_false_upper_bound(self):
        histogram = LatencyHistogram()
        size = len(histogram.buckets)
        for _ in range(100001):
            histogram.add(1.1)
        histogram.add(60001)
        report = histogram.summary()
        self.assertEqual(histogram.count, 100002)
        self.assertEqual(len(histogram.buckets), size)
        self.assertEqual(report["p99Ms"], 2)
        self.assertEqual(report["overflowCount"], 1)
        self.assertIsNone(histogram.percentile(1))

    def test_sustained_load_runs_past_old_request_cap_and_short_sampling_cannot_claim_full_duration(self):
        for sustained in (False, True):
            with self.subTest(sustained=sustained), tempfile.TemporaryDirectory() as folder:
                calls = [0]

                def request(*args, **kwargs):
                    calls[0] += 1
                    return 2.1, None

                clock = SimpleNamespace(monotonic=lambda: 1 if calls[0] >= 100003 else 0)
                service = SimpleNamespace(api=1234, output=Path(folder), sample=lambda: {})
                with patch("ldbc_acceptance.time", clock), patch("ldbc_acceptance.execute", side_effect=request):
                    report = mixed_load(service, [{"operation": "IS1"}], 1, 1, sustained=sustained)
                self.assertEqual(report["status"], "PASS" if sustained else "FAIL")
                self.assertEqual(report["durationComplete"], sustained)
                self.assertEqual(report["sampleLimitReached"], not sustained)
                self.assertEqual(report["latencies"]["IS1"]["count"], 100003 if sustained else 100000)
                if sustained:
                    progress = json.loads((Path(folder) / "load-progress.json").read_text())
                    self.assertEqual(progress["status"], "PASS")
                    self.assertEqual(progress["protocolOutcomes"], {"rest.IS1.success": 100003})

    def test_mixed_protocol_load_requires_both_protocols_and_closes_worker_sessions(self):
        paired = threading.Barrier(2, timeout=5)
        finished = threading.Event()
        totals = Counter()
        lock = threading.Lock()
        closed = []
        session = SimpleNamespace(close=lambda: closed.append("bolt"))
        driver = SimpleNamespace(session=lambda **kwargs: session)

        def request(protocol):
            def run(*args, **kwargs):
                with lock:
                    totals[protocol] += 1
                    if sum(totals.values()) == 6:
                        finished.set()
                paired.wait()
                return 3.1, None
            return run

        with tempfile.TemporaryDirectory() as folder:
            service = SimpleNamespace(api=1234, output=Path(folder), sample=lambda: {}, bolt_driver=driver)
            clock = SimpleNamespace(monotonic=lambda: 1 if finished.is_set() else 0)
            with (patch("ldbc_acceptance.time", clock),
                  patch("ldbc_acceptance.execute", side_effect=request("rest")),
                  patch("ldbc_acceptance.execute_bolt", side_effect=request("bolt"))):
                report = mixed_load(service, [{"operation": "IS1"}], 2, 1, sustained=True, protocols=("rest", "bolt"))
            self.assertEqual(report["status"], "PASS")
            self.assertEqual(report["protocolOutcomes"], {"rest.IS1.success": 3, "bolt.IS1.success": 3})
            self.assertEqual(set(report["protocolLatencies"]), {"rest.IS1", "bolt.IS1"})
            self.assertEqual(closed, ["bolt"])

    def test_sustained_sampler_failure_stops_other_workers_and_preserves_the_failure(self):
        running = threading.Event()

        def request(*args, **kwargs):
            running.set()
            return 1, None

        def sample():
            if running.is_set():
                raise RuntimeError("sampling failed")
            return {}

        with tempfile.TemporaryDirectory() as folder:
            service = SimpleNamespace(api=1234, output=Path(folder), sample=sample)
            with patch("ldbc_acceptance.execute", side_effect=request):
                with self.assertRaisesRegex(RuntimeError, "sampling failed"):
                    mixed_load(service, [{"operation": "IS1"}], 2, 3600, sustained=True)

    def test_sustained_busy_limit_is_checked_without_counting_rejections_as_success(self):
        calls = [0]

        def request(*args, **kwargs):
            calls[0] += 1
            if calls[0] <= 11:
                raise QueryBusy(1)
            return 2, None

        with tempfile.TemporaryDirectory() as folder:
            service = SimpleNamespace(api=1234, output=Path(folder), sample=lambda: {})
            clock = SimpleNamespace(monotonic=lambda: 1 if calls[0] >= 100 else 0)
            with patch("ldbc_acceptance.time", clock), patch("ldbc_acceptance.execute", side_effect=request):
                report = mixed_load(service, [{"operation": "IS1"}], 1, 1, sustained=True)
            self.assertEqual(report["status"], "FAIL")
            self.assertTrue(report["durationComplete"])
            self.assertTrue(report["operationCoverageComplete"])
            self.assertEqual(report["failedRequests"], 0)
            self.assertFalse(report["busyWithinLimit"])
            self.assertEqual(report["busyPercent"], 11)
            self.assertEqual(report["successfulRequestsPerSecond"], 89)

    def test_bolt_auto_commit_consumes_and_compares_results_without_retrying_server_errors(self):
        class ServerError(Exception):
            def __init__(self, code):
                self.code = code

        exceptions = ModuleType("neo4j.exceptions")
        exceptions.Neo4jError = ServerError
        modules = {"neo4j": ModuleType("neo4j"), "neo4j.exceptions": exceptions}
        case = {"id": "test", "operation": "IS1", "group": "test", "cypher": "query", "parameters": {},
                "columns": ["id"], "rows": [[1]]}

        class Result:
            def keys(self):
                return ["id"]

            def __iter__(self):
                return iter([SimpleNamespace(values=lambda: [self.value])])

        result = Result()
        result.value = 1
        result.consume = Mock()
        session = SimpleNamespace(run=Mock(return_value=result))
        with patch.dict("sys.modules", modules):
            execute_bolt(session, case)
            result.consume.assert_called_once()
            session.run.assert_called_once_with("query", {})
            result.value = True
            with self.assertRaises(QueryValidationFailure) as caught:
                execute_bolt(session, case)
            self.assertEqual(caught.exception.record["errorCode"], "RESULT_MISMATCH")
            for code in ("Neo.TransientError.General.DatabaseUnavailable", "Neo.TransientError.Request.NoThreadsAvailable",
                         "Neo.TransientError.General.UnknownError", "Neo.ClientError.Statement.SyntaxError"):
                session.run = Mock(side_effect=ServerError(code))
                expected = QueryBusy if code.endswith(("DatabaseUnavailable", "NoThreadsAvailable")) else QueryValidationFailure
                with self.assertRaises(expected) as caught:
                    execute_bolt(session, case)
                if code.endswith("NoThreadsAvailable"):
                    self.assertEqual(caught.exception.reason, "bolt-worker")
                session.run.assert_called_once()

    def test_drain_samples_preserve_stale_and_refreshed_observations(self):
        with patch("ldbc_acceptance.time.sleep") as sleep:
            service = SimpleNamespace(close_clients=Mock())
            with patch.object(service, "sample", side_effect=[{"poolActive": 8}, {"poolActive": 0}], create=True):
                self.assertEqual(drain_samples(service), [{"poolActive": 8}, {"poolActive": 0}])
            sleep.assert_called_once_with(1.1)
            self.assertEqual(service.close_clients.call_count, 1)
            with patch.object(service, "sample", side_effect=[{"poolActive": 8}, {"poolActive": 8}], create=True):
                self.assertEqual(drain_samples(service)[-1]["poolActive"], 8)

    def test_bolt_clients_close_once_before_drain_samples(self):
        service = LdbcService.__new__(LdbcService)
        driver = service.bolt_driver = Mock()
        def sample():
            driver.close.assert_called_once()
            self.assertIsNone(service.bolt_driver)
            return {}
        with patch.object(service, "sample", side_effect=sample), patch("ldbc_acceptance.time.sleep"):
            drain_samples(service)
            drain_samples(service)
        driver.close.assert_called_once()

    def test_bolt_drain_requires_all_metrics_and_zero_resources(self):
        service = SimpleNamespace(protocols=("rest", "bolt"))
        empty = dict.fromkeys(("queryInflight", "poolActive", "poolPending", "boltConnectionsActive",
                              "boltConnectionsUnauthenticated", "boltResultsReserved", "boltResultsBuffered",
                              "boltRowsBuffered"), 0)
        check_drained(service, empty)
        for key in empty:
            for value in (None, 1):
                with self.assertRaisesRegex(AssertionError, key):
                    check_drained(service, empty | {key: value})
            with self.assertRaisesRegex(AssertionError, key):
                check_drained(service, {k: v for k, v in empty.items() if k != key})
        check_drained(SimpleNamespace(protocols=("rest",)), {k: 0 for k in ("queryInflight", "poolActive", "poolPending")})

    def test_failed_query_preserves_original_execution_summary_without_replay(self):
        service = type("Fixture", (), {"api": 1234})()
        case = {"id": "IC13-test", "operation": "IC13", "group": "distance-3", "cypher": "query", "parameters": {}}
        responses = [(200, b'{"instanceId":"instance-a"}'), (504, b'{"code":"QUERY_TIMEOUT"}'),
                     (200, b'{"execution":{"state":"FAILED"},"query":{"outcome":"timeout","sqlExecutions":30}}')]
        with patch.object(service, "request", side_effect=responses, create=True) as request:
            with self.assertRaises(QueryValidationFailure) as caught:
                execute(service, case, tracked=True)
            self.assertEqual(caught.exception.record["summary"]["sqlExecutions"], 30)
            self.assertEqual(caught.exception.record["httpStatus"], 504)
            self.assertEqual([call.args[1] for call in request.call_args_list], ["PUT", "POST", "GET"])

    def test_mixed_http_load_reuses_one_connection_per_worker(self):
        ports = set()
        counts = Counter()
        lock = threading.Lock()
        paired = threading.Barrier(2, timeout=5)
        finished = threading.Event()

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                with lock:
                    ports.add(self.client_address[1])
                    counts[self.client_address[1]] += 1
                    if sum(counts.values()) == 6:
                        finished.set()
                # 两个客户端各完成三次请求；即使启动慢，也验证各自真正使用同一条连接。
                paired.wait()
                body = b'{"version":1,"truncated":false,"columns":["id"],"rows":[[1]]}'
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            fixture = type("Fixture", (), {"api": server.server_port, "sample": lambda self: {}})()
            case = {"id": "test", "operation": "IS1", "cypher": "query", "parameters": {}, "columns": ["id"], "rows": [[1]]}
            try:
                clock = SimpleNamespace(monotonic=lambda: 1 if finished.is_set() else 0)
                with patch("ldbc_acceptance.time", clock):
                    report = mixed_load(fixture, [case], 2, .1)
                self.assertEqual(report["status"], "PASS", json.dumps(report, ensure_ascii=False))
                self.assertEqual(len(ports), 2)
                self.assertEqual(sorted(counts.values()), [3, 3])
                self.assertEqual(report["outcomes"], {"IS1.success": 6})
            finally:
                server.shutdown()
                thread.join(timeout=3)


if __name__ == "__main__":
    unittest.main()
