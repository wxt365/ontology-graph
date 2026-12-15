"""防止统一入口把未运行的集成测试记成通过。"""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch
import check


class CheckRunnerTest(unittest.TestCase):
    def test_browser_driver_matches_packaged_bytes_instead_of_a_fixed_local_version(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            jar = root / 'service.jar'
            with zipfile.ZipFile(jar, 'w') as archive:
                archive.writestr('BOOT-INF/lib/mysql-connector-j-candidate.jar', b'packaged-driver')
            connector = check.browser_connector(jar, root, {})
            self.assertEqual('mysql-connector-j-candidate.jar', connector.name)
            self.assertEqual(b'packaged-driver', connector.read_bytes())

    def test_browser_explicit_driver_override_is_preserved_and_missing_file_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            driver = root / 'override.jar'
            driver.write_bytes(b'override')
            env = {'WORKBENCH_JDBC_DRIVER_JAR': str(driver)}
            self.assertEqual(driver, check.browser_connector(root / 'unused.jar', root, env))
            driver.unlink()
            with self.assertRaisesRegex(RuntimeError, 'WORKBENCH_JDBC_DRIVER_JAR'):
                check.browser_connector(root / 'unused.jar', root, env)

    def test_browser_missing_or_ambiguous_packaged_driver_fails_before_database_work(self):
        for count in (0, 2):
            with self.subTest(count=count), tempfile.TemporaryDirectory() as folder:
                root = Path(folder)
                jar = root / 'service.jar'
                with zipfile.ZipFile(jar, 'w') as archive:
                    for index in range(count):
                        archive.writestr(f'BOOT-INF/lib/mysql-connector-j-{index}.jar', b'driver')
                with self.assertRaisesRegex(RuntimeError, '唯一MySQL驱动'):
                    check.browser_connector(jar, root, {})

    def test_timing_keeps_wall_clock_gaps_without_changing_monotonic_duration(self):
        # 同一段单调耗时分别遇到正常墙钟、向前跳变、向后校时，均保留原始证据。
        for wall_end, expected_wall, expected_gap in [(102, 2, 0), (162, 62, 60), (94, -6, -8)]:
            with self.subTest(wall_end=wall_end):
                with patch.object(check.time, 'monotonic', return_value=12), \
                        patch.object(check.time, 'time', return_value=wall_end):
                    self.assertEqual(check.elapsed(10, 100), {
                        'seconds': 2, 'wallSeconds': expected_wall, 'clockGapSeconds': expected_gap,
                    })

    def test_grouping_keeps_mixed_class_local_methods_and_excludes_paused_scenarios(self):
        local = ','.join(check.selectors('unit'))
        doris = ','.join(check.selectors('doris'))
        metadata = ','.join(check.selectors('metadata'))
        self.assertIn('officialProtocol_customQuerySpi', local)
        self.assertIn('CompilerContractTest#', local)
        self.assertIn('DorisQuerySqlTest#', local)
        self.assertNotIn('officialProtocol_realDoris', local)
        self.assertIn('officialProtocol_realDoris', doris)
        self.assertIn('WorkbenchCompositionDatabaseTest', metadata)
        for group in (local, doris, metadata):
            self.assertNotIn('SustainedLoadTest', group)
            self.assertNotIn('compareTwoHopLayouts', group)
            self.assertNotIn('query_ldbcSmallDataset', group)
            self.assertNotIn('ClusterEntryDorisTest', group)

    def test_explicit_doris_without_environment_fails_and_records_failure(self):
        with tempfile.TemporaryDirectory() as folder:
            report = Path(folder) / 'report.json'
            env = dict(os.environ)
            env.pop('DORIS_TEST_URL', None)
            value = subprocess.run([sys.executable, str(check.ROOT/'tools/check.py'), '--groups', 'doris', '--report', str(report)],env=env,capture_output=True)
            self.assertNotEqual(0,value.returncode)
            entry = json.loads(report.read_text())['groups'][0]
            self.assertEqual('failed', entry['status'])
            for field in ('seconds', 'wallSeconds', 'clockGapSeconds'):
                self.assertIsInstance(entry[field], (int, float))
            self.assertIn(b'DORIS_TEST_URL',value.stderr)


if __name__ == '__main__':
    unittest.main()
