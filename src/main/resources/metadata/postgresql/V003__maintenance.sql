-- V001后执行；停止不支持冻结闸门的旧应用，再由部署账号升级。V002为集群专用增量。
BEGIN;
CREATE TABLE og_metadata_maintenance
(
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    frozen_token VARCHAR(36) COLLATE "C"
);
INSERT INTO og_metadata_maintenance(singleton_id, frozen_token)
VALUES (1, NULL);
UPDATE og_metadata_version
SET version=2
WHERE singleton_id = 1
  AND version = 1;
COMMIT;
