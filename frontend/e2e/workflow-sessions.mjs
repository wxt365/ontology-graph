import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { readCypher } from "./cypher-editor-helper.mjs";
import { editBoard } from "./workspace-helper.mjs";
const { chromium } = await import(process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright");
const origin = process.env.WORKBENCH_E2E_URL;
assert.ok(origin, "需要静态工作台地址，全部业务API由隔离替身提供");
const schema = JSON.parse(fs.readFileSync(new URL("../../examples/modern/schema.json", import.meta.url), "utf8"));
const browser = await chromium.launch({ headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH } : {}),
});
const instanceId = "e1c41e2d-4ee3-45ad-ad30-5dbf1e3fd65c";
function deferred() { let resolve; const promise = new Promise(value => { resolve = value; }); return { promise, resolve }; }
async function fixture(page) {
  const requests = [], entries = new Map(), held = [], submitted = [], unexpected = [];
  const saves = [], started = deferred();
  let conflicts = 1, revision = "9223372036854775806";
  const content = { title: "队列看板", cards: Array.from({ length: 5 }, (_, i) => ({
    id: "card" + i, title: "卡片" + i, graph: "workflow", cypher: "MATCH (n) RETURN count(n)",
    parameters: "{}", view: "text", span: 6, height: 160,
  })) };
  const snapshot = entry => ({ ...entry, instanceId, createdAt: "2026-12-12T00:00:00Z", startedAt: null, finishedAt: null, errorCode: null });
  await page.route("**/*", async route => {
    const request = route.request(), path = new URL(request.url()).pathname;
    if (!path.startsWith("/graphs/") && !path.startsWith("/workbench/api/")) return route.continue();
    requests.push(request.method() + " " + path);
    const reply = (value, status = 200) => route.fulfill({ status, contentType: "application/json",
      body: JSON.stringify(value).replaceAll('"EXACT_REVISION"', revision) });
    if (path === "/workbench/api/catalog/tables/people/columns") return reply([{ name: "id", type: "BIGINT", nullable: false, key: "", description: "" }, { name: "name", type: "STRING", nullable: true, key: "", description: "" }]);
    if (path === "/workbench/api/catalog/catalogs") return reply({ items: [{name: "internal"}], nextCursor: null });
    if (path === "/workbench/api/catalog/databases") return reply({ items: [{name: "graph_demo"}], nextCursor: null });
    if (path === "/workbench/api/bootstrap") return reply({ requiresAuthentication: false });
    if (path === "/workbench/api/graphs") return reply({ items: ["workflow", "other"].map(graph => ({
      graph, publishedVersion: 1, draftRevision: 0, draftBaseVersion: null, dashboardRevision: 1 })), nextAfter: null });
    if (/^\/graphs\/(workflow|other)\/schema(?:\/versions\/1)?$/.test(path)) return reply({ version: 1, schema });
    if (/\/draft$|\/versions\/1\/model$/.test(path)) return reply({ code: "NOT_FOUND", message: "未保存" }, 404);
    if (/\/dashboards$/.test(path)) return reply({ items: [{ id: "default", title: content.title, revision: 1 }], nextAfter: null });
    if (/\/queries$/.test(path)) return reply({ items: [], nextAfter: null });
    if (/\/dashboard$/.test(path)) {
      if (request.method() === "PUT") {
        saves.push(request.postData());
        if (conflicts-- > 0) return reply({ code: "VERSION_CONFLICT", message: "测试CAS冲突" }, 409);
        revision = "9223372036854775807";
        return reply({ revision: "EXACT_REVISION", content: JSON.parse(request.postData()).content });
      }
      return reply({ revision: "EXACT_REVISION", content });
    }
    if (/\/executions\//.test(path)) {
      const id = path.split("/")[6], graph = path.split("/")[4];
      if (request.method() === "PUT") {
        const entry = { id, graph, path: JSON.parse(request.postData()).path, state: "RESERVED" };
        entries.set(id, entry); return reply(snapshot(entry));
      }
      const entry = entries.get(id); assert.ok(entry);
      if (path.endsWith("/cancel")) entry.state = "CANCELLED";
      return reply(snapshot(entry));
    }
    if (/^\/graphs\/(workflow|other)\/query$/.test(path)) {
      const id = request.headers()["x-ontograph-execution-id"], entry = entries.get(id);
      assert.ok(entry); entry.state = "RUNNING"; submitted.push(id);
      if (submitted.length === 2) started.resolve();
      const gate = deferred(); held.push(gate); await gate.promise;
      return reply({ code: "QUERY_CANCELLED", message: "已停止" }, 409);
    }
    unexpected.push(request.method() + " " + path);
    return reply({ code: "FIXTURE_UNKNOWN", message: "未知替身接口" }, 404);
  });
  return { requests, entries, submitted, saves, unexpected, started, release: () => held.forEach(gate => gate.resolve()) };
}
try {
  const page = await browser.newPage({ viewport: { width: 1540, height: 1080 } });
  const errors = []; page.on("pageerror", error => errors.push(error.message));
  page.on("dialog", dialog => dialog.accept());
  const f = await fixture(page);
  try {
    await page.goto(origin + "/workbench/");
    await selectGraph(page, "workflow");
    await page.getByRole("button", { name: "person person", exact: true }).waitFor();
    assert.equal(f.requests.filter(path => /\/queries$|\/dashboard$|\/dashboards$/.test(path)).length, 0,
      "未打开查询或看板时，不初始化隐藏页面");
    await page.getByRole("button", { name: "person person", exact: true }).click();
    await page.getByText("显示名称与说明", { exact: true }).click();
    await page.getByLabel("显示名称", { exact: true }).fill("保留中文人员");
    await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
    await page.getByLabel("Cypher 查询", { exact: true }).fill("MATCH (n:person) RETURN n LIMIT 7");
    await page.getByRole("button", { name: "数据看板", exact: true }).click();
    await page.locator(".dashboard-card").nth(4).waitFor();
    const initialLoads = f.requests.filter(path => /\/dashboard$/.test(path)).length;
    await editBoard(page);
    await page.getByLabel("看板名称", { exact: true }).fill("本地未保存布局");
    await page.getByRole("button", { name: "模型与映射", exact: true }).click();
    assert.equal(await page.getByLabel("显示名称", { exact: true }).inputValue(), "保留中文人员");
    await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
    assert.equal(await readCypher(page), "MATCH (n:person) RETURN n LIMIT 7");
    await page.getByRole("button", { name: "数据看板", exact: true }).click();
    assert.equal(await page.getByLabel("看板名称", { exact: true }).inputValue(), "本地未保存布局");
    assert.equal(f.requests.filter(path => /\/dashboard$/.test(path)).length, initialLoads);
    console.log("通过：首次访问才初始化，切页保留模型中文说明、查询和未保存布局，重返看板不重复读取");
    await page.getByRole("button", { name: "保存布局", exact: true }).click();
    await page.getByRole("alert").filter({ hasText: "本地卡片与布局已保留" }).waitFor();
    assert.equal(await page.getByLabel("看板名称", { exact: true }).inputValue(), "本地未保存布局");
    await page.getByRole("button", { name: "保存布局", exact: true }).click();
    await page.getByText("已保存 · revision 9223372036854775807", { exact: true }).waitFor();
    assert.equal(f.saves.length, 2);
    for (const body of f.saves) assert.match(body, /"expectedRevision":9223372036854775806/);
    console.log("通过：看板CAS冲突保留布局，再次显式保存沿用原精确revision，不发生大整数舍入");
    await page.getByRole("button", { name: "刷新看板", exact: true }).click();
    let timer;
    try {
      await Promise.race([f.started.promise, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error("两个worker未在观察期限内提交")), 10_000);
      })]);
    } finally { clearTimeout(timer); }
    assert.equal(f.submitted.length, 2, "两个worker占满时不能提交第三张卡片");
    await page.getByRole("button", { name: "停止本次刷新", exact: true }).click();
    await page.getByText(/刷新完成.*已停止提交后续卡片/).waitFor();
    assert.equal(f.submitted.length, 2);
    assert.ok([...f.entries.values()].every(entry => entry.state === "CANCELLED"));
    console.log("通过：刷新队列最多两个在途执行，停止取消原执行并阻止后续卡片，不自动重放");
    await selectGraph(page, "other");
    await page.locator(".dashboard-card").nth(4).waitFor();
    assert.equal(await page.getByLabel("看板名称", { exact: true }).count(), 1);
    assert.equal(f.requests.filter(path => /\/graphs\/other\/draft$/.test(path)).length, 0);
    assert.deepEqual(f.unexpected, []); assert.deepEqual(errors, []);
    console.log("通过：切图重新建立当前页会话，不初始化另一个图的隐藏模型页");
  } finally { f.release(); await page.close(); }
} finally { await browser.close(); }
