-- 请在专用示例库中执行；同一个 local_id 在不同 site 下代表不同顶点。
CREATE TABLE people (
    site VARCHAR(32) NOT NULL,
    local_id LARGEINT NOT NULL,
    name VARCHAR(32)
) UNIQUE KEY(site, local_id)
DISTRIBUTED BY HASH(site, local_id) BUCKETS 1
PROPERTIES ('replication_num'='1');

CREATE TABLE relations (
    site VARCHAR(32) NOT NULL,
    local_id LARGEINT NOT NULL,
    source_site VARCHAR(32),
    source_id LARGEINT,
    target_site VARCHAR(32),
    target_id LARGEINT,
    weight INT
) UNIQUE KEY(site, local_id)
DISTRIBUTED BY HASH(site, local_id) BUCKETS 1
PROPERTIES ('replication_num'='1');

INSERT INTO people VALUES
('华北', 9223372036854775808, '张三'),
('华南', 9223372036854775808, '李四');

INSERT INTO relations VALUES
('关系', 1, '华北', 9223372036854775808, '华南', 9223372036854775808, 1),
('关系', 2, '华北', 9223372036854775808, '华南', 9223372036854775808, 2);
