#!/usr/bin/env python3
"""只读运行分析模板并按完整身份补齐零度节点；不建表、不发布、不保存资产或重试。"""
import argparse
import base64
from datetime import datetime, timezone
from decimal import Decimal
import json
import os
from pathlib import Path
import re
import urllib.error
import urllib.parse
import urllib.request


# 客户端报告的顶点数量保护，不修改服务端预算；可由--max-vertices显式调整。
DEFAULT_MAX_VERTICES = 100000


def templates():
    return json.loads(Path(__file__).with_name('queries.json').read_text())


def integer(value):
    if type(value) is not int or value < 0:
        raise ValueError('计数必须为非负整数')
    return value


def vertex(value):
    if not isinstance(value, dict) or value.get('type') != 'vertex':
        raise ValueError('分析结果必须返回规范顶点')
    identity = value.get('elementId')
    labels = value.get('labels')
    if not isinstance(identity, str) or not identity or not isinstance(value.get('id'), str):
        raise ValueError('顶点身份不完整')
    if not isinstance(labels, list) or not labels or not all(isinstance(label, str) for label in labels):
        raise ValueError('顶点标签不完整')
    return identity


def decimal_text(value):
    if isinstance(value, Decimal):
        return str(value)
    raise TypeError('报告包含不可序列化的值')


def assemble(results, max_vertices=DEFAULT_MAX_VERTICES):
    """只合并完整、同映射版本的结果；缺失、截断、重复身份或计数冲突均失败。"""
    if type(max_vertices) is not int or max_vertices < 1:
        raise ValueError('max-vertices必须为正整数')
    catalog = templates()
    if set(results) != {item['id'] for item in catalog}:
        raise ValueError('分析结果集合不完整')
    version = None
    for item in catalog:
        result = results[item['id']]
        if not isinstance(result, dict) or result.get('truncated') is not False:
            raise ValueError('分析结果不完整，不能补零或解释为零度节点')
        current = integer(result.get('version'))
        if current < 1 or version is not None and current != version:
            raise ValueError('分析期间映射版本不一致')
        version = current
        rows = result.get('rows')
        if result.get('columns') != item['columns'] or not isinstance(rows, list):
            raise ValueError('分析结果列或行格式不合法')
        if any(not isinstance(row, list) or len(row) != len(item['columns']) for row in rows):
            raise ValueError('分析结果行宽不合法')
    vertices = {}
    for row in results['vertices']['rows']:
        identity = vertex(row[0])
        if identity in vertices:
            raise ValueError('顶点清单出现重复身份')
        if len(vertices) >= max_vertices:
            raise ValueError('顶点清单超过客户端max-vertices上限')
        vertices[identity] = {'vertex': row[0], 'outDegree': 0, 'inDegree': 0, 'totalDegree': 0,
                              'incidentEdges': 0, 'outNeighbors': 0, 'inNeighbors': 0, 'neighbors': 0}
    for name, edge_field, neighbor_field in [('outgoing', 'outDegree', 'outNeighbors'),
                                              ('incoming', 'inDegree', 'inNeighbors'),
                                              ('incident', 'incidentEdges', 'neighbors')]:
        seen = set()
        for value, edges, neighbors in results[name]['rows']:
            identity = vertex(value)
            if identity not in vertices or identity in seen or vertices[identity]['vertex'] != value:
                raise ValueError('聚合顶点与完整清单不一致，不能补零')
            seen.add(identity)
            if integer(neighbors) > min(integer(edges), len(vertices)) or edges == 0 or neighbors == 0:
                raise ValueError('关系数和不同邻居数不一致')
            vertices[identity][edge_field] = edges
            vertices[identity][neighbor_field] = neighbors
    relationships = {}
    for kind in ('knows', 'uses'):
        rows = results[kind]['rows']
        if len(rows) != 1:
            raise ValueError('关系分布必须是完整单行聚合')
        edges, sources, targets = map(integer, rows[0])
        if max(sources, targets) > min(edges, len(vertices)) or (edges == 0) != (sources == targets == 0):
            raise ValueError('关系分布的身份计数不一致')
        if edges and (sources == 0 or targets == 0):
            raise ValueError('非空关系必须有起终点')
        relationships[kind] = dict(edges=edges, sources=sources, targets=targets)
    edge_count = sum(value['edges'] for value in relationships.values())
    if any(sum(row[field] for row in vertices.values()) != edge_count for field in ('outDegree', 'inDegree')):
        raise ValueError('关系分布与入/出度合计不一致，源数据可能在分析期间变化')
    self_loops = 0
    for row in vertices.values():
        row['totalDegree'] = row['inDegree'] + row['outDegree']
        loops = row['totalDegree'] - row['incidentEdges']
        if not 0 <= loops <= min(row['inDegree'], row['outDegree']):
            raise ValueError('自环与无向关联边计数不一致')
        if not max(row['inNeighbors'], row['outNeighbors']) <= row['neighbors'] <= row['inNeighbors'] + row['outNeighbors']:
            raise ValueError('无向邻居并集与入/出邻居数不一致')
        self_loops += loops
    return dict(mappingVersion=version, vertexCount=len(vertices), edgeCount=edge_count, selfLoops=self_loops,
                relationships=relationships, vertices=[vertices[key] for key in sorted(vertices)])


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, new_url):
        raise ValueError('不跟随重定向，请核对服务直连地址')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--url', default='http://127.0.0.1:8080')
    parser.add_argument('--graph', default='analytics')
    parser.add_argument('--max-vertices', type=int, default=DEFAULT_MAX_VERTICES)
    args = parser.parse_args()
    parsed = urllib.parse.urlsplit(args.url)
    if parsed.scheme not in ('http', 'https') or not parsed.netloc or parsed.username or parsed.password or parsed.query or parsed.fragment:
        parser.error('url必须是无凭据、查询和片段的HTTP服务地址')
    if not re.fullmatch(r'[a-z][a-z0-9-]{0,63}', args.graph) or args.max_vertices < 1:
        parser.error('图标识或max-vertices不合法')
    headers = {'Content-Type': 'application/json'}
    user, password = os.environ.get('GRAPH_HTTP_USER', ''), os.environ.get('GRAPH_HTTP_PASSWORD', '')
    if bool(user) != bool(password):
        parser.error('HTTP账号和密码须同时提供')
    if user:
        headers['Authorization'] = 'Basic ' + base64.b64encode((user + ':' + password).encode()).decode()
    opener = urllib.request.build_opener(NoRedirect())

    def call(path, data=None):
        request = urllib.request.Request(args.url.rstrip('/') + path, headers=headers,
            data=None if data is None else json.dumps(data, ensure_ascii=False).encode(),
            method='GET' if data is None else 'POST')
        try:
            with opener.open(request, timeout=30) as response:
                return json.load(response, parse_float=Decimal)
        except urllib.error.HTTPError as error:
            raise ValueError(f'服务返回HTTP {error.code}，分析终止且不重试') from error

    path = f'/graphs/{args.graph}'
    version = call(path + '/schema')['version']
    results = {item['id']: call(path + '/query', {'cypher': item['cypher'], 'parameters': item['parameters']})
               for item in templates()}
    report = assemble(results, args.max_vertices)
    if version != report['mappingVersion'] or version != call(path + '/schema')['version']:
        raise ValueError('分析期间映射已变化，请核对后重新发起')
    report.update(graph=args.graph, observedAt=datetime.now(timezone.utc).isoformat(),
                  timeBasis='多条只读查询的观察，非同一源数据快照；计数一致性检查不证明数据未变化')
    # 顶点属性可含精确DECIMAL；输出为十进制字符串，原图身份与整数计数不经浮点转换。
    print(json.dumps(report, ensure_ascii=False, default=decimal_text))


if __name__ == '__main__':
    main()
