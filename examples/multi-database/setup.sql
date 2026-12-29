-- 只在独立测试实例上运行，遇错停止。三个库必须是新库，单副本用于本机演示。
CREATE DATABASE db_a;
CREATE DATABASE db_b;
CREATE DATABASE db_c;

CREATE TABLE db_a.entity (id BIGINT, name VARCHAR(32))
UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES("replication_num"="1");

CREATE TABLE db_b.entity (id BIGINT, name VARCHAR(32))
UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES("replication_num"="1");

CREATE TABLE db_c.links (edge_id BIGINT, origin_id BIGINT, target_id BIGINT)
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");

INSERT INTO db_a.entity VALUES (1, 'A');
INSERT INTO db_b.entity VALUES (1, 'B');
INSERT INTO db_c.links VALUES (10, 1, 1);
