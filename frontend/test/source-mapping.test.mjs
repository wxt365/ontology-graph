import test from "node:test";
import assert from "node:assert/strict";
import { parse } from "lossless-json";
import { addSourceMapping } from "../src/model/source-mapping.mjs";
import { migrateLogical } from "../src/model/logical.mjs";

const columns = [
  "tenant",
  "id",
  "src_tenant",
  "src_id",
  "dst_tenant",
  "dst_id",
  "name",
].map((name) => ({ name, type: "BIGINT" }));
const draft = () => ({
  baseVersion: parse("9007199254740993"),
  schema: { vertices: {}, edges: {}, identityLabels: {} },
  editor: { vertices: {}, edges: {} },
});
const vertex = (label = "Person") => ({
  kind: "vertices",
  label,
  catalog: "internal", database: "graph_demo", table: "person",
  idColumns: ["tenant", "id"],
  properties: [{ name: "__proto__", column: "name" }],
});
const edge = {
  kind: "edges",
  label: "knows",
  catalog: "internal", database: "graph_demo", table: "knows",
  idColumns: ["id"],
  properties: [],
  from: "Person",
  to: "Person",
  srcColumns: ["src_tenant", "src_id"],
  dstColumns: ["dst_tenant", "dst_id"],
};

test("从表添加保留原草稿、精确基准和属性原型同名字段，复合端点按顺序绑定", () => {
  const original = draft(),
    withVertex = addSourceMapping(original, vertex(), columns);
  const result = addSourceMapping(withVertex, edge, columns);
  assert.equal(String(result.baseVersion), "9007199254740993");
  assert.deepEqual(original.schema.vertices, {});
  assert.deepEqual(withVertex.schema.edges, {});
  assert.deepEqual(result.schema.edges.knows.srcColumns, [
    "src_tenant",
    "src_id",
  ]);
  assert.equal(
    Object.hasOwn(result.schema.vertices.Person.properties, "__proto__"),
    true,
  );
  assert.equal(result.schema.vertices.Person.properties.__proto__, "name");
  assert.equal(
    Object.getPrototypeOf(result.schema.vertices.Person.properties),
    Object.prototype,
  );
});

test("拒绝无效、重复标签及键列、属性别名和过量映射，不覆盖现有内容", () => {
  const value = addSourceMapping(draft(), vertex(), columns);
  assert.throws(() => addSourceMapping(value, vertex(), columns), /已存在/);
  assert.throws(
    () => addSourceMapping(draft(), { ...vertex(), label: "" }, columns),
    /标签/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        draft(),
        { ...vertex(), idColumns: ["id", "id"] },
        columns,
      ),
    /身份键/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        draft(),
        { ...vertex(), idColumns: ["missing"] },
        columns,
      ),
    /身份键/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        draft(),
        {
          ...vertex(),
          properties: [
            { name: "a", column: "id" },
            { name: "a", column: "name" },
          ],
        },
        columns,
      ),
    /属性/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        draft(),
        { ...vertex(), properties: [{ name: "a", column: "missing" }] },
        columns,
      ),
    /属性/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        draft(),
        {
          ...vertex(),
          properties: Array.from({ length: 129 }, (_, i) => ({
            name: "a" + i,
            column: "id",
          })),
        },
        columns,
      ),
    /128/,
  );
});

test("拒绝缺失端点及复合端点数量不一致，允许明确自环及零属性边", () => {
  const value = addSourceMapping(draft(), vertex(), columns);
  assert.throws(
    () => addSourceMapping(value, { ...edge, from: "missing" }, columns),
    /源端点/,
  );
  assert.throws(
    () => addSourceMapping(value, { ...edge, srcColumns: ["src_id"] }, columns),
    /数量/,
  );
  assert.throws(
    () =>
      addSourceMapping(
        value,
        { ...edge, dstColumns: ["dst_id", "dst_id"] },
        columns,
      ),
    /目标端点/,
  );
  assert.equal(
    addSourceMapping(value, edge, columns).schema.edges.knows.from,
    "Person",
  );
});

test("独立逻辑模型增添映射保留原UUID与声明，新增边引用真实顶点UUID", () => {
  const original = migrateLogical(addSourceMapping(draft(), vertex(), columns));
  const [id, before] = Object.entries(original.logical.vertices)[0];
  const result = addSourceMapping(original, edge, columns);
  assert.equal(result.logical.vertices[id], before);
  assert.equal(Object.keys(original.logical.edges).length, 0);
  const relation = Object.values(result.logical.edges)[0];
  assert.equal(relation.from, id);
  assert.equal(relation.to, id);
  assert.deepEqual(result.schema.edges.knows.srcColumns, [
    "src_tenant",
    "src_id",
  ]);
  assert.throws(() => addSourceMapping(result, vertex(), columns), /已存在/);
});

test("多库同名表及第三库关系经过逻辑模型投影保留位置", () => {
  const first = addSourceMapping(
    draft(),
    {
      ...vertex(),
      catalog: "internal",
      database: "db_a",
    },
    columns,
  );
  const second = addSourceMapping(
    first,
    {
      ...vertex("Target"),
      catalog: "internal",
      database: "db_b",
    },
    columns,
  );
  const model = addSourceMapping(
    migrateLogical(second),
    {
      ...edge,
      to: "Target",
      catalog: "internal",
      database: "db_c",
    },
    columns,
  );
  assert.equal(model.schema.vertices.Person.database, "db_a");
  assert.equal(model.schema.vertices.Target.database, "db_b");
  assert.equal(model.schema.edges.knows.database, "db_c");
  assert.equal(model.schema.edges.knows.catalog, "internal");
  for (const invalid of [
    { catalog: undefined, database: undefined },
    { catalog: undefined, database: "db" },
    { catalog: "internal", database: undefined },
    { database: null, catalog: null },
    { catalog: "internal", database: "x.inject" },
  ]) {
    assert.throws(() =>
      addSourceMapping(draft(), { ...vertex(), ...invalid }, columns),
    );
  }
});

test("本地换库、远端换表时整组选择来源，不能拼成新表", async () => {
  const { mergeDraft } = await import("../src/model/draft-merge.mjs");
  const variant = (database, table) =>
    addSourceMapping(
      draft(),
      {
        ...vertex(),
        table,
        catalog: "internal",
        database,
      },
      columns,
    );
  const versions = [
    variant("a", "one"),
    variant("b", "one"),
    variant("a", "two"),
  ];
  const result = mergeDraft(...versions);
  assert.equal(result.unresolved, 1);
  const resolved = mergeDraft(...versions, {
    "/schema/vertices/Person/source": "remote",
  });
  assert.equal(resolved.merged.schema.vertices.Person.database, "a");
  assert.equal(resolved.merged.schema.vertices.Person.table, "two");
});
