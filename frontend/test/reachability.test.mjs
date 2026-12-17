import test from "node:test";
import assert from "node:assert/strict";
import { LosslessNumber, parse } from "lossless-json";
import {
  assertReachabilityResult,
  reachabilityOptions,
  reachabilityDefinitions,
  toggleReachabilitySource,
} from "../src/model/reachability.mjs";

const sources = [
  { elementId: "graph/v:P:a" },
  { elementId: "graph/v:P:b", label: "Child" },
];

test("影响范围声明从实际参数生成，保留精确版本且不接受任意过程", () => {
  const value = {
    mappingVersion: new LosslessNumber("9007199254740993"),
    sources,
  };
  const definitions = reachabilityDefinitions(
    "CALL algo.reachability($input);",
    { input: value },
  );
  assert.equal(definitions.input.type, "REACHABILITY_OPTIONS");
  assert.equal(definitions.input.required, true);
  assert.equal(
    String(parse(definitions.input.defaultJson).mappingVersion),
    "9007199254740993",
  );
  assert.throws(() =>
    reachabilityDefinitions("CALL other.run($input)", { input: value }),
  );
  assert.throws(() =>
    reachabilityDefinitions("CALL algo.reachability($input)", { input: "{}" }),
  );
  assert.throws(() =>
    reachabilityDefinitions("CALL algo.reachability($input)", {
      input: value,
      extra: 1,
    }),
  );
});
const options = () =>
  reachabilityOptions(
    new LosslessNumber("9007199254740993"),
    sources,
    "OUT",
    ["R"],
    "3",
    ["R"],
  );
const result = () => ({
  version: new LosslessNumber("9007199254740993"),
  truncated: false,
  columns: ["elementId", "distance", "sourceElementId"],
  rows: [
    [sources[0].elementId, 0, sources[0].elementId],
    [sources[1].elementId, 0, sources[1].elementId],
    ["graph/v:P:c", new LosslessNumber("1"), sources[0].elementId],
  ],
});

test("多起点按完整身份切换，构造请求保留精确版本与显式子标签", () => {
  const one = toggleReachabilitySource([], "graph/v:P:a");
  assert.deepEqual(one, [{ elementId: "graph/v:P:a" }]);
  assert.deepEqual(toggleReachabilitySource(one, "graph/v:P:a"), []);
  assert.equal(toggleReachabilitySource(one, "graph/v:Q:a").length, 2);
  const input = options();
  assert.equal(String(input.mappingVersion), "9007199254740993");
  assert.deepEqual(input.sources, sources);
  assert.notEqual(input.sources, sources);
  input.sources[0].elementId = "changed";
  assert.equal(sources[0].elementId, "graph/v:P:a");
  assert.deepEqual(
    reachabilityOptions(1, sources, "BOTH", [], "0", ["R"]).relationshipTypes,
    [],
  );
});

test("影响范围拒绝非法表单，但不把服务端可配置起点上限固定在前端", () => {
  for (const hops of ["-1", "01", "1.5", "2147483648", "1e3", "", " 1"])
    assert.throws(() =>
      reachabilityOptions(1, sources, "OUT", ["R"], hops, ["R"]),
    );
  assert.throws(() => reachabilityOptions(0, sources, "OUT", [], "1", []));
  assert.throws(() => reachabilityOptions(1, [], "OUT", [], "1", []));
  assert.throws(() =>
    reachabilityOptions(1, [sources[0], sources[0]], "OUT", [], "1", []),
  );
  assert.throws(() => reachabilityOptions(1, sources, "out", [], "1", []));
  assert.throws(() =>
    reachabilityOptions(1, sources, "OUT", ["R", "R"], "1", ["R"]),
  );
  assert.throws(() =>
    reachabilityOptions(1, sources, "OUT", ["unknown"], "1", ["R"]),
  );
  assert.throws(() =>
    reachabilityOptions(1, [{ elementId: "a", label: "" }], "OUT", [], "1", []),
  );
  assert.equal(
    reachabilityOptions(
      1,
      Array.from({ length: 129 }, (_, i) => ({ elementId: String(i) })),
      "OUT",
      [],
      "1",
      [],
    ).sources.length,
    129,
  );
});

test("完整结果验证区分版本、截断、固定列、排序与起点来源，避免错误表格误导", () => {
  assert.doesNotThrow(() => assertReachabilityResult(result(), options()));
  for (const patch of [
    { version: 1 },
    { truncated: true },
    { columns: ["sourceElementId", "distance", "elementId"] },
  ])
    assert.throws(() =>
      assertReachabilityResult({ ...result(), ...patch }, options()),
    );
  for (const rows of [
    [],
    result().rows.slice(1),
    [...result().rows, result().rows[0]],
    [...result().rows.slice(0, 2), ["c", "1", sources[0].elementId]],
    [...result().rows.slice(0, 2), ["c", 4, sources[0].elementId]],
    [...result().rows.slice(0, 2), ["c", 1, "foreign-source"]],
    [result().rows[1], result().rows[0]],
    [[sources[0].elementId, 0, sources[1].elementId], result().rows[1]],
  ])
    assert.throws(() =>
      assertReachabilityResult({ ...result(), rows }, options()),
    );
});
