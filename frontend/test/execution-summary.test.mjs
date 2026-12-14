import test from "node:test";
import assert from "node:assert/strict";
import { parse } from "lossless-json";
import { decodeResponse } from "../src/model/response.mjs";
import { assertSummaryIdentity } from "../src/model/execution-summary.mjs";

const path = "/workbench/api/graphs/example/executions/id/summary";
const status = {
  instanceId: "instance",
  id: "id",
  graph: "example",
  path: "/graphs/example/query",
  state: "RUNNING",
  createdAt: "now",
  startedAt: "now",
  finishedAt: null,
  errorCode: null,
};
const query = {
  schemaVersion: 1,
  mode: "frontier",
  reason: "VARIABLE_RELATIONSHIP",
  outcome: "running",
  stage: "execute",
  elapsedMs: 10,
  stageMs: { compile: 1 },
  backfillMs: null,
  sqlAttempts: 1,
  sqlExecutions: 1,
  jdbcRows: 2,
  work: { seeds: 2 },
  layers: [
    {
      sequence: 1,
      segment: 0,
      depth: 1,
      inputVertices: 2,
      recordKind: "EDGE_RECORDS",
      adjacencyBatches: 1,
      adjacencyRecords: 2,
      completed: false,
      targetFound: false,
    },
  ],
  omittedLayers: 0,
  failure: null,
  returnedRows: null,
  resultTruncated: null,
  dorisScannedRows: null,
  profiledStatements: 0,
  profileStatus: "NOT_COLLECTED",
};
const summary = () => structuredClone({ execution: status, query });

test("摘要接受预留、运行、成功和失败证据，并原样保留Long精度", () => {
  for (const state of ["RESERVED", "RUNNING", "SUCCEEDED", "FAILED"]) {
    const value = summary();
    value.execution.state = state;
    if (state === "RESERVED") value.query = null;
    if (state === "FAILED")
      value.query.failure = {
        code: "TIMEOUT",
        stage: "execute",
        layer: 1,
        limit: { constraint: "deadline", maximum: 30, observed: null },
      };
    assert.equal(decodeResponse(path, value), value);
  }
  const value = parse(
    JSON.stringify(summary()).replace(
      '"jdbcRows":2',
      '"jdbcRows":9223372036854775807',
    ),
  );
  assert.equal(
    String(decodeResponse(path, value).query.jdbcRows),
    "9223372036854775807",
  );
});

test("缺失嵌套字段、错误集合和计数拒绝进入渲染，不能补0", () => {
  const mutations = [
    (v) => delete v.query.stageMs,
    (v) => delete v.query.work,
    (v) => delete v.query.layers,
    (v) => (v.query.layers = {}),
    (v) => (v.query.work = []),
    (v) => (v.query.stageMs.compile = "1"),
    (v) => (v.query.layers[0].inputVertices = -1),
    (v) => delete v.query.layers[0].completed,
    (v) => (v.query.sqlAttempts = 1.5),
    (v) => (v.query.jdbcRows = Number.MAX_SAFE_INTEGER + 1),
    (v) => (v.query.failure = { code: "TIMEOUT" }),
    (v) => (v.query = undefined),
    (v) => delete v.execution.instanceId,
    (v) => (v.execution.state = "UNKNOWN"),
  ];
  for (const mutate of mutations) {
    const value = summary();
    mutate(value);
    assert.throws(() => decodeResponse(path, value));
  }
});

test("摘要身份必须与原执行一致", () => {
  assert.doesNotThrow(() => assertSummaryIdentity(summary(), status));
  for (const key of ["id", "graph", "path", "instanceId"]) {
    assert.throws(
      () => assertSummaryIdentity(summary(), { ...status, [key]: "different" }),
      /不一致/,
    );
  }
});
