CREATE TABLE analytics_people (person_id VARCHAR(32) NOT NULL, name VARCHAR(64))
UNIQUE KEY(person_id) DISTRIBUTED BY HASH(person_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE analytics_artifacts (artifact_id VARCHAR(32) NOT NULL, name VARCHAR(64))
UNIQUE KEY(artifact_id) DISTRIBUTED BY HASH(artifact_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE analytics_knows (edge_id VARCHAR(32) NOT NULL, source_id VARCHAR(32), target_id VARCHAR(32))
DUPLICATE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE analytics_uses LIKE analytics_knows;
INSERT INTO analytics_people VALUES ('A','人员A'),('B','人员B'),('C','人员C'),('D','孤立人员');
INSERT INTO analytics_artifacts VALUES ('B','软件B'),('Z','孤立软件');
INSERT INTO analytics_knows VALUES
('e1','A','B'),('e2','A','B'),('e2','A','B'),('e3','A','A'),('e4','B','A'),('e5','B','C'),
('dangling-target','A','MISSING'),('dangling-source','MISSING','A');
INSERT INTO analytics_uses VALUES ('e1','A','B');
