"""从自有容器回环运维口采集连接占用；记录采样最大值，不冒充瞬时峰值。"""
import json
import math
import re
import shlex
import subprocess
import threading
import time
import uuid


METRICS = {
    ('hikaricp_connections_active', 'ontograph-doris'): 'businessActive',
    ('hikaricp_connections', 'ontograph-doris'): 'businessTotal',
    ('hikaricp_connections_active', 'ontograph-doris-health'): 'healthActive',
    ('hikaricp_connections', 'ontograph-doris-health'): 'healthTotal',
    ('ontograph_query_inflight', None): 'queryInflight',
    ('ontograph_doris_statements_active', None): 'dorisStatements',
    ('ontograph_doris_cancellations_active', None): 'dorisCancellations',
    ('ontograph_bolt_connections_active', None): 'boltConnections',
    ('ontograph_bolt_results_buffered', None): 'boltResultsBuffered',
    ('ontograph_bolt_rows_buffered', None): 'boltRowsBuffered',
}


def parse_resources(content):
    values = {}
    for line in content.splitlines():
        match = re.fullmatch(r'(\w+)(?:\{(.*)\})?\s+(\S+)', line)
        if not match:
            continue
        pool = re.search(r'(?:^|,)\s*pool="([^"]+)"(?:,|$)', match[2] or '')
        key = METRICS.get((match[1], pool[1] if pool else None))
        if key is None:
            continue
        try:
            value = float(match[3])
        except ValueError:
            raise ValueError('资源指标不是有效数值') from None
        if key in values or not math.isfinite(value) or value < 0 or not value.is_integer():
            raise ValueError('资源指标缺失、重复或不是有效非负整数')
        values[key] = int(value)
    if set(values) != set(METRICS.values()):
        raise ValueError('资源指标不完整，不得将缺失值补零')
    values['regularDorisTotal'] = values['businessTotal'] + values['healthTotal']
    return values


def summarize(samples, started, ended):
    selected = [row for row in samples if started <= row['at'] <= ended]
    points = [started, *(row['at'] for row in selected), ended]
    max_gap = max((right - left for left, right in zip(points, points[1:])), default=ended - started)
    return dict(sampleCount=len(selected), nominalIntervalSeconds=1,
                maxObservedGapSeconds=max_gap, coverageComplete=bool(selected) and max_gap <= 3,
                exactInstantaneousPeaksMeasured=False,
                sampledMaxima={key: max(row['values'][key] for row in selected)
                               for key in (*METRICS.values(), 'regularDorisTotal')} if selected else None)


class ResourceSamples:
    def __init__(self, lab, nodes, label, seconds):
        self.lab, self.nodes, self.label = lab, tuple(nodes), label
        self.limit = math.ceil(seconds) + 15
        if not self.nodes or len(set(self.nodes)) != len(self.nodes) or not 1 <= seconds <= 60 or any(node not in ('a', 'b', 'c') for node in nodes):
            raise ValueError('资源采样仅用于已知节点的有界窗口')
        self.states = {}

    def _read(self, state):
        frame = None
        try:
            for line in state['process'].stdout:
                line = line.rstrip('\n')
                if line == '__OG_RESOURCE_BEGIN__':
                    frame = []
                elif line == '__OG_RESOURCE_END__':
                    try:
                        state['samples'].append(dict(at=time.monotonic(), values=parse_resources('\n'.join(frame or []))))
                    except ValueError:
                        state['errors'].append('invalid-metrics')
                    state['ready'].set()
                    frame = None
                elif frame is not None and any(line.startswith(name) for name, _ in METRICS):
                    frame.append(line)
            if frame is not None:
                state['errors'].append('incomplete-frame')
        except (OSError, ValueError):
            state['errors'].append('sampling-read-failed')
        finally:
            state['ready'].set()

    def start(self):
        try:
            for node in self.nodes:
                name = self.lab.prefix + '-' + node
                if name not in self.lab.containers:
                    raise ValueError('拒绝采集非本轮容器')
                self.lab.docker('exec', name, 'sh', '-c', 'command -v wget')
                marker = '/tmp/og-resource-' + uuid.uuid4().hex
                # 持久exec只使用轻量wget；不为每秒每节点重复启动探针JVM。
                script = ('i=0; while [ "$i" -lt ' + str(self.limit) + ' ] && [ ! -f ' + shlex.quote(marker) + ' ]; do '
                          "printf '__OG_RESOURCE_BEGIN__\\n'; "
                          'wget -qO- -T 2 http://127.0.0.1:8081/actuator/prometheus || exit 1; '
                          "printf '\\n__OG_RESOURCE_END__\\n'; i=$((i+1)); sleep 1; done")
                stderr = (self.lab.private / ('resources-' + self.label + '-' + node + '.log')).open('w')
                try:
                    process = subprocess.Popen(['docker', 'exec', name, 'sh', '-c', script], stdout=subprocess.PIPE,
                                               stderr=stderr, text=True, bufsize=1)
                except BaseException:
                    stderr.close()
                    raise
                state = dict(process=process, stderr=stderr, marker=marker, name=name, samples=[], errors=[], ready=threading.Event())
                self.states[node] = state
                state['thread'] = threading.Thread(target=self._read, args=(state,), daemon=True)
                state['thread'].start()
            deadline = time.monotonic() + 5
            for state in self.states.values():
                if (not state['ready'].wait(max(0, deadline - time.monotonic())) or not state['samples'] or state['errors']):
                    raise RuntimeError('节点资源采样未就绪，不能开始完整证据窗口')
        except BaseException:
            self.stop()
            raise

    def stop(self):
        for state in self.states.values():
            try:
                self.lab.docker('exec', state['name'], 'touch', state['marker'])
                if state['process'].wait(timeout=5) != 0:
                    state['errors'].append('sampling-process-failed')
            except (OSError, RuntimeError, subprocess.TimeoutExpired):
                state['errors'].append('sampling-stop-failed')
                if state['process'].poll() is None:
                    state['process'].terminate()
                    try:
                        state['process'].wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        state['process'].kill()
                        try:
                            state['process'].wait(timeout=3)
                        except subprocess.TimeoutExpired:
                            state['errors'].append('sampling-process-not-reaped')
            state['thread'].join(timeout=3)
            if state['thread'].is_alive():
                state['errors'].append('sampling-reader-not-stopped')
            if not state['thread'].is_alive():
                state['process'].stdout.close()
            state['stderr'].close()

    def results(self, started, ended):
        result = {}
        for node, state in self.states.items():
            value = summarize(state['samples'], started, ended)
            value['errors'] = state['errors']
            value['coverageComplete'] = value['coverageComplete'] and not state['errors']
            result[node] = value
        path = self.lab.private / ('resources-' + self.label + '.json')
        path.write_text(json.dumps({node: state['samples'] for node, state in self.states.items()}, indent=2) + '\n')
        path.chmod(0o600)
        return result
