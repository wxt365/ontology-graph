"""3A规模夹具及独立参考结果；不调用引擎，也不从被测查询生成预期。"""
import base64
from collections import defaultdict, deque
import hashlib
import importlib.util
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
GRAPH = 'analytics'
SPEC = importlib.util.spec_from_file_location('analytics_report', ROOT / 'examples/graph-analytics/report.py')
ANALYTICS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ANALYTICS)


def element_id(label, key):
    def encoded(text):
        return base64.urlsafe_b64encode(str(text).encode()).decode().rstrip('=')
    return encoded(GRAPH) + '/v:' + label + ':' + encoded(key)


def fingerprint(rows, ordered=False):
    # JSON保留布尔/数字类型区别；聚合无ORDER BY，按整行规范表示比较多重集。
    values = [json.dumps(row, ensure_ascii=False, sort_keys=True, allow_nan=False,
                         separators=(',', ':')) for row in rows]
    if not ordered:
        values.sort()
    return hashlib.sha256(('\n'.join(values)).encode()).hexdigest()


class Fixture:
    def __init__(self, nodes, fanout):
        if type(nodes) is not int or not 129 <= nodes <= 50000 or type(fanout) is not int or not 1 <= fanout <= 16:
            raise ValueError('每标签顶点数须为129～50000，fanout须为1～16')
        self.nodes, self.fanout = nodes, fanout
        self.vertices = {(label, key): dict(type='vertex', elementId=element_id(label, key), id=str(key),
                                          labels=[label], properties={'name': label + '-' + str(key)})
                         for label in ('person', 'artifact') for key in range(nodes)}
        active = nodes - 1
        self.edges = [('knows', number, ('person', number // fanout),
                       ('person', (number // fanout + number % fanout + 1) % active))
                      for number in range(active * fanout)]
        # 保留有向环、平行边、自环、跨标签同ID与每标签一个孤立点。
        self.edges += [('knows', active * fanout, ('person', 0), ('person', 0)),
                       ('knows', active * fanout + 1, ('person', 0), ('person', 1))]
        self.edges += [('uses', key, ('person', 0), ('artifact', key)) for key in range(active)]
        self.edges += [('uses', active, ('person', 0), ('artifact', 0))]

    def reachable(self, sources, direction, types, hops):
        adjacency = defaultdict(set)
        for kind, _, source, target in self.edges:
            if kind not in types:
                continue
            if direction in ('OUT', 'BOTH'):
                adjacency[source].add(target)
            if direction in ('IN', 'BOTH'):
                adjacency[target].add(source)
        # 每个起点独立BFS后合并，不复刻被测的层内多源竞争实现。
        best = {}
        for source in set(sources):
            queue, distances = deque([source]), {source: 0}
            while queue:
                node = queue.popleft()
                if distances[node] == hops:
                    continue
                for neighbor in adjacency[node]:
                    if neighbor not in distances:
                        distances[neighbor] = distances[node] + 1
                        queue.append(neighbor)
            source_id = element_id(*source)
            for node, distance in distances.items():
                candidate = (distance, source_id)
                if node not in best or candidate < best[node]:
                    best[node] = candidate
        return sorted([[element_id(*node), distance, source] for node, (distance, source) in best.items()],
                      key=lambda row: (row[1], row[0]))

    def aggregates(self):
        results = {'vertices': [[value] for value in self.vertices.values()]}
        for direction, name in [('OUT', 'outgoing'), ('IN', 'incoming'), ('BOTH', 'incident')]:
            edges, neighbors = defaultdict(set), defaultdict(set)
            for kind, key, source, target in self.edges:
                pairs = ([(source, target)] if direction == 'OUT' else [(target, source)] if direction == 'IN'
                         else [(source, target), (target, source)])
                for node, other in pairs:
                    edges[node].add((kind, key))
                    neighbors[node].add(other)
            results[name] = [[self.vertices[node], len(values), len(neighbors[node])]
                             for node, values in edges.items()]
        for kind in ('knows', 'uses'):
            selected = [edge for edge in self.edges if edge[0] == kind]
            results[kind] = [[len(selected), len({edge[2] for edge in selected}), len({edge[3] for edge in selected})]]
        return results

    def cases(self):
        cases = []
        configurations = [
            ('single', [('person', 0)], 'OUT', ['knows'], 4),
            ('sources-32', [('person', key) for key in range(32)], 'BOTH', ['knows'], 3),
            ('sources-128', [('person', key) for key in range(128)], 'OUT', ['knows'], 4),
            ('high-degree', [('person', 0)], 'OUT', ['uses'], 1),
            ('mixed-labels', [('artifact', 1), ('artifact', 2), ('person', 2)], 'BOTH', ['knows', 'uses'], 2),
            ('deep-64', [('person', 0)], 'OUT', ['knows'], 64),
            ('zero-isolated', [('person', 0), ('person', self.nodes - 1), ('artifact', self.nodes - 1)], 'OUT', ['knows', 'uses'], 0),
        ]
        for name, sources, direction, types, hops in configurations:
            options = dict(mappingVersion=1, sources=[{'elementId': element_id(*value)} for value in sources],
                           direction=direction, relationshipTypes=types, maxHops=hops)
            cases.append(dict(id='reach-' + name, group='reachability', cypher='CALL algo.reachability($options)',
                              parameters={'options': options}, columns=['elementId', 'distance', 'sourceElementId'],
                              rows=self.reachable(sources, direction, types, hops), ordered=True))
        rows = self.aggregates()
        for item in ANALYTICS.templates():
            cases.append(dict(id='aggregate-' + item['id'], group='aggregation', cypher=item['cypher'],
                              parameters={}, columns=item['columns'], rows=rows[item['id']], ordered=False))
        for case in cases:
            case['expectedRows'] = len(case['rows'])
            case['expectedSha256'] = fingerprint(case.pop('rows'), case['ordered'])
        return cases
