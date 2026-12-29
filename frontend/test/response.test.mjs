import test from "node:test";
import assert from "node:assert/strict";
import { parse, stringify } from "lossless-json";
import { decodeResponse } from "../src/model/response.mjs";
const schema = {vertices:{Person:{catalog: "internal", database: "graph_demo", table: "people",id:"id",properties:{name:"name"}}},edges:{}};
const draft = {baseVersion:0,schema,editor:{vertices:{},edges:{}}};
const check = (path,value) => decodeResponse(path,parse(stringify(value)));
test("模型和查询结果保留Long精度及原对象，不转换数字", () => {
  const value = parse('{"version":9223372036854775807,"columns":["id"],"rows":[[9223372036854775807]],"truncated":false}');
  assert.equal(decodeResponse('/graphs/modern/query',value),value);
  assert.equal(String(value.rows[0][0]),'9223372036854775807');
  assert.equal(check('/graphs/modern/schema',{version:1,schema}).schema.vertices.Person.table,'people');
  assert.equal(String(check('/workbench/api/graphs/modern/draft',{revision:1,content:draft}).revision),'1');
});
test("拒绝错误版本、缺失结构、列宽不一致及错误截断类型", () => {
  const good = {version:1,columns:['id'],rows:[[1]],truncated:false};
  for(const value of [null,{...good,version:'1'},{...good,version:-1},{...good,version:1.5},{...good,rows:[[]]},{...good,truncated:'false'}])
    assert.throws(()=>check('/graphs/modern/query',value));
  assert.throws(()=>decodeResponse('/graphs/modern/query',parse('{"version":9223372036854775808,"columns":[],"rows":[],"truncated":false}')));
  assert.throws(()=>check('/graphs/modern/schema',{version:1,schema:{vertices:[],edges:{}}}));
  assert.throws(()=>check('/workbench/api/graphs/modern/draft',{revision:1,content:{}}));
});
test("发布证据必须一致，错误成功响应不能当成已提交", () => {
  const value={publicationId:'p',modelRevision:'m',expectedVersion:0,status:'COMMITTED',version:1};
  check('/workbench/api/graphs/a/publications/p',value);
  for(const changed of [{status:'UNKNOWN'},{version:null},{status:'PREPARED'}])
    assert.throws(()=>check('/workbench/api/graphs/a/publications/p',{...value,...changed}));
  assert.throws(()=>check('/workbench/api/graphs/a/publications/p/prepare',{publicationId:'p'}));
  assert.throws(()=>check('/workbench/api/graphs/a/publications/p/review',{digest:'x',report:{canCommit:true}}));
});
test("分页、看板、资产及升级响应检查嵌套字段，允许未知扩展字段", () => {
  const card={id:'c',title:'计数',graph:'a',cypher:'MATCH (n) RETURN n',parameters:'{}',view:'table',span:6,height:160};
  const path='/workbench/api/graphs/a/dashboards/default';
  check(path,{revision:1,content:{title:'看板',cards:[card]},extra:true});
  assert.throws(()=>check(path,{revision:1,content:{title:'看板',cards:[{...card,view:'unknown'}]}}));
  assert.throws(()=>check('/workbench/api/graphs',{items:[{graph:'a'}],nextAfter:null}));
  assert.throws(()=>check('/workbench/api/graphs/a/queries/q',{id:'q',content:{}}));
  assert.throws(()=>check(path+'/cards/c/upgrade/preview',{}));
  assert.throws(()=>check(path+'/cards/c/upgrade/trial',{version:1,columns:['x'],rows:[[1]],truncated:null}));
  assert.throws(()=>check('/workbench/api/catalog/tables/x/columns',[{name:'id',type:'BIGINT'}]));
});
test("草稿诊断、报告、版本列表和历史对比响应检查完整字段", () => {
  const issue = {
    path: "schema.vertices.Person",
    code: "INVALID",
    message: "无效",
  };
  const validation = {
    valid: true,
    checkedAt: "now",
    elapsedMs: 1,
    issues: [issue],
    elements: [
      {
        target: "VERTEX",
        label: "Person",
        path: "p",
        structure: "PASSED",
        mapping: "PASSED",
        properties: [],
        issues: [],
      },
    ],
  };
  check("/workbench/api/graphs/a/draft/validate", {
    draftRevision: 1,
    modelRevision: "m",
    baseVersion: 0,
    report: validation,
  });
  check("/workbench/api/graphs/a/draft/review", {
    draftRevision: 1,
    modelRevision: "m",
    validation: null,
    quality: null,
  });
  check("/workbench/api/graphs/a/draft/review", {
    draftRevision: 1,
    modelRevision: null,
    validation: null,
    quality: null,
  });
  check("/workbench/api/graphs/a/draft/preview", {
    draftRevision: 1,
    modelRevision: "m",
    baseVersion: 0,
    target: "VERTEX",
    label: "Person",
    limit: 20,
    mapping: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: {} },
    columns: ["id"],
    rows: [[1]],
    truncated: false,
  });
  check("/workbench/api/graphs/a/draft/quality", {
    draftRevision: 1,
    modelRevision: "m",
    baseVersion: 0,
    checkedAt: "now",
    options: {},
    report: {
      complete: true,
      valid: true,
      plannedChecks: 0,
      completedChecks: 0,
      elapsedMs: 1,
      checks: [],
    },
  });
  check("/graphs/a/schema/versions", {
    currentVersion: 2,
    versions: [{ version: 2, current: true }],
    nextBeforeVersion: null,
  });
  check("/workbench/api/graphs/a/versions/comparison", {
    graph: "a",
    beforeVersion: 1,
    afterVersion: 2,
    beforeModelRevision: null,
    afterModelRevision: "m",
    changes: [],
  });
  check("/workbench/api/graphs/a/models/m/review", {
    draftRevision: 1,
    modelRevision: "m",
    validation: null,
    quality: null,
  });
  assert.throws(() =>
    check("/workbench/api/graphs/a/draft/validate", {
      draftRevision: 1,
      modelRevision: "m",
      baseVersion: 0,
      report: { ...validation, issues: [{ message: "字段缺失" }] },
    }),
  );
});
test("新增报告路由拒绝缺失或错误响应，历史游标和预览行宽必须合法", () => {
  const base = "/workbench/api/graphs/a/";
  const paths = [
    "/graphs/a/schema/versions?limit=20",
    base + "versions/comparison?fromVersion=1&toVersion=2",
    base + "draft/validate",
    base + "draft/preview",
    base + "draft/quality",
    base + "draft/review?draftRevision=1",
    base + "models/m/review",
  ];
  for (const path of paths) {
    for (const invalid of [null, {}, [], { valid: true }]) {
      assert.throws(() => check(path, invalid), path);
    }
  }
  const versions = {
    currentVersion: 2,
    versions: [{ version: 2, current: true }],
    nextBeforeVersion: null,
  };
  for (const changed of [
    { nextBeforeVersion: "1" },
    { versions: [{ version: 2, current: "true" }] },
  ])
    assert.throws(() => check(paths[0], { ...versions, ...changed }));
  const preview = {
    draftRevision: 1,
    modelRevision: "m",
    baseVersion: 0,
    target: "VERTEX",
    label: "Person",
    limit: 20,
    mapping: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: {} },
    columns: ["id"],
    rows: [[1]],
    truncated: false,
  };
  for (const changed of [
    { rows: [[]] },
    { target: "unknown" },
    { mapping: null },
    { truncated: "false" },
  ]) {
    assert.throws(() =>
      check(base + "draft/preview", { ...preview, ...changed }),
    );
  }
});
test("质量未完成保留null结论，Long计数和历史版本不经浮点数转换", () => {
  const base = "/workbench/api/graphs/a/";
  const payload = parse(`{
    "draftRevision":9223372036854775807,"modelRevision":"m","baseVersion":9223372036854775806,
    "checkedAt":"now","options":{"timeoutMs":5000,"maxExamples":0,"maxChecks":128},
    "report":{"complete":false,"valid":null,"plannedChecks":2,"completedChecks":1,"elapsedMs":5000,
      "checks":[
        {"target":"VERTEX","label":"Person","rule":"NULL_ID","status":"FAILED",
         "violations":9223372036854775807,"unit":"ROWS","examples":[],"examplesTruncated":true,"errorCode":null},
        {"target":"VERTEX","label":"Person","rule":"DUPLICATE_ID","status":"TIMED_OUT",
         "violations":null,"unit":"IDS","examples":[],"examplesTruncated":false,"errorCode":"QUERY_TIMEOUT"}
      ]}
  }`);
  assert.equal(decodeResponse(base + "draft/quality", payload), payload);
  assert.equal(payload.report.valid, null);
  assert.equal(
    String(payload.report.checks[0].violations),
    "9223372036854775807",
  );
  assert.throws(() =>
    decodeResponse(base + "draft/quality", {
      ...payload,
      report: { ...payload.report, valid: true },
    }),
  );
  assert.throws(() =>
    decodeResponse(base + "draft/quality", {
      ...payload,
      report: {
        ...payload.report,
        checks: [{ ...payload.report.checks[1], violations: "0" }],
      },
    }),
  );
  const history = parse(
    '{"currentVersion":9223372036854775807,"versions":[{"version":9223372036854775806,"current":false}],"nextBeforeVersion":9223372036854775806}',
  );
  assert.equal(decodeResponse("/graphs/a/schema/versions", history), history);
  assert.equal(String(history.nextBeforeVersion), "9223372036854775806");
});
test("邻居返回嵌套结果与续页信息，路径和节点定位直接返回结果", () => {
  const result={version:1,columns:['v'],rows:[[null]],truncated:false};
  const path='/workbench/api/graphs/a/exploration/';
  check(path+'vertex',result); check(path+'path',result);
  const page={result,nextCursor:null,edges:1,neighbors:1,instanceId:'instance'};
  check(path+'neighbors',page);
  assert.throws(()=>check(path+'neighbors',result));
  assert.throws(()=>check(path+'neighbors',{...page,nextCursor:1}));
  assert.throws(()=>check(path+'path',{...result,rows:[[]]}));
});

test("图名 analysis 不改变发布、看板及查询资产的响应类型", () => {
  const base = "/workbench/api/graphs/analysis";
  const receipt = {publicationId:"p", modelRevision:"m", expectedVersion:0, status:"COMMITTED", version:1};
  check(base + "/publications/p", receipt);
  check(base + "/dashboards/default", {revision:1, content:{title:"看板",cards:[]}});
  assert.throws(() => check(base + "/queries/q", {}));
});

test("作业回执按完整路径及方法校验，不能用 deleted 字段代替作业状态", () => {
  const path = "/workbench/api/graphs/g/analysis/queries/01234567-0000-4000-8000-000000000001";
  assert.throws(() => decodeResponse(path, {deleted:true}, "GET"));
  assert.throws(() => decodeResponse(path, {deleted:false}, "DELETE"));
  assert.deepEqual(decodeResponse(path, {deleted:true}, "DELETE"), {deleted:true});
});
