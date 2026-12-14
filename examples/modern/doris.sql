CREATE TABLE people (person_id VARCHAR(32) NOT NULL, full_name VARCHAR(64), age INT)
UNIQUE KEY(person_id) DISTRIBUTED BY HASH(person_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE software (software_id VARCHAR(32) NOT NULL, title VARCHAR(64), lang VARCHAR(32))
UNIQUE KEY(software_id) DISTRIBUTED BY HASH(software_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE knows (edge_id VARCHAR(32) NOT NULL, source_id VARCHAR(32), target_id VARCHAR(32), weight DOUBLE)
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES ("replication_num"="1");
CREATE TABLE created LIKE knows;
INSERT INTO people VALUES ('v1','marko',29),('v2','vadas',27),('v4','josh',32),('v6','peter',35);
INSERT INTO software VALUES ('v3','lop','java'),('v5','ripple','java');
INSERT INTO knows VALUES ('e7','v1','v2',0.5),('e8','v1','v4',1.0);
INSERT INTO created VALUES ('e9','v1','v3',0.4),('e10','v4','v5',1.0),('e11','v4','v3',0.4),('e12','v6','v3',0.2);
