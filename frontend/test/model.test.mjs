import test from "node:test";
import assert from "node:assert/strict";
import { parse, stringify } from "lossless-json";
import { initialHistory, edit, undo, redo } from "../src/model/history.mjs";
import { instanceElements, modelElements } from "../src/model/graph.mjs";
import { assertDraft } from "../src/model/draft.mjs";

test("编辑历史保留50级，撤销后编辑清除重做分支", () => {
  let h = initialHistory(0);
  for (let i = 1; i <= 60; i++) h = edit(h, i);
  assert.equal(h.past.length, 50);
  for (let i = 0; i < 50; i++) h = undo(h);
  assert.equal(h.present, 10);
  assert.equal(undo(h), h);
  h = redo(h);
  assert.equal(h.present, 11);
  h = edit(h, 70);
  assert.equal(h.future.length, 0);
});
test("路径按elementId合并，平行边、自环和真实方向保留，边端点只作占位", () => {
  const a = {
      type: "vertex",
      elementId: "a",
      id: "same",
      labels: ["P"],
      properties: {},
    },
    b = { ...a, elementId: "b" };
  const edge = (id, source = "b", target = "a") => ({
    type: "edge",
    elementId: id,
    label: "R",
    source,
    target,
    properties: {},
  });
  const value = instanceElements([
    [
      { type: "path", vertices: [a, b, a], edges: [edge("r1"), edge("r2")] },
      edge("loop", "a", "a"),
      edge("r3", "a", "missing"),
    ],
  ]);
  assert.equal(value.nodes, 3);
  assert.equal(value.edges, 4);
  const r = value.elements.find((e) => e.data.id === "e:r1");
  assert.equal(r.data.source, "v:b");
  assert.equal(r.data.target, "v:a");
  const stub = value.elements.find((e) => e.data.id === "v:missing");
  assert.equal(stub.data.stub, true);
  assert.deepEqual(stub.data.value, { elementId: "missing" });
});
test("节点/边画布上限单独记录，不制造越限端点", () => {
  const edge = {
    type: "edge",
    elementId: "r",
    source: "a",
    target: "b",
    label: "R",
  };
  const result = instanceElements([[edge]], 1, 1);
  assert.equal(result.nodes, 0);
  assert.equal(result.edges, 0);
  assert.equal(result.omitted, 1);
});
test("实例图未指定显示属性时优先使用name，显式字段优先级更高", () => {
  const vertex = {
      type: "vertex",
      elementId: "v1",
      id: "p-1",
      labels: ["project"],
      properties: { name: "图分析工作台", code: "p-graph" },
    },
    edge = {
      type: "edge",
      elementId: "e1",
      label: "owns",
      source: "v1",
      target: "v1",
      properties: { name: "负责" },
    };
  const automatic = instanceElements([[vertex, edge]]);
  assert.equal(
    automatic.elements.find((element) => element.data.id === "v:v1").data.label,
    "图分析工作台",
  );
  assert.equal(
    automatic.elements.find((element) => element.data.id === "e:e1").data.label,
    "负责",
  );
  const explicit = instanceElements(
    [[vertex]],
    400,
    800,
    { vertices: { project: { displayProperty: "code" } } },
  );
  assert.equal(
    explicit.elements.find((element) => element.data.id === "v:v1").data.label,
    "p-graph",
  );
});
test("点边同名不冲突，未映射端点边不会伪造可执行关系", () => {
  const draft = {
    schema: {
      vertices: { same: { properties: {} } },
      edges: {
        same: { from: "same", to: "same" },
        other: { from: "same", to: "missing" },
      },
    },
    editor: { vertices: {}, edges: {} },
  };
  assert.deepEqual(
    modelElements(draft).map((e) => e.data.id),
    ["v:same", "e:same"],
  );
});
test("LARGEINT、DECIMAL、64位CAS版本无损往返，重复JSON键拒绝", () => {
  const source =
    '{"revision":9223372036854775807,"parameters":{"id":170141183460469231731687303715884105727,"price":0.123456789012345678901234567890}}';
  assert.equal(stringify(parse(source)), source);
  assert.equal(String(parse(source).revision), "9223372036854775807");
  assert.throws(() => parse('{"x":1,"x":2}'));
});
test("无效JSON草稿在进入受控编辑器前拒绝", () => {
  const valid = {
    baseVersion: 0,
    schema: { vertices: {}, edges: {} },
    editor: { vertices: {}, edges: {} },
  };
  assert.equal(assertDraft(valid), valid);
  for (const bad of [
    null,
    {},
    { ...valid, schema: { vertices: [], edges: {} } },
    { ...valid, schema: { vertices: { Person: null }, edges: {} } },
    { ...valid, editor: { vertices: { missing: {} }, edges: {} } },
  ])
    assert.throws(() => assertDraft(bad));
});

test("发布恢复比较忽略对象键顺序，保留复合键顺序及精确数值差异", async () => {
  const { sameJson } = await import("../src/model/equality.mjs");
  assert.equal(
    sameJson(
      parse('{"x":1.0,"r":9223372036854775807}'),
      parse('{"r":9223372036854775807,"x":1}'),
    ),
    true,
  );
  assert.equal(
    sameJson(
      parse('{"r":9223372036854775807}'),
      parse('{"r":9223372036854775806}'),
    ),
    false,
  );
  assert.equal(sameJson({ keys: ["a", "b"] }, { keys: ["b", "a"] }), false);
});

test("发布和卡片标识使用UUID v4且不依赖randomUUID接口", async () => {
  const { randomId } = await import("../src/model/ids.mjs");
  const values = new Set();
  for (let i = 0; i < 100; i++) {
    const value = randomId();
    assert.match(
      value,
      /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/,
    );
    values.add(value);
  }
  assert.equal(values.size, 100);
});

test("部分模型节点缺少坐标时保留已有坐标，并为其他节点分配稳定默认位置", () => {
  const draft = {
    schema: {
      vertices: { B: { properties: {} }, A: { properties: {} } },
      edges: {},
    },
    editor: { vertices: { A: { x: 222.5, y: 333.25 } }, edges: {} },
  };
  const elements = modelElements(draft);
  assert.deepEqual(elements.find((e) => e.data.id === "v:A").position, {
    x: 222.5,
    y: 333.25,
  });
  assert.ok(elements.find((e) => e.data.id === "v:B").position);
  const reordered = {
    ...draft,
    schema: {
      ...draft.schema,
      vertices: { A: { properties: {} }, B: { properties: {} } },
    },
  };
  assert.deepEqual(
    modelElements(reordered).map((e) => e.position),
    elements.map((e) => e.position),
  );
});
