-- 人员与软件协作演示扩展，仅在独立演示库加载；先装入 examples/modern/doris.sql。
-- 不修改people/software/knows/created。新增表使用固定前缀，已存在时直接失败，避免覆盖。
CREATE TABLE collab_teams (team_id VARCHAR(32) NOT NULL, name VARCHAR(64), department VARCHAR(64))
UNIQUE KEY(team_id) DISTRIBUTED BY HASH(team_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_teams VALUES ('t-platform','平台研发组','技术平台'),('t-data','数据应用组','数据研发');
CREATE TABLE collab_projects (project_id VARCHAR(32) NOT NULL, name VARCHAR(128), status VARCHAR(32), budget DECIMAL(18,2), started_on DATE)
UNIQUE KEY(project_id) DISTRIBUTED BY HASH(project_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_projects VALUES ('p-graph','图分析工作台','进行中',300000.00,'2026-10-01'),('p-risk','风险关系分析','试运行',180000.00,'2026-10-15'),('p-observe','服务依赖观测','规划中',120000.00,'2026-11-01');
CREATE TABLE collab_releases (release_id VARCHAR(32) NOT NULL, version VARCHAR(32), status VARCHAR(32), released_on DATE)
UNIQUE KEY(release_id) DISTRIBUTED BY HASH(release_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_releases VALUES ('rel-lop-10','1.0.0','已发布','2026-10-20'),('rel-lop-11','1.1.0','已发布','2026-11-20'),('rel-ripple-20','2.0.0','已发布','2026-11-01'),('rel-ripple-21','2.1.0','候选版本',NULL);
CREATE TABLE collab_issues (issue_id VARCHAR(32) NOT NULL, title VARCHAR(160), severity VARCHAR(32), status VARCHAR(32), estimated_hours DECIMAL(8,2))
UNIQUE KEY(issue_id) DISTRIBUTED BY HASH(issue_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_issues VALUES ('i-101','复杂路径查询内存优化','高','处理中',16.00),('i-102','结果导出精度核对','中','待验证',8.00),('i-103','并发连接释放检查','高','待处理',12.00),('i-104','邻居展开交互优化','低','已解决',6.00),('i-105','升级后接口兼容验证','中','待处理',10.00);
CREATE TABLE collab_members (edge_id VARCHAR(32) NOT NULL, person_id VARCHAR(32), team_id VARCHAR(32), work_role VARCHAR(64), joined_on DATE)
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_members VALUES ('m1','v1','t-platform','技术负责人','2026-01-01'),('m2','v2','t-platform','后端工程师','2026-02-01'),('m3','v4','t-data','数据工程师','2026-01-15'),('m4','v6','t-data','测试工程师','2026-03-01');
CREATE TABLE collab_ownership (edge_id VARCHAR(32) NOT NULL, team_id VARCHAR(32), project_id VARCHAR(32), responsibility VARCHAR(64))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_ownership VALUES ('o1','t-platform','p-graph','研发交付'),('o2','t-data','p-risk','业务验证'),('o3','t-platform','p-observe','方案设计');
CREATE TABLE collab_participation (edge_id VARCHAR(32) NOT NULL, person_id VARCHAR(32), project_id VARCHAR(32), work_role VARCHAR(64), allocation DECIMAL(5,2))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_participation VALUES ('p1','v1','p-graph','架构设计',0.60),('p2','v2','p-graph','查询开发',0.80),('p3','v4','p-risk','数据分析',0.70),('p4','v6','p-risk','测试验证',0.50),('p5','v1','p-observe','方案评审',0.20),('p6','v4','p-graph','数据建模',0.30);
CREATE TABLE collab_usage (edge_id VARCHAR(32) NOT NULL, project_id VARCHAR(32), software_id VARCHAR(32), purpose VARCHAR(64))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_usage VALUES ('u1','p-graph','v3','图计算基础库'),('u2','p-risk','v5','关系分析服务'),('u3','p-risk','v3','底层遍历依赖'),('u4','p-observe','v5','依赖关系可视化');
CREATE TABLE collab_dependencies (edge_id VARCHAR(32) NOT NULL, source_id VARCHAR(32), target_id VARCHAR(32), constraint_version VARCHAR(32), reason VARCHAR(128))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_dependencies VALUES ('d1','v5','v3','1.1.x','复用底层图遍历能力');
CREATE TABLE collab_release_links (edge_id VARCHAR(32) NOT NULL, software_id VARCHAR(32), release_id VARCHAR(32), channel VARCHAR(32))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_release_links VALUES ('l1','v3','rel-lop-10','正式'),('l2','v3','rel-lop-11','正式'),('l3','v5','rel-ripple-20','正式'),('l4','v5','rel-ripple-21','候选');
CREATE TABLE collab_reporting (edge_id VARCHAR(32) NOT NULL, person_id VARCHAR(32), issue_id VARCHAR(32), reported_on DATE)
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_reporting VALUES ('r1','v6','i-101','2026-11-21'),('r2','v4','i-102','2026-11-22'),('r3','v2','i-103','2026-11-23'),('r4','v1','i-104','2026-11-24'),('r5','v6','i-105','2026-11-25');
CREATE TABLE collab_assignment (edge_id VARCHAR(32) NOT NULL, issue_id VARCHAR(32), person_id VARCHAR(32), responsibility VARCHAR(64))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_assignment VALUES ('a1','i-101','v1','性能修复'),('a2','i-102','v2','精度验证'),('a3','i-103','v2','连接检查'),('a4','i-104','v4','交互改进'),('a5','i-105','v1','兼容核对');
CREATE TABLE collab_impact (edge_id VARCHAR(32) NOT NULL, issue_id VARCHAR(32), release_id VARCHAR(32), impact VARCHAR(128))
UNIQUE KEY(edge_id) DISTRIBUTED BY HASH(edge_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO collab_impact VALUES ('f1','i-101','rel-lop-11','深路径查询峰值内存偏高'),('f2','i-102','rel-lop-11','需要验证高精度导出'),('f3','i-103','rel-ripple-20','并发资源释放需核对'),('f4','i-104','rel-ripple-20','交互修复已完成'),('f5','i-105','rel-ripple-21','候选版本发布前验证');
