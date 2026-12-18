"""到期版本验收的独立反例：空计划、越界改写及错误回退不能被记为通过。"""
from copy import deepcopy
import json
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from phase2_upgrade_expiration import UpgradeExpiration, assert_expiration_changes, migration_result


class UpgradeExpirationTest(unittest.TestCase):
    def fixture(self):
        before = dict(documents=[['history/2', 'source', 900], ['pinned/1', 'fixed', 800]],
                      graphs=['fixture'], version=3, frozenToken='token', readerCapabilities=['supported'])
        after = deepcopy(before)
        after['documents'][0] = ['history/2', 'receipt', 300]
        replacements = [dict(key='history/2', sourceSha256='source', beforeBytes=900,
                             replacementSha256='receipt', afterBytes=300)]
        return before, after, replacements

    def test_migration_requires_one_object_result_not_just_successful_exit(self):
        result = {'reused': False, 'planDigest': 'fixture'}
        line = 'METADATA_MIGRATION ' + json.dumps(result)
        self.assertEqual(migration_result('startup log\n' + line + '\nshutdown log'), result)
        for output in ['startup only', line + '\n' + line, 'METADATA_MIGRATION []',
                       'METADATA_MIGRATION invalid-json']:
            with self.subTest(output=output), self.assertRaises((AssertionError, ValueError)):
                migration_result(output)

    def test_only_planned_history_changes_and_other_state_is_preserved(self):
        assert_expiration_changes(*self.fixture())

    def test_empty_plan_does_not_prove_expiration(self):
        before, _, _ = self.fixture()
        with self.assertRaises(AssertionError):
            assert_expiration_changes(before, before, [])

    def test_changed_pin_missing_document_added_document_and_floor_are_rejected(self):
        before, after, replacements = self.fixture()
        invalid = []
        changed = deepcopy(after)
        changed['documents'][1][1] = 'changed-fixed-card'
        invalid.append(changed)
        missing = deepcopy(after)
        missing['documents'].pop()
        invalid.append(missing)
        extra = deepcopy(after)
        extra['documents'].append(['other', 'unexpected', 10])
        invalid.append(extra)
        floor = dict(after, readerCapabilities=[])
        invalid.append(floor)
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(AssertionError):
                assert_expiration_changes(before, value, replacements)

    def test_wrong_source_duplicate_plan_and_duplicate_documents_are_rejected(self):
        before, after, replacements = self.fixture()
        for entries in [[dict(replacements[0], sourceSha256='other')], replacements * 2]:
            with self.assertRaises(AssertionError):
                assert_expiration_changes(before, after, entries)
        duplicate = deepcopy(after)
        duplicate['documents'].append(duplicate['documents'][0])
        with self.assertRaises(AssertionError):
            assert_expiration_changes(before, duplicate, replacements)

    def expiration(self):
        lab = SimpleNamespace(scenario=Mock())
        lab.scenario.request.return_value = {'code': 'QUERY_REVISION_EXPIRED'}
        return UpgradeExpiration(SimpleNamespace(lab=lab), dict(base='/fixture', query='id'))

    def test_all_nodes_read_inspect_execute_return_gone_without_doris(self):
        expiration = self.expiration()
        with patch('phase2_upgrade_expiration.read_metrics', return_value={'executions': 7}):
            expiration.assert_expired()
        calls = expiration.lab.scenario.request.call_args_list
        self.assertEqual(len(calls), 9)
        self.assertEqual({call.args[0] for call in calls}, {'a', 'b', 'c'})
        self.assertTrue(all(call.kwargs['expected'] == 410 for call in calls))
        self.assertEqual([call.args[1] for call in calls[:3]],
                         ['/fixture/queries/id?revision=2', '/fixture/queries/id/inspect',
                          '/fixture/queries/id/execute'])

    def test_expired_response_must_not_hide_execution_or_another_error(self):
        expiration = self.expiration()
        with patch('phase2_upgrade_expiration.read_metrics',
                   side_effect=[{'executions': 7}, {'executions': 8}]), self.assertRaises(AssertionError):
            expiration.assert_expired()
        expiration.lab.scenario.request.return_value = {'code': 'QUERY_ASSET_NOT_FOUND'}
        with patch('phase2_upgrade_expiration.read_metrics', return_value={'executions': 7}), \
                self.assertRaises(AssertionError):
            expiration.assert_expired()


if __name__ == '__main__':
    unittest.main()
