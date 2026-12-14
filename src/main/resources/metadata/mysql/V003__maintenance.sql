-- MySQL DDL隐式提交；先停止旧应用，备份元数据库，逐条执行并核实最后的版本标记。
CREATE TABLE og_metadata_maintenance
(
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    frozen_token VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin
) ENGINE=InnoDB;
INSERT INTO og_metadata_maintenance(singleton_id, frozen_token)
VALUES (1, NULL);
UPDATE og_metadata_version
SET version=2
WHERE singleton_id = 1
  AND version = 1;
