# 历史模型与映射对照

2026-12-11。历史页面可选择两个已提交版本，比较物理映射、模型说明、显示配置及逻辑模型的稳定 UUID。对照不更新草稿或发布版本。多库模式下读取历史详情会向 Doris 发送零行投影核权。恢复历史模型并重新发布仍遵循[发布恢复](model-publications.md)和[发布影响确认](publication-review.md)。

## 接口

`GET /workbench/api/graphs/{graph}/versions/comparison?fromVersion=1&toVersion=2`

沿用业务 HTTP 认证。版本为正的有符号 64 位整数，允许同版和反向比较；不存在或尚未提交的版本返回 404。格式非法、零、负数及溢出返回 400。读取时分别验证映射历史、发布关联与不可变模型摘要；关联缺失、模型损坏等返回 500，不回退到最新草稿。

响应包含 `graph`、`beforeVersion`、`afterVersion`、`beforeModelRevision`、`afterModelRevision`、`changes`。每项变化包含 `path/category/operation/before/after/risky`，字段口径复用发布差异。只有 Schema 的旧版本，其模型修订为 null，并明确未记录模型说明；不会根据最新模型补造历史说明，也不根据当前 Doris 元数据推测历史源列类型。

每个服务实例同时只允许一个历史对照请求，繁忙返回 503。最多 4096 项变化、完整 JSON 最多 8 MiB，超限整份返回结果限制错误，不返回貌似完整的部分差异；所有失败路径均释放比较额度。版本历史不删除时，分别读取的已提交版本保持不可变；本接口没有跨主机协调或历史自动清理合同。

## 页面

模型页展开“发布恢复与模型历史”，读取映射历史后查看某个版本，即可选择基准和目标版本。目标默认为本次已读取的当前版本；比较结果始终标注实际对照的两个版本和修订，当前版本继续前进不会改写已有报告。

差异每页展示 50 项。输入修改或读取失败时，旧报告保留并明确标识；切换历史模型或图后，旧请求的迟到响应不能覆盖新选择。比较不自动恢复草稿，也不自动提交或生成发布意向。

## 验证

```sh
mvn -Dtest=ModelComparisonTest,ModelComparisonDorisTest test
cd frontend
npm run test:model-comparison
```

真实 Doris 测试使用随机数据库；验证发布关联、同 Schema 不同说明、未发布草稿隔离、Schema-only 历史、映射变化、源表删除后仍可对照、认证/非法版本/损坏记录及额度释放。浏览器使用独立 modern 样例服务，验证真实超过 50 项的分页、同版/反向比较、旧说明缺失标识、失败保留、迟到响应隔离及草稿和当前版本不变。环境准备见[工作台验收](workbench.md)。
