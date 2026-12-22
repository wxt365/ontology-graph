# 前端会话与工作流

更新日期：2026-12-21。最初按代码审查 R07、R09 提取页面会话与工作流，后续补齐响应解码、异步作业状态隔离及大型表单拆分。下文描述当前职责，HTTP 路径、请求字段和持久文档格式沿用既有合同。

## 职责

| 模块 | 负责内容 | 保留的边界 |
|---|---|---|
| `useDraftEditor` | 草稿加载、编辑历史、JSON缓冲、脏状态、CAS保存及检查前保存 | revision与发布version分开；冲突保留本地编辑；加载代次阻止旧响应覆盖当前读取 |
| `usePublicationFlow` | 冻结准备、影响审查、确认提交、原标识恢复及历史模型恢复 | 使用原publicationId和冻结modelRevision；当前编辑不作为恢复提交内容；模型回读与草稿同步失败不撤销提交证据 |
| `publication-state.mjs` | 发布证据及审查报告的事件归并 | 明确区分准备、观察、审查、失败、结束恢复；恢复准备后取得的模型标识不会被旧快照覆盖 |
| `useDashboardDocument` | 看板列表、读取、新建、CAS保存和接收服务器更新文档 | 看板文档与运行结果分开；CAS失败保留布局；revision仍使用无损数字 |
| `useCardRefreshQueue` | 双worker刷新、逐卡检查、结果来源、停止后续提交 | 绑定卡片保持固定查询修订和看板revision；在途取消复用HTTP执行账本；失效批次不能写回新结果 |
| `useAnalysisJobs` | 作业目录、映射读取、提交收据、原标识恢复、轮询、取消及结果导出 | 图会话、节点和 UUID 共同限定归属，提交时使旧观察失效，待确认期间只恢复原作业。明确版本冲突后刷新映射并要求重选投影 |
| `PageSession` | 首次访问挂载、之后隐藏保留 | 切页保留模型、查询、布局及恢复标识；切图通过父级graph键销毁旧会话并触发原卸载清理 |

页面保留展示、元素选择、表单编辑及对上述工作流的组合。首次访问挂载不等于动态代码分包，也不会暂停已经打开页面中的执行。

工作台的无图首页只保留侧栏的建图入口。创建图后进入模型与映射页面，再按“配置映射、执行查询、沉淀看板、运行分析”的顺序切换任务。查询页的查询库统一承载保存操作，页面底部的执行历史只负责重新载入当前会话中的语句。

`DesignerPage` 组合 `MappingEditor` 和 `AppearanceEditor`。`LogicalEditor` 组合 `LogicalElementForm` 与 `LogicalPropertyForm` 中的表单，继续由父级协调草稿、选择项和撤销历史。`DashboardCardEditor` 修改所属看板的卡片配置，刷新队列和临时运行参数仍由看板页面协调。拆分没有增加自动保存或自动执行。

`style.css` 只保留样式入口，基础、布局、抽屉、源映射、编辑器和分析页面规则位于 `styles/`。导入顺序沿用原级联顺序，响应式规则的位置也保留。

单行字段按内容约束宽度，基础变量 `--field-short`、`--field-select`、`--field-text` 分别为 160、280、400px。数值和显式短字段使用短尺寸，图元素选择器单独允许 360px。字段在窄容器内缩小，代码和 JSON 多行编辑区保留完整宽度。两点路径将起点及其标签、终点及其标签成组排列，按容器可用空间换行，兼容完整查询结果与看板卡片。基础规则使用 `:where()` 降低选择器优先级，允许组件按字段含义覆盖。

## 类型与响应

`logical.mjs`、`history.mjs`及发布状态模块增加JSDoc并启用模块级`@ts-check`；既有执行状态模块继续检查。投影中的可空字段与`types.ts`对齐，保留稳定UUID、中文显示名称、原型同名技术名称和复合键顺序。

HTTP 执行的服务端状态统一为 `ExecutionState`，与页面 PREPARING、SUBMITTED、UNKNOWN 分开。预留、状态及取消响应先通过 `assertExecutionStatus`，再核对原执行的标识、图、路径及实例并归并。`response.mjs` 根据路径与方法校验关键成功响应，作业路由使用完整路径匹配，图名为 analysis 或节点名为 queries 时不会误选其他解码器。解码失败标记为 INVALID_RESPONSE，保留原操作标识及未知结果，不自动重放。无损数值解析和序列化继续使用 `lossless-json`。

`src` 下的 `.mjs` 已启用全局 checkJs，补齐补全上下文、三方合并、源映射、画布及导出模型的 JSDoc 类型。运行时字段校验、归属核对和 TypeScript 类型检查分别执行，不能仅凭 `api<T>` 的类型声明采纳响应。邻居页校验嵌套 result 和游标，节点与路径接口直接校验 Result。

## 复验入口

```sh
cd frontend
npm test
npm run build

# 静态页面即可，业务API全部由浏览器夹具拦截。
WORKBENCH_E2E_URL=http://127.0.0.1:8080 npm run test:workflow-sessions
WORKBENCH_E2E_URL=http://127.0.0.1:8080 npm run test:execution-recovery
```

浏览器脚本沿用`WORKBENCH_PLAYWRIGHT_MODULE`与`WORKBENCH_CHROMIUM_PATH`可选配置。`workflow-sessions.mjs`检查隐藏页不初始化、切页保留、切图隔离、看板CAS冲突、64位修订无损传输及双worker停止；`execution-recovery.mjs`保留原终态乱序、悬挂响应及期限场景。纯逻辑测试包含发布状态恢复和执行响应结构反例。

真实后端回归使用独立状态及随机Doris测试库，依次运行`test:publications`、`test:publication-review`、`test:draft-reconciliation`、`test:logical-model`、`test:dashboards`、`test:query-assets`、`test:workspace-flow`。这些脚本创建测试图并写入测试元数据，不能指向用户已有验收状态目录。

`test:wcc-jobs` 额外验证旧作业迟到响应与新提交回执隔离、提交响应丢失后只按原 UUID 恢复，以及同图映射重新发布后的刷新与重选。响应单元测试覆盖图名 analysis、节点名 queries、默认看板、发布记录与无效删除回执。统一执行方法见[检查说明](../testing/checks.md)。

## 后续边界

动态代码分包在本批试验中出现模块加载失败被浏览器缓存、重新创建React.lazy仍不能恢复的现象，因此最终实现仅延迟首次挂载。未来分包须先明确失败恢复、资源版本更新和未保存会话保留策略，不能用整页刷新作为默认恢复而丢失其他页面编辑。

上述模块按当前职责维护，后续是否拆分更多组件取决于实际维护需要。前端回归不替代生产持续负载或跨主机故障验收，实际交付与验收范围见[项目状态](../project/project-status.md)。
