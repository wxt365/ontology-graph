import test from "node:test";
import assert from "node:assert/strict";
import { parse, stringify } from "lossless-json";
import { mergeDraft, sameStoredDraft } from "../src/model/draft-merge.mjs";
import {
  logicalDraft,
  emptyLogicalElement,
  emptyLogicalProperty,
  migrateLogical,
} from "../src/model/logical.mjs";
const copy = (v) => parse(stringify(v));
const id = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;
const base = () =>
  logicalDraft(0, {
    formatVersion: 1,
    vertices: { [id(1)]: emptyLogicalElement() },
    edges: {},
  });
test("独立字段合并后重新投影，精确数值和原始快照不变", () => {
  const b = base(),
    l = copy(b),
    r = copy(b),
    original = stringify(b);
  l.logical.vertices[id(1)].details.name = "Person";
  l.logical.vertices[id(1)].details.x = 10;
  l.logical.vertices[id(1)].details.y = 20;
  Object.assign(r.logical.vertices[id(1)], { catalog: "internal", database: "graph_demo", table: "people" });
  r.baseVersion = parse("9223372036854775807");
  const result = mergeDraft(
    b,
    logicalDraft(0, l.logical),
    logicalDraft(r.baseVersion, r.logical),
  );
  assert.equal(result.unresolved, 0);
  assert.equal(result.merged.schema.vertices.Person.table, "people");
  assert.equal(String(result.merged.baseVersion), "9223372036854775807");
  assert.equal(result.merged.editor.vertices.Person.x, 10);
  assert.equal(stringify(b), original);
});
test("冲突必须显式选一方，删除/修改在父对象整项处理，不复活删除内容", () => {
  const b = base(),
    l = copy(b),
    r = copy(b);
  delete l.logical.vertices[id(1)];
  r.logical.vertices[id(1)].details.description = "远端修改";
  const args = [b, logicalDraft(0, l.logical), logicalDraft(0, r.logical)];
  const result = mergeDraft(...args);
  assert.equal(result.unresolved, 1);
  assert.equal(result.merged, null);
  assert.equal(result.entries[0].local.present, false);
  const key = `/logical/vertices/${id(1)}`;
  assert.equal(
    Object.keys(mergeDraft(...args, { [key]: "local" }).merged.logical.vertices)
      .length,
    0,
  );
  assert.equal(
    mergeDraft(...args, { [key]: "remote" }).merged.logical.vertices[id(1)]
      .details.description,
    "远端修改",
  );
});
test("候选键列顺序及枚举数组整体冲突，相同修改无需重复选择", () => {
  const b = base();
  b.logical.vertices[id(1)].idColumns = ["a", "b"];
  const l = copy(b),
    r = copy(b);
  l.logical.vertices[id(1)].idColumns = ["b", "a"];
  r.logical.vertices[id(1)].idColumns = ["a", "c"];
  const args = [
    logicalDraft(0, b.logical),
    logicalDraft(0, l.logical),
    logicalDraft(0, r.logical),
  ];
  assert.equal(mergeDraft(...args).unresolved, 1);
  const key = `/logical/vertices/${id(1)}/idColumns`;
  assert.deepEqual(
    mergeDraft(...args, { [key]: "remote" }).merged.logical.vertices[id(1)]
      .idColumns,
    ["a", "c"],
  );
  assert.equal(mergeDraft(args[0], args[1], args[1]).unresolved, 0);
});
test("格式迁移与远端修改冲突时整模型选择，不能混合UUID与标签引用", () => {
  const b = {
    baseVersion: 0,
    schema: {
      vertices: { P: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: {} } },
      edges: {},
    },
    editor: { vertices: {}, edges: {} },
  };
  const l = migrateLogical(b),
    r = copy(b);
  r.schema.vertices.P.table = "others";
  const result = mergeDraft(b, l, r);
  assert.equal(
    result.entries.find((e) => e.path === "/model").kind,
    "conflict",
  );
  assert.equal(
    mergeDraft(b, l, r, { "/model": "remote" }).merged.logical,
    undefined,
  );
  assert.ok(mergeDraft(b, l, r, { "/model": "local" }).merged.logical);
});
test("原型同名技术字段不触发原型赋值器", () => {
  const b = base();
  b.logical.vertices[id(1)].details.name = "__proto__";
  b.logical.vertices[id(1)].properties[id(2)] = {
    ...emptyLogicalProperty(),
    name: "__proto__",
    column: "name",
  };
  const l = copy(b),
    r = copy(b);
  l.logical.vertices[id(1)].properties[id(2)].description = "本地";
  r.logical.vertices[id(1)].details.description = "远端";
  const result = mergeDraft(
    logicalDraft(0, b.logical),
    logicalDraft(0, l.logical),
    logicalDraft(0, r.logical),
  );
  assert.ok(Object.hasOwn(result.merged.schema.vertices, "__proto__"));
  assert.equal(
    result.merged.editor.vertices.__proto__.properties.__proto__.description,
    "本地",
  );
  assert.equal(
    Object.getPrototypeOf(result.merged.schema.vertices),
    Object.prototype,
  );
});

test("缺失与null分开显示，精确版本冲突不通过浮点数比较", () => {
  const b = base(),
    l = copy(b),
    r = copy(b);
  delete b.logical.vertices[id(1)].details.description;
  delete l.logical.vertices[id(1)].details.description;
  r.logical.vertices[id(1)].details.description = null;
  const args = [
    logicalDraft(0, b.logical),
    logicalDraft(parse("9223372036854775806"), l.logical),
    logicalDraft(parse("9223372036854775807"), r.logical),
  ];
  const result = mergeDraft(...args);
  assert.equal(result.unresolved, 1);
  const entry = result.entries.find((e) => e.path.endsWith("/description"));
  assert.equal(entry.base.present, false);
  assert.equal(entry.remote.present, true);
  assert.equal(
    String(
      mergeDraft(...args, { "/baseVersion": "remote" }).merged.baseVersion,
    ),
    "9223372036854775807",
  );
});

test("副本回读接受服务端可选null补齐，但身份顺序及实际修改必须不同", () => {
  const a = {
    baseVersion: 0,
    schema: {
      vertices: { P: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: {} } },
      edges: {},
    },
    editor: { vertices: {}, edges: {} },
  };
  const b = copy(a);
  b.schema.identityLabels = {};
  b.schema.vertices.P.from = null;
  assert.ok(sameStoredDraft(a, b));
  b.schema.vertices.P.table = "others";
  assert.equal(sameStoredDraft(a, b), false);
});

test("过量差异不能得到可应用的部分报告，跨字段冲突无效候选不能应用", () => {
  const b = base(),
    l = copy(b),
    r = copy(b);
  for (let n = 2; n <= 202; n++) {
    const e = emptyLogicalElement();
    e.details.name = `P${n}`;
    e.details.description = "基线";
    b.logical.vertices[id(n)] = e;
    l.logical.vertices[id(n)] = {
      ...copy(e),
      catalog: "internal", database: "graph_demo", table: "local",
      idColumns: ["a"],
      selectedKey: id(1000),
      identityParent: id(1001),
      inherits: id(1002),
      details: {
        ...e.details,
        description: "本地",
        displayName: "本地",
        color: "#001122",
      },
    };
    r.logical.vertices[id(n)] = {
      ...copy(e),
      catalog: "internal", database: "graph_demo", table: "remote",
      idColumns: ["b"],
      selectedKey: id(1003),
      identityParent: id(1004),
      inherits: id(1005),
      details: {
        ...e.details,
        description: "远端",
        displayName: "远端",
        color: "#112233",
      },
    };
  }
  assert.throws(
    () =>
      mergeDraft(
        logicalDraft(0, b.logical),
        logicalDraft(0, l.logical),
        logicalDraft(0, r.logical),
      ),
    /超过1000/,
  );
  const legacy = {
    baseVersion: 0,
    schema: {
      vertices: { P: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: {} } },
      edges: {},
    },
    editor: { vertices: { P: { description: "基线" } }, edges: {} },
  };
  const local = copy(legacy),
    remote = copy(legacy);
  delete local.schema.vertices.P;
  delete local.editor.vertices.P;
  remote.editor.vertices.P.description = "远端";
  const result = mergeDraft(legacy, local, remote, {
    "/editor/vertices/P": "remote",
  });
  assert.equal(result.merged, null);
  assert.match(result.error, /字段引用不一致/);
});
