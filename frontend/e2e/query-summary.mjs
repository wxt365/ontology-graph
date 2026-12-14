import { executionDetails } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern工作台测试服务");
const graph = "summary-" + Date.now().toString(36),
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
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } }),
  errors = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
const controls = () =>
  page.getByLabel("服务端执行状态", { exact: true }).first();
const panel = () => controls().getByLabel("本次查询执行摘要", { exact: true });
let posts = 0;
async function execute(cypher, state = "SUCCEEDED") {
  await page.getByLabel("Cypher 查询", { exact: true }).fill(cypher);
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const text = state === "SUCCEEDED" ? "服务端已成功结束" : "服务端执行失败";
  await controls().getByRole("status").filter({ hasText: text }).waitFor();
}
async function summary() {
  await executionDetails(controls());
  await controls()
    .getByRole("button", { name: "读取本次执行摘要", exact: true })
    .click();
  await panel()
    .getByText(/实际映射版本/)
    .waitFor();
}
try {
  const schema = fs.readFileSync(
    new URL("../../examples/modern/schema.json", import.meta.url),
    "utf8",
  );
  const published = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    {
      headers: { ...headers, "Content-Type": "application/json" },
      data: schema,
    },
  );
  assert.equal(published.status(), 200, await published.text());
  await page.route(`${origin}/graphs/${graph}/query`, (route) => {
    if (route.request().method() === "POST") posts++;
    return route.continue();
  });
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await execute(
    "MATCH (a:person {name:'marko'})-[:knows]->(b:person)-[:created]->(c:software) RETURN count(*)",
  );
  await summary();
  assert.ok((await panel().innerText()).includes("固定关系段合计不超过3段"));
  assert.ok((await panel().innerText()).includes("SQL调用 1"));
  assert.ok((await panel().innerText()).includes("Doris扫描行数：未采集"));
  console.log(
    "通过：固定两跳摘要显示单SQL及选择理由，Doris扫描量未采集，不用JDBC行数冒充扫描量",
  );
  await execute(
    "MATCH p=(a:person {name:'marko'})-[:knows*1..2]->(b:person) RETURN p",
  );
  await summary();
  assert.ok((await panel().innerText()).includes("含变长关系段"));
  const layers = panel().getByRole("table", { name: "逐层邻接工作量" });
  assert.equal(await layers.locator("tbody tr").count(), 2);
  assert.ok((await layers.innerText()).includes("边记录（保留平行边）"));
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
  await execute(
    "MATCH (a:person {name:'marko'}),(b:person {name:'josh'}),p=shortestPath((a)-[:knows*]->(b)) RETURN p,length(p)",
  );
  await summary();
  assert.ok((await panel().innerText()).includes("BFS已分组记录"));
  assert.ok((await panel().innerText()).includes("已找到目标，提前结束"));
  console.log(
    "通过：Frontier逐层输入顶点、SQL批次和边记录；BFS独立标注分组口径及提前找到目标，回填作为执行子项展示",
  );
  await execute("CREATE (n)", "FAILED");
  await summary();
  assert.ok((await panel().innerText()).includes("未选定执行方式"));
  assert.ok((await panel().innerText()).includes("SQL调用 0"));
  assert.ok(
    (await panel().getByLabel("执行失败定位").innerText()).includes("编译"),
  );
  const oldId = (await controls().locator(".execution-id").innerText()).match(
    /执行 ([a-f0-9-]{36})/,
  )[1];
  const endpoint = `${origin}/workbench/api/graphs/${graph}/executions/${oldId}/summary`;
  await page.route(endpoint, (route) =>
    route.fulfill({
      status: 404,
      contentType: "application/json",
      body: JSON.stringify({
        code: "EXECUTION_NOT_FOUND",
        message: "执行标识已过期",
      }),
    }),
  );
  await controls()
    .getByRole("button", { name: "重新读取执行摘要", exact: true })
    .click();
  await panel()
    .getByRole("alert")
    .filter({ hasText: "以下为上次摘要，仅作对照" })
    .waitFor();
  assert.ok(
    (await controls().getByRole("status").innerText()).includes(
      "服务端执行失败",
    ),
  );
  assert.equal(posts, 4);
  await page.unroute(endpoint);
  console.log(
    "通过：失败查询也可读摘要，编译前未选定模式；摘要过期保留旧观察，不改写执行状态，也不自动重跑",
  );
  let release, notify;
  const held = new Promise((r) => {
      release = r;
    }),
    observed = new Promise((r) => {
      notify = r;
    });
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    notify();
    await held;
    await route.fulfill({ response });
  });
  await controls()
    .getByRole("button", { name: "重新读取执行摘要", exact: true })
    .click();
  await observed;
  await execute("MATCH (n:person) RETURN count(*)");
  const late = page.waitForResponse((r) => r.url() === endpoint);
  release();
  await late;
  assert.equal(await panel().count(), 0);
  await summary();
  assert.ok(!(await panel().innerText()).includes(oldId));
  assert.equal(posts, 5);
  assert.deepEqual(errors, []);
  console.log(
    "通过：新执行替换旧执行后，旧摘要的迟到响应不会出现在新结果上；摘要读取未新增任何查询执行",
  );
} finally {
  await browser.close();
}
