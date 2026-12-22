"""大结果负载的客户端进程隔离；避免HTTP解码/校验与Bolt消费争用同一个Python解释器。"""
from collections import Counter
import http.client
import multiprocessing
import os
import platform
from queue import Empty
from types import SimpleNamespace
import time

from ldbc_acceptance import LatencyHistogram, QueryBusy

# 固定客户端拉取批次用于同条件比较，与服务端行数和结果预算分别记录。
BOLT_FETCH_SIZE = 1000


def bolt_client_runtime():
    """记录客户端版本与实际加载的编解码实现，避免把客户端切换归因于服务端优化。"""
    import neo4j
    from neo4j._codec.packstream import v1
    from importlib.metadata import PackageNotFoundError, version
    try:
        extension = version('neo4j-rust-ext')
    except PackageNotFoundError:
        extension = None
    # 固定驱动版本的内部观测字段。版本变化而字段缺失时保留未知，不能仅凭已安装判定启用。
    def implementation(name):
        if not hasattr(v1, name):
            return 'unknown'
        value = getattr(v1, name)
        return None if value is None else getattr(value, '__module__', None) or 'unknown'
    pack, unpack = implementation('_rust_pack'), implementation('_rust_unpack')
    active = None if 'unknown' in (pack, unpack) else pack is not None and unpack is not None
    return dict(pythonVersion=platform.python_version(), driverVersion=neo4j.__version__,
                rustExtensionVersion=extension, rustAccelerationActive=active,
                packImplementation=pack, unpackImplementation=unpack, fetchSize=BOLT_FETCH_SIZE)


def worker(index, api, cases, deadline, start, stop, messages):
    from phase3_capacity import query
    for key in ('GRAPH_USER', 'GRAPH_PASSWORD', 'DORIS_TEST_URL'):
        os.environ.pop(key, None)
    protocol = ('rest', 'bolt')[index % 2]
    counts, reasons, histograms, errors = Counter(), Counter(), {}, []
    driver = connection = None
    runtime = None
    ready = False
    try:
        if protocol == 'rest':
            connection = http.client.HTTPConnection('127.0.0.1', api['http'], timeout=40)
            connection.connect()
        else:
            from neo4j import GraphDatabase
            driver = GraphDatabase.driver('bolt://127.0.0.1:' + str(api['bolt']), auth=None,
                max_connection_pool_size=1, max_transaction_retry_time=0, connection_timeout=3,
                connection_acquisition_timeout=5)
            driver.verify_connectivity()
            connection = driver.session(database='analytics', default_access_mode='READ', fetch_size=BOLT_FETCH_SIZE)
            runtime = bolt_client_runtime()
        messages.put(('ready', index, None))
        ready = True
        if not start.wait(60):
            raise TimeoutError('客户端启动同步超时')
        iteration = index
        while time.monotonic() < deadline.value and not stop.is_set():
            case = cases[iteration % len(cases)]
            name = protocol + '.' + case['id']
            outcome = 'success'
            try:
                elapsed, _ = query(SimpleNamespace(api=api['http']), case, protocol, connection)
                if name not in histograms:
                    histograms[name] = LatencyHistogram()
                histograms[name].add(elapsed)
            except QueryBusy as error:
                outcome = 'busy'
                reasons[protocol + '.' + error.reason] += 1
            except Exception as error:
                outcome = 'failed'
                errors.append(getattr(error, 'record', {'case': case['id'], 'protocol': protocol,
                                                       'failureType': type(error).__name__}))
                stop.set()
            counts[name + '.' + outcome] += 1
            iteration += 1
    except Exception as error:
        errors.append({'protocol': protocol, 'failureType': type(error).__name__, 'stage': 'client-lifecycle'})
        stop.set()
    finally:
        for resource in (connection, driver):
            if resource is not None:
                try:
                    resource.close()
                except Exception as error:
                    errors.append({'protocol': protocol, 'failureType': type(error).__name__, 'stage': 'client-close'})
        if not ready:
            messages.put(('ready', index, {'failureType': 'CLIENT_START_FAILED'}))
        messages.put(('result', index, dict(outcomes=dict(counts), busyReasons=dict(reasons),
                                           histograms=histograms, errors=errors, clientRuntime=runtime)))


def combine(results):
    counts, reasons, histograms, errors = Counter(), Counter(), {}, []
    for result in results:
        counts.update(result['outcomes'])
        reasons.update(result['busyReasons'])
        errors.extend(result['errors'])
        for name, value in result['histograms'].items():
            if name not in histograms:
                histograms[name] = LatencyHistogram()
            target = histograms[name]
            target.count += value.count
            target.total += value.total
            for index, count in enumerate(value.buckets):
                if count:
                    target.buckets[index] += count
    return counts, reasons, histograms, errors


def load(service, cases, clients, seconds):
    context = multiprocessing.get_context('spawn')
    start, stop = context.Event(), context.Event()
    deadline, messages = context.Value('d', 0), context.Queue()
    processes, results, samples = [], {}, []
    api = {'http': service.api, 'bolt': service.bolt_port}
    # 端口由独立服务启动后取得；不传递现有连接，子进程入口即移除Doris凭据。
    ready_deadline = time.monotonic() + 60
    try:
        for index in range(clients):
            process = context.Process(target=worker, args=(index, api, cases, deadline, start, stop, messages))
            process.start()
            processes.append(process)
        ready = set()
        while len(ready) < clients:
            if time.monotonic() > ready_deadline:
                raise TimeoutError('客户端进程未全部就绪')
            try:
                kind, index, value = messages.get(timeout=1)
            except Empty:
                if any(process.exitcode not in (None, 0) for process in processes):
                    raise RuntimeError('客户端进程启动失败')
                continue
            if kind != 'ready' or value is not None:
                raise RuntimeError('客户端连接准备失败')
            ready.add(index)
        samples.append(service.sample() | {'sampleMonotonic': time.monotonic()})
        wall_started = time.time()
        started = time.monotonic()
        deadline.value = started + seconds
        start.set()
        next_sample = started + 1
        while len(results) < clients:
            now = time.monotonic()
            if now > deadline.value + 45:
                raise TimeoutError('客户端负载收尾超过观察上限')
            try:
                kind, index, value = messages.get(timeout=max(.001, min(1, next_sample - now)))
                if kind != 'result' or index in results:
                    raise RuntimeError('客户端统计重复或格式不正确')
                results[index] = value
            except Empty:
                if any(process.exitcode not in (None, 0) for process in processes):
                    raise RuntimeError('客户端负载进程异常退出')
            now = time.monotonic()
            if now >= next_sample:
                sample = service.sample()
                sample['elapsedSeconds'] = now - started
                sample['sampleMonotonic'] = time.monotonic()
                samples.append(sample)
                next_sample = now + 1
        elapsed = time.monotonic() - started
        wall_elapsed = time.time() - wall_started
        samples.append(service.sample() | {'sampleMonotonic': time.monotonic()})
    finally:
        stop.set()
        start.set()
        join_deadline = time.monotonic() + 5
        for process in processes:
            process.join(max(0, join_deadline - time.monotonic()))
        forced = [process for process in processes if process.is_alive()]
        for process in forced:
            process.terminate()
        for process in forced:
            process.join(3)
        messages.close()
        if forced:
            raise RuntimeError('客户端进程未正常收尾，已停止本轮自有进程')
    if any(process.exitcode != 0 for process in processes):
        raise RuntimeError('客户端进程退出码非零')
    counts, reasons, histograms, errors = combine(results.values())
    success = sum(value for key, value in counts.items() if key.endswith('.success'))
    busy_percent = sum(reasons.values()) * 100 / sum(counts.values()) if counts else 0
    coverage = set(histograms) == {protocol + '.' + case['id'] for protocol in ('rest', 'bolt') for case in cases}
    gaps = [b['sampleMonotonic'] - a['sampleMonotonic'] for a, b in zip(samples, samples[1:])]
    passed = bool(success and not errors and coverage and elapsed >= seconds and busy_percent <= 10
                  and gaps and 0 <= max(gaps) <= 3)
    return dict(status='PASS' if passed else 'FAIL', clients=clients, configuredSeconds=seconds,
                clientIsolation='one-process-per-client', elapsedSeconds=elapsed, wallElapsedSeconds=wall_elapsed,
                successfulRequests=success,
                successfulRequestsPerSecond=success / elapsed, busyPercent=busy_percent, busyProtectionPercent=10,
                errors=errors, outcomes=dict(counts), busyReasons=dict(reasons), coverageComplete=coverage,
                boltClientRuntimes=[result['clientRuntime'] for result in results.values()
                                    if result.get('clientRuntime') is not None],
                latencies={key: value.summary() for key, value in histograms.items()}, samples=samples,
                maxSampleGapSeconds=max(gaps, default=None), exactInstantaneousPeaksMeasured=False)
