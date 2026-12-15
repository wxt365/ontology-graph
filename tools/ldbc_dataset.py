"""将 SNB v1 MergeForeign CSV 的全部所需分片流式转换，同时建立独立 SQLite 结果对照。"""
from collections import defaultdict, deque
from contextlib import closing
from datetime import date, datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import sqlite3


HEADERS = {
    "person": "id|firstName|lastName|gender|birthday|creationDate|locationIP|browserUsed|place",
    "place": "id|name|url|type|isPartOf",
    "post": "id|imageFile|creationDate|locationIP|browserUsed|language|content|length|creator|Forum.id|place",
    "comment": "id|creationDate|locationIP|browserUsed|content|length|creator|place|replyOfPost|replyOfComment",
    "person_knows_person": "Person.id|Person.id|creationDate",
}
TABLES = {
    "person": ("snb_person", "id,first_name,last_name,gender,birthday,created,ip,browser,city"),
    "place": ("snb_city", "id"),
    "post": ("snb_post", "id,creator"),
    "comment": ("snb_comment", "id,creator,parent,created,content"),
    "person_knows_person": ("snb_knows", "id,src,dst,created"),
}
QUERY_HASHES = {
    "IS1": "313fccbebf9ff29880d15514984ddf48d77f921908d1bd42b7b9626bd96479dc",
    "IS3": "424bda25c79699433d5cf6a18893b6431980155a573a97220867c00be547d323",
    "IS5": "28d461db14b3817cfe00140fbabc7f7af796a2661b8c2492d8cf950ffce40fcd",
    "IC8": "d393a6d23e5162a4894a4629f9cc18aed69f61c1e6f683b04a2630a26135c357",
    "IC13": "1fc0927090f33b336890090b5ffe65fcd6e40ae90fb8b572173fe239f0689d07",
}
DDL = """
CREATE TABLE snb_person(id INTEGER PRIMARY KEY,first_name TEXT,last_name TEXT,gender TEXT,
 birthday TEXT,created TEXT,ip TEXT,browser TEXT,city INTEGER);
CREATE TABLE snb_city(id INTEGER PRIMARY KEY);
CREATE TABLE snb_post(id INTEGER PRIMARY KEY,creator INTEGER);
CREATE TABLE snb_comment(id INTEGER PRIMARY KEY,creator INTEGER,parent INTEGER,created TEXT,content TEXT);
CREATE TABLE snb_knows(id TEXT PRIMARY KEY,src INTEGER,dst INTEGER,created TEXT);
CREATE VIEW snb_message AS SELECT id,creator FROM snb_post UNION ALL SELECT id,creator FROM snb_comment;
CREATE INDEX post_creator ON snb_post(creator);
CREATE INDEX comment_creator ON snb_comment(creator);
CREATE INDEX comment_parent ON snb_comment(parent);
CREATE INDEX knows_src ON snb_knows(src);
CREATE INDEX knows_dst ON snb_knows(dst);
"""


def digest(path):
    value = hashlib.sha256()
    with Path(path).open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            value.update(chunk)
    return value.hexdigest()


def integer(value):
    if not re.fullmatch(r"[0-9]+", value) or not 0 <= int(value) <= 9223372036854775807:
        raise ValueError("LDBC ID 必须为非负 64 位整数")
    return int(value)


def timestamp(value):
    parsed = datetime.fromisoformat(value)
    if parsed.tzinfo is None:
        raise ValueError("源时间必须显式指定时区")
    if parsed.microsecond % 1000:
        raise ValueError("源时间超出毫秒精度")
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def transform(kind, values, identity):
    if kind == "person":
        return [integer(values[0]), *values[1:4], date.fromisoformat(values[4]).isoformat(),
                timestamp(values[5]), *values[6:8], integer(values[8])]
    if kind == "place":
        return [integer(values[0])] if values[3] == "city" else None
    if kind == "post":
        return [integer(values[0]), integer(values[8])]
    if kind == "comment":
        if bool(values[8]) == bool(values[9]):
            raise ValueError("评论必须恰好有一个回复端点")
        return [integer(values[0]), integer(values[6]), integer(values[8] or values[9]),
                timestamp(values[1]), values[4]]
    if kind == "person_knows_person":
        return [identity, integer(values[0]), integer(values[1]), timestamp(values[2])]
    raise ValueError("未知源类型")


def prepare(root, output):
    root, output = Path(root).resolve(), Path(output).resolve()
    output.mkdir(parents=True, exist_ok=False)
    manifest = {"format": "SNB-v1-CsvMergeForeign-StringDateFormatter", "tables": {}, "files": []}
    # Connection上下文只提交/回滚事务，closing负责在成功或异常后真正关闭数据库。
    with closing(sqlite3.connect(output / "oracle.sqlite")) as db, db:
        db.executescript(DDL)
        for kind, (table, fields) in TABLES.items():
            folder = "static" if kind == "place" else "dynamic"
            files = sorted(path for path in (root / folder).glob(kind + "_*.csv")
                           if re.fullmatch(re.escape(kind) + r"_\d+_\d+\.csv", path.name))
            if not files:
                raise ValueError("缺少必需分片，类型=" + kind)
            columns = fields.split(",")
            total = 0
            with (output / (table + ".jsonl")).open("x", encoding="utf-8") as target:
                for path in files:
                    count, accepted, batch = 0, 0, []
                    relative = path.relative_to(root).as_posix()
                    with path.open(encoding="utf-8", newline="") as source:
                        if source.readline().rstrip("\r\n") != HEADERS[kind]:
                            raise ValueError("分片表头不兼容，文件=" + relative)
                        width = len(HEADERS[kind].split("|"))
                        for number, line in enumerate(source, 1):
                            values = line.rstrip("\r\n").split("|")
                            if len(values) != width:
                                raise ValueError("分片列数错误，文件=" + relative + "，行=" + str(number + 1))
                            count += 1
                            row = transform(kind, values, relative + ":" + str(number))
                            if row is None:
                                continue
                            accepted += 1
                            batch.append(row)
                            target.write(json.dumps(dict(zip(columns, row)), ensure_ascii=False) + "\n")
                            if len(batch) >= 2000:
                                db.executemany("INSERT INTO " + table + " VALUES (" + ",".join("?" for _ in row) + ")", batch)
                                batch.clear()
                        if batch:
                            db.executemany("INSERT INTO " + table + " VALUES (" + ",".join("?" for _ in columns) + ")", batch)
                    total += accepted
                    manifest["files"].append({"path": relative, "sha256": digest(path), "sourceRows": count,
                                              "selectedRows": accepted, "bytes": path.stat().st_size})
            manifest["tables"][table] = {"rows": total, "sha256": digest(output / (table + ".jsonl"))}
            db.commit()
        checks = {
            "messageIds": "SELECT COUNT(*)-COUNT(DISTINCT id) FROM snb_message",
            "personCity": "SELECT COUNT(*) FROM snb_person p LEFT JOIN snb_city c ON p.city=c.id WHERE c.id IS NULL",
            "postCreator": "SELECT COUNT(*) FROM snb_post m LEFT JOIN snb_person p ON m.creator=p.id WHERE p.id IS NULL",
            "commentCreator": "SELECT COUNT(*) FROM snb_comment m LEFT JOIN snb_person p ON m.creator=p.id WHERE p.id IS NULL",
            "commentParent": "SELECT COUNT(*) FROM snb_comment c LEFT JOIN snb_message m ON c.parent=m.id WHERE m.id IS NULL",
            "knowsEndpoints": "SELECT COUNT(*) FROM snb_knows e LEFT JOIN snb_person a ON e.src=a.id LEFT JOIN snb_person b ON e.dst=b.id WHERE a.id IS NULL OR b.id IS NULL",
        }
        manifest["quality"] = {name: db.execute(sql).fetchone()[0] for name, sql in checks.items()}
        if any(manifest["quality"].values()):
            raise ValueError("源数据身份或端点校验失败")
    (output / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n")
    return manifest


SQL = {
    "IS1": "SELECT p.first_name AS firstName,p.last_name AS lastName,p.birthday AS birthday,p.ip AS locationIP,p.browser AS browserUsed,c.id AS cityId,p.gender AS gender,p.created AS creationDate FROM snb_person p JOIN snb_city c ON p.city=c.id WHERE p.id=?",
    "IS3": "SELECT f.id AS personId,f.first_name AS firstName,f.last_name AS lastName,k.created AS friendshipCreationDate FROM snb_person f JOIN snb_knows k ON (k.src=? AND k.dst=f.id) OR (k.dst=? AND k.src=f.id) ORDER BY friendshipCreationDate DESC,personId ASC",
    "IS5": "SELECT p.id AS personId,p.first_name AS firstName,p.last_name AS lastName FROM snb_message m JOIN snb_person p ON m.creator=p.id WHERE m.id=?",
    "IC8": "SELECT p.id AS personId,p.first_name AS personFirstName,p.last_name AS personLastName,c.created AS commentCreationDate,c.id AS commentId,c.content AS commentContent FROM snb_message m JOIN snb_comment c ON c.parent=m.id JOIN snb_person p ON c.creator=p.id WHERE m.creator=? ORDER BY commentCreationDate DESC,commentId ASC LIMIT 20",
}


def normal_rows(rows, columns):
    def value(cell, column):
        if column in ("creationDate", "friendshipCreationDate", "commentCreationDate") and isinstance(cell, str):
            parsed = datetime.fromisoformat(cell)
            return parsed.replace(tzinfo=parsed.tzinfo or timezone.utc).astimezone(timezone.utc).isoformat(timespec="milliseconds")
        return cell
    return [[value(cell, columns[index]) for index, cell in enumerate(row)] for row in rows]


def distances(adjacency, source):
    found, queue = {source: 0}, deque([source])
    while queue:
        node = queue.popleft()
        for target in adjacency[node]:
            if target not in found:
                found[target] = found[node] + 1
                queue.append(target)
    return found


def build_cases(prepared, reference):
    """从初始快照分层选择参数，避免套用带更新序列的官方预期结果。"""
    cases = []
    with closing(sqlite3.connect(Path(prepared) / "oracle.sqlite")) as db, db:
        people = [row[0] for row in db.execute("SELECT id FROM snb_person ORDER BY id")]
        adjacency = defaultdict(set)
        for src, dst in db.execute("SELECT src,dst FROM snb_knows"):
            adjacency[src].add(dst)
            adjacency[dst].add(src)
        ranked = sorted(people, key=lambda person: (len(adjacency[person]), person))
        selected = sorted({ranked[int((len(ranked) - 1) * q)] for q in (0, .1, .5, .9, 1)})

        def add(operation, parameters, bindings, expected=None, group="degree-stratified"):
            family = "short" if operation.startswith("IS") else "complex"
            path = Path(reference) / "cypher/queries" / ("interactive-" + family + "-" + operation[2:] + ".cypher")
            if digest(path) != QUERY_HASHES[operation]:
                raise ValueError("查询模板与固定提交不一致，操作=" + operation)
            text = path.read_text()
            query = text[text.index("MATCH"):].strip()
            if expected is None:
                cursor = db.execute(SQL[operation], bindings)
                columns = [column[0] for column in cursor.description]
                rows = cursor.fetchall()
            else:
                columns, rows = expected
            cases.append({"id": operation + "-" + str(len(cases)), "operation": operation, "group": group,
                          "cypher": query, "parameters": parameters, "columns": columns, "rows": normal_rows(rows, columns),
                          "sql": SQL.get(operation), "bindings": bindings})

        for person in selected:
            add("IS1", {"personId": person}, [person])
            add("IS3", {"personId": person}, [person, person])
            add("IC8", {"personId": person}, [person])
        # 帖子和评论分别取头、中、尾，核对共享 Message 身份的两种来源。
        for table in ("snb_post", "snb_comment"):
            size = db.execute("SELECT COUNT(*) FROM " + table).fetchone()[0]
            for offset in sorted({0, size // 2, size - 1}):
                message = db.execute("SELECT id FROM " + table + " ORDER BY id LIMIT 1 OFFSET ?", [offset]).fetchone()[0]
                add("IS5", {"messageId": message}, [message], group=table)
        pairs = {}
        for source in selected:
            found = distances(adjacency, source)
            for target in people:
                distance = found.get(target, -1)
                pairs.setdefault(distance, (source, target))
        for distance, (source, target) in sorted(pairs.items()):
            add("IC13", {"person1Id": source, "person2Id": target}, [],
                (["shortestPathLength"], [[distance]]), group="distance-" + str(distance))
    return cases
