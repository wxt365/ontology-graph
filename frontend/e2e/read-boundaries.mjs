import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { executionDetails, openLibrary } from "./workspace-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL;
assert.ok(origin, "需要Vite工作台地址，业务API全部由隔离替身提供");
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage();
const errors = [],
  entries = new Map();
page.on("pageerror", (error) => errors.push(error.message));
page.on("dialog", (dialog) => dialog.accept());
const schema = JSON.parse(
  fs.readFileSync(
    new URL("../../examples/modern/schema.json", import.meta.url),
    "utf8",
  ),
);
let summaries = 0,
  graphPages = 0,
  releaseGraph,
  releaseQueries,
  queryPages = 0;
const graphWait = new Promise((resolve) => {
  releaseGraph = resolve;
});
const queryWait = new Promise((resolve) => {
  releaseQueries = resolve;
});
const graphInfo = (graph) => ({
  graph,
  publishedVersion: 1,
  draftRevision: 0,
  draftBaseVersion: null,
  dashboardRevision: 0,
});
const queryInfo = (id) => ({
  id,
  revision: 1,
  savedAt: "now",
  name: id,
  mappingVersion: 1,
});
const observation = (entry) => ({
  ...entry,
  instanceId: "instance",
  createdAt: "now",
  startedAt: null,
  finishedAt: null,
  errorCode: null,
});
await page.route("**/*", async (route) => {
  const req = route.request(),
    url = new URL(req.url()),
    path = url.pathname;
  if (!path.startsWith("/graphs/") && !path.startsWith("/workbench/api/"))
    return route.continue();
  const reply = (value, status = 200) =>
    route.fulfill({
      status,
      contentType: "application/json",
      body: JSON.stringify(value),
    });
  if (path.endsWith("/bootstrap"))
    return reply({ requiresAuthentication: false });
  if (path === "/workbench/api/graphs") {
    if (url.searchParams.has("after")) {
      graphPages++;
      await graphWait;
      return reply({
        items: [graphInfo("demo"), graphInfo("other")],
        nextAfter: null,
      });
    }
    return reply({ items: [graphInfo("demo")], nextAfter: "demo" });
  }
  if (/^\/graphs\/[^/]+\/schema$/.test(path))
    return reply({ version: 1, schema });
  if (path.endsWith("/queries")) {
    if (url.searchParams.has("after")) {
      queryPages++;
      await queryWait;
      return reply({
        items: [queryInfo("first"), queryInfo("second")],
        nextAfter: null,
      });
    }
    return reply({ items: [queryInfo("first")], nextAfter: "first" });
  }
  if (/\/executions\//.test(path)) {
    const id = path.split("/")[6];
    if (req.method() === "PUT") {
      const entry = {
        id,
        graph: "demo",
        path: JSON.parse(req.postData()).path,
        state: "RESERVED",
      };
      entries.set(id, entry);
      return reply(observation(entry));
    }
    const entry = entries.get(id);
    assert.ok(entry);
    if (path.endsWith("/summary")) {
      summaries++;
      const query = {
        schemaVersion: 1,
        mode: "sql",
        reason: "FIXED_UP_TO_THREE_SEGMENTS",
        outcome: "success",
        stage: "service",
        elapsedMs: 1,
        stageMs: { execute: 1 },
        backfillMs: null,
        sqlAttempts: 1,
        sqlExecutions: 1,
        jdbcRows: 123,
        work: {},
        layers: [],
        omittedLayers: 0,
        failure: null,
        returnedRows: 1,
        resultTruncated: false,
        dorisScannedRows: null,
        profiledStatements: 0,
        profileStatus: "NOT_COLLECTED",
      };
      if (summaries === 2) delete query.stageMs;
      const execution = observation(entry);
      if (summaries === 3) execution.instanceId = "wrong-instance";
      return reply({ execution, query });
    }
    return reply(observation(entry));
  }
  if (path === "/graphs/demo/query") {
    const entry = entries.get(req.headers()["x-ontograph-execution-id"]);
    assert.ok(entry);
    entry.state = "SUCCEEDED";
    return reply({
      version: 1,
      columns: ["count"],
      rows: [[1]],
      truncated: false,
    });
  }
  if (path.endsWith("/tables")) return reply([]);
  return reply({ code: "NOT_FOUND", message: "隔离测试未保存文档" }, 404);
});
try {
  await page.goto(origin + "/workbench/");
  const moreGraphs = page.getByRole("button", {
    name: "加载更多图",
    exact: true,
  });
  await moreGraphs.waitFor();
  await moreGraphs.evaluate((button) => {
    button.click();
    button.click();
  });
  await page.waitForFunction(
    () => document.querySelector('[aria-label="刷新图列表"]').disabled,
  );
  assert.equal(graphPages, 1);
  releaseGraph();
  await moreGraphs.waitFor({ state: "detached" });
  await selectGraph(page, "demo");
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const controls = page.getByLabel("服务端执行状态", { exact: true }).first();
  await controls
    .getByRole("status")
    .filter({ hasText: "服务端已成功结束" })
    .waitFor();
  await executionDetails(controls);
  await controls
    .getByRole("button", { name: "读取本次执行摘要", exact: true })
    .click();
  const panel = controls.getByLabel("本次查询执行摘要", { exact: true });
  await panel.getByText(/JDBC读取行数 123/).waitFor();
  await controls
    .getByRole("button", { name: "重新读取执行摘要", exact: true })
    .click();
  await panel.getByRole("alert").filter({ hasText: "上次摘要" }).waitFor();
  assert.match(await panel.innerText(), /JDBC读取行数 123/);
  await controls
    .getByRole("button", { name: "重新读取执行摘要", exact: true })
    .click();
  await panel.getByRole("alert").filter({ hasText: "不一致" }).waitFor();
  assert.match(await panel.innerText(), /JDBC读取行数 123/);
  await openLibrary(page);
  const moreQueries = page.getByRole("button", {
    name: "更多查询",
    exact: true,
  });
  await moreQueries.waitFor();
  await moreQueries.evaluate((button) => {
    button.click();
    button.click();
  });
  await page.waitForFunction(() =>
    [...document.querySelectorAll("button")].some(
      (b) => b.textContent === "更多查询" && b.disabled,
    ),
  );
  assert.equal(queryPages, 1);
  releaseQueries();
  await moreQueries.waitFor({ state: "detached" });
  assert.equal(
    await page
      .getByRole("button", { name: "first · revision 1", exact: true })
      .count(),
    1,
  );
  assert.equal(
    await page
      .getByRole("button", { name: "second · revision 1", exact: true })
      .count(),
    1,
  );
  assert.deepEqual(errors, []);
  console.log(
    "通过：真实React图/查询列表双击去重；摘要损坏和身份不符时保留上次有效摘要，工作台无渲染异常。",
  );
} finally {
  releaseGraph();
  releaseQueries();
  await browser.close();
}
