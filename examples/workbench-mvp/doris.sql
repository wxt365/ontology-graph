-- 仅用于独立验收数据库；对应首版设计中的可选外键及共享身份统计场景。
CREATE TABLE mvp_customers (id BIGINT NOT NULL) UNIQUE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO mvp_customers VALUES (42);
CREATE TABLE mvp_orders (order_id BIGINT NOT NULL, customer_id BIGINT NULL) UNIQUE KEY(order_id)
DISTRIBUTED BY HASH(order_id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO mvp_orders VALUES (1,NULL),(2,42),(3,999);
-- 匿名订单保留为顶点；非空但失效的引用留在边源中供质量检查诊断。
CREATE VIEW mvp_placed_orders AS SELECT order_id,customer_id FROM mvp_orders WHERE customer_id IS NOT NULL;
CREATE TABLE mvp_people (id BIGINT NOT NULL) UNIQUE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO mvp_people SELECT CAST(number+1 AS BIGINT) FROM numbers("number"="100");
CREATE VIEW mvp_employees AS SELECT id FROM mvp_people WHERE id<=20;
CREATE TABLE mvp_sales (id BIGINT NOT NULL, gross_amount DECIMAL(18,2), net_amount DECIMAL(18,2)) UNIQUE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES("replication_num"="1");
INSERT INTO mvp_sales VALUES (1,120.00,100.00),(2,240.00,200.00);
