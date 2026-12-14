"""使用部署jar执行元数据维护命令，不启动查询服务。凭据由环境注入。"""
import argparse
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path, help="固定且不被构建覆盖的完整部署jar")
    parser.add_argument("--java", default="java", help="Java 21可执行文件")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not args.jar.is_file() or not args.command:
        parser.error("必须指定部署jar和维护命令")
    result = subprocess.run([
        args.java, "-Dloader.main=org.ontograph.metadata.storage.MetadataMigration",
        "-cp", str(args.jar.resolve()), "org.springframework.boot.loader.launch.PropertiesLauncher", *args.command,
    ])
    raise SystemExit(result.returncode)


if __name__ == "__main__":
    main()
