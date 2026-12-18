"""验证资源观测的独立计数、缺口和进程收尾，不连接Docker或Doris。"""
import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from phase2_resource_samples import ResourceSamples, parse_resources, summarize


CONTENT = '''hikaricp_connections_active{pool="ontograph-doris"} 8.0
hikaricp_connections{pool="ontograph-doris"} 8.0
hikaricp_connections_active{pool="ontograph-doris-health"} 1.0
hikaricp_connections{pool="ontograph-doris-health"} 1.0
hikaricp_connections_active{pool="ontograph-metadata"} 99.0
ontograph_query_inflight 7.0
ontograph_doris_statements_active 6.0
ontograph_doris_cancellations_active 0.0
ontograph_bolt_connections_active 8.0
ontograph_bolt_results_buffered 4.0
ontograph_bolt_rows_buffered 12.0
'''


class ResourceSamplesTest(unittest.TestCase):
    def test_parse_keeps_business_and_health_separate_and_ignores_other_pools(self):
        values = parse_resources(CONTENT)
        self.assertEqual((values['businessActive'], values['healthActive'], values['regularDorisTotal']), (8, 1, 9))
        self.assertEqual(values['queryInflight'], 7)
        self.assertNotIn(99, values.values())
        self.assertEqual(parse_resources(CONTENT.replace('pool="ontograph-doris"', 'application="fixture",pool="ontograph-doris"')),
                         values)

    def test_missing_duplicate_nonfinite_or_negative_metrics_cannot_become_zero(self):
        for content in ['', CONTENT.replace('ontograph_query_inflight 7.0\n', ''),
                        CONTENT + 'ontograph_query_inflight 7.0\n', CONTENT.replace('7.0', 'NaN'),
                        CONTENT.replace('7.0', '-1'), CONTENT.replace('7.0', '0.5')]:
            with self.subTest(content=content), self.assertRaises(ValueError):
                parse_resources(content)

    def test_window_filters_external_samples_and_marks_missing_coverage(self):
        values = parse_resources(CONTENT)
        rows = [dict(at=at, values=values | {'queryInflight': 100 if at < 0 or at > 6 else at})
                for at in [-1, 1, 2, 3, 4, 5, 7]]
        result = summarize(rows, 0, 6)
        self.assertTrue(result['coverageComplete'])
        self.assertFalse(result['exactInstantaneousPeaksMeasured'])
        self.assertEqual(result['sampleCount'], 5)
        self.assertEqual(result['sampledMaxima']['queryInflight'], 5)
        self.assertEqual(result['sampledMaxima']['regularDorisTotal'], 9)
        self.assertFalse(summarize(rows, 0, 12)['coverageComplete'])
        self.assertFalse(summarize([], 0, 6)['coverageComplete'])
        self.assertIsNone(summarize([], 0, 6)['sampledMaxima'])

    def test_owned_collector_reaps_process_and_nonzero_exit_invalidates_evidence(self):
        for code in [0, 1]:
            with self.subTest(code=code), tempfile.TemporaryDirectory() as folder:
                lab = SimpleNamespace(prefix='og-phase2-fixture', containers=['og-phase2-fixture-a'],
                                      private=Path(folder), docker=Mock())
                process = SimpleNamespace(stdout=io.StringIO('__OG_RESOURCE_BEGIN__\n' + CONTENT +
                    'unrelated_metric{label="private-label"} 1\n__OG_RESOURCE_END__\n'),
                    wait=Mock(return_value=code), poll=Mock(return_value=code))
                sampling = ResourceSamples(lab, ('a',), 'single', 60)
                with patch('phase2_resource_samples.subprocess.Popen', return_value=process) as spawn:
                    sampling.start()
                sampling.stop()
                at = sampling.states['a']['samples'][0]['at']
                result = sampling.results(at - 1, at + 1)
                self.assertEqual(result['a']['coverageComplete'], code == 0)
                args = spawn.call_args.args[0]
                self.assertEqual(args[:4], ['docker', 'exec', 'og-phase2-fixture-a', 'sh'])
                self.assertIn('127.0.0.1:8081/actuator/prometheus', args[-1])
                self.assertNotIn('java', args[-1])
                process.wait.assert_called_once_with(timeout=5)
                self.assertTrue(process.stdout.closed)
                self.assertEqual(lab.docker.call_args.args[:3], ('exec', 'og-phase2-fixture-a', 'touch'))
                saved = Path(folder) / 'resources-single.json'
                self.assertEqual(saved.stat().st_mode & 0o777, 0o600)
                self.assertNotIn('private-label', saved.read_text())
                self.assertEqual(json.loads(saved.read_text())['a'][0]['values']['regularDorisTotal'], 9)

    def test_invalid_metrics_abort_start_and_close_collector_without_echoing_body(self):
        with tempfile.TemporaryDirectory() as folder:
            lab = SimpleNamespace(prefix='og-phase2-fixture', containers=['og-phase2-fixture-a'],
                                  private=Path(folder), docker=Mock())
            process = SimpleNamespace(stdout=io.StringIO('__OG_RESOURCE_BEGIN__\nprivate-body\n__OG_RESOURCE_END__\n'),
                                      wait=Mock(return_value=0), poll=Mock(return_value=0))
            with patch('phase2_resource_samples.subprocess.Popen', return_value=process):
                with self.assertRaises(RuntimeError) as failure:
                    ResourceSamples(lab, ('a',), 'single', 60).start()
            self.assertNotIn('private-body', str(failure.exception))
            self.assertTrue(process.stdout.closed)

    def test_unknown_or_unowned_nodes_are_rejected_before_starting_process(self):
        lab = SimpleNamespace(prefix='og-phase2-fixture', containers=[], private=Path('/not-used'), docker=Mock())
        for nodes in [(), ('x',), ('a', 'a')]:
            with self.subTest(nodes=nodes), self.assertRaises(ValueError):
                ResourceSamples(lab, nodes, 'single', 60)
        with patch('phase2_resource_samples.subprocess.Popen') as spawn:
            with self.assertRaises(ValueError):
                ResourceSamples(lab, ('a',), 'single', 60).start()
            spawn.assert_not_called()
            lab.docker.assert_not_called()
