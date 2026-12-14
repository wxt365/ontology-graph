-- 在独立modern样例库中追加探索夹具；不改变原modern图的点边统计。
CREATE TABLE explore_edges LIKE knows;
INSERT INTO explore_edges VALUES
('p1','v1','v2',1),('p2','v1','v2',1),('p3','v1','v2',1),
('loop','v1','v1',1),('back','v2','v1',1);
CREATE VIEW explore_parallel AS SELECT * FROM explore_edges WHERE edge_id IN ('p1','p2','p3');
