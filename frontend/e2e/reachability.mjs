import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern真实Doris夹具");
const headers = {
  Authorization:
    "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
};
const graph = "reachability-" + Date.now().toString(36),
  endpoint = `${origin}/graphs/${graph}/query`;
const schema = JSON.parse(
  fs.readFileSync(
    new URL("../../examples/modern/schema.json", import.meta.url),
    "utf8",
  ),
);
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } });
const errors = [];
page.on("pageerror", (error) => errors.push(error.message));
const drawer = () =>
  page.getByRole("dialog", { name: "多起点影响范围", exact: true });
const result = () => drawer().getByLabel("影响范围结果", { exact: true });
const input = () => drawer().getByLabel("影响范围最大跳数");
async function open() {
  if (!(await drawer().isVisible()))
    await page.getByRole("button", { name: /^多起点影响范围（/ }).click();
}
async function close() {
  await drawer()
    .getByRole("button", { name: "关闭多起点影响范围", exact: true })
    .click();
}
async function query(cypher) {
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page.getByLabel("Cypher 查询", { exact: true }).fill(cypher);
  const response = page.waitForResponse(
    (value) => value.url() === endpoint && value.request().method() === "POST",
  );
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const value = await response;
  assert.equal(value.status(), 200, await value.text());
  return value.json();
}
async function run() {
  await drawer()
    .getByRole("button", { name: "分析影响范围", exact: true })
    .click();
  await drawer()
    .getByRole("button", { name: "分析影响范围", exact: true })
    .waitFor();
}
try {
  const publication = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: schema },
  );
  assert.equal(publication.status(), 200, await publication.text());
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  const editor = page.getByLabel("Cypher 查询", { exact: true });
  await editor.fill("CALL alg");
  await editor.press("Control+Space");
  await page.getByRole("option").filter({ hasText: "algo.reachability" }).first().click();
  assert.equal(await editor.innerText(), "CALL algo.reachability($options)");
  console.log("通过：编辑器只补全已实现的固定CALL，不自动提交查询");
  await query("MATCH (n:person {name:'marko'}) RETURN n");
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page.getByRole("button", { name: "选择影响起点", exact: true }).click();
  const canvas = page.getByRole("img", { name: "查询实例图", exact: true });
  await canvas.scrollIntoViewIfNeeded();
  const bounds = await canvas.boundingBox();
  assert.ok(bounds);
  await canvas.click({
    position: { x: bounds.width / 2, y: bounds.height / 2 },
  });
  await page
    .getByRole("button", { name: "多起点影响范围（1）", exact: true })
    .waitFor();
  await canvas.click({
    position: { x: bounds.width / 2, y: bounds.height / 2 },
  });
  await page
    .getByRole("button", { name: "多起点影响范围（0）", exact: true })
    .waitFor();
  console.log("通过：真实画布点击切换起点，选择模式与详情选择独立");

  const original = await query("MATCH (n) RETURN n LIMIT 20");
  const ids = new Map(
    original.rows.map((row) => [row[0].id, row[0].elementId]),
  );
  const marko = ids.get("v1"),
    josh = ids.get("v4");
  assert.ok(marko && josh);
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page
    .getByLabel("查看图元素", { exact: true })
    .selectOption("v:" + marko);
  await page.getByRole("button", { name: "加入影响起点", exact: true }).click();
  await open();
  await drawer()
    .getByRole("checkbox", { name: "选择起点 person · v4", exact: true })
    .check();
  await drawer()
    .getByRole("checkbox", { name: "影响关系 knows", exact: true })
    .check();
  await drawer()
    .getByRole("checkbox", { name: "影响关系 created", exact: true })
    .check();
  await input().fill("2");
  const algorithmResponse = page.waitForResponse(
    (response) =>
      response.url() === endpoint &&
      response.request().postDataJSON()?.cypher ===
        "CALL algo.reachability($options)",
  );
  await run();
  const response = await algorithmResponse;
  assert.equal(response.status(), 200, await response.text());
  const actual = await response.json();
  assert.equal(actual.rows.length, 5);
  assert.equal(actual.truncated, false);
  assert.deepEqual(actual.columns, [
    "elementId",
    "distance",
    "sourceElementId",
  ]);
  await result()
    .getByRole("heading", { name: "可达节点 5 个", exact: true })
    .waitFor();
  assert.equal(await result().locator("tbody tr").count(), 5);
  const options = response.request().postDataJSON().parameters.options;
  assert.equal(options.mappingVersion, 1);
  assert.equal(options.maxHops, 2);
  assert.deepEqual(
    new Set(options.sources.map((value) => value.elementId)),
    new Set([marko, josh]),
  );
  const software = actual.rows.find((row) => row[0] === ids.get("v3"));
  assert.deepEqual(software, [ids.get("v3"), 1, marko]);
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(/\.png$/, "-impact.png"),
      fullPage: true,
    });
  await input().fill("0"); // 编辑表单不能改写上一结果的导出来源。
  const downloaded = page.waitForEvent("download");
  await result()
    .getByRole("button", { name: "导出当前结果 JSON", exact: true })
    .click();
  const download = await downloaded;
  const exported = JSON.parse(fs.readFileSync(await download.path(), "utf8"));
  assert.equal(exported.rowCount, 5);
  assert.equal(exported.source.parameters.options.maxHops, 2);
  assert.deepEqual(exported.rows, actual.rows);
  await run();
  await result()
    .getByRole("heading", { name: "可达节点 2 个", exact: true })
    .waitFor();
  console.log(
    "通过：真实Doris多起点/并列来源、零跳及冻结结果导出，不追加伪造关系边",
  );

  await drawer().getByRole("button", { name: "清空起点", exact: true }).click();
  await drawer()
    .getByRole("checkbox", { name: "选择起点 person · v1", exact: true })
    .check();
  await input().fill("2");
  // 以下只替换响应内容，仍实际转发一次RUN使执行账本正常结束；这是前端分页替身证据。
  const paged = async (route) => {
    const response = await route.fetch({ maxRetries: 0 });
    assert.equal(response.status(), 200);
    const value = await response.json();
    const prefix = marko.slice(0, marko.lastIndexOf(":") + 1);
    const rows = Array.from({ length: 200 }, (_, i) => [
      prefix +
        Buffer.from("page-" + String(i).padStart(3, "0")).toString("base64url"),
      1,
      marko,
    ]);
    rows.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0));
    value.rows = [[marko, 0, marko], ...rows];
    await route.fulfill({ response, json: value });
  };
  await page.route(endpoint, paged);
  await run();
  await result()
    .getByRole("heading", { name: "可达节点 201 个", exact: true })
    .waitFor();
  assert.equal(await result().locator("tbody tr").count(), 100);
  await result().getByRole("button", { name: "下一页", exact: true }).click();
  assert.equal(await result().locator("tbody tr").count(), 100);
  await result().getByRole("button", { name: "下一页", exact: true }).click();
  assert.equal(await result().locator("tbody tr").count(), 1);
  await page.unroute(endpoint, paged);
  console.log(
    "通过（响应替身）：201行分页只渲染当前100行，末页与完整行数分别展示",
  );

  let release, arrived, handled;
  const gate = new Promise((resolve) => {
    release = resolve;
  });
  const seen = new Promise((resolve) => {
    arrived = resolve;
  });
  const done = new Promise((resolve) => {
    handled = resolve;
  });
  const late = async (route) => {
    const response = await route.fetch({ maxRetries: 0 });
    assert.equal(response.status(), 200);
    arrived();
    await gate;
    await route.fulfill({ response }).catch(() => {});
    handled();
  };
  await page.route(endpoint, late);
  await drawer()
    .getByRole("button", { name: "分析影响范围", exact: true })
    .click();
  await seen;
  const aborted = page.waitForEvent("requestfailed", {
    predicate: (request) =>
      request.url() === endpoint && request.method() === "POST",
  });
  await close();
  await page.getByRole("button", { name: "清空画布", exact: true }).click();
  assert.match((await aborted).failure().errorText, /ABORTED/);
  release();
  await done;
  await page.unroute(endpoint, late);
  await page.getByRole("button", { name: "恢复原查询图", exact: true }).click();
  await open();
  assert.equal(await result().count(), 0);
  assert.equal(
    await drawer().getByRole("checkbox", { checked: true }).count(),
    0,
  );
  console.log(
    "通过（响应延迟）：清空画布终止在途等待，恢复后无旧起点及迟到结果",
  );

  await drawer()
    .getByRole("checkbox", { name: "选择起点 person · v1", exact: true })
    .check();
  let continueRequest, reserved;
  const reservedGate = new Promise((resolve) => {
    continueRequest = resolve;
  });
  const reservedSeen = new Promise((resolve) => {
    reserved = resolve;
  });
  let executionId;
  const hold = async (route) => {
    executionId = route.request().headers()["x-ontograph-execution-id"];
    reserved();
    await reservedGate;
    await route.abort().catch(() => {});
  };
  await page.route(endpoint, hold);
  await drawer()
    .getByRole("button", { name: "分析影响范围", exact: true })
    .click();
  await reservedSeen;
  await drawer()
    .getByRole("button", { name: "请求停止执行", exact: true })
    .click();
  await drawer()
    .getByRole("status")
    .filter({ hasText: "服务端已确认本地执行停止" })
    .waitFor();
  continueRequest();
  await page.unroute(endpoint, hold);
  const state = await page.request.get(
    `${origin}/workbench/api/graphs/${graph}/executions/${executionId}`,
    { headers },
  );
  assert.equal((await state.json()).state, "CANCELLED");
  console.log(
    "通过（提交前延迟）：停止预留执行回读真实服务端CANCELLED，未重放查询",
  );

  const changed = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=1`,
    { headers, data: schema },
  );
  assert.equal(changed.status(), 200, await changed.text());
  await run();
  await drawer()
    .getByRole("alert")
    .filter({ hasText: "映射版本已变化" })
    .waitFor();
  assert.equal(await result().count(), 0);
  await close();
  await page.getByRole("button", { name: "原始 JSON", exact: true }).click();
  assert.deepEqual(
    JSON.parse(await page.locator(".results > .json-view").innerText()),
    original,
  );
  console.log("通过：真实映射版本冲突拒绝执行，原查询结果保持不变");
  assert.deepEqual(errors, []);
} catch (failure) {
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(
        /\.png$/,
        "-failure.png",
      ),
      fullPage: true,
    });
  throw failure;
} finally {
  await browser.close();
}
