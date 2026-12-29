"""阶段3B～3D双协议短窗及独占进程恢复演练。只使用已有Doris和本轮拥有的随机库。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import threading
import time
from urllib.parse import quote
import uuid

from doris_performance import metric
from ldbc_acceptance import LatencyHistogram, drain_samples
from phase3_capacity import CapacityService, budget_arguments, preflight, require_drained
from phase3_graph_fixture import GRAPH, ROOT, element_id

OBSERVED = 'MATERIALIZED_OBSERVATION'
BASE = '/workbench/api/graphs/' + GRAPH + '/analysis/local/'
NODES = 20000
FANOUT = 4


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def request(service, method, path, body=None, expected=200):
    status, raw = service.request(service.api, method, path, body)
    value = json.loads(raw)
    require(status == expected, f'{method} {path} HTTP {status} {value.get("code")}')
    return value


def point(key, label='person'):
    return {'elementId': element_id(label, key)}


def operations():
    def call(proc, **options):
        return {'cypher': 'CALL algo.' + proc + '($options)',
                'parameters': {'options': dict(mappingVersion=1, **options)}}
    return {
        'cost': call('weightedShortestPath', source=point(0, 'stop'), target=point(128, 'stop'),
                     direction='OUT', relationshipType='links', weightProperty='cost'),
        'jaccard': call('jaccard', direction='OUT', relationshipTypes=['knows'],
                        pairs=[dict(left=point(1), right=point(2))]),
        'cycle': call('cycleDetection', vertices=[point(i) for i in range(64)], relationshipTypes=['knows']),
        'dag': call('cycleDetection', vertices=[point(i) for i in range(1, 65)], relationshipTypes=['knows']),
    }


def validate(name, columns, rows):
    require(len(rows) == 1 and len(rows[0]) == len(columns) and rows[0][-1] == OBSERVED, '返回行数或一致性错误')
    row = rows[0]
    if name == 'jaccard':
        require(columns == ['leftElementId', 'rightElementId', 'leftNeighbors', 'rightNeighbors',
                            'commonNeighbors', 'unionNeighbors', 'jaccard', 'inputConsistency'], '邻居列序错误')
        require(row[:-1] == [element_id('person', 1), element_id('person', 2), 4, 4, 3, 5, 0.6], '邻居集合错误')
        return
    if name == 'cost':
        require(columns == ['path', 'totalCost', 'found', 'inputDigest', 'inputConsistency'], '成本列序错误')
        require(row[1] == '8' and row[2] is True and re.fullmatch('[0-9a-f]{64}', row[3]), '成本错误')
        # 每步至多前进4，32条成本0.25的边抵达128，只有逐步前进4这一种最优顶点序列。
        path, expected = row[0], [element_id('stop', i) for i in range(0, 129, 4)]
    else:
        require(columns == ['hasCycle', 'cycle', 'topologicalOrder', 'inputDigest', 'inputConsistency'], '判环列序错误')
        require(re.fullmatch('v1:[0-9a-f]{64}', row[3]), '诱导图摘要错误')
        if name == 'dag':
            require(row[0] is False and row[1] is None and
                    row[2] == [element_id('person', i) for i in range(1, 65)], '拓扑顺序错误')
            return
        require(row[0] is True and row[2] is None, '未发现自环')
        path, expected = row[1], [element_id('person', 0)] * 2
    if isinstance(path, dict):
        ids = [v['elementId'] for v in path['vertices']]
        edges = [(e['source'], e['target']) for e in path['edges']]
    else:
        ids = [v.element_id for v in path.nodes]
        edges = [(e.start_node.element_id, e.end_node.element_id) for e in path.relationships]
    require(ids == expected and edges == list(zip(expected, expected[1:])), '路径顶点或有向边错误')


def execute(service, session, name, payload):
    if session is None:
        value = request(service, 'POST', '/graphs/' + GRAPH + '/query', payload)
        require(value['version'] == 1 and value['truncated'] is False, '版本变化或结果截断')
        validate(name, value['columns'], value['rows'])
    else:
        result = session.run(payload['cypher'], payload['parameters'])
        columns = list(result.keys())
        rows = [record.values() for record in result]
        result.consume()
        validate(name, columns, rows)


def reference(vertices, edges):
    """独立无向连通性参考，按分量最小完整身份生成每一行预期。"""
    adjacent = {key: [] for key in vertices}
    for a, b in edges:
        adjacent[a].append(b)
        adjacent[b].append(a)
    seen, rows = set(), []
    for seed in adjacent:
        if seed in seen:
            continue
        seen.add(seed)
        members = [seed]
        for node in members:
            for neighbor in adjacent[node]:
                if neighbor not in seen:
                    seen.add(neighbor)
                    members.append(neighbor)
        smallest = min(members)
        rows.extend([key, smallest, len(members)] for key in members)
    return sorted(rows)


def sf1_reference(folder):
    def records(path):
        with (folder / path).open() as stream:
            next(stream)
            for line in stream:
                yield line.split('|', 2)
    vertices = [element_id('person', int(row[0])) for row in records('person_0_0.csv')]
    edges = [(element_id('person', int(a)), element_id('person', int(b)))
             for a, b, _ in records('person_knows_person_0_0.csv')]
    require(len(set(vertices)) == len(vertices) == 9892 and len(edges) == 180623, '要求完整SF1 person/knows子集')
    return reference(vertices, edges)


def synthetic_reference():
    # 有向环连通所有活跃person，0号person连通所有活跃artifact。最后各有一个孤立点。
    group = [element_id(label, i) for label in ('person', 'artifact') for i in range(NODES - 1)]
    first = min(group)
    isolated = [element_id(label, NODES - 1) for label in ('person', 'artifact')]
    return sorted([[key, first, len(group)] for key in group] + [[key, key, 1] for key in isolated])


def submit(service, version):
    route = BASE + str(uuid.uuid4())
    body = dict(mappingVersion=version, vertexLabels=['person', 'artifact'] if version == 1 else ['person'],
                relationshipTypes=['knows', 'uses'] if version == 1 else ['knows'])
    request(service, 'PUT', route, body, 202)
    return route


def verify_job(service, route, expected, version):
    deadline = time.monotonic() + 310
    while True:
        status = request(service, 'GET', route)
        if status['state'] == 'SUCCEEDED':
            break
        require(status['state'] in ('QUEUED', 'LOADING', 'COMPUTING', 'WRITING') and time.monotonic() < deadline,
                f'作业未成功 {status["state"]} {status.get("failure")}')
        time.sleep(.05)
    require(status['consistency'] == OBSERVED and status['resultRows'] == len(expected)
            and status['components'] == len({row[1] for row in expected})
            and status['progress']['edges'] == (99998 if version == 1 else 180623), '作业统计不符')
    offset, cursor = 0, None
    while True:
        page = request(service, 'GET', route + '/results?limit=1000' +
                       ('&after=' + quote(cursor, safe='') if cursor else ''))
        rows = page['rows']
        require(page['inputDigest'] == status['inputDigest'] and page['mappingVersion'] == version
                and page['columns'] == ['elementId', 'componentId', 'componentSize']
                and rows and rows == expected[offset:offset + len(rows)], '分页结果与独立参考不符')
        offset += len(rows)
        cursor = page['nextAfter']
        if cursor is None:
            break
    require(offset == len(expected), '分量不完整')
    return status


def window(service, names, seconds, expected=None):
    """每个协议一个同步客户端。后台两份在途作业共用独立池，均完成后再提交下一批。"""
    cases = operations()
    jobs, samples = [], []
    gate = threading.Barrier(4 if expected else 3, timeout=10)
    deadline = 0

    def worker(bolt):
        hist = {name: LatencyHistogram() for name in names}
        session = service.bolt_driver.session(database=GRAPH) if bolt else None
        try:
            gate.wait()
            index = 0
            while time.monotonic() < deadline:
                name = names[index % len(names)]
                start = time.monotonic()
                execute(service, session, name, cases[name])
                hist[name].add((time.monotonic() - start) * 1000)
                index += 1
            require(all(h.count for h in hist.values()), '协议覆盖不完整')
            return time.monotonic(), {key: h.summary() for key, h in hist.items()}
        finally:
            if session:
                session.close()

    def background():
        gate.wait()
        while time.monotonic() < deadline:
            routes = [submit(service, 1), submit(service, 1)]
            for route in routes:
                status = verify_job(service, route, expected, 1)
                jobs.append(status['progress'])
                request(service, 'DELETE', route)

    with ThreadPoolExecutor(max_workers=3) as pool:
        clients = [pool.submit(worker, bolt) for bolt in (False, True)]
        work = pool.submit(background) if expected else None
        started = time.monotonic()
        deadline = started + seconds
        gate.wait()
        while time.monotonic() < deadline:
            samples.append(service.sample())
            time.sleep(min(1, max(0, deadline - time.monotonic())))
        result = [client.result() for client in clients]
        if work:
            work.result()
            require(len(jobs) >= 2, '没有完成配对作业')
    elapsed = max(end for end, _ in result) - started
    count = sum(value['count'] for _, hist in result for value in hist.values())
    return dict(seconds=elapsed, successes=count, qps=count / elapsed, rest=result[0][1],
                bolt=result[1][1], jobs=jobs, samples=samples)


def recover(service, expected, completed, original):
    # 只中断本工具创建的专用Java进程。Doris保持运行，复制独占分析卷到新目录。
    active = submit(service, 2)
    state = request(service, 'GET', active)['state']
    require(state in ('LOADING', 'COMPUTING', 'WRITING'), '未捕获在途作业')
    service.process.kill()
    service.process.wait(timeout=10)
    service.log.close()
    service.close_clients()
    service.ready = False
    folder = service.output
    for name in ('server.log', 'gc.log'):
        (folder / name).rename(folder / ('before-' + name))
    volume = folder / 'restored-analysis'
    shutil.copytree(folder / 'schemas-analysis', volume)
    service.server_arguments = budget_arguments() + ('--graph.analysis.state-dir=' + str(volume),)
    service.start()
    require(request(service, 'GET', active)['state'] == 'INTERRUPTED', '在途作业未标记中断')
    restored = verify_job(service, completed, expected, 2)
    require(original == restored, '恢复后成功状态改变')
    require(request(service, 'GET', BASE.removesuffix('/local/'))['instanceId'] != original['ownerInstance'], '未切换实例')
    return dict(before=state, after='INTERRUPTED', preservedRows=len(expected), sameOwner=True)


def measure(service, data, seconds, report):
    expected = synthetic_reference()
    sf1 = sf1_reference(data)
    source = service.data('create', NODES, FANOUT)
    report['source'] = source
    helper = service.data_helper
    try:
        service.data_helper = str(ROOT / 'tools/Phase3AnalysisData.java')
        service.data('analysis', data)
    finally:
        service.data_helper = helper
    service.start()
    schema = json.loads((ROOT / 'examples/graph-analytics/schema.json').read_text())
    for group in ("vertices", "edges"):
        for mapping in schema[group].values():
            mapping["database"] = service.database
    schema['vertices']['stop'] = dict(catalog='internal', database=service.database, table='cost_points', id='person_id', properties={})
    schema['edges']['links'] = dict(schema['edges']['knows'], table='cost_edges', to='stop',
                                   properties={'cost': 'cost'}) | {'from': 'stop'}
    request(service, 'PUT', '/graphs/' + GRAPH + '/schema?expectedVersion=0', schema)
    with service.bolt_driver.session(database=GRAPH) as session:
        for name, payload in operations().items():
            for connection in (None, session):
                execute(service, connection, name, payload)
    report['weighted'] = window(service, ['cost'], seconds)
    status, raw = service.request(service.management, 'GET', '/actuator/prometheus')
    require(status == 200, '未取得阶段耗时')
    for stage in ('load', 'validate', 'search', 'recover'):
        label = 'stage="' + stage + '"'
        count = metric(raw.decode(), 'ontograph_weighted_duration_seconds_count', label)
        total = metric(raw.decode(), 'ontograph_weighted_duration_seconds_sum', label)
        require(count == report['weighted']['successes'] + 2 and total is not None, '阶段计时缺失')
        report.setdefault('weightedMeanMsIncludingWarmup', {})[stage] = 1000 * total / count
    for key, rows in [('baseline', None), ('withWcc', expected)]:
        report[key] = window(service, ['jaccard', 'cycle', 'dag'], seconds, rows)
        print(key, report[key]['qps'], flush=True)
    schema = {'vertices': {'person': dict(catalog='internal', database=service.database, table='snb_people', id='id', properties={})},
              'edges': {'knows': dict(schema['edges']['knows'], table='snb_knows', id='id', src='src', dst='dst')}}
    request(service, 'PUT', '/graphs/' + GRAPH + '/schema?expectedVersion=1', schema)
    completed = submit(service, 2)
    job = verify_job(service, completed, sf1, 2)
    report['sf1'] = dict(rows=job['resultRows'], components=job['components'], progress=job['progress'])
    report['drained'] = drain_samples(service)
    require_drained(service, report['drained'][-1])
    report['recovery'] = recover(service, sf1, completed, job)
    # 读取保留结果不会访问业务库。用一条独立查询验证恢复后的在线服务并初始化惰性业务池。
    online = request(service, 'POST', '/graphs/' + GRAPH + '/query',
                     {'cypher': 'MATCH (p:person) RETURN count(p) AS total', 'parameters': {}})
    require(online['version'] == 2 and online['rows'] == [[len(sf1)]] and online['truncated'] is False,
            '恢复后的SF1在线查询不完整')
    report['afterRecovery'] = drain_samples(service)
    require_drained(service, report['afterRecovery'][-1])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', required=True, type=Path)
    parser.add_argument('--sf1-dynamic', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--seconds', type=int, default=30)
    args = parser.parse_args()
    if not 5 <= args.seconds <= 60 or os.getenv('GRAPH_PHASE3_DISPOSABLE') != 'true':
        parser.error('要求5～60秒，显式设置GRAPH_PHASE3_DISPOSABLE=true')
    preflight(os.environ['DORIS_TEST_URL'])
    folder = args.output.resolve()
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    service = CapacityService(args.jar, folder)
    report = dict(status='FAILED', cleanup='FAILED', productionCapacityAccepted=False,
                  jarSha256=hashlib.sha256(service.jar.read_bytes()).hexdigest())
    try:
        try:
            measure(service, args.sf1_dynamic.resolve(), args.seconds, report)
        finally:
            service.close()
            report['cleanup'] = 'PASSED'
        report['status'] = 'PASSED_LOCAL'
    finally:
        (folder / 'report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
