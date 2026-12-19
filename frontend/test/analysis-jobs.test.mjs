import test from "node:test";
import assert from "node:assert/strict";
import { LosslessNumber } from "lossless-json";
import {
  assertAnalysisStatus,
  assertAnalysisPage,
  assertAnalysisListing,
  wccProjection,
  exportAnalysis,
} from "../src/model/analysis-jobs.mjs";

const digest = "v1:" + "a".repeat(64);
const job = () => ({
  id: "00000000-0000-0000-0000-000000000001",
  graph: "g",
  ownerNode: "local",
  ownerInstance: "00000000-0000-0000-0000-000000000002",
  projection: {
    mappingVersion: new LosslessNumber("9007199254740993"),
    vertexLabels: ["P"],
    relationshipTypes: ["R"],
  },
  submittedAt: "2026-12-19T00:00:00Z",
  updatedAt: "2026-12-19T00:00:01Z",
  expiresAt: "2026-12-20T00:00:00Z",
  state: "SUCCEEDED",
  progress: {
    vertices: 3,
    edges: 1,
    sqlExecutions: 2,
    jdbcRows: 4,
    workBytes: 100,
    stageMs: { load: 5 },
  },
  failure: null,
  resultRows: 3,
  resultBytes: 128,
  components: 2,
  inputDigest: digest,
  mappingDigest: "b".repeat(64),
  consistency: "MATERIALIZED_OBSERVATION",
});
const page = (rows, nextAfter) => ({
  columns: ["elementId", "componentId", "componentSize"],
  rows,
  nextAfter,
  inputDigest: digest,
  mappingVersion: new LosslessNumber("9007199254740993"),
});

test("WCC投影显式选择，保留大版本且不接受空范围或重复标签", () => {
  assert.equal(
    String(
      wccProjection(new LosslessNumber("9007199254740993"), ["P"], ["R"], "v1")
        .mappingVersion,
    ),
    "9007199254740993",
  );
  for (const [v, e] of [
    [[], ["R"]],
    [["P", "P"], ["R"]],
  ])
    assert.throws(() => wccProjection(1, v, e, ""));
});

test("显式空关系集合表达纯顶点WCC，不隐式扩展为全部关系", () => {
  assert.deepEqual(wccProjection(1, ["P"], [], "").relationshipTypes, []);
});

test("状态、列表与结果页拒绝错误终态证据和非正分量规模", () => {
  assertAnalysisStatus(job());
  assert.throws(() => assertAnalysisStatus({ ...job(), inputDigest: null }));
  assert.throws(() => assertAnalysisStatus({ ...job(), state: "UNKNOWN" }));
  assertAnalysisListing({
    ownerNode: "local",
    instanceId: job().ownerInstance,
    availableNodes: ["local"],
    items: [job()],
    nextAfter: null,
  });
  assertAnalysisPage(page([["v1", "v1", 1]], null));
  assert.throws(() => assertAnalysisPage(page([["v1", "v1", 0]], null)));
});

test("完整导出逐页保存冻结输入，最后核对总行数并写完成标记", async () => {
  const output = [],
    cursors = [];
  await exportAnalysis(
    job(),
    async (cursor) => {
      cursors.push(cursor);
      return cursor == null
        ? page(
            [
              ["a", "a", 2],
              ["b", "a", 2],
            ],
            "next",
          )
        : page([["c", "c", 1]], null);
    },
    async (line) => output.push(line),
    () => {},
  );
  assert.deepEqual(cursors, [null, "next"]);
  assert.ok(output[0].includes("9007199254740993"));
  assert.deepEqual(JSON.parse(output.at(-1)), {
    completed: true,
    rows: 3,
    inputDigest: digest,
  });
});

test("导出拒绝错摘要、循环游标、行数缺失及停止；失败不写完成标记", async () => {
  for (const read of [
    async () => ({ ...page([], null), inputDigest: "v1:" + "c".repeat(64) }),
    async () => page([["a", "a", 1]], "same"),
    async () => page([["a", "a", 1]], null),
  ]) {
    const output = [];
    await assert.rejects(
      exportAnalysis(
        job(),
        read,
        async (line) => output.push(line),
        () => {},
      ),
    );
    assert.ok(!output.some((line) => line.includes('"completed":true')));
  }
  await assert.rejects(
    exportAnalysis(
      job(),
      async () => page([], null),
      async () => {},
      () => {
        throw new Error("stop");
      },
    ),
  );
});
