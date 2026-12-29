import test from "node:test";
import assert from "node:assert/strict";
import {
  logicalDraft,
  migrateLogical,
  emptyLogicalElement,
  emptyLogicalProperty,
  logicalProjection,
} from "../src/model/logical.mjs";
import { assertDraft } from "../src/model/draft.mjs";
import { initialHistory, edit, undo, redo } from "../src/model/history.mjs";
import { parse, stringify } from "lossless-json";
const id = (n) => `00000000-0000-4000-8000-${String(n).padStart(12, "0")}`;
const model = () => ({
  formatVersion: 1,
  vertices: { [id(1)]: emptyLogicalElement() },
  edges: {},
});
test("未命名元素及属性可保存且不造假标签；JSON入口检查投影一致性", () => {
  const logical = model();
  logical.vertices[id(1)].properties[id(2)] = emptyLogicalProperty();
  const draft = logicalDraft(parse("9223372036854775807"), logical);
  assert.equal(Object.keys(draft.schema.vertices).length, 0);
  assert.ok(
    logicalProjection(logical).issues.some((issue) =>
      issue.path.includes(id(2)),
    ),
  );
  assert.deepEqual(assertDraft({ baseVersion: 0, logical }).logical, logical);
  assertDraft(parse(stringify(draft)));
  assert.throws(
    () =>
      assertDraft({
        ...draft,
        schema: { ...draft.schema, vertices: { Fake: { properties: {} } } },
      }),
    /不一致/,
  );
  assert.equal(String(draft.baseVersion), "9223372036854775807");
});
test("改名保持元素属性UUID和关系引用；候选键选择顺序与继承说明相互独立", () => {
  const logical = model(),
    vertex = logical.vertices[id(1)];
  vertex.details.name = "P";
  Object.assign(vertex, { catalog: "internal", database: "graph_demo", table: "people" });
  vertex.idColumns = ["old"];
  vertex.properties[id(3)] = {
    ...emptyLogicalProperty(),
    name: "name",
    column: "full_name",
    type: "string",
  };
  vertex.candidateKeys[id(4)] = { name: "复合业务键", columns: ["site", "id"] };
  vertex.selectedKey = id(4);
  logical.vertices[id(5)] = {
    ...emptyLogicalElement(),
    details: { ...vertex.details, name: "Child" },
    catalog: "internal", database: "graph_demo", table: "members",
    idColumns: ["site", "id"],
    inherits: id(1),
  };
  logical.edges[id(2)] = {
    ...emptyLogicalElement(true),
    details: { ...vertex.details, name: "R" },
    catalog: "internal", database: "graph_demo", table: "relations",
    from: id(1),
    to: id(5),
    idColumns: ["eid"],
    sourceColumns: ["site", "sid"],
    targetColumns: ["site", "tid"],
  };
  const initial = logicalDraft(0, logical);
  assert.deepEqual(initial.schema.identityLabels, {});
  assert.deepEqual(initial.schema.vertices.P.idColumns, ["site", "id"]);
  const renamed = parse(stringify(initial));
  renamed.logical.vertices[id(1)].details.name = "Renamed";
  renamed.logical.vertices[id(1)].properties[id(3)].name = "renamedName";
  const next = logicalDraft(0, renamed.logical);
  assert.equal(next.schema.edges.R.from, "Renamed");
  assert.equal(next.logical.edges[id(2)].from, id(1));
  assert.equal(
    next.schema.vertices.Renamed.properties.renamedName,
    "full_name",
  );
  let history = edit(initialHistory(initial), next);
  assert.equal(undo(history).present.logical.vertices[id(1)].details.name, "P");
  assert.equal(
    redo(undo(history)).present.logical.vertices[id(1)].details.name,
    "Renamed",
  );
  delete renamed.logical.vertices[id(1)];
  const broken = logicalDraft(0, renamed.logical);
  assert.equal(broken.schema.edges.R.from, "");
  assert.ok(
    logicalProjection(renamed.logical).issues.some((issue) =>
      issue.path.endsWith(".endpoints"),
    ),
  );
});
test("显式迁移保留物理绑定及成员引用，后续编辑不重复分配UUID", () => {
  const legacy = {
    baseVersion: 1,
    schema: {
      vertices: {
        P: { catalog: "internal", database: "graph_demo", table: "people", id: "id", properties: { name: "name" } },
        C: { catalog: "internal", database: "graph_demo", table: "members", id: "id", properties: {} },
      },
      edges: {
        R: {
          catalog: "internal", database: "graph_demo", table: "rel",
          id: "rid",
          from: "P",
          to: "C",
          src: "sid",
          dst: "tid",
          properties: {},
        },
      },
      identityLabels: { C: "P" },
    },
    editor: { vertices: { P: { displayName: "人员", x: 5, y: 7 } }, edges: {} },
  };
  const draft = migrateLogical(legacy),
    parent = Object.entries(draft.logical.vertices).find(
      ([, v]) => v.details.name === "P",
    ),
    child = Object.values(draft.logical.vertices).find(
      (v) => v.details.name === "C",
    );
  assert.equal(child.identityParent, parent[0]);
  assert.equal(child.inherits, null);
  assert.equal(parent[1].details.x, 5);
  assert.deepEqual(draft.schema.vertices.P.idColumns, ["id"]);
  assert.deepEqual(migrateLogical(draft), draft);
  assertDraft(draft);
  const duplicate = parse(stringify(draft));
  duplicate.logical.edges[parent[0]] = Object.values(
    duplicate.logical.edges,
  )[0];
  assert.throws(() => logicalDraft(0, duplicate.logical), /唯一/);
  const broken = parse(stringify(legacy));
  broken.schema.edges.R.from = "Deleted";
  assert.throws(() => migrateLogical(broken), /未定义端点标签/);
});

test("合法技术名称可与JS原型字段同名，投影不能遗漏或修改对象原型", () => {
  const logical = model(),
    vertex = logical.vertices[id(1)];
  vertex.details.name = "__proto__";
  Object.assign(vertex, { catalog: "internal", database: "graph_demo", table: "people" });
  vertex.idColumns = ["id"];
  vertex.properties[id(2)] = {
    ...emptyLogicalProperty(),
    name: "__proto__",
    column: "full_name",
  };
  const draft = logicalDraft(0, logical);
  assert.equal(Object.keys(draft.schema.vertices).length, 1);
  assert.ok(Object.hasOwn(draft.schema.vertices, "__proto__"));
  assert.equal(
    draft.schema.vertices.__proto__.properties.__proto__,
    "full_name",
  );
  assert.equal(Object.getPrototypeOf(draft.schema.vertices), Object.prototype);
  assertDraft(draft);
  assertDraft(parse(stringify(draft)));
});
