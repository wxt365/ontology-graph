import { location } from "./fixture-schema.mjs";
import { executionDetails } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立测试服务及HTTP账号");
const graph = "cancel-" + Date.now().toString(36),
  headers = {
    Authorization:
      "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
  };
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1080 } }),
  errors = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
const path = origin + `/graphs/${graph}/query`,
  states = origin + `/workbench/api/graphs/${graph}/executions/`;
async function state(id) {
  const r = await page.request.get(states + id, { headers });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
function control() {
  return page.locator(".query-main > .execution-control");
}
async function id() {
  await executionDetails(control());
  return (await control().innerText()).match(/[a-f0-9]{8}-[a-f0-9-]{27}/)[0];
}
async function running(id) {
  const deadline = Date.now() + 5000;
  while (Date.now() < deadline) {
    if ((await state(id)).state === "RUNNING") return;
    await new Promise((r) => setTimeout(r, 25));
  }
  throw new Error("执行未进入RUNNING");
}
try {
  const mapping = {
    vertices: {
      Slow: { ...location, table: "cancel_slow", id: "id", properties: { wait: "delayed" } },
    },
    edges: {},
  };
  const published = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: mapping },
  );
  assert.equal(published.status(), 200, await published.text());
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (n:Slow) RETURN n.wait");
  // UUID在PREPARING阶段已显示，但只有预留确认后，状态GET才承诺能回读。
  const firstReservation = page.waitForResponse(response => response.url().startsWith(states)
    && response.request().method() === "PUT");
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const reservedResponse = await firstReservation;
  assert.equal(reservedResponse.status(), 200, await reservedResponse.text());
  const reservedStatus = await reservedResponse.json();
  await control()
    .getByRole("button", { name: "请求停止执行", exact: true })
    .waitFor();
  const first = await id();
  assert.equal(first, reservedStatus.id);
  await running(first);
  await control()
    .getByRole("button", { name: "请求停止执行", exact: true })
    .click();
  await control()
    .getByText(/服务端已确认本地执行停止/)
    .waitFor();
  assert.equal((await state(first)).state, "CANCELLED");
  console.log(
    "通过：工作台预留标识后执行，停止请求到达服务端，确认取消后保留原语句与参数",
  );
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (n:Slow) RETURN count(n)");
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await page
    .locator(".query-main > .results")
    .getByText("1", { exact: true })
    .waitFor();
  const success = await id();
  assert.notEqual(success, first);
  await page.request.post(states + success + "/cancel", { headers, data: {} });
  assert.equal((await state(success)).state, "SUCCEEDED");
  console.log(
    "通过：取消后新执行使用新标识并成功；成功执行的迟到取消保持SUCCEEDED",
  );
  let release, seen;
  const gate = new Promise((r) => (release = r)),
    reserved = new Promise((r) => (seen = r));
  let submitted = 0;
  const count = async (route) => {
    submitted++;
    await route.continue();
  };
  await page.route(path, count);
  const held = async (route) => {
    if (route.request().method() !== "PUT") return route.continue();
    const response = await route.fetch();
    assert.equal(response.status(), 200);
    seen();
    await gate;
    await route.fulfill({ response });
  };
  await page.route(states + "*", held);
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await reserved;
  await control()
    .getByRole("button", { name: "请求停止执行", exact: true })
    .click();
  await control()
    .getByText(/服务端已确认本地执行停止/)
    .waitFor();
  release();
  await page.getByRole("button", { name: "执行查询", exact: true }).waitFor();
  await page.waitForFunction(
    () =>
      !document.querySelector(".query-main .actions button.primary")?.disabled,
  );
  assert.equal(submitted, 0);
  await page.unroute(states + "*", held);
  await page.unroute(path, count);
  console.log("通过：预留成功响应迟到时先停止，迟到执行被阻止，不发送数据查询");
  let requests = 0;
  const lost = async (route) => {
    requests++;
    const response = await route.fetch();
    assert.equal(response.status(), 200);
    await route.abort("failed");
  };
  await page.route(path, lost);
  const unavailable = async (route) => {
    if (route.request().method() === "GET") return route.abort("failed");
    return route.continue();
  };
  await page.route(states + "*", unavailable);
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await control()
    .getByText(/执行结果未知/)
    .waitFor();
  await page.waitForFunction(
    () =>
      !document.querySelector(".query-main .actions button.primary")?.disabled,
  );
  assert.equal(requests, 1);
  assert.equal(
    await control()
      .getByText(/服务端已确认本地执行停止/)
      .count(),
    0,
  );
  await page.unroute(states + "*", unavailable);
  await page.unroute(path, lost);
  await control()
    .getByRole("button", { name: "读取执行状态", exact: true })
    .click();
  await control()
    .getByText(/服务端已成功结束/)
    .waitFor();
  assert.equal(requests, 1);
  console.log(
    "通过：结果和状态响应丢失显示未知，回读原标识确认成功但不自动重跑或伪造取消",
  );
  assert.deepEqual(errors, []);
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
