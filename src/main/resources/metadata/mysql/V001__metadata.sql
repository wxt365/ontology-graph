CREATE TABLE og_metadata_version
(
    singleton_id INTEGER PRIMARY KEY,
    version      INTEGER NOT NULL,
    CHECK (singleton_id = 1)
) ENGINE=InnoDB;
CREATE TABLE og_metadata_graph
(
    graph_name VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY
) ENGINE=InnoDB;
CREATE TABLE og_metadata_document
(
    document_key VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    graph_name   VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    content_hash VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload      LONGBLOB                                          NOT NULL,
    CONSTRAINT og_metadata_document_graph_fk FOREIGN KEY (graph_name) REFERENCES og_metadata_graph (graph_name),
    INDEX        og_metadata_document_graph (graph_name)
) ENGINE=InnoDB;
INSERT INTO og_metadata_version(singleton_id, version)
VALUES (1, 1);
