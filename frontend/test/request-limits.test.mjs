import test from "node:test";
import assert from "node:assert/strict";
import {
  requestLimits,
  validateTimeout,
} from "../src/model/request-limits.mjs";

test("传输预算保留默认值，可分别覆盖且结果不可变", () => {
  assert.deepEqual(requestLimits({}), {
    requestTimeoutMs: 75000,
    controlTimeoutMs: 10000,
  });
  const configured = requestLimits({
    VITE_REQUEST_TIMEOUT_MS: "120000",
    VITE_CONTROL_TIMEOUT_MS: "20000",
  });
  assert.deepEqual(configured, {
    requestTimeoutMs: 120000,
    controlTimeoutMs: 20000,
  });
  assert.ok(Object.isFrozen(configured));
  assert.equal(
    requestLimits({ VITE_REQUEST_TIMEOUT_MS: "3600000" }).requestTimeoutMs,
    3600000,
  );
});

test("环境配置和单次请求均拒绝非法、非整数及溢出的期限", () => {
  for (const key of ["VITE_REQUEST_TIMEOUT_MS", "VITE_CONTROL_TIMEOUT_MS"]) {
    for (const value of [
      "",
      "0",
      "-1",
      "1.5",
      "NaN",
      "Infinity",
      "3600001",
      "9007199254740992",
      "1s",
      " 10 ",
      10,
    ]) {
      assert.throws(
        () => requestLimits({ [key]: value }),
        undefined,
        `${key}=${value}`,
      );
    }
  }
  for (const value of [0, -1, 1.5, NaN, Infinity, 3600001, "1000", null]) {
    assert.throws(() => validateTimeout(value, "等待时间"));
  }
  assert.equal(validateTimeout(1, "等待时间"), 1);
});
