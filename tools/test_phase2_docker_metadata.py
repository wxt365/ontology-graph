"""验证元数据库演练的证据与隔离边界；不连接真实Docker或数据库。"""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
import urllib.error

from phase2_docker_acceptance import Lab
from phase2_docker_metadata import MetadataFailover, business_manifest, sql_literal, suppress_commit_response


class MetadataFailoverTest(unittest.TestCase):
    def lab(self, directory):
        with patch.dict(os.environ, {"JAVA_HOME": "/test/jdk"}), patch('phase2_docker_acceptance.port', return_value=12345):
            return Lab(argparse.Namespace(output=Path(directory) / 'run'))

    def test_manifest_recomputes_bytes_and_rejects_false_declared_digest(self):
        payload = '{"版本":1}'.encode()
        snapshot = dict(documents=[['fixture.json', hashlib.sha256(payload).hexdigest(), payload.hex()]],
                        graphs=['fixture'], version=2, frozenToken=None)
        result = business_manifest(snapshot)
        self.assertEqual(result['documents'][0][2], len(payload))
        self.assertNotIn(payload.hex(), json.dumps(result))
        snapshot['documents'][0][1] = '0' * 64
        with self.assertRaises(AssertionError):
            business_manifest(snapshot)

    def test_sql_literal_escapes_quotes_and_rejects_non_text_and_nul(self):
        self.assertEqual(sql_literal("x'y"), "'x''y'")
        for value in (None, 1, 'x\x00y'):
            with self.assertRaises(ValueError):
                sql_literal(value)

    def test_promotion_never_proceeds_without_owned_and_confirmed_stopped_primary(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.pg = lab.prefix + '-metadata'
            failover = MetadataFailover(lab)
            failover.standby = lab.prefix + '-metadata-standby'
            lab.docker = Mock(return_value=subprocess.CompletedProcess([], 0, b'true\n'))
            failover.sql = Mock()
            with self.assertRaises(AssertionError):
                failover.promote()
            lab.docker.assert_not_called()
            lab.containers = [lab.pg, failover.standby]
            with self.assertRaises(AssertionError):
                failover.promote()
            failover.sql.assert_not_called()
            self.assertEqual(lab.docker.call_args_list[0].args, ('kill', lab.pg))

    def test_admin_rejects_any_non_fixture_control_command_without_connecting(self):
        with tempfile.TemporaryDirectory() as directory:
            failover = MetadataFailover(self.lab(directory))
            with patch('phase2_docker_metadata.socket.create_connection') as connect:
                for command in ('enable server metadata_writer/old-primary', 'shutdown sessions server unrelated/node',
                                'enable server metadata_writer/promoted\nshutdown frontend anything'):
                    with self.assertRaises(ValueError):
                        failover.admin(command)
                connect.assert_not_called()

    def test_container_start_command_is_after_image_and_cleanup_ownership_is_kept(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.network = lab.prefix
            import ipaddress
            lab.subnet = ipaddress.ip_network('172.29.99.0/24')
            lab.docker = Mock()
            name = lab.prefix + '-standby'
            lab.run_container(name, 'fixture-image', 5, '--entrypoint', '/bin/sh', command=('/run/start.sh',))
            self.assertEqual(lab.docker.call_args_list[0].args[-2:], ('fixture-image', '/run/start.sh'))
            self.assertEqual(lab.docker.call_args_list[0].args[0], 'create')
            self.assertEqual(lab.docker.call_args_list[1].args, ('start', name))
            self.assertEqual(lab.containers, [name])

    def test_start_failure_keeps_created_container_registered_for_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.network = lab.prefix
            import ipaddress
            lab.subnet = ipaddress.ip_network('172.29.99.0/24')
            lab.docker = Mock(side_effect=[Mock(), RuntimeError('start failed')])
            name = lab.prefix + '-standby'
            with self.assertRaises(RuntimeError):
                lab.run_container(name, 'fixture-image', 5)
            self.assertEqual(lab.containers, [name])
            lab.containers.clear()
            lab.docker = Mock(side_effect=RuntimeError('create failed'))
            with self.assertRaises(RuntimeError):
                lab.run_container(name, 'fixture-image', 5)
            self.assertEqual(lab.containers, [])

    def test_rebuild_rejects_unowned_or_running_primary_before_removing_data(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.pg = lab.prefix + '-metadata'
            lab.containers = [lab.pg]
            failover = MetadataFailover(lab)
            for running, owner in [(True, lab.run_id), (False, 'another-run')]:
                info = dict(State=dict(Running=running), Config=dict(Labels={'ontograph.phase2.run': owner}))
                lab.docker = Mock(return_value=Mock(stdout=json.dumps(info).encode()))
                with self.assertRaises(AssertionError):
                    failover.remove_fenced_primary()
                lab.docker.assert_called_once()
                self.assertEqual(lab.containers, [lab.pg])
            info = dict(Id='old-container', State=dict(Running=False),
                        Config=dict(Labels={'ontograph.phase2.run': lab.run_id}))
            lab.docker = Mock(side_effect=[Mock(stdout=json.dumps(info).encode()),
                                          Mock(stdout=b'original-log', stderr=b''), Mock()])
            self.assertEqual(failover.remove_fenced_primary(), 0)
            self.assertEqual(lab.docker.call_args_list[-1].args, ('rm', '-v', lab.pg))
            self.assertEqual(lab.containers, [])
            self.assertEqual((lab.private / 'metadata-old-primary-before-rebuild.log').read_bytes(), b'original-log')

    def test_rebuild_requires_owned_writable_source_before_touching_old_primary(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock()
            lab.pg = lab.prefix + '-metadata'
            failover = MetadataFailover(lab)
            failover.standby = lab.prefix + '-metadata-standby'
            failover.sql = Mock(return_value='t')
            failover.remove_fenced_primary = Mock()
            with self.assertRaises(AssertionError):
                failover.rebuild_and_failback({})
            failover.sql.assert_not_called()
            lab.containers.append(failover.standby)
            with self.assertRaises(AssertionError):
                failover.rebuild_and_failback({})
            failover.remove_fenced_primary.assert_not_called()

    def test_uncommitted_request_keeps_exact_metadata_rejection_and_never_accepts_unknown_error(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock(urls={'a': 'http://127.0.0.1:12345'}, auth='fixture-secret')
            failover = MetadataFailover(lab)
            state = dict(path='/workbench/api/graphs/fixture/publications/id', submission={})
            def error(status, code):
                return urllib.error.HTTPError('http://127.0.0.1:12345', status, '', {},
                                               io.BytesIO(json.dumps(dict(code=code)).encode()))
            response = error(503, 'STORE_UNAVAILABLE')
            with patch('phase2_docker_metadata.urllib.request.urlopen', side_effect=response) as run:
                self.assertEqual(failover.uncommitted_request(state),
                                 dict(outcome='rejected', status=503, code='STORE_UNAVAILABLE'))
                run.assert_called_once()
            self.assertTrue(response.closed)
            for status, code in ((400, 'INVALID_JSON'), (503, 'UNEXPECTED_CODE'), (409, 'CONFLICT')):
                response = error(status, code)
                with patch('phase2_docker_metadata.urllib.request.urlopen', side_effect=response):
                    with self.assertRaises(AssertionError):
                        failover.uncommitted_request(state)
                self.assertTrue(response.closed)

    def test_uncommitted_request_closes_error_response_when_body_is_invalid(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock(urls={'a': 'http://127.0.0.1:12345'}, auth='fixture-secret')
            response = urllib.error.HTTPError('http://127.0.0.1:12345', 503, '', {}, io.BytesIO(b'{'))
            with patch('phase2_docker_metadata.urllib.request.urlopen', side_effect=response) as run:
                with self.assertRaises(json.JSONDecodeError):
                    MetadataFailover(lab).uncommitted_request(dict(path='/commit', submission={}))
                run.assert_called_once()
            self.assertTrue(response.closed)

    def test_cas_revision_closes_expected_and_unexpected_error_responses(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock(urls={'a': 'http://127.0.0.1:12345'}, auth='fixture-secret')
            for status in (409, 503):
                with self.subTest(status=status):
                    response = urllib.error.HTTPError('http://127.0.0.1:12345', status, '', {}, io.BytesIO(b''))
                    with patch('phase2_docker_metadata.urllib.request.urlopen', side_effect=response) as run:
                        if status == 409:
                            self.assertEqual(MetadataFailover(lab).cas_revision('a', '/query', {}), 409)
                        else:
                            with self.assertRaises(AssertionError):
                                MetadataFailover(lab).cas_revision('a', '/query', {})
                        run.assert_called_once()
                    self.assertTrue(response.closed)

    def test_response_drop_is_real_single_forward_and_cannot_mislabel_upstream_failure(self):
        attempts = []
        current = {'status': 200}

        class Commit(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                attempts.append(self.path)
                self.rfile.read(int(self.headers['Content-Length']))
                body = b'{"version":1}'
                self.send_response(current['status'])
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with ThreadingHTTPServer(('127.0.0.1', 0), Commit) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                origin = 'http://127.0.0.1:' + str(server.server_port)
                result = suppress_commit_response(origin, 'fixture-secret', '/commit', {'expected': 1})
                self.assertIn(result['clientFailure'], ('RemoteDisconnected', 'ConnectionResetError'))
                self.assertEqual(result['forwardedRequests'], 1)
                self.assertEqual(result['upstream']['body'], {'version': 1})
                self.assertEqual(attempts, ['/commit'])
                current['status'] = 503
                with self.assertRaises(AssertionError):
                    suppress_commit_response(origin, 'fixture-secret', '/commit', {'expected': 1})
                self.assertEqual(len(attempts), 2)
            finally:
                server.shutdown()
                thread.join(timeout=5)


if __name__ == '__main__':
    unittest.main()
