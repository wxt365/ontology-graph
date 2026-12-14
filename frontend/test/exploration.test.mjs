import test from "node:test";
import assert from "node:assert/strict";
import { canvasBatches, appendBatch } from "../src/model/exploration.mjs";
const v = (id, name) => ({
  type: "vertex",
  elementId: id,
  id,
  labels: ["P"],
  properties: { name },
});
const e = (id, source, target) => ({
  type: "edge",
  elementId: id,
  id,
  label: "R",
  source,
  target,
  properties: {},
});
const b = (id, rows, version = 1) => ({
  id,
  graph: "g",
  version,
  rows,
  bytes: 100,
});
test("批次合并保留平行边、自环、来源和最新属性；移除后恢复早期属性及占位", () => {
  const base = b("query", [
    [e("e1", "a", "b"), e("e2", "a", "b"), e("loop", "a", "a"), v("a", "old")],
  ]);
  const newer = b("load", [[v("a", "new"), v("b", "loaded")]]);
  const graph = canvasBatches([base, newer]);
  assert.equal(graph.nodes, 2);
  assert.equal(graph.edges, 3);
  const a = graph.elements.find((element) => element.data.id === "v:a");
  assert.equal(a.data.value.properties.name, "new");
  assert.deepEqual(a.data.provenance, {
    batches: ["query", "load"],
    propertyBatch: "load",
  });
  const restored = canvasBatches([base]);
  assert.equal(
    restored.elements.find((element) => element.data.id === "v:a").data.value
      .properties.name,
    "old",
  );
  assert.equal(
    restored.elements.find((element) => element.data.id === "v:b").data.stub,
    true,
  );
  const hidden = canvasBatches([base, newer], ["v:a"]);
  assert.equal(hidden.nodes, 1);
  assert.equal(hidden.edges, 0);
  assert.equal(canvasBatches([]).nodes, 0);
});
test("跨版本合并、元素/批次数量和累积字节上限不能绕过", () => {
  assert.throws(
    () => appendBatch([b("a", [])], b("b", [], 2)),
    /不同图或映射版本/,
  );
  const full = b("a", [
    Array.from({ length: 400 }, (_, i) => v(String(i), "n")),
  ]);
  assert.throws(
    () => appendBatch([full], b("b", [[v("extra", "n")]])),
    /超过400点/,
  );
  assert.equal(appendBatch([full], b("b", [[v("0", "updated")]])).length, 2);
  assert.throws(
    () =>
      appendBatch(
        Array.from({ length: 32 }, (_, i) => b(String(i), [])),
        b("extra", []),
      ),
    /32批/,
  );
  assert.throws(
    () => appendBatch([{ ...b("a", []), bytes: 32 * 1024 * 1024 }], b("b", [])),
    /32 MiB/,
  );
  assert.throws(() => appendBatch([b("a", [])], b("a", [])), /标识已存在/);
});
