# 独立逻辑模型、稳定标识与未完成草稿

更新日期：2026-12-11。工作台可保存尚未命名、未映射或引用待修复的Vertex、Edge和Property。逻辑模型使用稳定UUID，查询服务继续使用技术标签和Doris映射。没有增加本体、推理或多租户语义。

## 草稿格式与边界

现有草稿接口、CAS revision及1 MiB请求/存储上限不变，新增可选的logical字段：

```json
{
  "baseVersion":0,
  "logical":{
    "formatVersion":1,
    "vertices":{
      "00000000-0000-4000-8000-000000000001":{
        "details":{"name":"","displayName":"客户","description":"待建模","color":"#126e65","x":null,"y":null},
        "table":"","idColumns":[],"properties":{},"candidateKeys":{},
        "selectedKey":null,"identityParent":null,"inherits":null
      }
    },
    "edges":{}
  }
}
```

只携带baseVersion和logical时，服务端生成schema/editor；同时提供投影时必须与服务端推导完全一致，否则400，不择一信任或丢弃未映射内容。查询、Bolt和原Schema API仍只接收可执行映射，不认识logical。不带logical的旧草稿、旧不可变模型和旧发布记录继续读取；新界面提供显式“启用独立逻辑模型”转换，分配一次UUID并保留绑定、展示信息和共享身份引用。旧草稿引用非空但不存在的端点/共享身份标签时拒绝转换，要求先修复，避免丢失原引用文本。

转换后从逻辑模型表单编辑；改技术名称不更换元素、属性、候选键UUID，也不改变关系/继承/共享身份的UUID引用。技术名称仍是Cypher使用的名称，改名会改变查询合同，发布报告照常列出原标签/属性删除新增及查询资产影响，不能以UUID稳定宣称旧Cypher自动兼容。恢复旧的纯映射历史仍按旧格式读取，不伪造过去不存在的稳定标识。

格式1包含：

| 对象 | 字段与含义 |
|---|---|
| logical.vertices / edges | UUID到元素的对象映射，每类最多256个 |
| details | name技术名称、displayName、description、color、x/y；画布使用UUID定位 |
| table / idColumns | Doris表或视图、直接指定的有序图身份列，1～8分量为完整配置；草稿可空 |
| properties | UUID到属性定义的映射，每元素最多128个 |
| 属性定义 | name、displayName、column、type、description、unit、enumValues |
| candidateKeys | UUID到候选业务键name/有序columns，每元素最多16组 |
| selectedKey | 选中的候选键UUID；非空时它的columns覆盖直接idColumns生成图身份 |
| 边的from/to | 源/目标顶点UUID，改名时不改引用；删除端点后保留悬空引用待修复 |
| 边的sourceColumns/targetColumns | 按序与顶点身份对应的Doris边端点列 |
| 边的cardinality | 业务期望基数说明，沿用现有四种声明，不改变查询返回行数 |
| 顶点的inherits | 逻辑继承说明父顶点UUID；不自动生成查询共享身份 |
| 顶点的identityParent | 显式共享身份主顶点UUID，投影成identityLabels，沿用键类型与成员约定 |

元素、属性和候选键UUID在一个模型内必须全部唯一且为小写标准形式。格式版本、字段/类型、UUID结构、文本/数量/坐标预算在保存时检查；键分量不能为null，最多8列。技术名称可空或暂不合法，也允许同类名称暂时重复；这些问题在逻辑模型中保留并阻止发布。缺失引用保留原UUID，不自动删除关系或猜测重连。

技术名称遵循当前引擎标识符规则。属性期望类型沿用unknown/string/integer/decimal/double/boolean/date/datetime/enum。枚举最多256个不重复字符串，每项最多256字符，null成员和非枚举类型携带非空枚举成员拒绝；空成员字符串是合法声明值。属性显示名称最多128字符、说明2000字符、单位64字符；元素说明最多4000字符。图身份/源列等Doris合法性仍在发布检查中执行，不能因保存成功推断物理映射正确。

## 投影与发布检查

服务端从logical确定schema/editor。只有合法且唯一的技术名称才能进入投影，不为未命名元素生成临时可查询标签。关系端点和共享身份引用通过UUID解析成技术名称。属性按技术名称和Doris列投影，显示名称、说明、期望类型、单位和枚举成员进入编辑说明；完整UUID模型继续保存在草稿和不可变修订中。

草稿校验和首次发布报告同时检查逻辑待完成项与物理投影，按logical.vertices/edges/属性UUID定位问题。未命名、重复名称、缺失属性绑定、空身份键/表、失效所选候选键、未选择端点、继承循环或错误共享身份都不能靠投影遗漏绕过。发布提交再检查冻结模型的逻辑完整性，已提交同标识重试保持原提交证据语义。

已选择的身份键和全部映射属性继续经过Schema结构及当前Doris原生表列/类型校验，继承说明不产生额外数据查询。未选择候选键是声明，不自动验证其列/唯一性，也不创建Doris约束或索引。所选候选键仍需满足普通图身份合同；真实唯一性、非空、悬空及成员子集由原显式质量检查诊断。枚举成员和基数是业务期望，不会自动过滤真实数据或声称已经全量验证。

部分预览和质量报告继续面向已命名的物理投影及其依赖，未配置的其他逻辑元素不阻塞局部预览。空范围或局部通过不能视为完整逻辑模型通过，整图发布使用完整校验。报告规模继续受已有结果/文件预算约束，超限不生成可提交的半份报告。

发布差异增加按稳定UUID的逻辑元素/属性/候选键变化、继承说明及显示信息；仍同时比较实际技术标签、键分量顺序、端点和源列，并检查保存查询及卡片依赖。逻辑模型与物理投影都参与不可变修订摘要和发布关联，改说明、枚举、候选键或坐标均产生不同模型修订。历史恢复保留UUID、原声明和布局，只将基准更新为当前发布版本；保存并发布后才生成新版本。

## 旧记录与部署

新增可选字段在值为null时不进入规范序列化，保留不带logical和新属性说明字段的原摘要格式。单元测试使用旧格式字面JSON构造的SHA-256，验证旧不可变模型按原ID读取，未将模型文件重算为新ID。已存在旧数据不会在读取时自动分配UUID或静默迁移。

新逻辑模型文件包含新字段，不能交给不认识这些字段的旧二进制写入，也没有完成混合版本滚动升级或跨主机元数据协调验收。备份恢复继续保留草稿、完整模型、发布意向和映射历史关联。1 MiB上限同时约束投影后的完整草稿；只提交logical不能绕过最终记录上限。

## 界面和验证

启用后可直接添加未命名点/边/属性，保存、撤销/重做、表列浏览、属性类型/显示名称/说明/单位/枚举、候选键选择、UUID端点和继承/共享身份编辑均接通。逻辑待完成项可定位所属元素；画布以UUID保存位置，普通关系使用实线，继承说明与显式共享身份使用不同虚线样式。未选端点关系保留在列表，完成引用后显示，不制造不存在的连接。

```sh
mvn -Dtest=LogicalModelTest,LogicalModelDorisTest,WorkbenchModelsTest,WorkbenchStoreTest,DraftInspectionTest,PublicationReviewTest,PublicationServiceTest,WorkbenchPublicationsDorisTest test
cd frontend
npm test
npm run build
npm run test:logical-model
npm run test:publications
npm run test:draft-review
npm run test:publication-review
npm run test:e2e
```

浏览器使用[独立工作台验收环境](workbench.md)的modern样例库。定向验证覆盖未完成保存/发布阻断、投影篡改拒绝、UUID改名与关系引用、声明不冒充数据过滤、CAS、冻结及重启/历史恢复、旧摘要兼容。持续负载及FE演练仍暂停，VAL-001至VAL-004不因定向通过而关闭。[草稿三方差异合并与另存副本](draft-reconciliation.md)已接入；历史保留及跨主机治理等剩余项继续推进。
