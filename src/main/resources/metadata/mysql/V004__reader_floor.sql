-- 可选增量：MySQL DDL隐式提交，先停止不兼容程序并备份。此脚本仅准备表，版本仍为2。
-- 按同TOKEN冻结后，用db-reader-floor-enable在一个事务内写入要求并将版本提升到3。
CREATE TABLE og_metadata_reader_floor
(
    capability VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY
) ENGINE=InnoDB;
