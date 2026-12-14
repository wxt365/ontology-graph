#!/usr/bin/env python3
"""只读验证已发布协作演示图；不加载源数据、不保存草稿、不发布或重试。"""
import argparse
import base64
from decimal import Decimal
import json
import os
from pathlib import Path
import re
import urllib.error
import urllib.request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--url', default='http://127.0.0.1:8080')
    parser.add_argument('--graph', default='modern')
    args = parser.parse_args()
    if not re.fullmatch(r'[a-z][a-z0-9-]{0,63}', args.graph):
        parser.error('图标识不合法')
    headers = {'Content-Type': 'application/json'}
    user = os.environ.get('GRAPH_HTTP_USER', '')
    if user:
        credentials = (user + ':' + os.environ.get('GRAPH_HTTP_PASSWORD', '')).encode()
        headers['Authorization'] = 'Basic ' + base64.b64encode(credentials).decode()
    def call(path, data=None):
        request = urllib.request.Request(args.url.rstrip('/') + path,
            data=None if data is None else json.dumps(data, ensure_ascii=False).encode(),
            method='GET' if data is None else 'POST', headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.load(response, parse_float=Decimal)
        except urllib.error.HTTPError as error:
            raise RuntimeError(f'HTTP {error.code}: {error.read().decode()}') from error
    def query(cypher):
        result = call(f'/graphs/{args.graph}/query', {'cypher': cypher, 'parameters': {}})
        assert not result['truncated'], '演示结果不应被截断'
        return result['rows']
    expected = {'person': 4, 'software': 2, 'team': 2, 'project': 3, 'release': 4, 'issue': 5}
    for label, count in expected.items():
        assert query(f'MATCH (n:{label}) RETURN count(n)') == [[count]], label
    assert query('MATCH ()-[r]->() RETURN count(r)') == [[43]], '关系总数'
    queries = json.loads(Path(__file__).with_name('queries.json').read_text())
    row_counts = [1, 8, 6, 5, 2, 1, 1, 5, 2]
    for index, item in enumerate(queries):
        rows = query(item['cypher'])
        assert len(rows) == row_counts[index], (item['name'], rows)
        if 'expectedScalar' in item:
            assert rows == [[item['expectedScalar']]], rows
        if index == 5:
            assert rows == [[4, Decimal('46.00')]], rows
        print(f'通过：{item["name"]}，{len(rows)}行')
    published = call(f'/graphs/{args.graph}/schema')
    draft = call(f'/workbench/api/graphs/{args.graph}/draft')['content']
    for kind in ['vertices', 'edges']:
        assert set(published['schema'][kind]) == set(draft['schema'][kind]), kind
        assert all(info.get('displayName') for info in draft['editor'][kind].values()), '中文显示名称缺失'
    print(f'协作演示通过：version {published["version"]}，6类点/20个顶点，11类边/43条关系')


if __name__ == '__main__':
    main()
