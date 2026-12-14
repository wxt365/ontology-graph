"""核对采样统计口径；不访问数据库或启动真实压测。"""
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
from phase2_capacity_probe import summarize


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
                self.wfile.write(json.dumps({"code": "REDIRECT", "version": 7, "rows": [["private-value"]]}).encode())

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


if __name__ == "__main__":
    unittest.main()
