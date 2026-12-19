import json
from pathlib import Path
import tempfile
import unittest

from wcc_export import endpoint, export_job


class WccExportTest(unittest.TestCase):
    def fixture(self):
        digest = "v1:" + "a" * 64
        return {"state": "SUCCEEDED", "resultRows": 3, "inputDigest": digest,
                "projection": {"mappingVersion": 9007199254740993}, "consistency": "MATERIALIZED_OBSERVATION"}, digest

    def test_complete_pages_are_delivered_atomically_with_large_versions_and_footer(self):
        job, digest = self.fixture()
        paths = []

        def read(path):
            paths.append(path)
            if len(paths) == 1:
                return job
            return {"columns": ["elementId", "componentId", "componentSize"], "mappingVersion": 9007199254740993,
                    "inputDigest": digest, "rows": [["a", "a", 2], ["b", "a", 2]] if len(paths) == 2 else [["c", "c", 1]],
                    "nextAfter": "next" if len(paths) == 2 else None}
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "complete.jsonl"
            self.assertEqual(3, export_job(read, "endpoint", output))
            lines = [json.loads(line) for line in output.read_text().splitlines()]
            self.assertEqual(9007199254740993, lines[0]["job"]["projection"]["mappingVersion"])
            self.assertEqual({"completed": True, "rows": 3, "inputDigest": digest}, lines[-1])
            self.assertIn("after=next", paths[-1])
            with self.assertRaises(ValueError):
                export_job(read, "endpoint", output)

    def test_missing_or_changed_pages_and_network_failure_never_create_completed_file(self):
        for problem in ("short", "digest", "network", "cursor"):
            job, digest = self.fixture()
            calls = 0

            def read(path):
                nonlocal calls
                calls += 1
                if calls == 1:
                    return job
                if problem == "network":
                    raise OSError("injected transport failure")
                return {"columns": ["elementId", "componentId", "componentSize"], "mappingVersion": 9007199254740993,
                        "inputDigest": "wrong" if problem == "digest" else digest,
                        "rows": [["a", "a", 1]], "nextAfter": "same" if problem == "cursor" else None}
            with tempfile.TemporaryDirectory() as directory:
                output = Path(directory) / "result.jsonl"
                with self.assertRaises((ValueError, OSError)):
                    export_job(read, "endpoint", output)
                self.assertFalse(output.exists())
                self.assertEqual([], list(Path(directory).iterdir()))

    def test_endpoint_rejects_credentials_arbitrary_paths_and_invalid_owner(self):
        for base in ("http://user:secret@localhost:8080", "http://localhost:8080/path", "http://localhost:8080?x=1", "file:///tmp"):
            with self.assertRaises(ValueError):
                endpoint(base, "g", "local", "00000000-0000-0000-0000-000000000001")
        self.assertTrue(endpoint("http://localhost:8080/", "g", "node-a", "00000000-0000-0000-0000-000000000001").endswith("000000000001"))
