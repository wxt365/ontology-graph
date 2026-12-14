import test from "node:test";
import assert from "node:assert/strict";
import { assertExecutionStatus, mergeExecutionObservation as merge } from "../src/model/execution-state.mjs";

test("执行控制响应必须具备合法状态、身份与可空字段，不以TS泛型冒充校验", () => {
  const valid = { instanceId: "instance", id: "execution", graph: "graph", path: "/graphs/graph/query",
    state: "RESERVED", createdAt: "2026-12-12T00:00:00Z", startedAt: null, finishedAt: null, errorCode: null };
  assert.equal(assertExecutionStatus(valid), valid);
  for (const invalid of [null, [], {}, { ...valid, state: "UNKNOWN" }, { ...valid, instanceId: 7 },
    { ...valid, errorCode: undefined }, { ...valid, startedAt: {} }, { ...valid, id: "" }])
    assert.throws(() => assertExecutionStatus(invalid), /执行响应|执行状态/);
});

test("迟到RUNNING和RESERVED不能覆盖取消、成功或失败终态", () => {
  for (const state of ["CANCELLED", "SUCCEEDED", "FAILED", "CANCEL_UNCONFIRMED", "EXPIRED"]) {
    const original = { state, evidence: "原终态" };
    for (const incoming of ["RUNNING", "RESERVED", "CANCEL_REQUESTED"])
      assert.equal(merge(original, { state: incoming, evidence: "旧回读" }, 1, 2), original);
  }
});
test("已请求取消不因较晚发起但读取到旧快照的请求倒退", () => {
  const original = { state: "CANCEL_REQUESTED" };
  assert.equal(merge(original, { state: "RUNNING" }, 3, 2), original);
  assert.equal(merge({ state: "RUNNING" }, { state: "RESERVED" }, 3, 2).state, "RUNNING");
});
test("过时观察不能覆盖新观察，但原请求取得的终态证据仍可接受", () => {
  const current = { state: "RUNNING" };
  assert.equal(merge(current, { state: "RESERVED" }, 1, 2), current);
  assert.equal(merge(current, { state: "SUCCEEDED" }, 1, 2).state, "SUCCEEDED");
});
test("未知状态与互相冲突的终态被拒绝，不能静默采纳", () => {
  assert.throws(() => merge(undefined, { state: "UNKNOWN" }, 1, 0), /状态不合法/);
  assert.throws(() => merge({ state: "SUCCEEDED" }, { state: "CANCELLED" }, 2, 1), /冲突的终态/);
});
test("正常进展、首次读取终态和相同终态重复读取保留证据", () => {
  assert.equal(merge(undefined, { state: "RESERVED" }, 1, 0).state, "RESERVED");
  assert.equal(merge({ state: "RUNNING" }, { state: "CANCEL_REQUESTED" }, 2, 1).state, "CANCEL_REQUESTED");
  const completed = { state: "SUCCEEDED", evidence: "第一次确认" };
  assert.equal(merge(completed, { state: "SUCCEEDED", evidence: "重复响应" }, 2, 1), completed);
});
