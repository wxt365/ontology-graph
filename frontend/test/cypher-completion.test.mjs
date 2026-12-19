import test from "node:test";
import assert from "node:assert/strict";
import {
  completionCatalog,
  cypherCompletions,
} from "../src/model/cypher-completion.mjs";

const schema = {
  vertices: {
    person: { properties: { name: "full_name", age: "age" } },
    software: { properties: { name: "title", lang: "lang" } },
  },
  edges: {
    created: { properties: { weight: "weight" } },
    knows: { properties: { since: "since" } },
  },
};
const catalog = completionCatalog(schema, {
  vertices: {
    person: {
      displayName: "人员",
      properties: { name: { displayName: "姓名" } },
    },
  },
  edges: { created: { displayName: "创建" } },
});
function complete(text, explicit = false, names = []) {
  return cypherCompletions(text, text.length, catalog, names, explicit);
}
const labels = (result) => result?.options.map((item) => item.label) ?? [];

test("点标签与边类型分开，中文参与搜索但插入技术名", () => {
  assert.deepEqual(labels(complete("MATCH (p:per")), ["person"]);
  assert.deepEqual(labels(complete("MATCH (p:人")), ["person"]);
  assert.match(complete("MATCH (p:人").options[0].detail, /人员/);
  assert.deepEqual(labels(complete("MATCH ()-[r:创")), ["created"]);
  assert.deepEqual(labels(complete("MATCH ()-[:knows|")), ["created", "knows"]);
});

test("属性补全按变量绑定，支持多MATCH、边属性及无标签变量", () => {
  assert.deepEqual(
    labels(complete("MATCH (p:person)-[r:created]->(s:software) RETURN p.")),
    ["age", "name"],
  );
  assert.deepEqual(
    labels(complete("MATCH (p:person)-[r:created]->(s:software) RETURN r.")),
    ["weight"],
  );
  assert.deepEqual(labels(complete("MATCH (p) MATCH (p:person) RETURN p.")), [
    "age",
    "name",
  ]);
  assert.deepEqual(labels(complete("MATCH (p) RETURN p.")), [
    "age",
    "lang",
    "name",
  ]);
  assert.deepEqual(labels(complete("MATCH (p:person) RETURN unknown.")), []);
  assert.deepEqual(labels(complete("MATCH (p:person) RETURN p.姓")), ["name"]);
});

test("内联属性键使用所属点/边，属性值和字符串中的伪造声明不污染候选", () => {
  assert.deepEqual(labels(complete("MATCH (p:person {")), ["age", "name"]);
  assert.deepEqual(labels(complete("MATCH ()-[r:created {we")), ["weight"]);
  assert.equal(complete("MATCH (p:person {name: '人"), null);
  assert.equal(
    complete("MATCH (p:person) WHERE p.name = 'MATCH (s:software) RETURN s."),
    null,
  );
  assert.deepEqual(
    labels(complete("MATCH (p:person {name:'(x:software)'}) RETURN x.")),
    [],
  );
  assert.equal(complete("MATCH (p:person) // p."), null);
  assert.equal(complete("MATCH (p:person) /* p."), null);
});

test("参数仅使用已知参数名，忽略非法名称并包含美元符号替换范围", () => {
  const text = "MATCH (p:person {name:$na";
  const result = complete(text, false, [
    "name",
    "limit",
    "中文键",
    "__proto__",
  ]);
  assert.deepEqual(labels(result), ["$name"]);
  assert.equal(result.from, text.indexOf("$"));
  assert.deepEqual(
    labels(complete("MATCH (p) RETURN $", false, ["limit", "limit"])),
    ["$limit"],
  );
});

test("光标位于标识符中间时替换完整名称，不留下重复后缀", () => {
  const text = "MATCH (p:person) RETURN p.name",
    at = text.indexOf("person") + 3;
  const result = cypherCompletions(text, at, catalog, [], true);
  assert.equal(
    text.slice(0, result.from) +
      result.options[0].label +
      text.slice(result.to),
    text,
  );
});

test("只提示现有只读语法，关键词和变量声明区分大小写与实际绑定", () => {
  assert.ok(labels(complete("mat")).includes("MATCH"));
  for (const unsupported of [
    "CREATE",
    "DELETE",
    "SET",
    "MERGE",
    "OPTIONAL MATCH",
    "WITH",
  ])
    assert.ok(!labels(complete("", true)).includes(unsupported));
  assert.ok(labels(complete("MATCH (P:person) RETURN ", true)).includes("P"));
  assert.deepEqual(labels(complete("MATCH (P:person) RETURN p.")), []);
});

test("量化谓词局部变量不借用同名外部类型，关闭局部作用域后仍保留外部绑定", () => {
  assert.deepEqual(
    labels(complete("MATCH (p:person) WHERE ALL(p IN nodes(path) WHERE p.")),
    [],
  );
  assert.deepEqual(
    labels(
      complete(
        "MATCH (p:person) WHERE ALL(p IN nodes(path) WHERE p.name='a') RETURN p.",
      ),
    ),
    ["age", "name"],
  );
});

test("超长文档停止语义补全，原型同名属性及候选上限安全处理", () => {
  assert.equal(cypherCompletions("x".repeat(200001), 2, catalog), null);
  const properties = Object.fromEntries([
    ["__proto__", "name"],
    ...Array.from({ length: 150 }, (_, i) => ["p" + i, "c" + i]),
  ]);
  const other = completionCatalog({
    vertices: { X: { properties } },
    edges: {},
  });
  const text = "MATCH (p:X) RETURN p.";
  const result = cypherCompletions(text, text.length, other);
  assert.equal(result.options.length, 100);
  assert.ok(labels(result).includes("__proto__"));
});

test("固定CALL补全只提供已实现过程及已知参数，不建议组合RETURN", () => {
  assert.ok(labels(complete("CA")).includes("CALL"));
  assert.deepEqual(labels(complete("CALL ", true)), [
    "algo.cycleDetection",
    "algo.jaccard",
    "algo.reachability",
    "algo.weightedShortestPath",
  ]);
  assert.equal(
    complete("CALL alg").options.find(
      (value) => value.label === "algo.reachability",
    ).apply,
    "algo.reachability($options)",
  );
  assert.deepEqual(labels(complete("call ALGO.rea")), ["reachability"]);
  assert.deepEqual(
    labels(complete("CALL algo.reachability($opt", false, ["options"])),
    ["$options"],
  );
  assert.equal(complete("CALL algo.reachability($options) ", true), null);
  assert.equal(complete("CALL unknown.", true), null);
});
