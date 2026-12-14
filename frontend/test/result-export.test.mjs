import test from "node:test";
import assert from "node:assert/strict";
import { parse, stringify } from "lossless-json";
import {
  effectiveParameters,
  executionSource,
  resultExport,
} from "../src/model/result-export.mjs";

test("导出保留原始大整数、DECIMAL、重复列名、图值与截断边界", () => {
  const result = parse(
    '{"version":9223372036854775807,"columns":["n","n"],"rows":[[170141183460469231731687303715884105727,0.123456789012345678901234567890]],"truncated":true}',
  );
  const values = parse('{"price":1234567890123456.7890}');
  const source = executionSource(
    "example",
    "MATCH (n) RETURN n",
    values,
    { id: "q", revision: parse("9223372036854775807") },
    "start",
    "received",
  );
  values.price = 0;
  const exported = parse(resultExport(result, source, "exported"));
  assert.equal(String(exported.mappingVersion), "9223372036854775807");
  assert.equal(String(exported.source.query.revision), "9223372036854775807");
  assert.equal(
    String(exported.source.parameters.price),
    "1234567890123456.7890",
  );
  assert.equal(stringify(exported.rows), stringify(result.rows));
  assert.deepEqual(exported.columns, ["n", "n"]);
  assert.equal(exported.truncated, true);
  assert.equal(String(exported.rowCount), "1");
  assert.equal(exported.source.receivedAt, "received");
  assert.equal(exported.exportedAt, "exported");
});
test("参数默认、卡片保存、本次输入按顺序覆盖且不修改输入", () => {
  const defs = {
    id: { defaultJson: "170141183460469231731687303715884105727" },
    name: { defaultJson: '"default"' },
  };
  const params = effectiveParameters(
    defs,
    '{"name":"saved"}',
    '{"name":"input"}',
  );
  assert.equal(String(params.id), "170141183460469231731687303715884105727");
  assert.equal(params.name, "input");
  assert.throws(() => effectiveParameters(defs, "[]"));
  assert.throws(() => effectiveParameters(defs, '{"name":1,"name":2}'));
  assert.equal(defs.name.defaultJson, '"default"');
});
test("空结果可导出，缺少执行来源拒绝导出，不伪造新执行", () => {
  const result = { version: 1, columns: ["x"], rows: [], truncated: false };
  const source = executionSource(
    "example",
    "MATCH (n) RETURN n",
    {},
    null,
    "start",
    "received",
    { type: "CARD", boardId: "default", cardId: "a" },
  );
  const value = parse(resultExport(result, source, "later"));
  assert.equal(String(value.rowCount), "0");
  assert.equal(value.source.query, null);
  assert.equal(value.source.origin.cardId, "a");
  assert.throws(() => resultExport(result, null, "later"));
});
