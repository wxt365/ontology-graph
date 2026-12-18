"""新格式回切验收的边界：先核对本轮主库和能力，清单必须包含持久读取要求。"""
from copy import deepcopy
import json
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from phase2_docker_metadata import MetadataFailover
from phase2_metadata_formats import MetadataFormats, REACHABILITY_CAPABILITY
from phase2_upgrade_expiration import EXPIRATION_CAPABILITY


class MetadataFormatsTest(unittest.TestCase):
    def harness(self):
        lab = SimpleNamespace(pg='owned-original', containers=['owned-promoted'],
                              scenario=Mock(), report={}, record=Mock())
        return MetadataFormats(SimpleNamespace(lab=lab, standby='owned-promoted',
                                               restored_primary=False, sql=Mock(), manifest=Mock()))

    def test_current_writer_follows_fenced_primary_change(self):
        formats = self.harness()
        self.assertEqual(formats.writer(), 'owned-promoted')
        formats.failover.restored_primary = True
        self.assertEqual(formats.writer(), 'owned-original')

    def test_unowned_or_already_failed_back_source_is_rejected_before_mutation(self):
        for containers, restored in [([], False), (['owned-promoted'], True)]:
            formats = self.harness()
            formats.lab.containers = containers
            formats.failover.restored_primary = restored
            with self.assertRaises(AssertionError):
                formats.prepare()
            formats.failover.sql.assert_not_called()
            formats.lab.scenario.request.assert_not_called()

    def test_all_nodes_must_support_both_formats_before_any_ddl(self):
        formats = self.harness()
        formats.lab.scenario.request.side_effect = [
            dict(readerCapabilities=[REACHABILITY_CAPABILITY, EXPIRATION_CAPABILITY], state='READY'),
            dict(readerCapabilities=[REACHABILITY_CAPABILITY], state='READY')]
        with self.assertRaises(AssertionError):
            formats.prepare()
        formats.failover.sql.assert_not_called()
        self.assertEqual(formats.lab.scenario.request.call_count, 2)

    def test_version3_manifest_includes_floor_but_version2_does_not_require_v004(self):
        floor = [EXPIRATION_CAPABILITY, REACHABILITY_CAPABILITY]
        for version in (2, 3):
            failover = MetadataFailover(SimpleNamespace())
            failover.sql = Mock(return_value=json.dumps(floor))
            basic = dict(documents=[], graphs=[], version=version, frozenToken=None)
            with patch('phase2_docker_metadata.read_business_manifest', return_value=deepcopy(basic)):
                result = failover.manifest('owned-primary')
            if version == 3:
                self.assertEqual(result['readerCapabilities'], floor)
                self.assertEqual(failover.sql.call_args.args[0], 'owned-primary')
            else:
                self.assertEqual(result, basic)
                failover.sql.assert_not_called()

    def test_unpromoted_replica_is_rejected_before_ddl(self):
        formats = self.harness()
        formats.lab.scenario.request.return_value = dict(
            readerCapabilities=[REACHABILITY_CAPABILITY, EXPIRATION_CAPABILITY], state='READY')
        formats.failover.sql.return_value = 't'
        with self.assertRaises(AssertionError):
            formats.prepare()
        formats.failover.sql.assert_called_once_with('owned-promoted', 'SELECT pg_is_in_recovery();')

    def test_recovered_asset_result_mismatch_cannot_be_reported_passed(self):
        formats = self.harness()
        formats.state, formats.expected = {}, {}
        formats.assert_assets = Mock()
        formats.expiration = SimpleNamespace(assert_expired=Mock())
        formats.algorithm = '/fixture/algorithm'
        formats.algorithm_request = {'revision': 1}
        formats.algorithm_result = {'rows': [['expected']]}
        formats.lab.scenario.request.return_value = {'rows': [['wrong']], 'truncated': False}
        with self.assertRaises(AssertionError):
            formats.verify()
        self.assertNotIn('metadataVersion3Failback', formats.lab.report)
        formats.lab.record.assert_not_called()


if __name__ == '__main__':
    unittest.main()
