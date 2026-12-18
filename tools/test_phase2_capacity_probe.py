"""核对采样统计口径；不访问数据库或启动真实压测。"""
import unittest
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
from phase2_capacity_probe import summarize, check_response, decode_json, sampling_assessment


class CapacityReportTest(unittest.TestCase):
    def test_later_failure_invalidates_earlier_success_streak(self):
        samples = [{"finishedAt": at, "elapsedMs": elapsed, "status": status, "code": code} for at, elapsed, status, code in [
            (1, 8, 200, "OK"), (2, 500, 503, "CLUSTER_NOT_ACCEPTING"),
            (3, 10, 200, "OK"), (4, 11, 200, "OK"), (5, 1000, 0, "UNKNOWN"),
            (6, 12, 200, "OK"), (7, 13, 200, "OK"), (8, 14, 200, "OK"),
        ]]
        report = summarize(list(reversed(samples)), 10, 2, 2)
        self.assertEqual(report["recovery"]["lastFailureAt"], 5)
        self.assertEqual(report["recovery"]["firstSustainedSuccessAt"], 6)
        self.assertEqual(report["recovery"]["lastFailureToSustainedSuccessSeconds"], 1)
        self.assertEqual(report["p95SuccessMs"], 14)
        self.assertEqual(report["p95AllMs"], 1000)
        self.assertEqual(report["successfulRequestsPerSecond"], .6)

    def test_insufficient_samples_do_not_claim_recovery(self):
        report = summarize([{"finishedAt": 4, "elapsedMs": 1, "status": 200, "code": "OK"}], 2, 3, 2)
        self.assertIsNone(report["recovery"]["firstSustainedSuccessAt"])
        self.assertIsNone(report["recovery"]["lastFailureToSustainedSuccessSeconds"])

    def test_empty_or_unmarked_run_keeps_unknown_metrics(self):
        report = summarize([], 2, 3)
        self.assertIsNone(report["p95SuccessMs"])
        self.assertIsNone(report["recovery"]["eventObservedAt"])
        self.assertEqual(report["successfulRequestsPerSecond"], 0)

    def test_result_requires_complete_shape_and_preserves_exact_numbers(self):
        expected = decode_json('{"version":9007199254740993,"columns":["value"],'
                               '"rows":[[12345678901234567890.1234]],"truncated":false}')
        self.assertEqual(expected["rows"][0][0], Decimal('12345678901234567890.1234'))
        self.assertTrue(check_response(expected, expected))
        for value in ({}, {"version": 1}, dict(expected, truncated=True), dict(expected, version=True),
                      dict(expected, columns=[1]), dict(expected, rows=[[1, 2]])):
            with self.subTest(value=value), self.assertRaises(ValueError):
                check_response(value, expected)
        self.assertFalse(check_response(dict(expected, version=1), expected))
        self.assertFalse(check_response(dict(expected, rows=[[Decimal('12345678901234567890.1235')]]), expected))
        scalar = dict(expected, rows=[[1]])
        self.assertFalse(check_response(dict(scalar, rows=[[True]]), scalar))
        self.assertFalse(check_response(dict(scalar, rows=[["1"]]), scalar))
        for invalid in ('{"version":1,"version":2}', '{"value":NaN}', '{"value":Infinity}'):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                decode_json(invalid)

    def test_assessment_rejects_early_sample_cap_even_if_last_slow_request_ends_after_deadline(self):
        sample = {"finishedAt": 70, "elapsedMs": 70000, "status": 200, "code": "OK"}
        report = summarize([sample], 70, 1)
        assessment = sampling_assessment(report, 30, .01, True, True)
        self.assertFalse(assessment["eligibleForCapacityReview"])
        self.assertIn("SAMPLING_WINDOW_INCOMPLETE", assessment["reasons"])
        self.assertFalse(assessment["capacityAccepted"])

    def test_assessment_requires_oracle_correct_results_and_requested_fault_event(self):
        sample = {"finishedAt": 1, "elapsedMs": 1, "status": 200, "code": "OK"}
        report = summarize([sample], 30, 1)
        assessment = sampling_assessment(report, 30, 30, False, False, True)
        self.assertEqual(assessment["reasons"], ["EXPECTED_RESULT_NOT_CONFIGURED", "FAULT_EVENT_NOT_OBSERVED"])
        report = summarize([sample, dict(sample, status=0, code="RESULT_MISMATCH")], 30, 1, .5)
        self.assertIn("UNEXPECTED_QUERY_FAILURES", sampling_assessment(report, 30, 30, False, True)["reasons"])
        empty = sampling_assessment(summarize([], 30, 1), 30, 30, False, True)
        self.assertIn("NO_SUCCESSFUL_QUERIES", empty["reasons"])

    def test_complete_sampling_exposes_busy_and_p99_without_accepting_capacity(self):
        samples = [{"finishedAt": index, "elapsedMs": index, "status": 200, "code": "OK"}
                   for index in range(1, 100)]
        samples.append({"finishedAt": 100, "elapsedMs": 200, "status": 503, "code": "QUERY_BUSY"})
        report = summarize(samples, 30, 1)
        self.assertEqual(report["queryBusyFraction"], .01)
        self.assertEqual(report["p99SuccessMs"], 99)
        self.assertEqual(report["p99AllMs"], 99)
        assessment = sampling_assessment(report, 30, 30, False, True)
        self.assertTrue(assessment["eligibleForCapacityReview"])
        self.assertFalse(assessment["capacityAccepted"])

    def test_runtime_classifies_redirect_without_replay_and_collects_only_metrics(self):
        seen = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                seen.append(self.path)
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                status = 302 if len(seen) == 1 else 200
                self.send_response(status)
                if status == 302:
                    self.send_header("Location", "/must-not-follow")
                self.end_headers()
                self.wfile.write(json.dumps({"code": "REDIRECT", "version": 7, "columns": ["name"],
                                            "rows": [["private-value"]], "truncated": False}).encode())

            def do_GET(self):
                assert self.path == "/actuator/prometheus"
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'hikaricp_connections_active{pool="ontograph-doris"} 2.0\n')

        with tempfile.TemporaryDirectory(prefix="ontograph-probe-test-") as directory:
            root = Path(directory)
            request, output = root / "request.json", root / "report.json"
            request.write_text('{"cypher":"MATCH (n) RETURN n","parameters":{}}')
            with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                origin = "http://127.0.0.1:" + str(server.server_port)
                env = os.environ.copy()
                env.update(GRAPH_PHASE2_DISPOSABLE="true", GRAPH_PHASE2_ENTRY_URL=origin,
                           GRAPH_PHASE2_HTTP_USER="fixture", GRAPH_PHASE2_HTTP_PASSWORD="fixture-secret",
                           GRAPH_PHASE2_MANAGEMENT_URLS=origin)
                try:
                    subprocess.run([sys.executable, str(Path(__file__).with_name("phase2_capacity_probe.py")),
                                    "--label", "fixture", "--graph", "fixture", "--request", str(request),
                                    "--output", str(output), "--seconds", "1", "--samples", "4", "--concurrency", "1"],
                                   env=env, capture_output=True, check=True, timeout=15)
                finally:
                    server.shutdown()
                    thread.join(timeout=2)
            report = json.loads(output.read_text())
            self.assertEqual(seen, ["/graphs/fixture/query"] * 4)
            self.assertEqual(report["successes"], 3)
            self.assertEqual(report["errorCategories"], {"302:REDIRECT": 1})
            self.assertEqual(report["observedDorisConnectionPeaks"], {"0": 2.0})
            self.assertNotIn("private-value", output.read_text())
            self.assertNotIn("fixture-secret", output.read_text())
            self.assertTrue(report["sampleLimitReached"])
            self.assertFalse(report["samplingAssessment"]["eligibleForCapacityReview"])

    def test_runtime_strict_mode_checks_oracle_and_writes_failed_report_without_retry(self):
        seen = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                seen.append(self.path)
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"version":1,"columns":["total"],"rows":[[2]],"truncated":false}')

        with tempfile.TemporaryDirectory(prefix="ontograph-probe-oracle-") as directory:
            root = Path(directory)
            request, expected, output = root / "request.json", root / "expected.json", root / "output.json"
            request.write_text('{"cypher":"MATCH (n) RETURN count(n)","parameters":{}}')
            expected.write_text('{"version":1,"columns":["total"],"rows":[[1]],"truncated":false}')
            with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                env = os.environ.copy()
                env.update(GRAPH_PHASE2_DISPOSABLE="true", GRAPH_PHASE2_ENTRY_URL="http://127.0.0.1:" + str(server.server_port),
                           GRAPH_PHASE2_HTTP_USER="fixture", GRAPH_PHASE2_HTTP_PASSWORD="secret",
                           GRAPH_PHASE2_MANAGEMENT_URLS="")
                try:
                    result = subprocess.run([sys.executable, str(Path(__file__).with_name("phase2_capacity_probe.py")),
                                             "--label", "strict-fixture", "--graph", "fixture", "--request", str(request),
                                             "--expected-result", str(expected), "--require-complete", "--output", str(output),
                                             "--seconds", "1", "--samples", "2", "--concurrency", "1"],
                                            env=env, capture_output=True, timeout=15)
                finally:
                    server.shutdown()
                    thread.join(timeout=2)
            self.assertEqual(result.returncode, 1)
            report = json.loads(output.read_text())
            self.assertEqual(seen, ["/graphs/fixture/query"] * 2)
            self.assertEqual(report["successes"], 0)
            self.assertEqual(report["errorCategories"], {"0:RESULT_MISMATCH": 2})
            self.assertEqual(len(report["expectedResultSha256"]), 64)
            self.assertFalse(report["samplingAssessment"]["capacityAccepted"])

    def test_runtime_complete_correct_window_is_reviewable_but_not_capacity_pass(self):
        seen = []
        result_body = b'{"version":1,"columns":["total"],"rows":[[4]],"truncated":false}'

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                seen.append(self.path)
                self.rfile.read(int(self.headers.get("Content-Length", "0")))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(result_body)

        with tempfile.TemporaryDirectory(prefix="ontograph-probe-complete-") as directory:
            root = Path(directory)
            request, expected, output = root / "request.json", root / "expected.json", root / "output.json"
            request.write_text('{"cypher":"MATCH (n) RETURN count(n) AS total","parameters":{}}')
            expected.write_bytes(result_body)
            with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                env = os.environ.copy()
                env.update(GRAPH_PHASE2_DISPOSABLE="true", GRAPH_PHASE2_ENTRY_URL="http://127.0.0.1:" + str(server.server_port),
                           GRAPH_PHASE2_HTTP_USER="fixture", GRAPH_PHASE2_HTTP_PASSWORD="secret",
                           GRAPH_PHASE2_MANAGEMENT_URLS="")
                try:
                    result = subprocess.run([sys.executable, str(Path(__file__).with_name("phase2_capacity_probe.py")),
                                             "--label", "complete-fixture", "--graph", "fixture", "--request", str(request),
                                             "--expected-result", str(expected), "--require-complete", "--output", str(output),
                                             "--seconds", "1", "--samples", "100000", "--concurrency", "1"],
                                            env=env, capture_output=True, timeout=15)
                finally:
                    server.shutdown()
                    thread.join(timeout=2)
            self.assertEqual(result.returncode, 0, result.stderr)
            report = json.loads(output.read_text())
            self.assertEqual(len(seen), report["attempts"])
            self.assertFalse(report["sampleLimitReached"])
            self.assertGreaterEqual(report["samplingWindowSeconds"], 1)
            self.assertTrue(report["samplingAssessment"]["eligibleForCapacityReview"])
            self.assertFalse(report["samplingAssessment"]["capacityAccepted"])


if __name__ == "__main__":
    unittest.main()
