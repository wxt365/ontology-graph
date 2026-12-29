"""PostgreSQL物理同步主备的同机模拟；先隔离旧主，再受控提升与切换，不模拟自动选主。"""
import concurrent.futures
from contextlib import closing
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
from urllib.parse import urlsplit
import uuid

from phase2_docker_faults import NODES
from phase2_metadata_cases import PublicationCases, business_manifest, read_business_manifest


ROOT = Path(__file__).resolve().parents[1]
DATABASE = "graph_meta_test_phase2"


def sql_literal(value):
    if not isinstance(value, str) or "\x00" in value:
        raise ValueError("SQL字面值不合法")
    return "'" + value.replace("'", "''") + "'"


def suppress_commit_response(origin, authorization, path, submission):
    """实际转发一次POST并读取上游200，随后关闭客户端连接而不发送任何HTTP响应。"""
    target = urlsplit(origin)
    if target.scheme != "http" or target.hostname != "127.0.0.1" or target.port is None:
        raise ValueError("仅允许本轮宿主回环服务")
    observed = []

    class DropResponse(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            if self.path != path or observed:
                self.send_error(404)
                return
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 65536:
                self.send_error(413)
                return
            body = self.rfile.read(length)
            if json.loads(body) != submission:
                self.send_error(400)
                return
            try:
                with closing(http.client.HTTPConnection(target.hostname, target.port, timeout=15)) as upstream:
                    upstream.request("POST", path, body=body, headers={"Authorization": authorization,
                                                                       "Content-Type": "application/json"})
                    response = upstream.getresponse()
                    data = response.read()
                    observed.append(dict(status=response.status, body=json.loads(data),
                                         sha256=hashlib.sha256(data).hexdigest()))
            except Exception as error:
                observed.append(dict(failure=type(error).__name__))
            finally:
                # 不发送响应头或正文，客户端无法取得上游的成功确认。
                self.close_connection = True
                try:
                    self.connection.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    with ThreadingHTTPServer(("127.0.0.1", 0), DropResponse) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        failure = None
        try:
            with closing(http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=15)) as client:
                client.request("POST", path, body=json.dumps(submission), headers={"Content-Type": "application/json"})
                try:
                    client.getresponse()
                except (http.client.RemoteDisconnected, ConnectionResetError) as error:
                    failure = type(error).__name__
        finally:
            server.shutdown()
            thread.join(timeout=5)
    if failure is None or len(observed) != 1 or observed[0].get("status") != 200:
        raise AssertionError("未同时确认单次上游提交成功及客户端响应丢失")
    return dict(clientFailure=failure, upstream=observed[0], forwardedRequests=1)


class MetadataFailover:
    def __init__(self, lab):
        self.lab = lab
        self.proxy = None
        self.sql_sequence = 0
        self.cases = PublicationCases(lab)
        self.restored_primary = False

    def entry_configuration(self, config):
        return config

    def sql(self, container, statement):
        self.sql_sequence += 1
        result = self.lab.docker("exec", "-i", "-e", "PGOPTIONS=-c statement_timeout=5000", container,
                                 "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-U", "graph_test", "-d", DATABASE,
                                 input=statement.encode(), check=False, timeout=15)
        (self.lab.private / ("pg-sql-" + str(self.sql_sequence) + ".log")).write_bytes(result.stdout + result.stderr)
        if result.returncode:
            raise RuntimeError("测试PostgreSQL命令失败，私有日志保留")
        return result.stdout.decode().strip()

    def metadata_host(self, node):
        if self.proxy is None:
            self.prepare_replication()
        return self.proxy

    def prepare_replication(self):
        lab = self.lab
        password = secrets.token_urlsafe(24)
        self.sql(lab.pg, "CREATE ROLE graph_replicator WITH REPLICATION LOGIN PASSWORD " + sql_literal(password) + ";")
        lab.docker("exec", "-i", lab.pg, "sh", "-c", 'cat >> "$PGDATA/pg_hba.conf"',
                   input=("\nhost replication graph_replicator " + str(lab.subnet) + " scram-sha-256\n").encode())
        self.sql(lab.pg, "SELECT pg_reload_conf();")
        script = lab.private / "start-replica.sh"
        script.write_text(r'''set -eu
if [ "${1:-}" != "replica-user" ]; then
    chown postgres:postgres "$PGDATA"
    chmod 700 "$PGDATA"
    exec gosu postgres /bin/sh "$0" replica-user
fi
umask 077
printf '%s:5432:replication:graph_replicator:%s\n' \
    "$GRAPH_REPLICATION_HOST" "$GRAPH_REPLICATION_PASSWORD" > /tmp/phase2-replication.pgpass
connection="host=$GRAPH_REPLICATION_HOST port=5432 user=graph_replicator"
connection="$connection passfile=/tmp/phase2-replication.pgpass application_name=phase2_standby"
pg_basebackup --dbname="$connection" --pgdata="$PGDATA" \
    --write-recovery-conf --wal-method=stream --checkpoint=fast
unset GRAPH_REPLICATION_PASSWORD
exec postgres -D "$PGDATA"
''')
        script.chmod(0o644)
        env = lab.environment("replica", {"GRAPH_REPLICATION_HOST": str(lab.subnet[2]),
                                           "GRAPH_REPLICATION_PASSWORD": password})
        self.standby = lab.prefix + "-metadata-standby"
        lab.run_container(self.standby, "postgres:16.15", 5, "--env-file", str(env), "--entrypoint", "/bin/sh",
                          "-v", str(script) + ":/run/phase2-start-replica.sh:ro",
                          command=("/run/phase2-start-replica.sh",))
        lab.wait(lambda: self.sql(self.standby, "SELECT pg_is_in_recovery();") == "t")
        lab.wait(lambda: self.sql(lab.pg, "SELECT state FROM pg_stat_replication "
                                         "WHERE application_name='phase2_standby';") == "streaming")
        self.sql(lab.pg, "ALTER SYSTEM SET synchronous_standby_names = 'FIRST 1 (phase2_standby)';")
        self.sql(lab.pg, "ALTER SYSTEM SET synchronous_commit = 'remote_apply';")
        self.sql(lab.pg, "SELECT pg_reload_conf();")
        lab.wait(lambda: self.sql(lab.pg, "SELECT sync_state FROM pg_stat_replication "
                                         "WHERE application_name='phase2_standby';") == "sync")
        assert self.sql(lab.pg, "SHOW synchronous_commit;") == "remote_apply"
        self.proxy = lab.prefix + "-metadata-writer"
        config = lab.output / "metadata-writer.cfg"
        config.write_text("global\n    maxconn 64\n    stats socket ipv4@0.0.0.0:9999 level admin\n"
                          "defaults\n    mode tcp\n    retries 0\n    no option redispatch\n"
                          "    timeout connect 3s\n    timeout client 360s\n    timeout server 360s\n"
                          "listen metadata_writer\n    bind 0.0.0.0:5432\n"
                          "    default-server inter 1s fall 2 rise 1\n"
                          "    server old-primary " + str(lab.subnet[2]) + ":5432 check\n"
                          "    server promoted " + str(lab.subnet[5]) + ":5432 check disabled\n")
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.admin_port = sock.getsockname()[1]
        lab.run_container(self.proxy, lab.args.haproxy_image, 4,
                          "-p", "127.0.0.1:" + str(self.admin_port) + ":9999",
                          "-v", str(config) + ":/usr/local/etc/haproxy/haproxy.cfg:ro")
        lab.record("synchronous-metadata-ready", commit="remote_apply", standbyState="sync",
                   promotion="先停止旧主，脚本受控提升", automaticElection=False)


    def manifest(self, container):
        value = read_business_manifest(lambda statement: self.sql(container, statement))
        if value["version"] >= 3:
            value["readerCapabilities"] = json.loads(self.sql(container,
                "SELECT coalesce(json_agg(capability ORDER BY capability),'[]'::json) FROM og_metadata_reader_floor;"))
        return value

    def admin(self, command):
        allowed = {"disable server metadata_writer/old-primary", "shutdown sessions server metadata_writer/old-primary",
                   "enable server metadata_writer/promoted"}
        if self.restored_primary:
            allowed.update({"disable server metadata_writer/promoted", "shutdown sessions server metadata_writer/promoted",
                            "enable server metadata_writer/old-primary"})
        if command not in allowed:
            raise ValueError("仅允许本轮已知后端的受控切换")
        with socket.create_connection(("127.0.0.1", self.admin_port), timeout=3) as connection:
            connection.sendall((command + "\n").encode())
            connection.shutdown(socket.SHUT_WR)
            result = connection.recv(65536)
        with (self.lab.private / "metadata-writer-admin.log").open("ab") as log:
            log.write(command.encode() + b"\n" + result)

    def promote(self):
        lab = self.lab
        if lab.pg not in lab.containers or self.standby not in lab.containers:
            raise AssertionError("拒绝对非本轮持有的元数据库执行故障动作")
        lab.docker("kill", lab.pg)
        assert lab.docker("inspect", lab.pg, "--format", "{{.State.Running}}").stdout.decode().strip() == "false"
        lab.record("old-metadata-primary-fenced", stopped=True)
        assert self.sql(self.standby, "SELECT pg_promote(true,10);") == "t"
        assert self.sql(self.standby, "SELECT pg_is_in_recovery();") == "f"
        self.admin("disable server metadata_writer/old-primary")
        self.admin("shutdown sessions server metadata_writer/old-primary")
        self.admin("enable server metadata_writer/promoted")
        lab.wait(lambda: any(row.get("svname") == "promoted" and row.get("status") == "UP"
                             for row in lab.stats(self.admin_port)), seconds=10)
        lab.record("metadata-standby-promoted", oldPrimaryRemainsStopped=True, automaticElection=False,
                   postPromotionReplication="当前单主降级；后续步骤重建同步副本并受控回切")

    def execute(self):
        lab = self.lab
        lab.report.update(scenario="metadata-failover", automaticElection=False, writerProxyIsSinglePoint=True)
        lab.prepare()
        lab.start_node("c")
        state = lab.scenario.base_phase()
        confirmed = self.cases.seed_confirmed()
        lost = self.cases.prepare_publication()
        dropped = suppress_commit_response(lab.scenario.urls["a"], lab.scenario.auth, lost["path"], lost["submission"])
        assert dropped["upstream"]["body"]["version"] == 1
        (lab.private / "suppressed-publication-response.json").write_text(json.dumps(dropped, ensure_ascii=False))
        lab.record("publication-response-suppressed", clientFailure=dropped["clientFailure"], forwardedRequests=1)
        uncommitted = self.cases.prepare_publication()
        self.fault_window(state, confirmed, lost, uncommitted)
        from phase2_metadata_formats import MetadataFormats
        formats = MetadataFormats(self)
        formats.prepare()
        self.rebuild_and_failback(confirmed)
        formats.verify()
        lab.bolt_probe("metadata-promoted", state)
        lab.resource_check()
        lab.report["status"] = "PASSED_LOCAL_SIMULATION"

    def remove_fenced_primary(self):
        """仅销毁本轮已停止的旧主，日志先归档；拒绝删除运行中或无所有权标记的容器。"""
        lab = self.lab
        if lab.pg != lab.prefix + "-metadata" or lab.pg not in lab.containers:
            raise AssertionError("旧主不属于本轮演练")
        info = json.loads(lab.docker("inspect", lab.pg, "--format", "{{json .}}").stdout)
        if (info.get("State", {}).get("Running") is not False
                or info.get("Config", {}).get("Labels", {}).get("ontograph.phase2.run") != lab.run_id
                or not isinstance(info.get("Id"), str) or not info["Id"]):
            raise AssertionError("旧主未确认隔离或所有权不一致，禁止重建")
        logs = lab.docker("logs", lab.pg)
        (lab.private / "metadata-old-primary-before-rebuild.log").write_bytes(logs.stdout + logs.stderr)
        # 不使用-f；若检查后被意外启动，Docker应拒绝删除，停止本轮而非强删。
        lab.docker("rm", "-v", lab.pg)
        position = lab.containers.index(lab.pg)
        lab.containers.remove(lab.pg)
        lab.record("old-metadata-primary-removed-for-rebuild", oldContainer=info["Id"], originalLogsPreserved=True)
        return position

    def rebuild_and_failback(self, confirmed):
        lab, scenario = self.lab, self.lab.scenario
        if self.standby not in lab.containers or self.sql(self.standby, "SELECT pg_is_in_recovery();") != "f":
            raise AssertionError("重建来源必须是本轮已提升的权威主库")
        original = dict(line.split("=", 1) for line in (lab.private / "replica.env").read_text().splitlines())
        if not (lab.private / "start-replica.sh").is_file() or not original.get("GRAPH_REPLICATION_PASSWORD"):
            raise AssertionError("重建所需的本轮脚本或复制身份缺失")
        env = lab.environment("rebuilt-primary", {
            "GRAPH_REPLICATION_HOST": str(lab.subnet[5]),
            "GRAPH_REPLICATION_PASSWORD": original["GRAPH_REPLICATION_PASSWORD"]})
        position = self.remove_fenced_primary()
        # 重用原主地址，但从提升后的权威库全量重建，不把已隔离的旧数据重新投入写服务。
        lab.run_container(lab.pg, "postgres:16.15", 2, "--env-file", str(env), "--entrypoint", "/bin/sh",
                          "-v", str(lab.private / "start-replica.sh") + ":/run/phase2-start-replica.sh:ro",
                          command=("/run/phase2-start-replica.sh",))
        # 保留依赖的清理顺序：先结束查询实例，再删除恢复后的元数据库。
        lab.containers.remove(lab.pg)
        lab.containers.insert(position, lab.pg)
        lab.wait(lambda: self.sql(lab.pg, "SELECT pg_is_in_recovery();") == "t")
        lab.wait(lambda: self.sql(self.standby, "SELECT state FROM pg_stat_replication "
                                 "WHERE application_name='phase2_standby';") == "streaming")
        self.sql(self.standby, "ALTER SYSTEM SET synchronous_standby_names = 'FIRST 1 (phase2_standby)';")
        self.sql(self.standby, "ALTER SYSTEM SET synchronous_commit = 'remote_apply';")
        self.sql(self.standby, "SELECT pg_reload_conf();")
        lab.wait(lambda: self.sql(self.standby, "SELECT sync_state FROM pg_stat_replication "
                                 "WHERE application_name='phase2_standby';") == "sync")
        assert self.sql(self.standby, "SHOW synchronous_commit;") == "remote_apply"
        path = confirmed["base"] + "/queries/" + confirmed["query"]
        content = dict(confirmed["firstContent"], name="同步副本重建后新修订")
        assert scenario.request("b", path, "PUT", {
            "expectedRevision": 4, "mappingVersion": 1, "content": content})["revision"] == 5
        before = self.manifest(self.standby)
        assert self.manifest(lab.pg) == before, "remote_apply确认后的修订在重建副本不一致"
        lab.record("metadata-synchronous-replica-rebuilt", source="promoted", replica="rebuilt-original",
                   commit="remote_apply", confirmedRevision=5, documents=len(before["documents"]))
        if self.standby not in lab.containers or lab.pg not in lab.containers:
            raise AssertionError("拒绝操作非本轮拥有的元数据库")
        lab.docker("kill", self.standby)
        assert lab.docker("inspect", self.standby, "--format", "{{.State.Running}}").stdout.decode().strip() == "false"
        lab.record("promoted-metadata-primary-fenced-for-failback", stopped=True)
        assert self.sql(lab.pg, "SELECT pg_promote(true,10);") == "t"
        assert self.sql(lab.pg, "SELECT pg_is_in_recovery();") == "f"
        self.restored_primary = True
        self.admin("disable server metadata_writer/promoted")
        self.admin("shutdown sessions server metadata_writer/promoted")
        self.admin("enable server metadata_writer/old-primary")
        lab.wait(lambda: any(row.get("svname") == "old-primary" and row.get("status") == "UP"
                             for row in lab.stats(self.admin_port)), seconds=10)
        assert self.manifest(lab.pg) == before, "回切后已确认的正文、指针及读取门槛不一致"
        for node in NODES:
            lab.wait(lambda: scenario.request(node, path)["revision"] == 5)
            assert scenario.request(node, path)["content"] == content
        result = scenario.request("entry", confirmed["base"] + "/dashboards/" + confirmed["board"]
                                  + "/cards/people/execute", "POST", {"expectedRevision": 1})
        assert result["rows"] == [[4]] and result["version"] == 1
        lab.report["metadataRebuildAndFailback"] = "PASSED"
        lab.record("metadata-rebuild-and-failback-passed", confirmedRevision=5, fixedCardPreserved=True,
                   automaticElection=False, postFailbackReplication="故障窗口为单主，不声明持续双副本")

    def fault_window(self, route, confirmed, lost, uncommitted):
        lab, scenario = self.lab, self.lab.scenario
        graph = route["graph"] + "-meta-slow"
        path = "/graphs/" + graph + "/query"
        scenario.request("a", "/graphs/" + graph + "/schema?expectedVersion=0", "PUT", {
            "vertices": {"slow": {"catalog": "internal", "database": lab.database, "table": "cancel_slow", "id": "id",
                                   "properties": {"id": "id", "delayed": "delayed"}}}, "edges": {}})
        identifier, _ = scenario.reserve("a", graph, path)
        identities = {node: scenario.request(node, "/cluster/ready")["instanceId"] for node in NODES}
        before = self.manifest(lab.pg)
        (lab.output / "metadata-before.json").write_text(json.dumps(before, ensure_ascii=False, indent=2) + "\n")
        lsn = self.sql(lab.pg, "SELECT pg_current_wal_flush_lsn();")
        lab.wait(lambda: self.sql(self.standby, "SELECT pg_last_wal_replay_lsn()>=" + sql_literal(lsn)
                                 + "::pg_lsn;") == "t", seconds=10)
        lab.record("standby-replayed-confirmed-data", walMarker=lsn, documents=len(before["documents"]))
        lock_log = lab.private / "uncommitted-lock.log"
        with lock_log.open("wb") as log:
            locker = subprocess.Popen(["docker", "exec", "-i", lab.pg, "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
                                       "-U", "graph_test", "-d", DATABASE],
                                      stdin=subprocess.PIPE, stdout=log, stderr=log)
            try:
                statements = "BEGIN; SELECT 1 FROM og_metadata_graph WHERE graph_name="
                statements += sql_literal(uncommitted["graph"])
                statements += " FOR UPDATE; SELECT 'HELD:'||pg_backend_pid();\n"
                locker.stdin.write(statements.encode())
                locker.stdin.flush()
                lab.wait(lambda: "HELD:" in lock_log.read_text(), seconds=10)
                pid = int(lock_log.read_text().split("HELD:", 1)[1].strip().splitlines()[0])
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    slow = pool.submit(scenario.execute, "a", graph, path, {
                        "cypher": "MATCH (n:slow) WHERE n.delayed>=0 RETURN n.id", "parameters": {}},
                        identifier, identities["a"], 409)
                    scenario.until(lambda: scenario.status("a", graph, identifier),
                                   lambda value: value["state"] == "RUNNING")
                    pending = pool.submit(self.uncommitted_request, uncommitted)
                    blocked_sql = "SELECT count(*) FROM pg_stat_activity WHERE " + str(pid)
                    blocked_sql += "=ANY(pg_blocking_pids(pid)) AND datname=current_database();"
                    lab.wait(lambda: int(self.sql(lab.pg, blocked_sql)) == 1, seconds=3)
                    lab.record("publication-transaction-blocked-before-commit",
                               publication=uncommitted["publication"])
                    self.promote()
                    scenario.request("a", scenario.base(graph) + "/executions/" + identifier + "/cancel", "POST", {},
                                     {"X-Ontograph-Execution-Instance": identities["a"]})
                    scenario.until(lambda: scenario.status("a", graph, identifier),
                                   lambda value: value["state"] == "CANCELLED")
                    assert slow.result(timeout=10)["code"] == "QUERY_CANCELLED"
                    outcome = pending.result(timeout=15)
                    assert outcome["outcome"] != "success", outcome
                    lab.record("inflight-query-cancelled-during-metadata-switch", uncommittedOutcome=outcome)
            finally:
                try:
                    locker.stdin.close()
                except BrokenPipeError:
                    pass
                try:
                    locker.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    locker.kill()
                    locker.wait(timeout=5)
        after = self.manifest(self.standby)
        (lab.output / "metadata-after.json").write_text(json.dumps(after, ensure_ascii=False, indent=2) + "\n")
        assert before == after, "主备切换后的已确认业务文档、指针、图及冻结门槛不一致"
        lab.record("metadata-business-manifest-identical", documents=len(after["documents"]))
        for node in NODES:
            def healthy():
                value = lab.docker("exec", lab.prefix + "-" + node, "java", "-cp", "/app", "ClusterContainerProbe",
                                   "GET", "/actuator/health/readiness", "")
                return value.stdout.decode().split("\n", 1)[0] == "200"
            lab.wait(healthy)
            assert scenario.request(node, "/cluster/ready")["instanceId"] == identities[node]
        assert self.cases.snapshots(confirmed) == confirmed["snapshots"]
        assert scenario.request("b", lost["path"])["status"] == "COMMITTED"
        assert scenario.request("b", lost["path"])["version"] == 1
        assert scenario.request("b", uncommitted["path"])["status"] == "PREPARED"
        scenario.request("b", "/graphs/" + uncommitted["graph"] + "/schema", expected=404)
        result = scenario.request("entry", confirmed["base"] + "/dashboards/" + confirmed["board"]
                                  + "/cards/people/execute", "POST", {"expectedRevision": 1})
        assert result["rows"] == [[4]] and result["version"] == 1
        assert scenario.status("entry", graph, identifier, identities["a"])["state"] == "CANCELLED"
        query_path = confirmed["base"] + "/queries/" + confirmed["query"]
        updated = dict(confirmed["firstContent"], name="切换后新修订")
        assert scenario.request("b", query_path, "PUT", {
            "expectedRevision": 2, "mappingVersion": 1, "content": updated})["revision"] == 3
        assert scenario.request("c", query_path)["content"] == updated
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda node: self.cas_revision(node, query_path, updated), ("a", "b")))
        assert sorted(results) == [200, 409]
        assert scenario.request("c", query_path)["revision"] == 4
        assert scenario.request("c", query_path + "?revision=1")["content"] == confirmed["firstContent"]
        assert lab.docker("inspect", lab.pg, "--format", "{{.State.Running}}").stdout.decode().strip() == "false"
        lab.record("metadata-three-outcomes-and-new-writes-passed", confirmedPublicationPreserved=True,
                   suppressedResponseResolvedByOriginalId=True, uncommittedPublicationRemainsPrepared=True,
                   casWinnerCount=1, queryGenerationsUnchanged=True)

    def uncommitted_request(self, state):
        request = urllib.request.Request(self.lab.scenario.urls["a"] + state["path"], method="POST",
            data=json.dumps(state["submission"]).encode(),
            headers={"Authorization": self.lab.scenario.auth, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                assert response.status == 200
                return dict(outcome="success")
        except urllib.error.HTTPError as error:
            # 错误响应也持有连接，解码或判定失败时同样必须关闭。
            with error:
                body = json.load(error)
                (self.lab.private / "uncommitted-response.json").write_text(json.dumps(body, ensure_ascii=False))
                assert error.code == 503 and body.get("code") in {
                    "STORE_UNAVAILABLE", "SCHEMA_BUSY", "CLUSTER_NOT_ACCEPTING"}
                return dict(outcome="rejected", status=error.code, code=body["code"])
        except (OSError, http.client.HTTPException, ValueError) as error:
            return dict(outcome="transport-error", exception=type(error).__name__)

    def cas_revision(self, node, path, content):
        # 竞争的409是预期分支，不能将其他错误折叠成竞争失败。
        request = urllib.request.Request(self.lab.scenario.urls[node] + path, method="PUT",
            data=json.dumps({"expectedRevision": 3, "mappingVersion": 1, "content": content}).encode(),
            headers={"Authorization": self.lab.scenario.auth, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                assert response.status == 200
                return response.status
        except urllib.error.HTTPError as error:
            with error:
                assert error.code == 409
                return error.code
