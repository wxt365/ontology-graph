"""独立参考、完整路径及分页失败检查，不依赖数据库。"""
from unittest import TestCase
from unittest.mock import patch

from phase3_analysis_capacity import OBSERVED, element_id, reference, validate, verify_job


class AnalysisCapacityTest(TestCase):
    def test_reference_includes_isolated_loop_duplicate_and_reverse(self):
        self.assertEqual(reference(['c', 'b', 'a'], [('b', 'a'), ('b', 'a'), ('c', 'c')]),
                         [['a', 'a', 2], ['b', 'a', 2], ['c', 'c', 1]])

    def test_cost_requires_correct_direction_and_intermediate_steps(self):
        columns = ['path', 'totalCost', 'found', 'inputDigest', 'inputConsistency']
        vertices = [element_id('stop', i) for i in range(0, 129, 4)]
        path = {'vertices': [{'elementId': key} for key in vertices],
                'edges': [{'source': a, 'target': b} for a, b in zip(vertices, vertices[1:])]}
        row = [path, '8', True, 'a' * 64, OBSERVED]
        validate('cost', columns, [row])
        path['edges'][0]['source'] = vertices[1]
        with self.assertRaises(AssertionError):
            validate('cost', columns, [row])

    def test_incomplete_pages_rejected_even_if_statistics_match(self):
        job = dict(state='SUCCEEDED', consistency=OBSERVED, resultRows=2, components=1,
                   progress={'edges': 99998}, inputDigest='abc')
        page = dict(columns=['elementId', 'componentId', 'componentSize'],
                    mappingVersion=1, inputDigest='abc', rows=[['a', 'a', 2]], nextAfter=None)
        with patch('phase3_analysis_capacity.request', side_effect=[job, page]):
            with self.assertRaises(AssertionError):
                verify_job(None, '/job', [['a', 'a', 2], ['b', 'a', 2]], 1)
