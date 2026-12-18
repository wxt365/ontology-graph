"""验证容量证据门槛及认证链路，不使用真实Doris。"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.client
import json
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from ldbc_acceptance import execute
from phase2_docker_capacity import (EntryService, Sf1Capacity, doris_pool_budget,
                                   require_correct_complete, require_window, validate_stream_url)
from phase2_docker_acceptance import Lab


class Sf1CapacityTest(unittest.TestCase):
    def test_pool_budget_keeps_health_separate_and_missing_unknown(self):
        business = 'hikaricp_connections_max{pool="ontograph-doris"} 8.0\n'
        health = 'hikaricp_connections_max{pool="ontograph-doris-health"} 1.0\n'
        metadata = 'hikaricp_connections_max{pool="ontograph-metadata"} 8.0\n'
        self.assertEqual(doris_pool_budget(business + health + metadata), dict(business=8, health=1, total=9))
        self.assertEqual(doris_pool_budget(business), dict(business=8, health=None, total=None))
        for invalid in ['', health, business + business, business + health.replace('1.0', 'NaN'),
                        business + health.replace('1.0', '0.5')]:
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                doris_pool_budget(invalid)

    def test_selected_topologies_do_not_silently_add_single_or_claim_full_matrix(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = Mock()
            lab.args = SimpleNamespace(capacity_topologies=['three', 'n-minus-one'], clients=16, seconds=60,
                                       ldbc_data=Path(directory), ldbc_reference=Path(directory))
            lab.output = Path(directory)
            lab.report = {}
            lab.prefix = 'og-phase2-fixture'
            capacity = Sf1Capacity(lab)
            capacity.install = Mock()
            capacity.window = Mock()
            cases = [{'operation': name} for name in ['IS1', 'IS3', 'IS5', 'IC8', 'IC13'] + ['IC13'] * 23]
            with patch('phase2_docker_capacity.prepare', return_value={'tables': {'snb_person': {'rows': 9892}}}), \
                    patch('phase2_docker_capacity.build_cases', return_value=cases):
                capacity.execute()
            self.assertFalse(lab.report['fullTopologyMatrix'])
            self.assertEqual(capacity.window.call_args_list[0].args, ('three', ('a', 'b', 'c')))
            self.assertEqual(capacity.window.call_args_list[1].args, ('n-minus-one', ('b', 'c')))
            self.assertEqual(capacity.window.call_count, 2)
            self.assertFalse(lab.report['productionCapacityAccepted'])
            self.assertEqual(lab.report['workload']['querySlotsPerNode'], 8)
            self.assertEqual(lab.report['workload']['poolSizePerNode'], 8)
            self.assertFalse(any(call.args[:1] == ('stop',) for call in lab.docker.call_args_list))

            lab.args.capacity_query_slots = 16
            lab.args.capacity_business_pool_size = 16
            with patch('phase2_docker_capacity.prepare', return_value={'tables': {'snb_person': {'rows': 9892}}}), \
                    patch('phase2_docker_capacity.build_cases', return_value=cases):
                capacity.execute()
            self.assertEqual(lab.report['workload']['querySlotsPerNode'], 16)
            self.assertEqual(lab.report['workload']['poolSizePerNode'], 16)
            self.assertIn('not a measured concurrency peak', lab.report['workload']['querySlotsEvidence'])

    def test_actual_pool_must_match_profile_before_accepting_budget(self):
        lab = Mock()
        lab.prefix = 'og-phase2-fixture'
        lab.args = SimpleNamespace(capacity_business_pool_size=16)
        metrics = 'hikaricp_connections_max{pool="ontograph-doris"} 8.0\n'
        health = 'hikaricp_connections_max{pool="ontograph-doris-health"} 1.0\n'
        lab.docker.return_value = subprocess.CompletedProcess([], 0, ('200\n' + metrics + health).encode())
        capacity = Sf1Capacity(lab)
        with self.assertRaises(AssertionError):
            capacity.pool_budgets(('a',))
        lab.docker.return_value.stdout = ('200\n' + metrics.replace('8.0', '16.0') + health).encode()
        self.assertEqual(capacity.pool_budgets(('a',)), {'a': dict(business=16, health=1, total=17)})

    def test_observation_timeout_is_recorded_once_and_does_not_become_zero(self):
        service = EntryService.__new__(EntryService)
        service.lab = Mock()
        service.lab.stats.side_effect = TimeoutError('private-detail')
        result = service.sample()
        self.assertIsNone(result['entry'])
        self.assertEqual(result['entrySamplingError'], 'TimeoutError')
        self.assertNotIn('private-detail', str(result))
        service.lab.stats.assert_called_once_with()

    def test_command_failure_keeps_private_stderr_without_leaking_it_to_exception(self):
        with tempfile.TemporaryDirectory() as directory:
            with patch.dict(os.environ, JAVA_HOME='/fixture/jdk'), patch('phase2_docker_acceptance.port', return_value=12345):
                lab = Lab(argparse.Namespace(output=Path(directory) / 'run'))
            with patch('phase2_docker_acceptance.subprocess.run', return_value=subprocess.CompletedProcess(
                    [], 1, b'output', b'private-detail')):
                with self.assertRaises(RuntimeError) as failure:
                    lab.command(['docker', 'start', lab.prefix + '-b'])
            self.assertNotIn('private-detail', str(failure.exception))
            evidence, = lab.private.glob('command-failure-*.log')
            self.assertIn(b'private-detail', evidence.read_bytes())
            self.assertEqual(evidence.stat().st_mode & 0o777, 0o600)

    def test_stream_url_rejects_credentials_redirect_paths_and_fragments(self):
        for value in ("", "ftp://localhost", "http://user:secret@localhost", "http://localhost/api",
                      "http://localhost/?x=1", "http://localhost/#private", "http://localhost:99999"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                validate_stream_url(value)
        self.assertEqual(validate_stream_url("http://127.0.0.1:18040").port, 18040)

    def test_incomplete_or_incorrect_window_never_qualifies(self):
        result = dict(status="PASS", durationComplete=True, sampleLimitReached=False,
                      operationCoverageComplete=True, failedRequests=0, busyWithinLimit=True)
        require_window(result)
        for key, value in dict(status="FAIL", durationComplete=False, sampleLimitReached=True,
                               operationCoverageComplete=False, failedRequests=1, busyWithinLimit=False).items():
            with self.subTest(key=key), self.assertRaises(AssertionError):
                require_window(result | {key: value})

    def test_saturation_keeps_failed_verdict_but_does_not_hide_other_topologies(self):
        result = dict(status='FAIL', durationComplete=True, sampleLimitReached=False,
                      operationCoverageComplete=True, failedRequests=0, busyWithinLimit=False)
        require_correct_complete(result)
        with self.assertRaises(AssertionError):
            require_window(result)
        for key, value in dict(durationComplete=False, operationCoverageComplete=False, failedRequests=1).items():
            with self.subTest(key=key), self.assertRaises(AssertionError):
                require_correct_complete(result | {key: value})

    def test_keepalive_execute_sends_auth_and_never_retries_rejection(self):
        observed = []
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers['Content-Length']))
                observed.append((self.path, self.headers.get('Authorization')))
                status = 200 if self.headers.get('Authorization') == 'Basic fixture' else 401
                self.send_response(status)
                self.end_headers()
                self.wfile.write(json.dumps(dict(version=1, columns=['n'], rows=[[1]], truncated=False)).encode())
            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        case = dict(id='auth', operation='IS1', group='fixture', columns=['n'], rows=[[1]],
                    cypher='RETURN 1 AS n', parameters={})
        connection = http.client.HTTPConnection('127.0.0.1', server.server_port)
        try:
            service = SimpleNamespace(request_headers={'Authorization': 'Basic fixture'})
            execute(service, case, connection=connection)
            service.request_headers = {}
            with self.assertRaises(AssertionError):
                execute(service, case, connection=connection)
            self.assertEqual(observed, [('/graphs/snb/query', 'Basic fixture'), ('/graphs/snb/query', None)])
        finally:
            connection.close()
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == '__main__':
    unittest.main()
