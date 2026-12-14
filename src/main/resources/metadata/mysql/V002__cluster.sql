CREATE TABLE og_cluster_version
(
    singleton_id INTEGER PRIMARY KEY,
    version      INTEGER NOT NULL,
    CHECK (singleton_id = 1)
) ENGINE=InnoDB;
CREATE TABLE og_cluster_node
(
    node_name   VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    instance_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    state       VARCHAR(16) CHARACTER SET ascii                   NOT NULL,
    lease_until TIMESTAMP(3)                                      NOT NULL
) ENGINE=InnoDB;
CREATE TABLE og_execution_owner
(
    subject_hash VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
    graph_name   VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
    execution_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
    instance_id  VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
    request_path VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reserved     BOOLEAN                                            NOT NULL DEFAULT FALSE,
    expires_at   TIMESTAMP(3)                                       NOT NULL,
    PRIMARY KEY (subject_hash, graph_name, execution_id),
    INDEX        og_execution_owner_instance(instance_id),
    INDEX        og_execution_owner_expiry(expires_at)
) ENGINE=InnoDB;
INSERT INTO og_cluster_version(singleton_id, version)
VALUES (1, 1);
