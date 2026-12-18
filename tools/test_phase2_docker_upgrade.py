"""版本演练的证据边界：拒绝同包冒充升级，替换仅限本轮节点，新格式启用前先排除旧包。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

from phase2_docker_acceptance import Lab
from phase2_docker_upgrade import CAPABILITY, RollingUpgrade, preserves_fields
from phase2_upgrade_expiration import EXPIRATION_CAPABILITY
from phase2_metadata_cases import PublicationCases


class RollingUpgradeTest(unittest.TestCase):
    def lab(self, directory):
        environment = {'JAVA_HOME': '/test/jdk'}
        with patch.dict(os.environ, environment), patch('phase2_docker_acceptance.port', return_value=12345):
            return Lab(argparse.Namespace(output=Path(directory) / 'run'))

    def test_common_fields_preserve_full_known_content_and_allow_only_added_fields(self):
        expected = {'version': 1, 'content': {'parameters': {}, 'name': 'fixture'}, 'rows': [[True, 'x']]}
        self.assertTrue(preserves_fields(expected, dict(expected, added='new')))
        self.assertFalse(preserves_fields(expected, dict(expected, version=2)))
        self.assertFalse(preserves_fields(expected, dict(expected, rows=[[1, 'x']])))
        self.assertFalse(preserves_fields(expected, dict(expected, rows=[])))
        self.assertFalse(preserves_fields(expected, dict(expected, content={'name': 'fixture'})))

    def test_identical_package_is_rejected_before_any_docker_mutation(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.args.old_jar = Path(directory) / 'old.jar'
            lab.args.old_jar.write_bytes(b'fixture-same-package')
            lab.report['jarSha256'] = hashlib.sha256(lab.args.old_jar.read_bytes()).hexdigest()
            lab.docker = Mock()
            with self.assertRaises(ValueError):
                RollingUpgrade(lab).prepare_old_image()
            lab.docker.assert_not_called()
            self.assertFalse((lab.output / 'old-image').exists())

    def test_replace_node_refuses_unowned_container_and_does_not_claim_failed_create(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            upgrade = RollingUpgrade(lab)
            lab.docker = Mock()
            with self.assertRaises(AssertionError):
                upgrade.replace_node('a', 'N')
            lab.docker.assert_not_called()
            name = lab.prefix + '-a'
            lab.containers = [name, lab.prefix + '-b']
            upgrade.images = {'N': 'fixture-new'}
            lab.docker.side_effect = [
                subprocess.CompletedProcess([], 0, json.dumps({'Running': False}).encode()),
                subprocess.CompletedProcess([], 0, b'fixture-old-log', b''),
                subprocess.CompletedProcess([], 0, b'', b'')]
            lab.start_node = Mock(side_effect=RuntimeError('create-failed'))
            with self.assertRaises(RuntimeError):
                upgrade.replace_node('a', 'N')
            self.assertEqual(lab.containers, [lab.prefix + '-b'])
            self.assertEqual(lab.node_images['a'], 'fixture-new')
            self.assertTrue(any(lab.private.glob('generation-*-a.log')))

    def test_new_format_cannot_be_enabled_while_any_node_still_uses_old_image(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock()
            lab.scenario.request.return_value = dict(
                readerCapabilities=[CAPABILITY, EXPIRATION_CAPABILITY], state='READY')
            lab.docker = Mock(side_effect=[subprocess.CompletedProcess([], 0, b'new-image\n'),
                                          subprocess.CompletedProcess([], 0, b'old-image\n')])
            upgrade = RollingUpgrade(lab)
            upgrade.image_ids = {'N': 'new-image'}
            upgrade.sql = Mock()
            upgrade.migration = Mock()
            with self.assertRaises(AssertionError):
                upgrade.new_format_and_refused_rollback({}, {})
            upgrade.sql.assert_not_called()
            upgrade.migration.assert_not_called()

    def test_publication_fixture_uses_explicit_writer_and_reviewer(self):
        with tempfile.TemporaryDirectory() as directory:
            lab = self.lab(directory)
            lab.scenario = Mock()
            lab.scenario.base.side_effect = lambda graph: '/workbench/api/graphs/' + graph
            lab.scenario.request.side_effect = [{}, {'modelRevision': 1},
                                                {'report': {'canCommit': True}, 'digest': 'fixture-digest'}]
            PublicationCases(lab).prepare_publication(writer='c', reviewer='b')
            self.assertEqual([call.args[0] for call in lab.scenario.request.call_args_list], ['c', 'c', 'b'])


if __name__ == '__main__':
    unittest.main()
