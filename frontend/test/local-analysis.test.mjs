import test from "node:test";
import assert from "node:assert/strict";
import { LosslessNumber, parse } from "lossless-json";
import {
  localAnalysisDefinitions,
  localAnalysisOptions,
  assertLocalAnalysisResult,
} from "../src/model/local-analysis.mjs";

const vertices = [
  { elementId: "g/v:P:a", labels: ["P"], title: "a" },
  { elementId: "g/v:P:b", labels: ["P"], title: "b" },
];
test("两种3C过程生成同名专用定义，保留大版本；拒绝任意对象过程", () => {
  for (const [name, type] of [
    ["jaccard", "JACCARD_OPTIONS"],
    ["cycleDetection", "CYCLE_OPTIONS"],
  ]) {
    const definitions = localAnalysisDefinitions(`CALL algo.${name}($x);`, {
      x: { mappingVersion: new LosslessNumber("9007199254740993") },
    });
    assert.equal(definitions.x.type, type);
    assert.equal(
      String(parse(definitions.x.defaultJson).mappingVersion),
      "9007199254740993",
    );
    assert.throws(() =>
      localAnalysisDefinitions(`CALL algo.${name}($x)`, { options: {} }),
    );
    assert.throws(() =>
      localAnalysisDefinitions(`CALL algo.${name}($x)`, { x: null }),
    );
  }
  assert.throws(() =>
    localAnalysisDefinitions("CALL other.run($x)", { x: {} }),
  );
});

test("表单显式选择端点、诱导顶点和关系，不生成全库候选", () => {
  const pair = localAnalysisOptions(
    "jaccard",
    1,
    vertices.map((v) => v.elementId),
    ["R"],
    "OUT",
    vertices,
    ["R"],
  );
  assert.deepEqual(pair.pairs[0].left, { elementId: vertices[0].elementId });
  const induced = localAnalysisOptions(
    "cycleDetection",
    1,
    [vertices[0].elementId],
    ["R"],
    "OUT",
    vertices,
    ["R"],
  );
  assert.equal(induced.vertices.length, 1);
  for (const ids of [
    [],
    ["unknown"],
    [vertices[0].elementId, vertices[0].elementId],
  ])
    assert.throws(() =>
      localAnalysisOptions("cycleDetection", 1, ids, ["R"], "OUT", vertices, [
        "R",
      ]),
    );
  assert.throws(() =>
    localAnalysisOptions(
      "jaccard",
      1,
      vertices.map((v) => v.elementId),
      [],
      "OUT",
      vertices,
      ["R"],
    ),
  );
  assert.throws(() =>
    localAnalysisOptions(
      "jaccard",
      1,
      vertices.map((v) => v.elementId),
      ["R"],
      "BAD",
      vertices,
      ["R"],
    ),
  );
});

test("完整结果检查拒绝截断、版本错位和错误一致性", () => {
  const result = {
    version: 1,
    truncated: false,
    columns: [
      "hasCycle",
      "cycle",
      "topologicalOrder",
      "inputDigest",
      "inputConsistency",
    ],
    rows: [
      [false, null, ["a"], "v1:" + "a".repeat(64), "MATERIALIZED_OBSERVATION"],
    ],
  };
  assertLocalAnalysisResult(result, "cycleDetection", 1);
  assert.throws(() =>
    assertLocalAnalysisResult(
      { ...result, truncated: true },
      "cycleDetection",
      1,
    ),
  );
  assert.throws(() => assertLocalAnalysisResult(result, "cycleDetection", 2));
  assert.throws(() =>
    assertLocalAnalysisResult(
      { ...result, rows: [[false]] },
      "cycleDetection",
      1,
    ),
  );
});

test("相似度响应核对端点、精确交并计数与空集语义", () => {
  const input = localAnalysisOptions(
    "jaccard",
    1,
    vertices.map((v) => v.elementId),
    ["R"],
    "OUT",
    vertices,
    ["R"],
  );
  const result = {
    version: 1,
    truncated: false,
    columns: [
      "leftElementId",
      "rightElementId",
      "leftNeighbors",
      "rightNeighbors",
      "commonNeighbors",
      "unionNeighbors",
      "jaccard",
      "inputConsistency",
    ],
    rows: [
      [
        vertices[0].elementId,
        vertices[1].elementId,
        2,
        3,
        1,
        4,
        0.25,
        "MATERIALIZED_OBSERVATION",
      ],
    ],
  };
  assertLocalAnalysisResult(result, "jaccard", 1, input);
  for (const [column, value] of [
    [0, "other"],
    [2, -1],
    [4, 3],
    [5, 5],
    [6, null],
    [6, 0.5],
  ]) {
    const copy = structuredClone(result);
    copy.rows[0][column] = value;
    assert.throws(() => assertLocalAnalysisResult(copy, "jaccard", 1, input));
  }
  const zero = {
    ...result,
    rows: [
      [
        vertices[0].elementId,
        vertices[1].elementId,
        0,
        0,
        0,
        0,
        null,
        "MATERIALIZED_OBSERVATION",
      ],
    ],
  };
  assertLocalAnalysisResult(zero, "jaccard", 1, input);
});

test("判环响应拒绝伪闭合、倒向边及不完整拓扑序", () => {
  const input = localAnalysisOptions(
    "cycleDetection",
    1,
    vertices.map((v) => v.elementId),
    ["R"],
    "OUT",
    vertices,
    ["R"],
  );
  const node = (id) => ({ type: "vertex", elementId: id });
  const [a, b] = vertices.map((v) => v.elementId);
  const result = {
    version: 1,
    truncated: false,
    columns: [
      "hasCycle",
      "cycle",
      "topologicalOrder",
      "inputDigest",
      "inputConsistency",
    ],
    rows: [
      [
        true,
        {
          type: "path",
          vertices: [node(a), node(b), node(a)],
          edges: [
            { type: "edge", source: a, target: b, label: "R" },
            { type: "edge", source: b, target: a, label: "R" },
          ],
        },
        null,
        "v1:" + "a".repeat(64),
        "MATERIALIZED_OBSERVATION",
      ],
    ],
  };
  assertLocalAnalysisResult(result, "cycleDetection", 1, input);
  const broken = structuredClone(result);
  broken.rows[0][1].edges[0].target = a;
  assert.throws(() =>
    assertLocalAnalysisResult(broken, "cycleDetection", 1, input),
  );
  const dag = {
    ...result,
    rows: [
      [false, null, [a], "v1:" + "a".repeat(64), "MATERIALIZED_OBSERVATION"],
    ],
  };
  assert.throws(() =>
    assertLocalAnalysisResult(dag, "cycleDetection", 1, input),
  );
  dag.rows[0][2] = [a, b];
  assertLocalAnalysisResult(dag, "cycleDetection", 1, input);
});
