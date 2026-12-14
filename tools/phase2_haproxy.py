"""从可信节点清单生成阶段2统一入口；认证值由HAProxy进程环境注入。"""
import argparse
import ipaddress
import json
from pathlib import Path
import re
from urllib.parse import urlsplit


def configuration(nodes, address="127.0.0.1", http_port=18080, bolt_port=17687, stats_socket=None):
    ipaddress.ip_address(address)
    for value in [http_port, bolt_port]:
        if type(value) is not int or not 1 <= value <= 65535:
            raise ValueError("入口端口必须为1到65535")
    if http_port == bolt_port or not isinstance(nodes, list) or not 2 <= len(nodes) <= 256:
        raise ValueError("需要2到256个节点及不同的HTTP/Bolt入口端口")
    peers = []
    names = set()
    for node in nodes:
        name, url, port = node["name"], urlsplit(node["http"]), node["boltPort"]
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,63}", name) or name in names:
            raise ValueError("节点名称不合法或重复")
        if (url.scheme != "http" or not url.hostname or not re.fullmatch(r"[A-Za-z0-9_.:-]+", url.hostname)
                or url.port is None or not 1 <= url.port <= 65535 or url.username is not None
                or url.password is not None or url.path not in ["", "/"] or url.query or url.fragment):
            raise ValueError("此入口模板需要含显式端口的可信HTTP根地址；TLS终止配置须按部署单独验证")
        if type(port) is not int or not 1 <= port <= 65535:
            raise ValueError("Bolt端口不合法")
        names.add(name)
        host = "[" + url.hostname + "]" if ":" in url.hostname else url.hostname
        peers.append((name, host, url.port, port))
    bind = "[" + address + "]" if ":" in address else address
    lines = [
        "global", "    maxconn 256", "    log stdout format raw local0", "",
        "defaults", "    log global", "    retries 0", "    no option redispatch",
        "    timeout connect 3s", "    timeout queue 2s", "    timeout client 360s", "    timeout server 360s", "",
        "frontend graph_http", "    mode http", f"    bind {bind}:{http_port}", "    timeout client 75s",
        "    timeout http-request 10s",
        "    acl execution_control path_reg ^/workbench/api/graphs/[^/]+/executions/",
        "    acl execution_id req.hdr(X-Ontograph-Execution-Id) -m found",
        "    acl instance_hint req.hdr(X-Ontograph-Execution-Instance) -m found",
        "    use_backend graph_control_nodes if execution_control",
        "    use_backend graph_accepted_nodes if execution_id or instance_hint",
        "    default_backend graph_http_nodes", "",
        "backend graph_http_nodes", "    mode http", "    balance roundrobin", "    timeout server 75s",
        "    option httpchk", '    http-check send meth GET uri /cluster/ready ver HTTP/1.1 hdr Host ontograph hdr Authorization "${GRAPH_CLUSTER_CHECK_AUTH}"',
        "    http-check expect status 200", "    default-server init-state fully-down inter 1s fall 2 rise 1",
    ]
    if stats_socket is not None:
        if not isinstance(stats_socket,str) or not re.fullmatch(r"/[A-Za-z0-9_./-]+",stats_socket):
            raise ValueError("统计套接字须为不含空白或配置字符的绝对路径")
        lines.insert(3,f"    stats socket {stats_socket} mode 600 level operator")
    lines += [f"    server {name} {host}:{http} check maxconn 32" for name, host, http, _ in peers]
    for backend, maximum in [("graph_control_nodes", 32), ("graph_accepted_nodes", 64)]:
        lines += ["", "backend " + backend, "    mode http", "    balance roundrobin", "    timeout server 75s",
                  "    option httpchk", '    http-check send meth GET uri /cluster/live ver HTTP/1.1 hdr Host ontograph hdr Authorization "${GRAPH_CLUSTER_CHECK_AUTH}"',
                  "    http-check expect status 200", "    default-server init-state fully-down inter 1s fall 2 rise 1"]
        lines += [f"    server {name} {host}:{http} check maxconn {maximum}" for name, host, http, _ in peers]
    lines += ["", "frontend graph_bolt", "    mode tcp", f"    bind {bind}:{bolt_port}", "    default_backend graph_bolt_nodes", "",
              "backend graph_bolt_nodes", "    mode tcp", "    balance roundrobin", "    option httpchk",
              '    http-check send meth GET uri /cluster/ready ver HTTP/1.1 hdr Host ontograph hdr Authorization "${GRAPH_CLUSTER_CHECK_AUTH}"',
              "    http-check expect status 200", "    default-server init-state fully-down inter 1s fall 2 rise 1"]
    lines += [f"    server {name} {host}:{bolt} check port {http} maxconn 32" for name, host, http, bolt in peers]
    # 不配置on-marked-down shutdown-sessions，排空期间保留既有Bolt连接。
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("nodes", type=Path, help="含nodes数组的JSON清单，不包含认证信息")
    parser.add_argument("output", type=Path)
    parser.add_argument("--address", default="127.0.0.1")
    parser.add_argument("--http-port", type=int, default=18080)
    parser.add_argument("--bolt-port", type=int, default=17687)
    parser.add_argument("--stats-socket")
    args = parser.parse_args()
    result = configuration(json.loads(args.nodes.read_text())["nodes"], args.address, args.http_port, args.bolt_port,args.stats_socket)
    args.output.write_text(result)


if __name__ == "__main__":
    main()
