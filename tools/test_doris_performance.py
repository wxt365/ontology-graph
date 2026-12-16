"""核对性能工具的正确性判定和并发失败传播，不连接 Doris。"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from doris_performance import Service, checked_response, expected_rows, metric, percentile, run_case


class PerformanceToolTest(unittest.TestCase):
    def test_sample_keeps_bolt_resource_values_and_missing_metrics(self):
        service = Service.__new__(Service)
        service.management = 1234
        service.process = SimpleNamespace(pid=1)
        metrics = {"boltConnectionsActive": "ontograph_bolt_connections_active",
                   "boltConnectionsUnauthenticated": "ontograph_bolt_connections_unauthenticated",
                   "boltResultsReserved": "ontograph_bolt_results_reserved",
                   "boltResultsBuffered": "ontograph_bolt_results_buffered",
                   "boltRowsBuffered": "ontograph_bolt_rows_buffered"}
        body = "\n".join(name + " " + str(index) for index, name in enumerate(metrics.values()))
        with patch.object(service, "request", return_value=(200, body.encode())), \
                patch("doris_performance.subprocess.run", return_value=SimpleNamespace(stdout="100")):
            sample = service.sample()
            for index, key in enumerate(metrics):
                self.assertEqual(sample[key], index)
        with patch.object(service, "request", return_value=(200, b"")), \
                patch("doris_performance.subprocess.run", return_value=SimpleNamespace(stdout="100")):
            sample = service.sample()
            for key in metrics:
                self.assertIsNone(sample[key])

    def test_shutdown_completion_does_not_hide_bolt_timeout_or_callback_failure(self):
        with tempfile.TemporaryDirectory() as folder:
            service = Service.__new__(Service)
            service.output = Path(folder)
            service.process = SimpleNamespace(poll=lambda: 0)
            service.log = None
            completed = "ontograph-doris - Shutdown completed\nBolt server has been shut down\n"
            for error in ("", "Connection have failed to terminate within acceptable duration (PT15S)",
                          "Failed to mark a promise as failure because it has failed already",
                          "[bolt-1] Failed to publish requestResultFailure event to listener Example"):
                (service.output / "server.log").write_text(error + "\n" + completed)
                with patch.object(service, "data", Mock()) as data:
                    if error:
                        with self.assertRaises(RuntimeError):
                            service.close()
                    else:
                        service.close()
                    data.assert_called_once_with("drop")

    def test_success_requires_exact_rows_and_complete_result(self):
        value = {"version": 1, "truncated": False, "rows": [[100]]}
        self.assertEqual(checked_response(200, value, "two-hop-count", 0, 10), "success")
        for changes, expected in [({"rows": [[99]]}, "RESULT_MISMATCH"),
                                  ({"truncated": True}, "INVALID_VERSION_OR_TRUNCATION"),
                                  ({"version": 2}, "INVALID_VERSION_OR_TRUNCATION")]:
            self.assertEqual(checked_response(200, value | changes, "two-hop-count", 0, 10), expected)

    def test_busy_and_failure_are_not_counted_as_success(self):
        self.assertEqual(checked_response(503, {"code": "QUERY_BUSY"}, "point", 0, 10), "busy")
        self.assertEqual(checked_response(504, {"code": "QUERY_TIMEOUT"}, "point", 0, 10), "504:QUERY_TIMEOUT")

    def test_oracles_cover_end_of_rotating_seed_range(self):
        self.assertEqual(expected_rows("point", 31, 10), [[31, "person-31"]])
        self.assertEqual(expected_rows("one-hop", 31, 10), [[v] for v in range(32, 42)])
        self.assertEqual(expected_rows("five-hop", 31, 10), [[36]])
        self.assertEqual(expected_rows("variable", 31, 10), [[v] for v in range(32, 37)])
        self.assertEqual(expected_rows("shortest", 31, 10), [[5]])

    def test_metrics_filter_labels_and_keep_missing_unknown(self):
        text = 'memory{area="heap",id="old"} 2\nmemory{area="heap",id="young"} 3\nmemory{area="nonheap"} 8\n'
        self.assertEqual(metric(text, "memory", 'area="heap"'), 5)
        self.assertIsNone(metric(text, "missing"))
        self.assertEqual(percentile([20, 1, 5, 7], .95), 20)
        self.assertIsNone(percentile([], .95))

    def test_profile_reads_same_execution_and_keeps_only_safe_summary_fields(self):
        service = Service.__new__(Service)
        service.api = 1234
        responses = [(200, b'{"instanceId":"instance-a"}'),
                     (200, b'{"version":1,"truncated":false,"rows":[[0,"person-0"]]}'),
                     (200, b'{"execution":{"state":"SUCCEEDED"},"query":{"mode":"sql","sqlExecutions":1,"private":"excluded"}}')]
        with patch.object(service, "request", side_effect=responses) as request:
            result = service.profile("point", 10)
            self.assertEqual(result["sqlExecutions"], 1)
            self.assertNotIn("private", result)
            reserve, execute, summary = request.call_args_list
            self.assertEqual(reserve.args[2] + "/summary", summary.args[2])
            self.assertEqual(execute.args[4]["X-Ontograph-Execution-Instance"], "instance-a")
            self.assertEqual(execute.args[4]["X-Ontograph-Execution-Id"], reserve.args[2].rsplit("/", 1)[1])

    def test_concurrent_request_errors_fail_report(self):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps({"version": 1, "truncated": False, "rows": [[-1]]}).encode())

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            service = type("Fixture", (), {"api": server.server_port, "sample": lambda self: {}})()
            try:
                report = run_case(service, "point", 2, .1, 10)
                self.assertEqual(report["status"], "FAIL")
                self.assertGreater(report["outcomes"]["RESULT_MISMATCH"], 0)
                self.assertEqual(report["successfulRequestsPerSecond"], 0)
                # 未捕获的工作线程错误必须传回主线程，不能输出 PASS。
                with patch("doris_performance.http.client.HTTPConnection", side_effect=RuntimeError("worker failed")):
                    with self.assertRaisesRegex(RuntimeError, "worker failed"):
                        run_case(service, "point", 2, .1, 10)
            finally:
                server.shutdown()
                thread.join(timeout=3)


if __name__ == "__main__":
    unittest.main()
