CREATE TABLE og_metadata_version
(
    singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
    version      INTEGER NOT NULL
);
CREATE TABLE og_metadata_graph
(
    graph_name VARCHAR(64) COLLATE "C" PRIMARY KEY
);
CREATE TABLE og_metadata_document
(
    document_key VARCHAR(512) COLLATE "C" PRIMARY KEY,
    graph_name   VARCHAR(64) COLLATE "C" NOT NULL REFERENCES og_metadata_graph (graph_name),
    content_hash VARCHAR(64)             NOT NULL,
    payload      BYTEA                   NOT NULL
);
CREATE INDEX og_metadata_document_graph ON og_metadata_document (graph_name);
INSERT INTO og_metadata_version(singleton_id, version)
VALUES (1, 1);
