import test from "node:test";
import assert from "node:assert/strict";
import {
  weightedPathSummary,
  weightedShortestPathCypher,
  weightedShortestPathDefinitions,
} from "../src/model/weighted-shortest-path.mjs";

test("保留精确成本，只将同版完整路径交给画布", () => {
  const digest = "a".repeat(64);
  const row = [
    { vertices: [{}, {}], edges: [{}] },
    "9007199254740993.01",
    true,
    digest,
    "MATERIALIZED_OBSERVATION",
  ];
  const result = {
    version: 1,
    truncated: false,
    columns: ["path", "totalCost", "found", "inputDigest", "inputConsistency"],
    rows: [row],
  };
  assert.match(weightedPathSummary(result, 1), /9007199254740993\.01/);
  assert.throws(() => weightedPathSummary(result, 2));
  assert.throws(() => weightedPathSummary({ ...result, truncated: true }, 1));
  assert.throws(() =>
    weightedPathSummary(
      { ...result, rows: [[null, null, true, digest, row[4]]] },
      1,
    ),
  );
  assert.match(
    weightedPathSummary(
      { ...result, rows: [[null, null, false, digest, row[4]]] },
      1,
    ),
    /不可达/,
  );
  assert.equal(
    weightedShortestPathDefinitions(weightedShortestPathCypher, {
      options: { mappingVersion: 1 },
    }).options.type,
    "WEIGHTED_PATH_OPTIONS",
  );
});
