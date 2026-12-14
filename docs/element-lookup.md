# 实例节点身份定位与属性加载

更新日期：2026-12-11。已接入交互探索的节点定位基础能力。邻居分页和多批次画布已按[邻居探索合同](neighbor-exploration.md)接入，[两点路径操作](path-exploration.md)已接入，不能将本合同等同于完整探索功能完成。

## 接口

`POST /workbench/api/graphs/{graph}/exploration/vertex`，沿用现有工作台HTTP认证，正文最多1 MiB，严格JSON字段及类型：

```json
{"mappingVersion":1,"elementId":"查询结果中的完整顶点elementId","label":"可选的主标签或子标签"}
```

mappingVersion必须为正整数，elementId不超过700000字符，label省略时按身份主标签定位。返回既有Result形状：version、columns=["vertex"]、rows=[[顶点]]、truncated=false。调用方无需将身份键列公开为属性，也无需在浏览器拆解身份编码。

仅接受本图查询返回的顶点身份；拒绝边、预览身份、其他图身份、非规范Base64、无效UTF-8、错误键分量边界、主身份标签别名及不匹配的键宽度。所选标签必须属于该身份域；选择子标签时同时校验主标签记录和子标签成员记录存在。无权限细分、多租户或跨图读取能力；不透明elementId也不是访问授权凭据。

读取当前映射后先比较请求版本，不一致返回409 VERSION_CONFLICT，提示重新查询。执行期间映射再次前进时仍使用已取得的版本，响应保留该原版本；不把它标记成最新版本。节点消失或不属于所选子标签返回404 ELEMENT_NOT_FOUND，非法身份或字段取值返回400 INVALID_EXPLORATION_REQUEST，JSON字段/类型/结构错误返回400 INVALID_JSON，源映射键不唯一或Doris错误仍为502 DORIS_ERROR，不返回部分成功。HTTP失败时不把节点存在或不存在当作已确认事实。

## Doris执行与预算

身份编码按UTF-8字节长度解码，随后读取本次请求涉及的Doris原生列类型。整数检查有符号8/16/32/64/128位范围；DECIMAL检查精度、标度及规范形式，不允许舍入、指数别名或前导零数值别名。字符串保持原文。WHERE使用完整原生键分量和JDBC值绑定，不将用户身份拼入SQL，不用拼接字符串或公共字符串类型替代键比较。

Connector/J直接绑定BigInteger在128位边界的等值查询中实测未命中；公共Query执行器现使用setBigDecimal精确数值绑定BigInteger，普通参数保持既有方式。测试覆盖LARGEINT最大值、最小值及相邻不匹配值，也覆盖Unicode、分隔符、空字符串和DECIMAL复合分量。

定位与REST/Bolt共用并发额度、Hikari及结果行/累计字节预算。一条请求用一个连接完成所需元数据、主标签与可选子标签定位，结果数有界；重复身份拒绝。元数据与数据阶段共用5秒执行预算，借连接仍受原池等待和网络期限约束，不能把5秒解释为所有故障下HTTP响应的硬期限。阶段、JDBC尝试和连接归还接入原查询观测，fingerprint仅标识定位操作，不保存身份值。

支持[HTTP执行标识与取消](http-executions.md)，预留path为本接口精确路径。取消贯穿元数据、定位和连接资源作用域；未知状态、资源关闭失败和实例变化沿用原合同。

## 页面

Query UI、看板图卡片和候选试跑的已发布图结果可以点击节点，或通过“查看图元素”选择节点，再显式加载当前属性。只返回边时，端点占位同样可以按elementId定位。可指定子标签，服务端核对成员资格；边详情不显示节点属性加载操作。草稿预览不开放此入口。

加载的属性与观察时间独立展示，原查询结果及导出不被改写；当前属性会作为独立批次合并到探索画布，也不把两次读取当作同一数据快照。关闭详情/离开画布会尽力取消在途定位；页面提供停止、状态回读和未知恢复。版本变化或节点消失时显示错误并保留原查询结果，不静默换版本或重跑原查询。属性批次、来源追溯和邻居展开已按[探索合同](neighbor-exploration.md)接入；[两点路径操作](path-exploration.md)已接入。

## 验证入口

```sh
mvn -Dtest=ElementLookupTest,ElementLookupDorisTest,QueryTest,CompositeKeyTest,CompositeKeyDorisTest,HttpExecutionsTest,HttpExecutionsDorisTest,QueryCancellationTest test
cd frontend
npm test
npm run build
npm run test:element-lookup
```

浏览器使用[工作台独立验收环境](workbench.md)，需要modern样例随机库。验证端点占位属性读取、原结果不变和版本变化拒绝。后端验证严格请求、精确原生复合键、成员资格、缺失记录、取消及连接归还。持续负载与FE故障演练仍暂停，已知超时单独记录，不以定向通过代替生产验收。
