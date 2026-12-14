import test from "node:test";
import assert from "node:assert/strict";
import { initialPublicationState, publicationTransition as step } from "../src/model/workflows/publication-state.mjs";
import { parse, stringify } from "lossless-json";

test("准备响应丢失时保留原发布标识与精确草稿修订", () => {
  const original = { publicationId: "original", draftRevision: parse("9223372036854775806"), status: "UNKNOWN" };
  const state = step(step(initialPublicationState(), { type: "track", attempt: original }), { type: "failed", rejected: false });
  assert.equal(state.attempt.publicationId, "original");
  assert.match(stringify(state.attempt), /9223372036854775806/);
  assert.equal(state.attempt.status, "UNKNOWN");
});

test("提交证据确认后，模型回读及草稿同步失败不把结果退回未知或拒绝", () => {
  const committed = { publicationId: "original", status: "COMMITTED", version: 3 };
  const state = step(initialPublicationState(), { type: "observed", attempt: committed });
  for (const rejected of [false, true]) {
    assert.equal(step(state, { type: "failed", rejected, fallback: { ...committed, status: "PREPARED" } }), state);
  }
});

test("重试准备取得冻结模型后，审查失败不能用旧恢复快照抹掉模型标识", () => {
  const original = { publicationId: "original", draftRevision: 7, status: "UNKNOWN" };
  let state = step(initialPublicationState(), { type: "track", attempt: original });
  state = step(state, { type: "prepared", intent: { ...original, modelRevision: "frozen", expectedVersion: 2 } });
  state = step(state, { type: "failed", rejected: false, fallback: original });
  assert.equal(state.attempt.modelRevision, "frozen");
  assert.equal(state.attempt.publicationId, "original");
  assert.equal(state.attempt.status, "UNKNOWN");
});

test("审查拒绝保留报告与原冻结修订，明确结束恢复才清理标识", () => {
  const intent = { publicationId: "original", modelRevision: "frozen", draftRevision: 7, expectedVersion: 2 };
  const review = { report: { canCommit: false }, digest: "report" };
  const state = step(step(initialPublicationState(), { type: "prepared", intent }), { type: "reviewed", review });
  assert.equal(state.attempt.status, "REJECTED");
  assert.equal(state.attempt.modelRevision, "frozen");
  assert.equal(step(state, { type: "clearReview" }).attempt, state.attempt);
  assert.equal(step(state, { type: "endRecovery" }).attempt, null);
  assert.equal(step(state, { type: "endRecovery" }).review, null);
});

test("历史原提交回读与当前映射版本分开，提交确认清除旧审查报告", () => {
  let state = step(initialPublicationState(), { type: "reviewed", review: { report: { canCommit: true } } });
  state = step(state, { type: "observed", attempt: { publicationId: "older", status: "COMMITTED", version: 1, currentVersion: 5 } });
  assert.equal(state.attempt.version, 1);
  assert.equal(state.attempt.currentVersion, 5);
  assert.equal(state.review, null);
  assert.equal(step(state, { type: "refresh" }).refresh, 1);
});
