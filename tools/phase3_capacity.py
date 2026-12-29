"""3A多源搜索与六份聚合模板的独立单实例短窗验收，不签发生产SLO。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import socket
import shutil
import subprocess
import time
from urllib.parse import urlsplit
import uuid

from doris_performance import metric
from ldbc_acceptance import LdbcService, QueryBusy, check_drained, drain_samples
from phase2_docker_capacity import doris_pool_budget
from phase3_capacity_workers import load
from phase3_graph_fixture import ANALYTICS, Fixture, GRAPH, ROOT, element_id, fingerprint


# 显式固定本轮普通实例的既有默认预算，避免外部启动属性改变对照条件。
NORMAL_BUDGETS = {
    'graph.max-concurrent-queries': 8,
    'spring.datasource.hikari.maximum-pool-size': 8,
    'graph.query-admission.max-queued': 8,
    'graph.query-admission.wait-timeout-ms': 50,
    'graph.query.max-result-rows': 100000,
    'graph.query.max-row-bytes': '512KB',
    'graph.query.max-result-bytes': '8MB',
    'graph.query.timeout-seconds': 30,
    'graph.reachability.max-sources': 128,
    'graph.reachability.max-visited': 100000,
    'graph.reachability.max-neighbors': 100000,
    'graph.reachability.batch-size': 512,
    'graph.reachability.timeout-ms': 5000,
}


def budget_arguments(limited=False):
    values = NORMAL_BUDGETS | ({'graph.reachability.max-neighbors': 32, 'graph.query.max-result-rows': 16} if limited else {})
    return tuple('--' + name + '=' + str(value) for name, value in values.items())


class CapacityFailure(AssertionError):
    def __init__(self, case, protocol, status, code):
        safe_code = code if isinstance(code, str) and re.fullmatch(r'[A-Za-z0-9_.]{1,128}', code) else 'UNKNOWN'
        self.record = dict(case=case['id'], protocol=protocol, httpStatus=status, errorCode=safe_code)
        super().__init__('用例失败：' + case['id'] + '，错误=' + safe_code)


def execution_seconds(text):
    """只取成功阶段，排除准入拒绝。JDBC 时间包含在 execute 内，不能重复累计。"""
    stages = ('acquire', 'compile', 'execute', 'normalize', 'release')
    values = {}
    name = 'ontograph_query_stage_duration_seconds_sum'
    # Prometheus 的标签顺序不保证固定。
    lines = '\n'.join(line for line in text.splitlines()
                      if line.startswith(name + '{') and 'outcome="success"' in line)
    for stage in stages:
        values[stage] = metric(lines, name, 'stage="' + stage + '"')
    values['statement'] = metric(text, 'ontograph_doris_statement_duration_seconds_sum', 'outcome="success"')
    for stage in ('borrow', 'first', 'drain'):
        values[stage] = metric(text, 'ontograph_doris_jdbc_duration_seconds_sum', 'stage="' + stage + '"')
    if any(value is None for value in values.values()):
        raise AssertionError('执行阶段计时指标不完整')
    return values


class CapacityService(LdbcService):
    data_helper = str(ROOT / 'tools/Phase3DorisData.java')
    protocols = ('rest', 'bolt')
    server_arguments = budget_arguments()
    ready = False

    def start(self):
        super().start()
        ports = re.findall(r"官方 Bolt 5\.0 监听 127\.0\.0\.1:(\d+)", (self.output / 'server.log').read_text())
        if len(ports) != 1:
            raise RuntimeError('无法确认本轮Bolt端口')
        self.bolt_port = int(ports[0])
        self.ready = True

    def close(self):
        if self.ready:
            return super().close()
        # 启动失败时不能要求“已启动连接池正常关闭”的日志；仍须回收自有进程和数据库。
        try:
            self.close_clients()
            if self.process is not None and self.process.poll() is None:
                self.process.terminate()
                try:
                    self.process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
                    raise RuntimeError('启动失败的测试进程未能正常退出')
        finally:
            if self.log is not None:
                self.log.close()
            try:
                self.data('drop')
            finally:
                shutil.rmtree(self.output / 'schemas', ignore_errors=True)

    def data(self, action, *args):
        marker = self.output / 'database-owner'
        if action == 'drop' and not marker.exists():
            if marker.with_suffix('.intent').exists():
                raise RuntimeError('建库请求结果未知，缺少所有权确认，不能声明源端清理通过')
            return {'notCreated': True}
        return super().data(action, marker, *args)

    def execution_snapshot(self):
        status, raw = self.request(self.management, 'GET', '/actuator/prometheus')
        if status != 200:
            raise AssertionError('预热阶段计时读取失败')
        return execution_seconds(raw.decode())

    def sample(self):
        values = super().sample()
        status, raw = self.request(self.management, 'GET', '/actuator/prometheus')
        if status != 200:
            raise AssertionError('资源指标读取失败')
        text = raw.decode()
        values['dorisPools'] = doris_pool_budget(text)
        values['executionSeconds'] = execution_seconds(text)
        for key, name, label in [
            ('analysisMax', 'hikaricp_connections_max', 'pool="ontograph-doris-analysis"'),
            ('analysisActive', 'hikaricp_connections_active', 'pool="ontograph-doris-analysis"'),
            ('analysisJobs', 'ontograph_analysis_active', ''),
            ('analysisQueued', 'ontograph_analysis_queued', ''),
            ('businessActive', 'hikaricp_connections_active', 'pool="ontograph-doris"'),
            ('healthActive', 'hikaricp_connections_active', 'pool="ontograph-doris-health"'),
            ('dorisStatements', 'ontograph_doris_statements_active', ''),
            ('dorisCancellations', 'ontograph_doris_cancellations_active', ''),
            ('sqlExecutions', 'ontograph_doris_executions_total', ''),
        ]:
            values[key] = metric(text, name, label)
            if values[key] is None:
                raise AssertionError('必需资源指标缺失：' + key)
        if values['dorisPools'] != {'business': 8, 'health': 1, 'total': 9}:
            raise AssertionError('实际池预算与本轮8+1声明不符')
        if values['analysisMax'] != 1:
            raise AssertionError('独立分析池应为1')
        values['totalPoolLimit'] = values['dorisPools']['total'] + values['analysisMax']
        return values


def preflight(value):
    """先查端口连通性；不认证、不发SQL，避免离线多入口的长握手拖延。"""
    if not value.startswith('jdbc:mysql://'):
        raise ValueError('DORIS_TEST_URL必须使用MySQL JDBC地址')
    uri = urlsplit(value.removeprefix('jdbc:'))
    authorities = uri.netloc.split(',')
    if not authorities or len(authorities) > 16:
        raise ValueError('Doris查询入口须为1～16个')
    endpoints = []
    for authority in authorities:
        endpoint = urlsplit('mysql://' + authority)
        if not endpoint.hostname or endpoint.username is not None or endpoint.password is not None:
            raise ValueError('JDBC地址不能内嵌凭据或缺少主机名')
        endpoints.append((endpoint.hostname, endpoint.port or 3306))

    def reachable(endpoint):
        try:
            with socket.create_connection(endpoint, timeout=3):
                return True
        except OSError:
            return False
    with ThreadPoolExecutor(max_workers=len(endpoints)) as pool:
        if not any(pool.map(reachable, endpoints)):
            raise ConnectionError('Doris全部查询入口TCP不可达；未发送建库或业务SQL')


def bolt_value(value):
    from neo4j.graph import Node
    if isinstance(value, Node):
        # Bolt不附带REST的原生id字段，从服务的规范身份无损解码，不使用驱动内部数字ID。
        import base64
        encoded = value.element_id.rsplit(':', 1)[1]
        key = base64.urlsafe_b64decode(encoded + '=' * (-len(encoded) % 4)).decode()
        return dict(type='vertex', elementId=value.element_id, id=key,
                    labels=sorted(value.labels), properties=dict(value))
    return value


def verify(case, columns, rows):
    if (columns != case['columns'] or not isinstance(rows, list) or len(rows) != case['expectedRows']
            or any(not isinstance(row, list) or len(row) != len(columns) for row in rows)
            or fingerprint(rows, case['ordered']) != case['expectedSha256']):
        raise AssertionError('结果与独立参考不一致：' + case['id'])


def query(service, case, protocol, connection=None, tracked=False):
    """每次只发送一条业务请求，包含完整消费及结果校验；摘要采集不覆盖原失败。"""
    started = time.monotonic()
    headers, path = {}, None
    if tracked:
        path = '/workbench/api/graphs/' + GRAPH + '/executions/' + str(uuid.uuid4())
        status, body = service.request(service.api, 'PUT', path, {'path': '/graphs/' + GRAPH + '/query'})
        if status != 200:
            raise AssertionError('不能预留诊断执行')
        headers = {'X-Ontograph-Execution-Id': path.rsplit('/', 1)[1],
                   'X-Ontograph-Execution-Instance': json.loads(body)['instanceId']}
    if protocol == 'rest':
        payload = {'cypher': case['cypher'], 'parameters': case['parameters']}
        if connection is None:
            status, body = service.request(service.api, 'POST', '/graphs/' + GRAPH + '/query', payload, headers)
        else:
            connection.request('POST', '/graphs/' + GRAPH + '/query', json.dumps(payload),
                               {'Content-Type': 'application/json'} | headers)
            response = connection.getresponse()
            status, body = response.status, response.read()
        try:
            value = json.loads(body)
        except (ValueError, UnicodeError):
            raise CapacityFailure(case, protocol, status, 'NON_JSON_RESPONSE') from None
        if not isinstance(value, dict):
            raise CapacityFailure(case, protocol, status, 'INVALID_RESPONSE')
        if status == 503 and value.get('code') == 'QUERY_BUSY':
            raise QueryBusy((time.monotonic() - started) * 1000)
        if status != 200:
            raise CapacityFailure(case, protocol, status, value.get('code'))
        if type(value.get('version')) is not int or value['version'] != 1 or value.get('truncated') is not False:
            raise CapacityFailure(case, protocol, status, 'INVALID_VERSION_OR_TRUNCATION')
        columns, rows = value.get('columns'), value.get('rows')
    else:
        from neo4j.exceptions import Neo4jError
        try:
            result = connection.run(case['cypher'], case['parameters'])
            columns = list(result.keys())
            rows = [[bolt_value(value) for value in record.values()] for record in result]
            result.consume()
        except Neo4jError as error:
            # 同一个 DatabaseUnavailable 也可能来自排空、元数据故障或结果缓冲耗尽。
            # 必须有查询额度拒绝的明确信号，未知原因按执行失败保留。
            if error.code == 'Neo.TransientError.Request.NoThreadsAvailable':
                raise QueryBusy((time.monotonic() - started) * 1000, 'bolt-worker') from None
            if (error.code == 'Neo.TransientError.General.DatabaseUnavailable'
                    and '并发查询已达到上限' in str(error.message)):
                raise QueryBusy((time.monotonic() - started) * 1000, 'query-admission') from None
            raise CapacityFailure(case, protocol, None, error.code) from None
    try:
        verify(case, columns, rows)
    except (AssertionError, TypeError, ValueError):
        raise CapacityFailure(case, protocol, 200 if protocol == 'rest' else None, 'RESULT_MISMATCH') from None
    elapsed = (time.monotonic() - started) * 1000
    summary = None
    if path:
        status, body = service.request(service.api, 'GET', path + '/summary', headers=headers)
        envelope = json.loads(body)
        if status != 200 or envelope.get('execution', {}).get('state') != 'SUCCEEDED' or envelope.get('query') is None:
            raise AssertionError('成功请求缺少终态摘要')
        summary = envelope['query']
    return elapsed, summary



def warm_up(service, cases):
    """每个用例/协议完整执行一次；慢查询不能因固定短时窗而永远无法完成预热覆盖。"""
    values = []
    # 独占服务仅在串行预热中可按用例归因，混合并发窗口仍取整体差值。
    before = service.execution_snapshot()
    for case in cases:
        for protocol in ('rest', 'bolt'):
            if protocol == 'rest':
                elapsed, _ = query(service, case, protocol)
            else:
                with service.bolt_driver.session(database=GRAPH) as session:
                    elapsed, _ = query(service, case, protocol, session)
            after = service.execution_snapshot()
            stages = {key: (value - before[key]) * 1000 for key, value in after.items()}
            stages['admissionEstimate'] = max(0, stages['acquire'] - stages['borrow'])
            values.append(dict(id=case['id'], protocol=protocol, elapsedMs=elapsed, stagesMs=stages))
            before = after
    return {'status': 'PASS', 'method': 'one-complete-pass-per-case-and-protocol', 'cases': values}


def require_drained(service, sample):
    check_drained(service, sample)
    for name in ('dorisStatements', 'dorisCancellations', 'analysisActive', 'analysisJobs', 'analysisQueued'):
        if sample.get(name) != 0:
            raise AssertionError('结束后Doris语句或取消未归零：' + name)


def boundary_checks(service, nodes):
    """专门缩小测试实例预算以触发失败，不改变容量实例的默认配置。"""
    base = dict(mappingVersion=1, sources=[{'elementId': element_id('person', 0)}],
                direction='OUT', relationshipTypes=['uses'], maxHops=1)
    checks = [
        ('neighbors', base, 422, 'TRAVERSAL_LIMIT'),
        ('rows', base | {'maxHops': 0, 'sources': [{'elementId': element_id('person', key)} for key in range(17)]},
         422, 'RESULT_LIMIT'),
        ('sources', base | {'maxHops': 0, 'sources': [{'elementId': element_id('person', key)} for key in range(129)]},
         400, 'INVALID_QUERY'),
        ('missing', base | {'sources': [{'elementId': element_id('person', nodes)}]}, 404, 'ELEMENT_NOT_FOUND'),
        ('version', base | {'mappingVersion': 2}, 409, 'VERSION_CONFLICT'),
    ]
    results = []
    for name, options, expected_status, expected_code in checks:
        status, body = service.request(service.api, 'POST', '/graphs/' + GRAPH + '/query',
                                       {'cypher': 'CALL algo.reachability($options)', 'parameters': {'options': options}})
        value = json.loads(body)
        if status != expected_status or value.get('code') != expected_code:
            raise AssertionError('边界反例未按合同失败：' + name)
        results.append(dict(name=name, httpStatus=status, code=value['code']))
    safe = dict(id='post-failure', cypher='CALL algo.reachability($options)', columns=['elementId', 'distance', 'sourceElementId'],
                parameters={'options': base | {'maxHops': 0}}, expectedRows=1, ordered=True,
                expectedSha256=fingerprint([[element_id('person', 0), 0, element_id('person', 0)]], True))
    query(service, safe, 'rest')
    with service.bolt_driver.session(database=GRAPH) as session:
        query(service, safe, 'bolt', session)
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--nodes', type=int, default=5000, help='每个标签的顶点数，含各一个孤立点')
    parser.add_argument('--fanout', type=int, default=4)
    parser.add_argument('--seconds', type=int, default=30)
    parser.add_argument('--clients', type=int, nargs='+', default=[2, 8, 16])
    args = parser.parse_args()
    if (not args.jar.is_file() or not 5 <= args.seconds <= 60 or not args.clients
            or len(set(args.clients)) != len(args.clients) or any(n < 2 or n > 16 or n % 2 for n in args.clients)):
        parser.error('要求已打包JAR、5～60秒及不重复的偶数客户端数2～16')
    if os.environ.get('GRAPH_PHASE3_DISPOSABLE') != 'true':
        parser.error('显式设置GRAPH_PHASE3_DISPOSABLE=true，确认允许创建/删除本轮随机测试库')
    for key in ('JAVA_HOME', 'DORIS_TEST_URL', 'GRAPH_USER', 'GRAPH_PASSWORD'):
        if not os.environ.get(key):
            parser.error('缺少环境变量：' + key)
    try:
        fixture = Fixture(args.nodes, args.fanout)
    except ValueError as error:
        parser.error(str(error))
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False, mode=0o700)
    report = dict(status='RUNNING', jarSha256=hashlib.file_digest(args.jar.open('rb'), 'sha256').hexdigest(),
                  scope='3A单实例静态合成图与闭环REST/Bolt短窗，不是LDBC或生产SLO',
                  productionCapacityAccepted=False, oneHourTest=False, nodesPerLabel=args.nodes, fanout=args.fanout,
                  windows=[], validation=[], sourceScannedRows=None, defaultQueryBudgetsUnchanged=True,
                  normalBudgets=NORMAL_BUDGETS)
    services = []
    primary_error = None
    try:
        preflight(os.environ['DORIS_TEST_URL'])
        report['sourceTcpPreflight'] = 'PASSED'
        report['toolSha256'] = {name: hashlib.sha256((ROOT / 'tools' / name).read_bytes()).hexdigest()
                               for name in ('phase3_capacity.py', 'phase3_capacity_workers.py', 'phase3_graph_fixture.py', 'Phase3DorisData.java')}
        cases = fixture.cases()
        (output / 'cases.json').write_text(json.dumps(cases, ensure_ascii=False, indent=2) + '\n')
        for limited in (False, True):
            folder = output / ('boundaries' if limited else 'capacity')
            folder.mkdir(mode=0o700)
            service = CapacityService(args.jar, folder)
            services.append(service)
            if hashlib.file_digest(service.jar.open('rb'), 'sha256').hexdigest() != report['jarSha256']:
                raise AssertionError('运行副本与验收产物摘要不符')
            service.server_arguments = budget_arguments(limited)
            actual = service.data('create', args.nodes, args.fanout)
            expected = dict(people=args.nodes, artifacts=args.nodes, knows=(args.nodes - 1) * args.fanout + 3, uses=args.nodes)
            if any(actual.get(key) != value for key, value in expected.items()):
                raise AssertionError('源端可见行数与生成规则不一致')
            report['source'] = actual
            service.start()
            schema = json.loads((ROOT / 'examples/graph-analytics/schema.json').read_text())
            for group in ("vertices", "edges"):
                for mapping in schema[group].values():
                    mapping["database"] = service.database
            status, _ = service.request(service.api, 'PUT', '/graphs/' + GRAPH + '/schema?expectedVersion=0', schema)
            if status != 200:
                raise AssertionError('发布规模图映射失败')
            if limited:
                report['boundaryChecks'] = boundary_checks(service, args.nodes)
            else:
                aggregation_results = {}
                for case in cases:
                    _, summary = query(service, case, 'rest', tracked=True)
                    if case['group'] == 'aggregation':
                        if summary['mode'] != 'sql' or summary['sqlExecutions'] != 1:
                            raise AssertionError('聚合模板不再是单SQL下推')
                        status, body = service.request(service.api, 'POST', '/graphs/' + GRAPH + '/query',
                            {'cypher': case['cypher'], 'parameters': {}})
                        if status != 200:
                            raise AssertionError('完整补零报告输入读取失败')
                        aggregation_results[case['id'].removeprefix('aggregate-')] = json.loads(body)
                    with service.bolt_driver.session(database=GRAPH) as session:
                        query(service, case, 'bolt', session)
                    report['validation'].append(dict(id=case['id'], protocols=['rest', 'bolt'], summary=summary))
                assembled = ANALYTICS.assemble(aggregation_results)
                if assembled['vertexCount'] != 2 * args.nodes or assembled['edgeCount'] != len(fixture.edges) or assembled['selfLoops'] != 1:
                    raise AssertionError('完整补零报告总量不符')
                report['zeroDegreeVertices'] = sum(row['totalDegree'] == 0 for row in assembled['vertices'])
                if report['zeroDegreeVertices'] != 2:
                    raise AssertionError('孤立点未完整补零')
                for group in ('reachability', 'aggregation'):
                    selected = [case for case in cases if case['group'] == group]
                    report.setdefault('warmup', {})[group] = warm_up(service, selected)
                    for clients in args.clients:
                        result = load(service, selected, clients, args.seconds)
                        result['group'] = group
                        report['windows'].append(result)
                        (output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
                        print(json.dumps({key: result[key] for key in ('group', 'clients', 'status', 'successfulRequestsPerSecond', 'busyPercent')}), flush=True)
                        if (result['errors'] or not result['coverageComplete'] or result['elapsedSeconds'] < args.seconds
                                or result['maxSampleGapSeconds'] is None or result['maxSampleGapSeconds'] > 3):
                            raise AssertionError('结果、覆盖或资源证据不完整，停止本轮且保留原失败')
            samples = drain_samples(service)
            require_drained(service, samples[-1])
            report.setdefault('drained', []).append({'limited': limited, 'samples': samples})
            service.close()
            services.remove(service)
        report['measurementComplete'] = True
        report['status'] = ('PASSED_SCOPED_CAPACITY' if all(window['status'] == 'PASS' for window in report['windows'])
                            else 'FAILED_BUSY_PROTECTION')
    except Exception as error:
        import traceback
        primary_error = error
        report.update(status='FAILED', failureType=type(error).__name__)
        # 输出目录仅当前用户可读；原始诊断不进入正式文档或可分享摘要。
        (output / 'failure.log').write_text(traceback.format_exc())
    finally:
        cleanup_errors = []
        for service in reversed(services):
            try:
                service.close()
            except Exception as error:
                cleanup_errors.append(type(error).__name__)
        report['cleanup'] = 'PASSED' if not cleanup_errors else cleanup_errors
        if cleanup_errors:
            report['status'] = 'FAILED_CLEANUP'
        (output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    if primary_error is not None or report['status'] != 'PASSED_SCOPED_CAPACITY':
        raise SystemExit('3A验收失败，结构化报告已保留；不重试业务请求')
    print('3A指定规模短窗及边界验收通过', flush=True)


if __name__ == '__main__':
    main()
