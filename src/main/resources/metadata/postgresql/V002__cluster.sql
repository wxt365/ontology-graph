CREATE TABLE og_cluster_version
(
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    version      INTEGER NOT NULL
);
CREATE TABLE og_cluster_node
(
    node_name   VARCHAR(64) COLLATE "C" PRIMARY KEY,
    instance_id VARCHAR(36) COLLATE "C" NOT NULL UNIQUE,
    state       VARCHAR(16)             NOT NULL,
    lease_until TIMESTAMPTZ             NOT NULL
);
CREATE TABLE og_execution_owner
(
    subject_hash VARCHAR(64) COLLATE "C"  NOT NULL,
    graph_name   VARCHAR(64) COLLATE "C"  NOT NULL,
    execution_id VARCHAR(36) COLLATE "C"  NOT NULL,
    instance_id  VARCHAR(36) COLLATE "C"  NOT NULL,
    request_path VARCHAR(512) COLLATE "C" NOT NULL,
    reserved     BOOLEAN                  NOT NULL DEFAULT FALSE,
    expires_at   TIMESTAMPTZ              NOT NULL,
    PRIMARY KEY (subject_hash, graph_name, execution_id)
);
CREATE INDEX og_execution_owner_instance ON og_execution_owner (instance_id);
CREATE INDEX og_execution_owner_expiry ON og_execution_owner (expires_at);
INSERT INTO og_cluster_version(singleton_id, version)
VALUES (1, 1);
