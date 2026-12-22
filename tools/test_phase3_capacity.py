"""3A参考结果、完整性与协议失败反例；不连接Doris。"""
import json
from pathlib import Path
import tempfile
import threading
import time
from queue import Queue
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch

from ldbc_acceptance import LatencyHistogram, QueryBusy
from phase3_capacity import CapacityFailure, CapacityService, NORMAL_BUDGETS, bolt_value, budget_arguments, execution_seconds, load, preflight, query, require_drained, verify, warm_up
from phase3_capacity_workers import bolt_client_runtime, combine, worker
from phase3_graph_fixture import ANALYTICS, Fixture, element_id, fingerprint


class Phase3CapacityTest(unittest.TestCase):
    def test_fixture_parallel_loop_cross_label_and_isolated_counts_are_independent(self):
        fixture = Fixture(129, 2)
        values = fixture.aggregates()
        self.assertEqual(values['knows'], [[258, 128, 128]])
        self.assertEqual(values['uses'], [[129, 1, 128]])
        node = fixture.vertices['person', 0]
        row = next(row for row in values['outgoing'] if row[0] == node)
        self.assertEqual(row[1:], [133, 131])
        original = {item['id']: dict(version=1, columns=item['columns'], rows=values[item['id']], truncated=False)
                    for item in ANALYTICS.templates()}
        assembled = ANALYTICS.assemble(original)
        self.assertEqual((assembled['vertexCount'], assembled['edgeCount'], assembled['selfLoops']), (258, 387, 1))
        self.assertEqual(sum(row['totalDegree'] == 0 for row in assembled['vertices']), 2)

    def test_per_source_bfs_resolves_ties_and_input_order_with_exact_scope(self):
        fixture = Fixture(129, 1)
        fixture.edges = [('knows', 1, ('person', 0), ('person', 2)),
                         ('knows', 2, ('person', 1), ('person', 2)),
                         ('knows', 3, ('person', 2), ('artifact', 0))]
        sources = [('person', 1), ('person', 0)]
        expected_source = min(element_id(*source) for source in sources)
        rows = fixture.reachable(sources, 'OUT', ['knows'], 2)
        self.assertEqual(rows, fixture.reachable(list(reversed(sources)), 'OUT', ['knows'], 2))
        self.assertIn([element_id('person', 2), 1, expected_source], rows)
        self.assertIn([element_id('artifact', 0), 2, expected_source], rows)
        self.assertNotEqual(element_id('person', 0), element_id('artifact', 0))
        self.assertEqual(fixture.reachable([('person', 128)], 'BOTH', ['knows'], 10),
                         [[element_id('person', 128), 0, element_id('person', 128)]])

    def test_case_coverage_and_multiset_hash_preserve_types_duplicates_and_order_contract(self):
        cases = Fixture(129, 1).cases()
        self.assertEqual(len(cases), 13)
        self.assertEqual(len({case['id'] for case in cases}), 13)
        self.assertIn('reach-sources-128', {case['id'] for case in cases})
        self.assertEqual(fingerprint([[1], [2]]), fingerprint([[2], [1]]))
        self.assertNotEqual(fingerprint([[1], [1]]), fingerprint([[1]]))
        self.assertNotEqual(fingerprint([[True]]), fingerprint([[1]]))
        self.assertNotEqual(fingerprint([[1], [2]], True), fingerprint([[2], [1]], True))

    def test_invalid_scale_is_rejected_before_database_actions(self):
        for nodes, fanout in [(128, 1), (50001, 1), (129, 0), (129, 17), (True, 1)]:
            with self.subTest(nodes=nodes, fanout=fanout), self.assertRaises(ValueError):
                Fixture(nodes, fanout)

    def test_verified_rows_reject_missing_columns_truncation_and_wrong_multisets(self):
        case = dict(id='one', columns=['id'], expectedRows=2, ordered=False, expectedSha256=fingerprint([[1], [2]]))
        verify(case, ['id'], [[2], [1]])
        for columns, rows in [(['wrong'], [[1], [2]]), (['id'], [[1], [1]]), (['id'], [[1]]),
                               (['id'], None), (['id'], [[1, 2], [2]])]:
            with self.subTest(columns=columns, rows=rows), self.assertRaises(AssertionError):
                verify(case, columns, rows)

    def test_http_failure_and_busy_send_once_and_do_not_collect_summary_or_retry(self):
        case = dict(id='one', cypher='MATCH (n) RETURN n.id', parameters={}, columns=['id'],
                    expectedRows=1, ordered=False, expectedSha256=fingerprint([[1]]))
        for status, body, error in [(503, {'code': 'QUERY_BUSY'}, QueryBusy),
                                    (503, {'code': 'CLUSTER_NOT_ACCEPTING'}, AssertionError),
                                    (200, {'version': 1, 'columns': ['id'], 'rows': [[1]], 'truncated': True}, AssertionError)]:
            service = SimpleNamespace(api=1, request=Mock(return_value=(status, json.dumps(body).encode())))
            with self.subTest(status=status, body=body), self.assertRaises(error):
                query(service, case, 'rest')
            self.assertEqual(service.request.call_count, 1)

    def test_http_error_keeps_original_status_and_safe_code_before_any_auxiliary_read(self):
        case = dict(id='slow', cypher='MATCH (n) RETURN n', parameters={})
        for raw, expected in [(b'{"code":"QUERY_TIMEOUT"}', 'QUERY_TIMEOUT'), (b'<html>bad</html>', 'NON_JSON_RESPONSE')]:
            service = SimpleNamespace(api=1, request=Mock(return_value=(504, raw)))
            with self.subTest(raw=raw), self.assertRaises(CapacityFailure) as caught:
                query(service, case, 'rest')
            self.assertEqual(caught.exception.record,
                             {'case': 'slow', 'protocol': 'rest', 'httpStatus': 504, 'errorCode': expected})
            self.assertEqual(service.request.call_count, 1)
        value = CapacityFailure(case, 'rest', 502, 'contains a secret or source SQL')
        self.assertEqual(value.record['errorCode'], 'UNKNOWN')

    def test_bolt_reader_unavailable_is_not_query_admission(self):
        class DriverError(Exception):
            code = 'Neo.TransientError.General.DatabaseUnavailable'

            def __init__(self, message):
                self.message = message

        exceptions = ModuleType('neo4j.exceptions')
        exceptions.Neo4jError = DriverError
        case = dict(id='test', cypher='MATCH (n) RETURN n', parameters={})
        with patch.dict('sys.modules', {'neo4j': ModuleType('neo4j'), 'neo4j.exceptions': exceptions}):
            for message, expected in [('实例正在排空或暂不可接收新Bolt RUN', CapacityFailure),
                                      ('并发查询已达到上限，请稍后重试', QueryBusy)]:
                session = Mock()
                session.run.side_effect = DriverError(message)
                with self.assertRaises(expected):
                    query(None, case, 'bolt', session)
                session.run.assert_called_once()

    def test_bolt_node_identity_keeps_full_labels_and_properties_without_driver_numeric_id(self):
        class Node(dict):
            element_id = element_id('person', 42)
            labels = ['person']
        graph = ModuleType('neo4j.graph')
        graph.Node = Node
        with patch.dict('sys.modules', {'neo4j': ModuleType('neo4j'), 'neo4j.graph': graph}):
            self.assertEqual(bolt_value(Node(name='person-42')), dict(type='vertex', elementId=element_id('person', 42),
                             id='42', labels=['person'], properties={'name': 'person-42'}))

    def test_warmup_completes_every_case_and_protocol_even_when_one_query_exceeds_old_five_seconds(self):
        service = SimpleNamespace(bolt_driver=MagicMock(), execution_snapshot=MagicMock(
            side_effect=[dict(acquire=i * 0.003, borrow=i * 0.001) for i in range(6)]))
        cases = [{'id': 'slow'}, {'id': 'small'}]
        with patch('phase3_capacity.query', return_value=(14000, None)) as execute:
            result = warm_up(service, cases)
        self.assertEqual(execute.call_count, 4)
        for entry in result['cases']:
            self.assertAlmostEqual(entry['stagesMs']['admissionEstimate'], 2)
        self.assertEqual({(value['id'], value['protocol']) for value in result['cases']},
                         {(case['id'], protocol) for case in cases for protocol in ('rest', 'bolt')})
        self.assertEqual(result['status'], 'PASS')
        with patch('phase3_capacity.query', side_effect=AssertionError('failed')) as execute:
            with self.assertRaises(AssertionError):
                warm_up(service, cases)
            self.assertEqual(execute.call_count, 1)

    def test_execution_seconds_excludes_rejections_and_requires_all_stages(self):
        name = 'ontograph_query_stage_duration_seconds_sum'
        stages = ['acquire', 'compile', 'execute', 'normalize', 'release']
        lines = [name + '{stage="' + stage + '",outcome="success"} 2.5' for stage in stages]
        lines += [name + '{outcome="error",stage="acquire"} 100',
                  'ontograph_doris_statement_duration_seconds_sum{outcome="success"} 1.5']
        jdbc = ('borrow', 'first', 'drain')
        lines += ['ontograph_doris_jdbc_duration_seconds_sum{stage="' + key + '"} 1.0' for key in jdbc]
        expected = dict.fromkeys(stages, 2.5) | {'statement': 1.5} | dict.fromkeys(jdbc, 1.0)
        self.assertEqual(execution_seconds('\n'.join(lines)), expected)
        with self.assertRaises(AssertionError):
            execution_seconds('\n'.join(lines[1:]))

    def test_capacity_budget_arguments_preserve_original_query_limits(self):
        for key, value in NORMAL_BUDGETS.items():
            self.assertIn('--' + key + '=' + str(value), CapacityService.server_arguments)
        self.assertEqual(NORMAL_BUDGETS['graph.query.timeout-seconds'], 30)
        self.assertEqual(NORMAL_BUDGETS['graph.reachability.timeout-ms'], 5000)
        self.assertEqual(NORMAL_BUDGETS['graph.max-concurrent-queries'], 8)
        limited = budget_arguments(True)
        self.assertEqual(sum(value.startswith('--graph.query.max-result-rows=') for value in limited), 1)
        self.assertIn('--graph.query.max-result-rows=16', limited)
        self.assertNotIn('--graph.query.max-result-rows=100000', limited)
        self.assertIn('--graph.reachability.max-neighbors=32', limited)

    def test_startup_failure_cleanup_does_not_require_running_pool_shutdown_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            service = object.__new__(CapacityService)
            service.output = Path(directory)
            service.process = Mock()
            service.process.poll.return_value = 1
            service.log, service.data, service.close_clients = Mock(), Mock(), Mock()
            service.close()
            service.data.assert_called_once_with('drop')
            service.log.close.assert_called_once()
            service.process.terminate.assert_not_called()

    def test_drained_requires_statement_and_cancellation_zero_not_missing_metrics(self):
        service = SimpleNamespace(protocols=('rest',))
        sample = dict(queryInflight=0, poolActive=0, poolPending=0, dorisStatements=0, dorisCancellations=0,
                      analysisActive=0, analysisJobs=0, analysisQueued=0)
        require_drained(service, sample)
        for name in ('dorisStatements', 'dorisCancellations', 'analysisActive', 'analysisJobs', 'analysisQueued'):
            with self.subTest(name=name), self.assertRaises(AssertionError):
                require_drained(service, sample | {name: 1})
            missing = sample.copy()
            missing.pop(name)
            with self.assertRaises(AssertionError):
                require_drained(service, missing)

    def test_unowned_database_cleanup_is_skipped(self):
        with tempfile.TemporaryDirectory() as directory:
            service = object.__new__(CapacityService)
            service.output = Path(directory)
            self.assertEqual(service.data('drop'), {'notCreated': True})
            (service.output / 'database-owner.intent').write_text('test')
            with self.assertRaises(RuntimeError):
                service.data('drop')

    def test_tcp_preflight_keeps_multiple_endpoints_and_rejects_credentials_before_network(self):
        with patch('phase3_capacity.socket.create_connection', side_effect=OSError) as connect:
            with self.assertRaises(ConnectionError):
                preflight('jdbc:mysql://one:9030,two:9031/?connectTimeout=3000')
            self.assertEqual({call.args[0] for call in connect.call_args_list}, {('one', 9030), ('two', 9031)})
        with patch('phase3_capacity.socket.create_connection') as connect:
            for value in ('jdbc:postgresql://host/', 'jdbc:mysql://user:secret@host/', 'jdbc:mysql:///'):
                with self.subTest(value=value), self.assertRaises(ValueError):
                    preflight(value)
            connect.assert_not_called()

    def test_load_records_failure_and_never_retries_the_failed_business_request(self):
        start, stop, messages = threading.Event(), threading.Event(), Queue()
        start.set()
        with patch('phase3_capacity.query', side_effect=CapacityFailure({'id': 'one'}, 'rest', 504, 'QUERY_TIMEOUT')) as execute:
            with patch('phase3_capacity_workers.http.client.HTTPConnection') as connection, patch.dict('os.environ', {}):
                worker(0, {'http': 1, 'bolt': 2}, [{'id': 'one'}], SimpleNamespace(value=time.monotonic() + 5), start, stop, messages)
        self.assertEqual(execute.call_count, 1)
        self.assertTrue(stop.is_set())
        self.assertEqual(messages.get()[0], 'ready')
        result = messages.get()[2]
        self.assertEqual(result['errors'][0]['errorCode'], 'QUERY_TIMEOUT')
        self.assertEqual(result['outcomes'], {'rest.one.failed': 1})
        connection.return_value.close.assert_called_once()

    def test_process_histograms_merge_counts_and_buckets_without_averaging_percentiles(self):
        results = []
        for elapsed in (1, 200):
            histogram = LatencyHistogram()
            histogram.add(elapsed)
            results.append(dict(outcomes={'rest.one.success': 1}, busyReasons={}, histograms={'rest.one': histogram}, errors=[]))
        counts, _, histograms, errors = combine(results)
        self.assertEqual(counts['rest.one.success'], 2)
        self.assertEqual(histograms['rest.one'].percentile(.95), 200)
        self.assertEqual(histograms['rest.one'].total, 201)
        self.assertFalse(errors)

    def test_client_runtime_distinguishes_installed_extension_from_loaded_codec(self):
        driver = ModuleType('neo4j')
        driver.__version__ = '6.4.1'
        packstream = ModuleType('neo4j._codec.packstream')
        for loaded in (False, True):
            implementation = SimpleNamespace(__module__='neo4j._rust.codec.packstream.v1') if loaded else None
            packstream.v1 = SimpleNamespace(_rust_pack=implementation, _rust_unpack=implementation)
            with self.subTest(loaded=loaded), patch.dict('sys.modules', {
                    'neo4j': driver, 'neo4j._codec.packstream': packstream}), \
                    patch('importlib.metadata.version', return_value='6.4.1.0'):
                value = bolt_client_runtime()
            self.assertEqual(value['rustExtensionVersion'], '6.4.1.0')
            self.assertEqual(value['rustAccelerationActive'], loaded)
            self.assertEqual(value['driverVersion'], '6.4.1')
            self.assertEqual(value['fetchSize'], 1000)

    def test_client_runtime_keeps_missing_codec_observation_unknown(self):
        from importlib.metadata import PackageNotFoundError
        driver = ModuleType('neo4j')
        driver.__version__ = 'future'
        packstream = ModuleType('neo4j._codec.packstream')
        for observation in (SimpleNamespace(), SimpleNamespace(_rust_pack=object(), _rust_unpack=object())):
            packstream.v1 = observation
            with patch.dict('sys.modules', {'neo4j': driver, 'neo4j._codec.packstream': packstream}), \
                    patch('importlib.metadata.version', side_effect=PackageNotFoundError):
                value = bolt_client_runtime()
            self.assertIsNone(value['rustExtensionVersion'])
            self.assertIsNone(value['rustAccelerationActive'])
            self.assertEqual(value['unpackImplementation'], 'unknown')

    def test_bolt_worker_reports_client_runtime_after_dropping_source_credentials(self):
        start, stop, messages = threading.Event(), threading.Event(), Queue()
        start.set()
        driver = MagicMock()
        module = ModuleType('neo4j')
        module.GraphDatabase = SimpleNamespace(driver=Mock(return_value=driver))
        runtime = dict(driverVersion='fixture', rustAccelerationActive=False)
        with patch.dict('sys.modules', {'neo4j': module}), \
                patch.dict('os.environ', {'GRAPH_USER': 'fixture', 'GRAPH_PASSWORD': 'private', 'DORIS_TEST_URL': 'private'}), \
                patch('phase3_capacity_workers.bolt_client_runtime', return_value=runtime):
            worker(1, {'http': 1, 'bolt': 2}, [], SimpleNamespace(value=0), start, stop, messages)
            for name in ('GRAPH_USER', 'GRAPH_PASSWORD', 'DORIS_TEST_URL'):
                self.assertNotIn(name, __import__('os').environ)
        self.assertEqual(messages.get(), ('ready', 1, None))
        result = messages.get()[2]
        self.assertEqual(result['clientRuntime'], runtime)
        self.assertFalse(result['errors'])
        driver.session.return_value.close.assert_called_once()
        driver.close.assert_called_once()


if __name__ == '__main__':
    unittest.main()
