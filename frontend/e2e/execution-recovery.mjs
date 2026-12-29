import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright");
const origin = process.env.WORKBENCH_E2E_URL;
assert.ok(origin, "需要工作台静态页面地址；本用例拦截全部业务API，不操作数据库");
const schema = JSON.parse(fs.readFileSync(new URL("../../examples/modern/schema.json", import.meta.url), "utf8"));
const browser = await chromium.launch({ headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH } : {}),
});
const instanceId = "e1c41e2d-4ee3-45ad-ad30-5dbf1e3fd65c";
function deferred() { let resolve; const promise = new Promise(value => { resolve = value; }); return { promise, resolve }; }
async function fixture(test, clock = false, reservationState = "RESERVED") {
  const page = await browser.newPage();
  const queryGate = deferred(), queryStarted = deferred(), readGate = deferred(), readStarted = deferred(), readFinished = deferred();
  const entries = new Map(), unexpected = [], errors = [];
  let submitted = 0, cancellations = 0, holdRead = false, readFails = false, statusFails = false;
  page.on("pageerror", error => errors.push(error.message));
  if (clock) await page.clock.install();
  const snapshot = entry => ({ instanceId, id: entry.id, graph: "recovery", path: "/graphs/recovery/query",
    state: entry.state, createdAt: new Date().toISOString(), startedAt: null, finishedAt: null, errorCode: null });
  await page.route("**/*", async route => {
    const request = route.request(), path = new URL(request.url()).pathname;
    const reply = (value, status = 200) => route.fulfill({ status, contentType: "application/json", body: JSON.stringify(value) });
    if (!path.startsWith("/graphs/") && !path.startsWith("/workbench/api/")) return route.continue();
    if (path === "/workbench/api/catalog/catalogs") return reply({ items: [{name: "internal"}], nextCursor: null });
    if (path === "/workbench/api/catalog/databases") return reply({ items: [{name: "graph_demo"}], nextCursor: null });
    if (path === "/workbench/api/bootstrap") return reply({ requiresAuthentication: false });
    if (path === "/workbench/api/graphs") return reply({ items: [{ graph: "recovery", publishedVersion: 1,
      draftRevision: 0, draftBaseVersion: null, dashboardRevision: 0 }], nextAfter: null });
    if (path === "/graphs/recovery/schema" || path === "/graphs/recovery/schema/versions/1") return reply({ version: 1, schema });
    if (["draft", "dashboard", "versions/1/model"].some(suffix => path === "/workbench/api/graphs/recovery/" + suffix))
      return reply({ code: "NOT_FOUND", message: "未保存" }, 404);
    if (path === "/workbench/api/graphs/recovery/dashboards") return reply({ items: [{ id: "default", title: "默认看板", revision: 0 }], nextAfter: null });
    if (path === "/workbench/api/graphs/recovery/queries") return reply({ items: [], nextAfter: null });
    if (path.startsWith("/workbench/api/graphs/recovery/executions/")) {
      const id = path.split("/")[6];
      if (request.method() === "PUT") { const entry = { id, state: reservationState }; entries.set(id, entry); return reply(snapshot(entry)); }
      const entry = entries.get(id); assert.ok(entry, "控制请求必须使用原预留标识");
      if (path.endsWith("/cancel")) { cancellations++; entry.state = "CANCELLED"; return reply(snapshot(entry)); }
      if (request.method() === "GET") {
        if (holdRead) {
          holdRead = false; const old = snapshot(entry); readStarted.resolve(); await readGate.promise;
          await reply(readFails ? { code: "STORE_UNAVAILABLE", message: "状态不可读" } : old, readFails ? 503 : 200);
          readFinished.resolve(); return;
        }
        if (statusFails) return reply({ code: "STORE_UNAVAILABLE", message: "状态不可读" }, 503);
        return reply(snapshot(entry));
      }
    }
    if (path === "/graphs/recovery/query") {
      submitted++;
      const entry = entries.get(request.headers()["x-ontograph-execution-id"]); assert.ok(entry);
      entry.state = "RUNNING";
      if (submitted === 1) { queryStarted.resolve(); await queryGate.promise; return reply({ code: "QUERY_CANCELLED", message: "查询已取消" }, 409); }
      entry.state = "SUCCEEDED"; return reply({ version: 1, columns: ["total"], rows: [[4]], truncated: false });
    }
    unexpected.push(request.method() + " " + path); return reply({ code: "FIXTURE_ROUTE_UNKNOWN", message: "未知替身接口" }, 404);
  });
  const control = () => page.locator(".query-main > .execution-control");
  const runButton = () => page.locator(".query-main .actions button.primary");
  try {
    await page.goto(origin + "/workbench/");
    await page.getByRole("combobox", { name: "当前图", exact: true }).click();
    await page.getByRole("listbox", { name: "可用图", exact: true }).getByRole("option", { name: "recovery", exact: true }).click();
    await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
    await page.getByRole("button", { name: "执行查询", exact: true }).click();
    if (reservationState === "RESERVED") await queryStarted.promise;
    await test({ page, control, runButton, entries, queryGate, readGate, readStarted, readFinished,
      holdRead: (failure = false) => { holdRead = true; readFails = failure; },
      failStatus: () => { statusFails = true; },
      submitted: () => submitted, cancellations: () => cancellations });
    assert.deepEqual(unexpected, []); assert.deepEqual(errors, []);
  } finally { queryGate.resolve(); readGate.resolve(); await page.close(); }
}
async function readStatus(f) {
  await f.control().locator("summary").filter({ hasText: "执行详情" }).click();
  await f.control().getByRole("button", { name: "读取执行状态", exact: true }).click();
}
async function runnable(f) { await f.page.waitForFunction(() => !document.querySelector(".query-main .actions button.primary")?.disabled); }
try {
  await fixture(async f => {
    await f.control().getByText("预留已过期，此标识不会再执行", { exact: true }).waitFor();
    await runnable(f); assert.equal(f.submitted(), 0);
  }, false, "EXPIRED");
  console.log("通过：预留回读已结束状态时保留终态，不发送执行也不显示已提交");
  for (const failedRead of [false, true]) await fixture(async f => {
    f.holdRead(failedRead); await readStatus(f); await f.readStarted.promise;
    await f.control().getByRole("button", { name: "请求停止执行", exact: true }).click();
    await f.control().getByText(/服务端已确认本地执行停止/).waitFor();
    await runnable(f); // 原执行响应仍被扣住，取消确认必须已经释放页面。
    f.readGate.resolve(); await f.readFinished.promise;
    await f.page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.match(await f.control().getByRole("status").innerText(), /服务端已确认本地执行停止/);
    assert.equal(await f.control().getByText("服务端执行中", { exact: true }).count(), 0);
    assert.equal(f.submitted(), 1);
    await f.page.getByRole("button", { name: "执行查询", exact: true }).click();
    await f.control().getByText("服务端已成功结束", { exact: true }).waitFor();
    assert.equal(f.entries.size, 2); assert.equal(f.submitted(), 2);
  });
  console.log("通过：迟到RUNNING与迟到错误均不能覆盖取消终态；取消确认可结束悬挂响应，新执行使用新UUID");
  await fixture(async f => {
    f.holdRead(); await readStatus(f); await f.readStarted.promise;
    f.failStatus();
    await f.control().getByRole("button", { name: "读取执行状态", exact: true }).click();
    await f.control().getByRole("status").filter({ hasText: "执行结果未知" }).waitFor();
    f.readGate.resolve(); await f.readFinished.promise;
    await f.page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.match(await f.control().getByRole("status").innerText(), /执行结果未知/);
    assert.equal(f.submitted(), 1);
  });
  console.log("通过：较新的读取失败保留未知，较旧的非终态响应不能掩盖恢复提示");
  await fixture(async f => {
    await f.page.clock.fastForward(75_001);
    await f.page.getByRole("alert").filter({ hasText: "响应等待已超时" }).waitFor();
    await runnable(f);
    assert.equal(f.submitted(), 1); assert.equal(f.cancellations(), 0);
    assert.equal([...f.entries.values()][0].state, "RUNNING");
    assert.equal(await f.control().getByText(/服务端已确认本地执行停止/).count(), 0);
  }, true);
  console.log("通过：执行传输到期释放忙碌，不伪造取消、不重发原执行");
  await fixture(async f => {
    f.holdRead(); await readStatus(f); await f.readStarted.promise;
    await f.page.clock.fastForward(10_001);
    await f.control().getByRole("status").filter({ hasText: "执行结果未知" }).waitFor();
    f.page.on("dialog", dialog => dialog.accept());
    await f.control().getByRole("button", { name: "结束本次执行恢复", exact: true }).click();
    await runnable(f); assert.equal(f.cancellations(), 0); assert.equal(f.submitted(), 1);
    assert.equal([...f.entries.values()][0].state, "RUNNING");
  }, true);
  console.log("通过：控制读取有独立期限，未知时可明确结束响应等待，原服务端执行不被冒充为取消");
  await fixture(async f => {
    [...f.entries.values()][0].state = "SUCCEEDED";
    await readStatus(f); await f.control().getByText("服务端已成功结束", { exact: true }).waitFor();
    f.page.on("dialog", dialog => dialog.accept());
    await f.control().getByRole("button", { name: "结束本次执行恢复", exact: true }).click();
    await runnable(f); assert.equal(f.cancellations(), 0); assert.equal(f.submitted(), 1);
    assert.match(await f.control().getByRole("status").innerText(), /服务端已成功结束/);
  });
  console.log("通过：成功终态但结果悬挂时可结束等待，保留成功证据且不自动重放");
} finally { await browser.close(); }
