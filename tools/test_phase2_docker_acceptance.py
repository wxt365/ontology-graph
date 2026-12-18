"""仅验证Docker演练的隔离和清理合同，不连接Docker或数据库。"""
import argparse
import contextlib
import io
import ipaddress
import os
from pathlib import Path
import socket
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from phase2_docker_acceptance import Lab, main, node_peers, re_credentials
from phase2_docker_faults import AdditionalFaults
from phase2_docker_entry import EntryFailover, ENTRY_HEADER, relay_configuration


class DockerLabTest(unittest.TestCase):
    def lab(self, root):
        args = argparse.Namespace(output=root / "run", jar=root / "application.jar")
        with patch.dict(os.environ, {"JAVA_HOME": "/test/jdk"}), patch('phase2_docker_acceptance.port', return_value=12345):
            return Lab(args)

    def test_environment_stays_private_and_rejects_multiline_without_writing(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            path = lab.environment("fixture", {"PASSWORD": "fixture-secret"})
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(lab.private.stat().st_mode & 0o777, 0o700)
            with self.assertRaises(ValueError):
                lab.environment("bad", {"PASSWORD": "one\ntwo"})
            self.assertFalse((lab.private / "bad.env").exists())

    def test_capacity_profile_only_changes_query_node_resources(self):
        for scenario, slots, pool in [('sf1-capacity', 8, 8), ('sf1-capacity', 16, 16), ('baseline', 8, 8)]:
            with self.subTest(scenario=scenario, slots=slots), tempfile.TemporaryDirectory() as folder:
                lab = self.lab(Path(folder))
                lab.args.scenario = scenario
                lab.args.capacity_query_slots = slots
                lab.args.capacity_business_pool_size = pool
                lab.args.container_doris_url = 'jdbc:mysql://fixture/{database}'
                lab.env.update(GRAPH_USER='fixture', GRAPH_PASSWORD='fixture')
                lab.pg, lab.pg_password = 'fixture-meta', 'fixture'
                lab.config, lab.image = Path(folder) / 'config', 'fixture-image'
                lab.run_container = Mock()
                lab.start_node('a', expect_ready=False)
                values = dict(line.split('=', 1) for line in (lab.private / 'a.env').read_text().splitlines())
                options = values['JAVA_TOOL_OPTIONS']
                if scenario == 'sf1-capacity':
                    self.assertIn('-Dgraph.max-concurrent-queries=' + str(slots), options)
                    self.assertIn('-Dspring.datasource.hikari.maximum-pool-size=' + str(pool), options)
                else:
                    self.assertEqual(options, '-Dlogging.level.root=WARN')
                self.assertNotIn('wait-timeout', options)
                self.assertNotIn('shortest-path', options)
                self.assertEqual(values['GRAPH_METADATA_JDBC_URL'],
                                 'jdbc:postgresql://fixture-meta:5432/graph_meta_test_phase2')

    def test_invalid_capacity_profile_is_rejected_before_creating_resources(self):
        base = ['phase2', '--jar', 'fixture.jar', '--output', 'fixture-output', '--java-image', 'fixture-java',
                '--haproxy-image', 'fixture-entry', '--bolt-classpath-file', 'fixture-cp',
                '--container-doris-url', 'jdbc:mysql://fixture/{database}']
        for extra in [
            ['--capacity-query-slots', '0'], ['--capacity-query-slots', '1025'],
            ['--capacity-business-pool-size', '0'], ['--capacity-business-pool-size', '1025'],
            ['--scenario', 'baseline', '--capacity-query-slots', '16'],
            ['--scenario', 'baseline', '--capacity-business-pool-size', '16'],
        ]:
            with self.subTest(extra=extra), patch('sys.argv', base + extra), \
                    patch('phase2_docker_acceptance.Lab') as create, contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as error:
                    main()
                self.assertEqual(error.exception.code, 2)
                create.assert_not_called()

    def node_lab(self, folder):
        lab = self.lab(Path(folder))
        lab.args.container_doris_url = 'jdbc:mysql://fixture/{database}'
        lab.env.update(GRAPH_USER='fixture', GRAPH_PASSWORD='fixture')
        lab.pg, lab.pg_password = 'fixture-meta', 'fixture'
        lab.config, lab.image = Path(folder) / 'config', 'fixture-image'
        return lab

    def test_late_third_node_uses_docker_port_when_preselected_port_is_occupied(self):
        with tempfile.TemporaryDirectory() as folder, socket.socket() as occupied, socket.socket() as published:
            occupied.bind(('127.0.0.1', 0))
            lab = self.node_lab(folder)
            lab.ports['c'] = occupied.getsockname()[1]
            old_url = 'http://127.0.0.1:' + str(lab.ports['c'])
            lab.env['GRAPH_PHASE2_C_URL'] = old_url
            lab.scenario = SimpleNamespace(urls={'c': old_url})

            def create(*args):
                value = args[args.index('-p') + 1]
                # 原实现会试图绑定已占用端口而失败；替身按Docker空端口语义分配。
                chosen = value.split(':')[1]
                published.bind(('127.0.0.1', int(chosen) if chosen else 0))

            lab.run_container = Mock(side_effect=create)
            lab.docker = Mock(side_effect=lambda *args: subprocess.CompletedProcess(
                args, 0, ('127.0.0.1:' + str(published.getsockname()[1]) + '\n').encode()))
            lab.start_node('c', expect_ready=False)
            actual = published.getsockname()[1]
            self.assertNotEqual(actual, occupied.getsockname()[1])
            self.assertEqual(lab.ports['c'], actual)
            self.assertEqual(lab.env['GRAPH_PHASE2_C_URL'], 'http://127.0.0.1:' + str(actual))
            self.assertEqual(lab.scenario.urls['c'], lab.env['GRAPH_PHASE2_C_URL'])
            lab.docker.assert_called_once_with('port', lab.prefix + '-c', '8080/tcp')

    def test_third_node_rejects_non_loopback_or_invalid_published_port(self):
        for value in ['0.0.0.0:12000', '127.0.0.1:0', '127.0.0.1:65536', '127.0.0.1:12000\n127.0.0.1:13000']:
            with self.subTest(value=value), tempfile.TemporaryDirectory() as folder:
                lab = self.node_lab(folder)
                lab.run_container = Mock()
                lab.docker = Mock(return_value=subprocess.CompletedProcess([], 0, value.encode()))
                with self.assertRaises(ValueError):
                    lab.start_node('c', expect_ready=False)

    def test_same_name_recovery_waits_for_authoritative_old_lease_without_writes(self):
        identity = '00000000-0000-4000-8000-000000000001'
        lab = SimpleNamespace(prefix='og-phase2-fixture', pg='og-phase2-fixture-metadata',
                              containers=['og-phase2-fixture-metadata', 'og-phase2-fixture-b'], record=Mock())
        lab.docker = Mock(side_effect=[subprocess.CompletedProcess([], 0, b'false\n'),
                                      subprocess.CompletedProcess([], 0, b'f\n'),
                                      subprocess.CompletedProcess([], 0, b't\n')])
        def wait(callback, seconds):
            self.assertEqual(seconds, 25)
            self.assertFalse(callback())
            self.assertTrue(callback())
        lab.wait = wait
        AdditionalFaults(lab).wait_old_lease('b', identity)
        self.assertEqual(lab.docker.call_count, 3)
        for call in lab.docker.call_args_list[1:]:
            self.assertEqual(call.args[:3], ('exec', lab.pg, 'psql'))
            self.assertTrue(call.args[-1].startswith('SELECT '))
            self.assertIn(identity, call.args[-1])
            self.assertNotIn('UPDATE', call.args[-1])
        self.assertEqual(lab.record.call_args.args[0], 'old-node-lease-expired')

    def test_peer_routes_stay_in_owned_subnet_without_resolving_offline_names(self):
        subnet = ipaddress.ip_network('172.29.99.0/24')
        with patch('socket.getaddrinfo', side_effect=AssertionError('离线节点不能依赖外部DNS')):
            values = node_peers(subnet)
        self.assertEqual(set(values), {'node-a', 'node-b', 'node-c'})
        self.assertEqual(values['node-b'], 'http://172.29.99.11:8080')
        for value in values.values():
            host = value.removeprefix('http://').removesuffix(':8080')
            self.assertIn(ipaddress.ip_address(host), subnet)

    def test_same_name_recovery_rejects_running_or_unowned_nodes(self):
        identity = '00000000-0000-4000-8000-000000000001'
        lab = SimpleNamespace(prefix='og-phase2-fixture', pg='postgres15', containers=[],
                              docker=Mock(), wait=Mock(), record=Mock())
        for owner, value in [('x', identity), ('b', "'invalid") , ('b', identity)]:
            with self.subTest(owner=owner, value=value), self.assertRaises(ValueError):
                AdditionalFaults(lab).wait_old_lease(owner, value)
        lab.docker.assert_not_called()
        lab.pg = 'og-phase2-fixture-metadata'
        lab.containers = [lab.pg, 'og-phase2-fixture-b']
        lab.docker.return_value = subprocess.CompletedProcess([], 0, b'true\n')
        with self.assertRaises(ValueError):
            AdditionalFaults(lab).wait_old_lease('b', identity)
        lab.wait.assert_not_called()

    def test_container_ownership_is_registered_only_after_successful_create(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.network = lab.prefix
            lab.subnet = ipaddress.ip_network('172.29.99.0/24')
            lab.docker = Mock(side_effect=RuntimeError('create-failed'))
            name = lab.prefix + '-a'
            with self.assertRaises(RuntimeError):
                lab.run_container(name, 'fixture-image', 10)
            self.assertEqual(lab.containers, [])
            lab.docker = Mock()
            lab.run_container(name, 'fixture-image', 10)
            self.assertEqual(lab.containers, [name])
            args = lab.docker.call_args_list[0].args
            self.assertIn('ontograph.phase2.run=' + lab.run_id, args)
            self.assertNotIn('fixture-secret', str(args))
            self.assertEqual(lab.docker.call_args_list[1].args, ('start', name))

    def test_cleanup_continues_after_log_and_container_errors_and_keeps_owned_db_cleanup(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.network = lab.prefix
            lab.containers = [lab.prefix + '-a', lab.prefix + '-b']
            lab.owner_marker.write_text(lab.database)
            actions = []

            def docker(*args, **kwargs):
                actions.append(args)
                if args[0] == 'logs':
                    raise OSError('fixture-log-error')
                if args[0] == 'rm' and args[-1].endswith('-b'):
                    raise subprocess.TimeoutExpired('docker', 1)
                return subprocess.CompletedProcess(args, 0, b'', b'')

            lab.docker = docker
            lab.fixture = Mock()
            lab.cleanup()
            self.assertEqual([args[-1] for args in actions if args[0] == 'rm'], list(reversed(lab.containers)))
            self.assertIn(('network', 'rm', lab.network), actions)
            lab.fixture.assert_called_once_with('drop')
            self.assertEqual(lab.report['status'], 'FAILED_CLEANUP')
            self.assertNotIn('fixture-log-error', (lab.output / 'report.json').read_text())

    def test_cleanup_without_ownership_never_deletes_doris_database(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.docker = Mock()
            lab.fixture = Mock()
            lab.cleanup()
            lab.fixture.assert_not_called()
            lab.docker.assert_not_called()
            self.assertEqual(lab.report['cleanup'], 'PASSED')

    def test_container_url_rejects_credentials_and_control_characters(self):
        self.assertFalse(re_credentials('jdbc:mysql://host.docker.internal:19030/{database}?useSSL=false'))
        for value in ('jdbc:mysql://root:secret@localhost/{database}', 'jdbc:mysql://localhost/{database}?user=root',
                      'jdbc:mysql://localhost/{database}?password=secret', 'jdbc:mysql://host/{database}\n'):
            with self.subTest(value=value):
                self.assertTrue(re_credentials(value))

    def test_metadata_probe_requires_real_tcp_connection_and_target_database_query(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.pg = lab.prefix + '-metadata'
            lab.docker = Mock(side_effect=[subprocess.CompletedProcess([], 2), subprocess.CompletedProcess([], 0)])
            self.assertFalse(lab.metadata_ready())
            self.assertTrue(lab.metadata_ready())
            args = lab.docker.call_args.args
            self.assertEqual(args[args.index('-h') + 1], '127.0.0.1')
            self.assertEqual(args[args.index('-d') + 1], 'graph_meta_test_phase2')
            self.assertEqual(args[-1], 'SELECT 1')

    def test_backend_convergence_requires_all_http_and_bolt_lanes(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            rows = [dict(pxname=name, svname='node-a', status='DOWN') for name in
                    ('graph_http_nodes', 'graph_control_nodes', 'graph_accepted_nodes', 'graph_bolt_nodes')]
            lab.stats = Mock(return_value=rows[:-1])
            self.assertFalse(lab.backend_state('a', False))
            lab.stats.return_value = rows
            self.assertTrue(lab.backend_state('a', False))
            rows[-1]['status'] = 'UP'
            self.assertFalse(lab.backend_state('a', False))
            self.assertFalse(lab.backend_state('a', True))
            lab.stats.return_value = [dict(row, status='UP') for row in rows]
            self.assertTrue(lab.backend_state('a', True))

    def test_entry_relay_uses_distinct_primary_backup_and_disables_replay(self):
        config = relay_configuration('172.29.99.3', '172.29.99.5')
        self.assertIn('retries 0', config)
        self.assertIn('no option redispatch', config)
        self.assertIn('server backup 172.29.99.5:8080 check port 8080 backup', config)
        self.assertIn('server backup 172.29.99.5:7687 check port 8080 backup', config)
        self.assertNotIn('shutdown-sessions', config)
        self.assertNotIn('admin', config)
        for bad in ('not-an-ip', '172.29.99.3\nserver other 1.1.1.1:80', '172.29.99.5'):
            with self.assertRaises(ValueError):
                relay_configuration(bad, '172.29.99.5')

    def test_entry_convergence_requires_both_protocols_and_healthy_backup(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            entry = EntryFailover(lab)
            entry.ports = dict(stats=12345)
            rows = [dict(pxname=backend, svname=server, status=status) for backend in
                    ('entries_http', 'entries_bolt') for server, status in (('primary', 'DOWN'), ('backup', 'UP'))]
            lab.stats = Mock(return_value=rows)
            self.assertTrue(entry.relay_state(False))
            self.assertFalse(entry.relay_state(True))
            lab.stats.return_value = rows[:-1]
            self.assertFalse(entry.relay_state(False))
            lab.stats.return_value = [dict(row, status='DOWN') for row in rows]
            self.assertFalse(entry.relay_state(False))

    def test_entry_provenance_requires_unique_http_frontend(self):
        with tempfile.TemporaryDirectory() as folder:
            entry = EntryFailover(self.lab(Path(folder)))
            source = 'frontend graph_http\n    mode http\n    bind 0.0.0.0:8080\n'
            result = entry.entry_configuration(source)
            self.assertEqual(result.count(ENTRY_HEADER + ' primary'), 1)
            for invalid in ('', source + source):
                with self.assertRaises(ValueError):
                    entry.entry_configuration(invalid)

    def test_old_http_response_is_unconfirmed_only_for_transport_failure(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.scenario = Mock()
            entry = EntryFailover(lab)
            lab.scenario.execute.side_effect = ConnectionResetError('fixture-private-message')
            result = entry.old_http_request('route-fixture', '/graphs/route-fixture/query', 'id')
            self.assertEqual(result, dict(outcome='transport-error', exception='ConnectionResetError'))
            lab.scenario.execute.assert_called_once()
            self.assertNotIn('private', str(result))
            lab.scenario.execute.side_effect = AssertionError('unexpected-application-response')
            with self.assertRaises(AssertionError):
                entry.old_http_request('route-fixture', '/graphs/route-fixture/query', 'id')

    def test_metadata_proxy_only_changes_a_link_and_is_created_once(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.pg = lab.prefix + '-metadata'
            lab.subnet = ipaddress.ip_network('172.29.99.0/24')
            lab.args.haproxy_image = 'fixture-haproxy'
            lab.run_container = Mock()
            faults = AdditionalFaults(lab)
            self.assertEqual(faults.metadata_host('b'), lab.pg)
            lab.run_container.assert_not_called()
            selected = faults.metadata_host('a')
            self.assertNotEqual(selected, lab.pg)
            self.assertEqual(faults.metadata_host('a'), selected)
            self.assertEqual(faults.metadata_host('c'), lab.pg)
            lab.run_container.assert_called_once()
            self.assertIn('172.29.99.2:5432', (lab.output / 'metadata-link.cfg').read_text())

    def test_bolt_owner_requires_exactly_one_connection_and_known_node(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            faults = AdditionalFaults(lab)
            row = dict(pxname='graph_bolt_nodes', svname='node-b', scur='1')
            lab.stats = Mock(return_value=[row])
            self.assertEqual(faults.bolt_owner(), 'b')
            for invalid in ([], [row, dict(row, svname='node-c')], [dict(row, scur='2')],
                            [dict(row, svname='untrusted-node')]):
                lab.stats.return_value = invalid
                with self.assertRaises(AssertionError):
                    faults.bolt_owner()

    def test_metadata_partition_reconnects_only_owned_proxy_after_failed_observation(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            lab.network = lab.prefix
            lab.subnet = ipaddress.ip_network('172.29.99.0/24')
            lab.scenario = Mock()
            lab.scenario.base.return_value = '/workbench/api/graphs/route-fixture'
            lab.scenario.request.return_value = dict(instanceId='fixture-instance')
            lab.scenario.reserve.return_value = ('fixture-execution', {})
            lab.docker = Mock()
            lab.wait = Mock(side_effect=RuntimeError('observation-failed'))
            faults = AdditionalFaults(lab)
            faults.proxy = lab.prefix + '-metadata-link'
            with self.assertRaises(RuntimeError):
                faults.metadata_partition(dict(graph='route-fixture'))
            self.assertEqual(lab.docker.call_args_list[0].args,
                             ('network', 'disconnect', lab.network, faults.proxy))
            self.assertEqual(lab.docker.call_args_list[-1].args,
                             ('network', 'connect', '--ip', '172.29.99.4', lab.network, faults.proxy))

    def test_fault_metrics_reject_missing_or_ambiguous_sequences(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            faults = AdditionalFaults(lab)
            lab.docker = Mock(return_value=subprocess.CompletedProcess([], 0, b'200\nexample 1.0\n'))
            self.assertEqual(faults.metrics('a', {'example'}), {'example': 1.0})
            for body in (b'200\n', b'200\nexample 1.0\nexample{label="other"} 2.0\n'):
                lab.docker.return_value.stdout = body
                with self.assertRaises(AssertionError):
                    faults.metrics('a', {'example'})

    def test_resource_check_requires_all_metrics_and_zero_values_on_each_node(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = self.lab(Path(folder))
            names = ('ontograph_query_inflight', 'ontograph_doris_statements_active',
                     'ontograph_doris_cancellations_active', 'hikaricp_connections_active',
                     'hikaricp_connections_pending', 'ontograph_bolt_connections_active',
                     'ontograph_bolt_connections_unauthenticated', 'ontograph_bolt_results_reserved',
                     'ontograph_bolt_results_buffered', 'ontograph_bolt_rows_buffered')
            valid = '\n'.join(name + ' 0.0' for name in names)
            results = ['200\n' + valid, '200\n' + valid.replace('ontograph_query_inflight 0.0',
                                                             'ontograph_query_inflight 1.0'),
                       '200\nontograph_query_inflight 0.0', '200\n' + valid]
            lab.docker = Mock(side_effect=[subprocess.CompletedProcess([], 0, value.encode(), b'') for value in results])
            calls = []

            def wait(callback, seconds):
                result = callback()
                calls.append(result)
                # 有限反例观察；单测不实际等待。
                if len(calls) == 2:
                    calls.append(callback())
                    self.assertTrue(callback())
                else:
                    self.assertTrue(result)

            lab.wait = wait
            # A完整零值，B活跃与缺失指标均不能成功；C仍须检查。
            lab.docker.side_effect = [subprocess.CompletedProcess([], 0, value.encode(), b'')
                                      for value in results + ['200\n' + valid]]
            lab.resource_check()
            self.assertEqual(calls, [True, False, False, True])
            self.assertEqual(lab.report['events'][-1]['name'], 'resources-released')


if __name__ == '__main__':
    unittest.main()
