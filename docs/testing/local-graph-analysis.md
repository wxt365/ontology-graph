# 阶段3C功能验收

验收对象为[有界共同邻居/Jaccard和有向诱导子图判环](../usage/local-graph-analysis.md)。复用现有Doris，在每次测试的随机库内建表，finally清理；不新增、重启或停止FE/BE。不把小图功能验收当作SF1、容量或生产长稳证明。

较大图上的短窗口与叠加 WCC 作业的对照见[联合验收](phase-3-analysis.md)。

## 可复用入口

Java21下从仓库根执行，不使用clean：

```sh
mvn -DskipWorkbench -Dtest=LocalGraphProceduresTest,DependencyAnalysisTest,LocalGraphAnalysisTest,LocalAnalysisExecutionTest,LocalAnalysisAssetsTest test
```

测试Doris时由环境注入根连接DORIS_TEST_URL及GRAPH_USER、GRAPH_PASSWORD，禁止把真实凭据写进提交文件：

```sh
mvn -DskipWorkbench -Dtest=LocalGraphAnalysisDorisTest test
```

`LocalGraphAnalysisDorisTest`覆盖两个过程的REST、官方Neo4j驱动完整消费、查询资产和固定卡片。低额度实例在同一随机库验证节点对、端点、邻居与边预算，以及结构化失败摘要和后续合法请求；不改变业务池大小。标准样例以两个身份域和重复行验证集合口径；另一个样例使用复合字符串/LARGEINT、主/子标签和重复成员行。

前端逻辑与含工作台打包：

```sh
npm --prefix frontend test
npm --prefix frontend run typecheck
mvn -DskipTests package
```

配置本机已有的Playwright浏览器（必要时通过WORKBENCH_CHROMIUM_PATH指定）和上述Doris环境后，运行真实工作台用例：

```sh
python3 tools/check.py --groups browser --browser-cases local-analysis --report target/local-analysis-browser.json
```

该入口创建独立Modern示例库并在结束后关闭专用应用、删除测试库。检查按需展开、三者中的指定点对相似度、诱导顶点选择、结果导出、交给编辑器、专用参数定义及查询保存。可结合既有`reachability,paths,cypher-editor`用例回归公共入口。报告与截图只写入target，不放正式文档目录。

## 判定矩阵

| 项目 | 通过条件 | 证据入口 |
| --- | --- | --- |
| 参数 | 固定过程、唯一同名参数、正整数版本、必填非空数组、未知/null拒绝；专用类型不能错配过程 | LocalGraphProceduresTest、LocalAnalysisAssetsTest |
| Jaccard | OUT/IN/BOTH与独立Set交并集参考一致；跨身份同ID不合并，平行边/重复行去重，自环与零邻居正确 | LocalGraphAnalysisDorisTest |
| 原生身份 | 复合键、LARGEINT不丢精度；缺失主/子成员拒绝，悬空端点不进入集合 | LocalGraphAnalysisDorisTest |
| 判环参考 | 固定种子250组随机有向图与独立传递闭包的有环判断一致 | DependencyAnalysisTest |
| 证据与拓扑 | 每条证据边存在、方向与路径连续且闭合；DAG拓扑覆盖全部输入且所有边均向后；输入/边排列不改变结果 | DependencyAnalysisTest |
| 深度 | 2万节点链及断开环不依赖递归栈；深链回边产生真实证据 | DependencyAnalysisTest |
| 完整性 | 邻居跨身份域累计、诱导边、去重前节点数超限整条失败，无成功前缀 | LocalGraphAnalysisTest、LocalGraphAnalysisDorisTest |
| 字节、期限、取消 | 小字节预算、过期总期限、已取消、读取后取消均失败；编译/借连接异常释放准入，新的合法请求恢复 | LocalGraphAnalysisTest、LocalAnalysisExecutionTest、DependencyAnalysisTest |
| 源端错误 | 相同边身份冲突端点失败，随后合法请求成功 | LocalGraphAnalysisDorisTest |
| 执行摘要 | similarity/cycle模式及固定理由，失败包含实际预算名；重复读取摘要不重新执行，资源归零 | LocalGraphAnalysisDorisTest |
| 资产/看板 | 完整默认值、整体覆盖、版本/依赖校验、固定修订执行、重启回读 | LocalAnalysisAssetsTest、LocalGraphAnalysisDorisTest |
| 迁移/读取门槛 | 资产和独立卡片分别推导新能力；未确认导入拒绝，显式确认后完整回读；旧要求保留 | LocalAnalysisAssetsTest、MetadataReaderFloorTest |
| 工作台 | 选择范围、空并集提示、完整结果校验、导出冻结来源、生成并保存同类定义 | local-analysis.test.mjs、e2e/local-analysis.mjs |

参数上限、字节估算、总期限和身份校验不是生产容量结论。共享元数据库事务和HA仍使用既有合同与专项测试；本轮新能力的跨主机升级组合、持续负载和容量需要另行实测。保留每轮原始失败，不用后续通过覆盖首次环境/脚本/产品问题。
