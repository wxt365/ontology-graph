# 前端会话与工作流

更新日期：2026-12-12。本批对应代码审查R07及R09的核心部分，只调整前端内部职责、首次挂载和类型边界；HTTP路径、请求字段、FILE/JDBC元数据格式及Doris查询策略保持原合同。

## 职责

| 模块 | 负责内容 | 保留的边界 |
|---|---|---|
| `useDraftEditor` | 草稿加载、编辑历史、JSON缓冲、脏状态、CAS保存及检查前保存 | revision与发布version分开；冲突保留本地编辑；加载代次阻止旧响应覆盖当前读取 |
| `usePublicationFlow` | 冻结准备、影响审查、确认提交、原标识恢复及历史模型恢复 | 使用原publicationId和冻结modelRevision；当前编辑不作为恢复提交内容；模型回读与草稿同步失败不撤销提交证据 |
| `publication-state.mjs` | 发布证据及审查报告的事件归并 | 明确区分准备、观察、审查、失败、结束恢复；恢复准备后取得的模型标识不会被旧快照覆盖 |
| `useDashboardDocument` | 看板列表、读取、新建、CAS保存和接收服务器更新文档 | 看板文档与运行结果分开；CAS失败保留布局；revision仍使用无损数字 |
| `useCardRefreshQueue` | 双worker刷新、逐卡检查、结果来源、停止后续提交 | 绑定卡片保持固定查询修订和看板revision；在途取消复用HTTP执行账本；失效批次不能写回新结果 |
| `PageSession` | 首次访问挂载、之后隐藏保留 | 切页保留模型、查询、布局及恢复标识；切图通过父级graph键销毁旧会话并触发原卸载清理 |

页面保留展示、元素选择、表单编辑及对上述工作流的组合。首次访问挂载不等于动态代码分包，也不会暂停已经打开页面中的执行。

## 类型与响应

`logical.mjs`、`history.mjs`及发布状态模块增加JSDoc并启用模块级`@ts-check`；既有执行状态模块继续检查。投影中的可空字段与`types.ts`对齐，保留稳定UUID、中文显示名称、原型同名技术名称和复合键顺序。

HTTP执行的服务端状态统一为`ExecutionState`，与页面PREPARING、SUBMITTED、UNKNOWN分开。预留、状态及取消响应必须先通过`assertExecutionStatus`，再核对原执行的标识、图、路径及实例并归并；错误结构不会因为`api<T>`的类型声明而被直接采纳。其他接口尚未全部引入运行时结构解码，其他未标注的mjs也未全部纳入检查，R09仍有后续工作。无损数值解析和序列化继续使用`lossless-json`。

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

## 后续边界

动态代码分包在本批试验中出现模块加载失败被浏览器缓存、重新创建React.lazy仍不能恢复的现象，因此最终实现仅延迟首次挂载。未来分包须先明确失败恢复、资源版本更新和未保存会话保留策略，不能用整页刷新作为默认恢复而丢失其他页面编辑。

R07本批完成上述会话和工作流提取，页面中的大型表单仍可按后续实际维护需要继续拆分；R09的其他模型类型及响应解码、R10统一质量入口尚未完成。前端回归不替代生产持续负载或跨主机故障验收。

收尾已对src下全部.mjs启用全局checkJs，补齐补全上下文、三方合并、源映射、图画布及导出模型的JSDoc类型；未新增any或关闭类型检查。关键成功响应由response.mjs按真实API合同校验，错误标记为INVALID_RESPONSE，保留无损Long、原操作标识与未知结果，不自动重放。预留/状态/取消仍沿用执行状态解码；邻居页校验嵌套result和游标，节点/路径直接校验Result。纯逻辑测试及CI异常时序入口见[统一检查](../testing/checks.md)。
