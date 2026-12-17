"""分析模板报告的身份、零度及完整性合同；不连接数据库。"""
import copy
from decimal import Decimal
import importlib.util
import json
from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('graph_analytics_report', ROOT / 'examples/graph-analytics/report.py')
REPORT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(REPORT)


def fixture(empty=False, no_edges=False):
    names = [] if empty else ['person:A', 'person:B', 'person:C', 'person:D', 'artifact:B', 'artifact:Z']
    nodes = {name: dict(type='vertex', elementId=name, id=name.split(':')[1],
                       labels=[name.split(':')[0]], properties={}) for name in names}
    # 独立身份集合参考：重复物理行只保留一条映射边，平行边和跨类型同ID边仍分别存在。
    edges = [] if empty or no_edges else [
        ('knows', 'e1', 'person:A', 'person:B'), ('knows', 'e2', 'person:A', 'person:B'),
        ('knows', 'e2', 'person:A', 'person:B'), ('knows', 'e3', 'person:A', 'person:A'),
        ('knows', 'e4', 'person:B', 'person:A'), ('knows', 'e5', 'person:B', 'person:C'),
        ('uses', 'e1', 'person:A', 'artifact:B')]
    edges = set(edges)
    results = {item['id']: dict(version=1, columns=item['columns'], rows=[], truncated=False)
               for item in REPORT.templates()}
    results['vertices']['rows'] = [[node] for node in nodes.values()]
    for name in nodes:
        for direction in ('outgoing', 'incoming', 'incident'):
            selected = [edge for edge in edges if direction == 'outgoing' and edge[2] == name
                        or direction == 'incoming' and edge[3] == name
                        or direction == 'incident' and name in edge[2:]]
            if not selected:
                continue
            neighbors = {edge[3] if edge[2] == name else edge[2] for edge in selected}
            results[direction]['rows'].append([nodes[name], len(selected), len(neighbors)])
    for kind in ('knows', 'uses'):
        selected = [edge for edge in edges if edge[0] == kind]
        results[kind]['rows'] = [[len(selected), len({edge[2] for edge in selected}),
                                 len({edge[3] for edge in selected})]]
    return results


class GraphAnalyticsReportTest(unittest.TestCase):
    def test_report_matches_static_oracle_and_keeps_parallel_self_and_cross_label_identities(self):
        actual = REPORT.assemble(fixture())
        expected = json.loads((ROOT / 'docs/testing/graph-analytics-cases.json').read_text())
        self.assertEqual(actual['relationships'], expected['relationships'])
        self.assertEqual(actual['edgeCount'], expected['edgeCount'])
        self.assertEqual(actual['selfLoops'], expected['selfLoops'])
        self.assertEqual(actual['vertexCount'], 6)
        rows = {row['vertex']['elementId']: [row[field] for field in expected['columns']]
                for row in actual['vertices']}
        self.assertEqual(rows, expected['vertices'])

    def test_report_empty_relations_and_empty_graph_return_complete_zero_counts(self):
        for empty in (True, False):
            actual = REPORT.assemble(fixture(empty=empty, no_edges=True))
            self.assertEqual(actual['edgeCount'], 0)
            self.assertEqual(actual['selfLoops'], 0)
            self.assertEqual(actual['vertexCount'], 0 if empty else 6)
            self.assertTrue(all(row['totalDegree'] == row['neighbors'] == 0 for row in actual['vertices']))

    def test_report_rejects_truncation_mapping_changes_missing_results_and_invalid_columns(self):
        original = fixture()
        for kind in original:
            changed = copy.deepcopy(original)
            changed[kind]['truncated'] = True
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                REPORT.assemble(changed)
        for field, value in [('version', 2), ('version', 0), ('version', True), ('columns', ['wrong']), ('rows', [[1]])]:
            changed = copy.deepcopy(original)
            changed['outgoing'][field] = value
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                REPORT.assemble(changed)
        original.pop('incoming')
        with self.assertRaises(ValueError):
            REPORT.assemble(original)

    def test_report_rejects_duplicate_or_unobserved_vertices_and_changed_properties(self):
        for kind in ('vertices', 'outgoing'):
            changed = fixture()
            changed[kind]['rows'].append(copy.deepcopy(changed[kind]['rows'][0]))
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                REPORT.assemble(changed)
        for field, value in [('elementId', 'missing'), ('properties', {'name': 'changed'}), ('type', 'edge')]:
            changed = copy.deepcopy(fixture())
            changed['outgoing']['rows'][0][0] = copy.deepcopy(changed['outgoing']['rows'][0][0])
            changed['outgoing']['rows'][0][0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                REPORT.assemble(changed)

    def test_report_rejects_invalid_counts_and_source_change_inconsistency(self):
        for value in (True, -1, 1.5, '4', None):
            changed = fixture()
            changed['knows']['rows'][0][0] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                REPORT.assemble(changed)
        for kind, column, value in [('outgoing', 1, 5), ('incident', 1, 3), ('incoming', 2, 99),
                                    ('knows', 1, 0), ('uses', 2, 2)]:
            changed = copy.deepcopy(fixture())
            changed[kind]['rows'][0][column] = value
            with self.subTest(kind=kind, column=column), self.assertRaises(ValueError):
                REPORT.assemble(changed)

    def test_report_enforces_client_bound_without_increasing_server_budget(self):
        self.assertEqual(REPORT.assemble(fixture(), 6)['vertexCount'], 6)
        for budget in (5, 0, -1, True):
            with self.subTest(budget=budget), self.assertRaises(ValueError):
                REPORT.assemble(fixture(), budget)

    def test_report_output_keeps_large_integers_and_decimal_properties_exact(self):
        value = {'count': 170141183460469231731687303715884105727,
                 'property': Decimal('12345678901234567890.1230')}
        encoded = json.dumps(value, default=REPORT.decimal_text)
        decoded = json.loads(encoded)
        self.assertEqual(decoded['count'], value['count'])
        self.assertEqual(decoded['property'], '12345678901234567890.1230')
        with self.assertRaises(TypeError):
            json.dumps({'unsupported': object()}, default=REPORT.decimal_text)


if __name__ == '__main__':
    unittest.main()
