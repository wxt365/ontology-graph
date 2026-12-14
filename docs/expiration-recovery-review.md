# 到期维护的只读恢复检查

2026-12-14。新增FILE及共享元数据库的恢复检查命令，在响应丢失、进程退出或重跑之前，核对当前冻结状态与原计划。检查不替换正文、不删除恢复标记、不解冻，也不将部分结果导出为新权威状态。

## 命令

保留原SOURCE、PLAN、TOKEN和PLAN_DIGEST，使用Java 21的固定部署包执行：

```sh
python3 tools/metadata_migration.py --jar "$JAR" \
  file-query-expiration-review "$STATE" "$SOURCE" "$PLAN" "$TOKEN" "$PLAN_DIGEST"

python3 tools/metadata_migration.py --jar "$JAR" \
  db-query-expiration-review "$SOURCE" "$PLAN" "$TOKEN" "$PLAN_DIGEST"
```

数据库凭据沿用原元数据库环境配置，不读取Doris连接。检查要求同TOKEN冻结，并完整校验源包、原计划、确认摘要及计划转换结果。FILE的源/状态隔离、计划在状态目录外及符号链接拒绝与[应用入口](file-query-expiration.md)共用。

检查无需声明目标读取能力，因为不会安装或转换任何数据；此处省略的能力声明不能沿用到apply命令。正式应用仍要求能力确认及完整重核。

## 报告

输出`METADATA_MIGRATION {JSON}`，包含digest和assessment。assessment绑定后端类型、原计划摘要、完整源/结果/观测文档摘要、恢复标记状态及文档计数，不含查询正文、参数、文档键、图名、路径、冻结TOKEN或数据库凭据。报告digest用于核对内容，不是签名或写入授权；相同字节与标记产生相同报告。

| state | 判断与后续操作 |
|---|---|
| ORIGINAL | 文档完整等于原源包，可在保持冻结及满足部署条件后使用原apply命令 |
| PARTIAL | 仅FILE、且恢复标记严格匹配；候选部分已替换，其余仍为原值，可使用原apply前向恢复 |
| COMPLETED | 文档完整等于核准结果；FILE标记可能尚在，仍需原apply核对、同步目录并清理标记 |
| CONFLICT | 存在其他变化，或部分结果缺少匹配FILE标记，或共享库出现部分结果；保持冻结，停止自动恢复 |

无候选时源与结果相同，按COMPLETED返回。共享库应用是单事务，检查不会把共享库的部分结果判为正常恢复进度。

`journal`为NONE、MATCHED或OTHER_OPERATION。OTHER_OPERATION表示可读取的标记与当前操作不一致，即使正文全部完成也返回CONFLICT。标记不可读、损坏JSON、符号链接或目录会直接失败，不伪造有效状态；不能通过移除标记重新解释部分结果。

`documents`分别统计：

- unchanged：非候选且与原值一致。
- awaiting、applied：候选仍为原值、或已经等于本计划结果。
- unexpected：已存在但既不是原值也不是核准结果。
- missing、extra：相对完整源文档集合的缺失项和额外项。

冲突时`resumable=false`，CLI在打印报告后非零退出；其他三个状态为true并正常退出。非法源包/计划、未冻结、错误TOKEN、读取超限、非法路径以及共享库存储摘要损坏等，直接抛错，不返回成功报告。未知正文只参与字节摘要与比较，不作为诊断正文返回。

## 观测边界

FILE在原维护锁内读取标记和全部业务文档；共享库复用冻结快照事务及维护闸门，按原存储摘要校验读取，不写业务表。FILE检查可能建立原有维护锁文件，计划与快照业务校验也会创建并清理私有临时目录；“只读”指不改业务文档、标记和冻结状态，不是无需文件系统操作。锁竞争和数据库不可用仍按原错误处理，不重试掩盖。

报告只代表这一轮观测，检查结束后锁已释放，其他操作者可能解冻或维护。`resumable=true`不证明兼容程序已全部部署，不授权解冻、切流或跳过能力检查；[FILE应用](file-query-expiration.md)和[共享库应用](database-query-expiration.md)会重新核对本次实际状态。检查也不补做应用完成所需的目录同步，因此不能用COMPLETED报告代替原FILE恢复命令。

本轮不增加自动清理、在线节点版本准入、正文逆向还原或删除功能，既有暂停演练和ENV/VAL状态保留。

## 验证入口

```sh
mvn -o -Dtest=ExpirationRecoveryTest,FileExpirationTest,DatabaseExpirationTest,SnapshotImportAdmissionTest,QueryExpirationBuildTest,QueryHistoryExpirationTest,MetadataMigrationTest,MetadataRetentionTest test
# 仅独立可丢弃元数据库，必须显式设置GRAPH_TEST_METADATA_*：
mvn -o -Dtest=DatabaseExpirationDatabaseTest,MetadataMigrationDatabaseTest test
```

FILE用例覆盖完整原状态/结果、三处进程退出、匹配/错误/损坏标记、无标记部分结果、异常/缺失/额外正文、路径/冻结/摘要门槛、无候选和CLI冲突退出，并逐文件证明检查未替换正文或清除标记。共享库用例覆盖独立连接池回读、回滚后的原状态、提交响应丢失后的完整结果、部分结果冲突和存储摘要损坏。合法Doris映射由元数据替身提供，不执行Doris业务查询。

本批未运行真实HTTP/Bolt/Doris或用户服务，未构建前端、替换验收进程或修改用户数据。进程退出验证不代替断电与磁盘持久性验收；在线节点版本准入、自动清理及完整生产发布仍未完成，既有ENV/VAL与暂停事项保留。
