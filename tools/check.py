#!/usr/bin/env python3
"""统一检查入口；数据库组显式选择，缺少环境或意外跳过均失败。不会运行容量、FE或跨主机演练。"""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
# 基线提交仅调整过JSON排版，语义与初始版本逐项相同；固定当前已复核的字节指纹。
# 禁止运行时自动接受当前文件，否则不能发现后续未经复核的基线修改。
CONTRACT_SHA = "d5b0a3f9c740e188657f1d811606895d517b9ce35bdd1db2663e74e70f8002f6"
ENV_GROUPS = {"DORIS_TEST_URL": "doris", "GRAPH_TEST_METADATA_DISPOSABLE": "metadata",
              "DORIS_LAYOUT_TEST_URL": "layout", "GRAPH_SOAK_TESTS": "soak", "LDBC_V1_DIR": "ldbc",
              "GRAPH_TEST_CLUSTER_DISPOSABLE": "cluster"}
REPORT = []


def run(command, env=None, cwd=ROOT, timeout=900):
    # 不记录含密码的环境值；调用方只能传无凭据的命令参数。
    subprocess.run(command, cwd=cwd, env=env, timeout=timeout, check=True)


def require(env, *names):
    missing = [name for name in names if not env.get(name)]
    if missing:
        raise RuntimeError("未配置环境变量：" + ", ".join(missing))


def elapsed(started, wall_started):
    """保留单调时钟和墙钟差异，供排查休眠或校时；差值本身不能确定原因。"""
    seconds = time.monotonic() - started
    wall_seconds = time.time() - wall_started
    return {"seconds": round(seconds, 3),
            "wallSeconds": round(wall_seconds, 3),
            "clockGapSeconds": round(wall_seconds - seconds, 3)}


def selectors(group):
    """按JUnit环境注解分组，混合类按方法选择；集成合同继承类保留全类执行。"""
    selected = []
    for path in sorted((ROOT / "src/test/java").rglob("*Test.java")):
        source = path.read_text()
        cls = re.search(r"\bclass\s+(\w+)", source)
        if not cls:
            continue
        class_env = re.findall(r'EnabledIfEnvironmentVariable\(named\s*=\s*"([^"]+)"', source[:cls.start()])
        methods = []
        for match in re.finditer(r"@(?:Test|ParameterizedTest|RepeatedTest|TestTemplate)\b(.*?)\bvoid\s+(\w+)\s*\(", source, re.S):
            conditions = class_env + re.findall(r'EnabledIfEnvironmentVariable\(named\s*=\s*"([^"]+)"', match[1])
            groups = {ENV_GROUPS.get(value, "unknown") for value in conditions}
            effective = "unit" if not groups else "metadata" if groups == {"metadata"} else "doris" if groups == {"doris"} else "excluded"
            if effective == group:
                methods.append(match[2])
        if methods:
            selected.append(cls[1] + "#" + "+".join(methods))
        elif re.search(r"extends\s+\w+Contract\b", source) and ("metadata" if class_env else "unit") == group:
            selected.append(cls[1])
    if not selected:
        raise RuntimeError("检查组没有可执行测试：" + group)
    return selected


def maven_tests(group, env):
    reports = ROOT / "target/surefire-reports"
    if reports.exists():
        shutil.rmtree(reports)
    selection = selectors(group)
    run(["mvn", "-B", "-Dtest=" + ",".join(selection), "test"], env)
    totals = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
    files = list(reports.glob("TEST-*.xml"))
    for path in files:
        suite = ET.parse(path).getroot()
        for key in totals:
            totals[key] += int(suite.get(key, "0"))
    if not files or not totals["tests"] or any(totals[key] for key in ("failures", "errors", "skipped")):
        raise RuntimeError("JUnit组未完整通过：" + json.dumps(totals))
    REPORT[-1]["junit"] = totals


def format_check():
    # 仓库保留现有紧凑Java与TS/JS风格；统一约束换行、尾空格及未解决冲突，不做全库机械排版。
    problems = []
    for folder in ("src/main", "src/test", "frontend/src", "frontend/test", "frontend/e2e", "tools"):
        for path in (ROOT / folder).rglob("*"):
            if not path.is_file() or path.suffix not in {".java", ".ts", ".tsx", ".mjs", ".py", ".yml"}:
                continue
            value = path.read_bytes()
            if b"\r" in value or value and not value.endswith(b"\n"):
                problems.append(str(path.relative_to(ROOT)) + ": 换行格式")
            for number, line in enumerate(value.splitlines(), 1):
                if line.rstrip(b" \t") != line or re.match(rb"^(<<<<<<< |=======|>>>>>>> )", line):
                    problems.append(f"{path.relative_to(ROOT)}:{number}: 尾空格或冲突标记")
    if problems:
        raise RuntimeError("\n".join(problems))
    run(["git", "diff", "--check"], {key: value for key, value in os.environ.items() if key != "GIT_CONFIG_COUNT"})
    assert hashlib.sha256((ROOT / "src/test/resources/planner/compiler-contract.json").read_bytes()).hexdigest() == CONTRACT_SHA, "固定编译合同基线改变"


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_ready(probe, process=None, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process and process.poll() is not None:
            raise RuntimeError("测试服务意外退出，请检查日志")
        try:
            if probe():
                return
        except (OSError, urllib.error.URLError):
            pass
        time.sleep(.25)
    raise RuntimeError("测试服务就绪超时")


@contextlib.contextmanager
def metadata_container(kind, env):
    suffix = uuid.uuid4().hex[:12]
    name, database, password = "graph-check-" + kind + "-" + suffix, "graph_meta_test_" + suffix, secrets.token_urlsafe(24)
    image, internal = ("postgres:16.15", 5432) if kind == "postgresql" else ("mysql:8.0.34", 3306)
    variables = {"POSTGRES_USER": "ontograph", "POSTGRES_PASSWORD": password, "POSTGRES_DB": database} if kind == "postgresql" else {"MYSQL_ROOT_PASSWORD": password, "MYSQL_DATABASE": database, "MYSQL_USER": "ontograph", "MYSQL_PASSWORD": password}
    # 凭据只写受限临时env文件，不出现在docker命令参数与检查报告中。
    with tempfile.TemporaryDirectory(prefix="graph-check-meta-") as temp:
        envfile = Path(temp) / "container.env"
        envfile.touch(mode=0o600); envfile.write_text("".join(f"{key}={value}\n" for key, value in variables.items()))
        started = False
        try:
            run(["docker", "run", "--rm", "-d", "--name", name, "--memory", "768m", "--env-file", str(envfile), "-p", f"127.0.0.1::{internal}", image], env)
            started = True
            address = subprocess.check_output(["docker", "port", name, str(internal) + "/tcp"], text=True).strip()
            check = ["docker", "exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "ontograph", "-d", database] if kind == "postgresql" else ["docker", "exec", name, "sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -e "SELECT 1"']
            wait_ready(lambda: subprocess.run(check, capture_output=True).returncode == 0)
            sql = b"\n".join((ROOT / "src/main/resources/metadata" / kind / file).read_bytes() for file in ("V001__metadata.sql", "V002__cluster.sql", "V003__maintenance.sql"))
            install = ["docker", "exec", "-i", name, "psql", "-h", "127.0.0.1", "-v", "ON_ERROR_STOP=1", "-U", "ontograph", "-d", database] if kind == "postgresql" else ["docker", "exec", "-i", name, "sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot "$MYSQL_DATABASE"']
            subprocess.run(install, input=sql, check=True, capture_output=True)
            yield dict(env, GRAPH_TEST_METADATA_DISPOSABLE="true", GRAPH_TEST_METADATA_URL=f"jdbc:{kind}://127.0.0.1:{address.rsplit(':',1)[1]}/{database}", GRAPH_TEST_METADATA_USER="ontograph", GRAPH_TEST_METADATA_PASSWORD=password)
        finally:
            if started:
                run(["docker", "stop", "--time", "5", name], env, timeout=30)


def browser_connector(jar, directory, env):
    """默认使用被测包内的同一驱动，避免构建升级后夹具仍悄悄加载旧版。"""
    override = env.get("WORKBENCH_JDBC_DRIVER_JAR")
    if override:
        connector = Path(override)
        if not connector.is_file():
            raise RuntimeError("配置WORKBENCH_JDBC_DRIVER_JAR为MySQL驱动jar")
        return connector
    import zipfile
    with zipfile.ZipFile(jar) as archive:
        names = [name for name in archive.namelist()
                 if name.startswith("BOOT-INF/lib/mysql-connector-j-") and name.endswith(".jar")]
        if len(names) != 1:
            raise RuntimeError("被测jar必须包含唯一MySQL驱动，不能猜测夹具使用的版本")
        connector = directory / Path(names[0]).name
        connector.write_bytes(archive.read(names[0]))
        return connector


@contextlib.contextmanager
def browser_service(env):
    require(env, "DORIS_TEST_URL", "GRAPH_USER", "GRAPH_PASSWORD", "JAVA_HOME")
    source = ROOT / "target/doris-graph-0.1.0-SNAPSHOT.jar"
    if not source.exists():
        raise RuntimeError("先运行package组生成含工作台的jar")
    if not env["DORIS_TEST_URL"].startswith("jdbc:mysql://"):
        raise RuntimeError("DORIS_TEST_URL必须为Doris MySQL协议根连接")
    database = "graph_ui_" + uuid.uuid4().hex
    java = str(Path(env["JAVA_HOME"]) / "bin/java")
    process = None
    with tempfile.TemporaryDirectory(prefix="graph-check-ui-") as temp:
        jar = Path(temp) / "application.jar"
        shutil.copyfile(source, jar); jar.chmod(0o444)
        connector = browser_connector(jar, Path(temp), env)
        helper = [java, "--class-path", str(connector), str(ROOT / "tools/WorkbenchUiDatabase.java")]
        http, management = port(), port()
        user, password = "ui-check", secrets.token_urlsafe(24)
        # 保留根JDBC查询参数，并让业务连接只访问本次随机库。
        base, mark, query = env["DORIS_TEST_URL"].partition("?")
        base = base.rstrip("/")
        if base.count("/") != 2:
            raise RuntimeError("DORIS_TEST_URL必须指向根连接，不能包含已有业务库")
        service_env = dict(env, GRAPH_JDBC_URL=base + "/" + database + (mark + query if mark else ""), GRAPH_HTTP_USER=user, GRAPH_HTTP_PASSWORD=password)
        logpath = ROOT / "target/check-browser-service.log"
        created = False
        try:
            # create中途失败仍删除已经分配的随机库。
            created = True
            run(helper + ["create", database], env)
            with logpath.open("w") as log:
                process = subprocess.Popen([java, "-jar", str(jar), f"--server.port={http}", f"--management.server.port={management}", "--graph.bolt.enabled=false", "--graph.cluster.enabled=false", "--server.address=127.0.0.1", "--management.server.address=127.0.0.1", "--graph.metadata.mode=FILE", f"--graph.state-dir={temp}/schemas", "--spring.main.banner-mode=off"], cwd=ROOT, env=service_env, stdout=log, stderr=log)
                def ready():
                    with urllib.request.urlopen(f"http://127.0.0.1:{management}/actuator/health/readiness", timeout=2) as response:
                        return response.status == 200 and json.load(response)["status"] == "UP"
                wait_ready(ready, process)
                yield dict(env, WORKBENCH_E2E_URL=f"http://127.0.0.1:{http}", WORKBENCH_E2E_DATABASE=database,
                           WORKBENCH_E2E_USER=user, WORKBENCH_E2E_PASSWORD=password)
        finally:
            if process:
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill(); process.wait(timeout=5)
            if created:
                run(helper + ["drop", database], env)


@contextlib.contextmanager
def static_browser_service(env):
    """确定性hook/传输异常只需要打包后的页面，不连接Doris或元数据库。"""
    dist = ROOT / "frontend/dist"
    if not (dist / "index.html").is_file():
        raise RuntimeError("先执行frontend组构建页面")
    with tempfile.TemporaryDirectory(prefix="graph-check-static-") as temp:
        (Path(temp) / "workbench").symlink_to(dist, target_is_directory=True)
        http = port()
        process = subprocess.Popen([sys.executable, "-m", "http.server", str(http), "--bind", "127.0.0.1", "--directory", temp], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            def ready():
                with urllib.request.urlopen(f"http://127.0.0.1:{http}/workbench/", timeout=2) as response:
                    return response.status == 200
            wait_ready(ready, process, seconds=10)
            yield dict(env, WORKBENCH_E2E_URL=f"http://127.0.0.1:{http}")
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill(); process.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--groups", default="format,frontend,unit", help="format,frontend,unit,package,postgresql,mysql,doris,browser,browser-mock")
    parser.add_argument("--metadata-containers", action="store_true", help="为所选PG/MySQL组自动创建并清理独立容器")
    parser.add_argument("--browser-cases", default="all", help="all或逗号分隔e2e文件名，不含.mjs")
    parser.add_argument("--report", default="target/check-report.json")
    args = parser.parse_args()
    groups = args.groups.split(",")
    allowed = {"format", "frontend", "unit", "package", "postgresql", "mysql", "doris", "browser", "browser-mock"}
    if not groups or set(groups) - allowed:
        parser.error("未知检查组")
    env = os.environ.copy()
    env.pop("GIT_CONFIG_COUNT", None)
    # 只保留显式分组对应的集成开关，普通组不受shell遗留压测变量影响。
    for name in ENV_GROUPS:
        env.pop(name, None)
    env["DORIS_TEST_URL"] = os.environ.get("DORIS_TEST_URL", "")
    try:
        for group in groups:
            entry = {"group": group, "status": "running"}; REPORT.append(entry)
            started = time.monotonic()
            wall_started = time.time()
            if group == "format":
                format_check()
            elif group == "frontend":
                run(["npm", "test"], env, ROOT / "frontend")
                run(["npm", "run", "build"], env, ROOT / "frontend")
            elif group == "unit":
                maven_tests("unit", env)
                run([sys.executable, "-m", "unittest", "discover", "-s", "tools", "-p", "test_*.py"], env)
            elif group == "package":
                run(["mvn", "-B", "-DskipTests", "clean", "package"], env)
                import zipfile
                with zipfile.ZipFile(ROOT / "target/doris-graph-0.1.0-SNAPSHOT.jar") as archive:
                    assert "BOOT-INF/classes/static/workbench/index.html" in archive.namelist(), "产物不含工作台"
                    assert not any(name.startswith("BOOT-INF/classes/") and (name.endswith("Test.class") or "compiler-contract.json" in name) for name in archive.namelist()), "测试内容误入产物"
            elif group in {"postgresql", "mysql"}:
                if args.metadata_containers:
                    with metadata_container(group, env) as configured:
                        maven_tests("metadata", configured)
                else:
                    configured = dict(env, **{name: os.environ.get(name, "") for name in ("GRAPH_TEST_METADATA_DISPOSABLE", "GRAPH_TEST_METADATA_URL", "GRAPH_TEST_METADATA_USER", "GRAPH_TEST_METADATA_PASSWORD")})
                    require(configured, "GRAPH_TEST_METADATA_URL", "GRAPH_TEST_METADATA_USER", "GRAPH_TEST_METADATA_PASSWORD")
                    if configured["GRAPH_TEST_METADATA_DISPOSABLE"] != "true" or not configured["GRAPH_TEST_METADATA_URL"].startswith(f"jdbc:{group}:") or "/graph_meta_test_" not in configured["GRAPH_TEST_METADATA_URL"]:
                        raise RuntimeError("需要对应类型的显式可丢弃graph_meta_test_库")
                    maven_tests("metadata", configured)
            elif group == "doris":
                require(env, "DORIS_TEST_URL", "GRAPH_USER", "GRAPH_PASSWORD")
                maven_tests("doris", env)
            elif group in {"browser", "browser-mock"}:
                service = static_browser_service if group == "browser-mock" else browser_service
                with service(env) as configured:
                    cases = sorted(path.stem for path in (ROOT / "frontend/e2e").glob("*.mjs") if not path.stem.endswith("helper")) if args.browser_cases == "all" else args.browser_cases.split(",")
                    if not cases:
                        raise RuntimeError("没有选择浏览器用例")
                    if group == "browser-mock":
                        cases = ["execution-recovery", "workflow-sessions", "read-boundaries"]
                    entry["cases"] = cases
                    entry["completedCases"] = []
                    for case in cases:
                        if not re.fullmatch(r"[a-z-]+", case) or not (ROOT / "frontend/e2e" / (case + ".mjs")).is_file():
                            raise RuntimeError("无效浏览器用例名")
                        print("浏览器用例：" + case, flush=True)
                        run(["node", "e2e/" + case + ".mjs"], configured, ROOT / "frontend", timeout=240)
                        entry["completedCases"].append(case)
            entry.update(status="passed", **elapsed(started, wall_started))
    except Exception as error:
        if REPORT:
            REPORT[-1].update(status="failed", error=str(error), **elapsed(started, wall_started))
        raise
    finally:
        output = ROOT / args.report
        output.parent.mkdir(parents=True, exist_ok=True)
        # 本入口不执行容量、持续负载或故障演练，不能替独立专项报告推断当前状态。
        output.write_text(json.dumps({"groups": REPORT, "productionAcceptance":
                                     "本报告仅覆盖所选检查组；容量、持续负载、FE及跨主机验收以独立专项报告为准"},
                                    ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
