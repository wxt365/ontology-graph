import test from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import cytoscape from "cytoscape";

// 使用生产同步代码与真实无界面 Cytoscape，覆盖增量结果的坐标和连边回归。
const directory = mkdtempSync(join(tmpdir(), "ontograph-canvas-"));
let syncGraphElements;
try {
  execFileSync(process.execPath, [
    "node_modules/typescript/bin/tsc",
    "src/vendor/syncGraphElements.ts",
    "--ignoreConfig",
    "--outDir",
    directory,
    "--module",
    "esnext",
    "--target",
    "es2022",
    "--moduleResolution",
    "bundler",
    "--skipLibCheck",
  ]);
  const source = readFileSync(join(directory, "syncGraphElements.js"), "utf8");
  ({ syncGraphElements } = await import(
    "data:text/javascript;base64," + Buffer.from(source).toString("base64")
  ));
} finally {
  rmSync(directory, { recursive: true, force: true });
}

test("增量样例保留拖动位置，新节点分开放置，显式坐标不丢失", () => {
  const cy = cytoscape({ headless: true });
  try {
    syncGraphElements(cy, [{ data: { id: "kept" } }]);
    cy.getElementById("kept").position({ x: 321, y: 456 });
    syncGraphElements(cy, [
      { data: { id: "kept", value: "更新属性" } },
      { data: { id: "new-a" } },
      { data: { id: "new-b" } },
      { data: { id: "positioned" }, position: { x: -100, y: -200 } },
      { data: { id: "edge", source: "kept", target: "new-a" } },
    ]);
    assert.deepEqual(cy.getElementById("kept").position(), { x: 321, y: 456 });
    assert.equal(cy.getElementById("kept").data("value"), "更新属性");
    assert.notDeepEqual(
      cy.getElementById("new-a").position(),
      cy.getElementById("new-b").position(),
    );
    assert.deepEqual(cy.getElementById("positioned").position(), {
      x: -100,
      y: -200,
    });
    syncGraphElements(cy, [
      { data: { id: "kept" } },
      { data: { id: "new-b" } },
      { data: { id: "edge", source: "new-b", target: "kept" } },
    ]);
    assert.equal(cy.nodes().length, 2);
    assert.equal(cy.edges().length, 1);
    assert.equal(cy.getElementById("edge").source().id(), "new-b");
    assert.equal(cy.getElementById("edge").target().id(), "kept");
    syncGraphElements(cy, []);
    assert.equal(cy.elements().length, 0);
  } finally {
    cy.destroy();
  }
});

test("单点图中心追加邻居不重叠，固定根节点位置不变", () => {
  const cy = cytoscape({ headless: true });
  try {
    syncGraphElements(cy, [{ data: { id: "root" } }]);
    const extent = cy.extent(),
      position = {
        x: (extent.x1 + extent.x2) / 2,
        y: (extent.y1 + extent.y2) / 2,
      };
    const root = cy.getElementById("root");
    root.position(position);
    root.lock();
    syncGraphElements(cy, [
      { data: { id: "root" } },
      { data: { id: "neighbor" } },
      { data: { id: "edge", source: "root", target: "neighbor" } },
    ]);
    assert.deepEqual(root.position(), position);
    assert.equal(root.locked(), true);
    const neighbor = cy.getElementById("neighbor").position();
    assert.ok(
      Math.hypot(neighbor.x - position.x, neighbor.y - position.y) >= 32,
      "新增邻居不能盖住根节点",
    );
  } finally {
    cy.destroy();
  }
});
