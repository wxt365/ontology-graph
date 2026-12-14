import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(
  origin && user && password,
  "需要独立modern及workbench-exploration夹具",
);
const graph = "paths-" + Date.now().toString(36),
  headers = {
    Authorization:
      "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
  };
const schema = JSON.parse(
  fs.readFileSync(
    new URL("../../examples/modern/schema.json", import.meta.url),
    "utf8",
  ),
);
schema.edges.parallel = { ...schema.edges.knows, table: "explore_parallel" };
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } }),
  errors = [];
page.on("pageerror", (e) => errors.push(e.message));
const panel = () => page.getByLabel("两点最短路径", { exact: true }),
  status = () => page.getByLabel("两点路径结果", { exact: true });
async function count(edges, batches) {
  await page
    .getByLabel("探索画布统计")
    .getByText(`画布 6 个点 · ${edges} 条边 · ${batches} 个批次`, {
      exact: false,
    })
    .waitFor();
}
async function run() {
  await panel()
    .getByRole("button", { name: "查询两点最短路径", exact: true })
    .click();
  await panel()
    .getByRole("button", { name: "查询两点最短路径", exact: true })
    .waitFor();
}
async function details() {
  const detail = status().locator("details");
  if (!(await detail.evaluate((element) => element.open)))
    await detail.locator("summary").click();
  return JSON.parse(await detail.locator("pre").innerText());
}
try {
  const published = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: schema },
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
    .fill("MATCH (n) RETURN n LIMIT 20");
  const response = page.waitForResponse(
    (r) =>
      r.url() === origin + `/graphs/${graph}/query` &&
      r.request().method() === "POST",
  );
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const original = await (await response).json();
  const vertices = new Map(
    original.rows.map((row) => [row[0].id, row[0].elementId]),
  );
  const a = vertices.get("v1"),
    b = vertices.get("v5"),
    vadas = vertices.get("v2");
  assert.ok(a && b && vadas);
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await count(0, 1);
  await page.getByLabel("查看图元素").selectOption("v:" + a);
  await page.getByRole("button", { name: "设为路径起点", exact: true }).click();
  await page.getByLabel("查看图元素").selectOption("v:" + b);
  await page.getByRole("button", { name: "设为路径终点", exact: true }).click();
  assert.equal(
    await panel().getByLabel("路径起点", { exact: true }).inputValue(),
    a,
  );
  assert.equal(
    await panel().getByLabel("路径终点", { exact: true }).inputValue(),
    b,
  );
  await panel().getByLabel("路径方向").selectOption("OUT");
  await panel().getByLabel("路径关系类型").fill("knows,created");
  await panel().getByLabel("路径最大跳数").fill("1");
  await run();
  await status()
    .getByText(/不可达，未追加批次/)
    .waitFor();
  await count(0, 1);
  await panel().getByLabel("路径最大跳数").fill("2");
  await run();
  await status()
    .getByText(/已取得2跳最短路径/)
    .waitFor();
  await count(2, 2);
  const forward = await details();
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(
        /\.png$/,
        "-forward.png",
      ),
      fullPage: true,
    });
  assert.deepEqual(
    forward.result.rows[0][0].vertices.map((vertex) => vertex.id),
    ["v1", "v4", "v5"],
  );
  assert.equal(forward.result.rows[0][1], 2);
  for (let i = 0; i < 2; i++) {
    assert.equal(
      forward.result.rows[0][0].edges[i].source,
      forward.result.rows[0][0].vertices[i].elementId,
    );
    assert.equal(
      forward.result.rows[0][0].edges[i].target,
      forward.result.rows[0][0].vertices[i + 1].elementId,
    );
  }
  console.log(
    "通过：从画布设起终点，最大跳数内不可达不追加；两跳异类路径按真实顺序返回并形成独立批次",
  );
  await panel().getByLabel("路径起点", { exact: true }).selectOption(b);
  await panel().getByLabel("路径终点", { exact: true }).selectOption(a);
  await panel().getByLabel("路径方向").selectOption("IN");
  await run();
  await status()
    .getByText(/已取得2跳最短路径/)
    .waitFor();
  await count(2, 3);
  const reverse = await details();
  assert.deepEqual(
    reverse.result.rows[0][0].vertices.map((vertex) => vertex.id),
    ["v5", "v4", "v1"],
  );
  assert.equal(reverse.result.rows[0][0].edges[0].source, vertices.get("v4"));
  assert.equal(reverse.result.rows[0][0].edges[0].target, b);
  await panel().getByLabel("路径起点", { exact: true }).selectOption(a);
  await panel().getByLabel("路径终点", { exact: true }).selectOption(a);
  await panel().getByLabel("路径最大跳数").fill("0");
  await run();
  await status()
    .getByText(/已取得0跳最短路径/)
    .waitFor();
  await count(2, 4);
  const zero = await details();
  assert.equal(zero.result.rows[0][0].vertices.length, 1);
  assert.equal(zero.result.rows[0][0].edges.length, 0);
  await panel().getByLabel("路径终点", { exact: true }).selectOption(vadas);
  await panel().getByLabel("路径最大跳数").fill("1");
  await panel().getByLabel("路径方向").selectOption("OUT");
  await panel().getByLabel("路径关系类型").fill("parallel");
  await run();
  await status()
    .getByText(/已取得1跳最短路径/)
    .waitFor();
  await count(3, 5);
  assert.equal((await details()).result.rows[0][0].edges.length, 1);
  await page.getByRole("button", { name: "原始 JSON", exact: true }).click();
  assert.deepEqual(
    JSON.parse(await page.locator(".results > .json-view").innerText()),
    original,
  );
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await count(3, 5);
  console.log(
    "通过：入向路径保留真实边方向、同点零跳和并行边任选一条；原查询及标签页往返保持原结果",
  );
  let release, signal, handled;
  const gate = new Promise((resolve) => (release = resolve)),
    arrived = new Promise((resolve) => (signal = resolve)),
    fulfilled = new Promise((resolve) => (handled = resolve));
  const held = async (route) => {
    const response = await route.fetch();
    assert.equal(response.status(), 200);
    signal();
    await gate;
    await route.fulfill({ response });
    handled();
  };
  const endpoint = origin + `/workbench/api/graphs/${graph}/exploration/path`;
  await page.route(endpoint, held);
  await panel()
    .getByRole("button", { name: "查询两点最短路径", exact: true })
    .click();
  await arrived;
  // 清空画布会卸载路径会话并结束传输，不能继续等待已中止请求的response事件。
  const aborted = page.waitForEvent("requestfailed", {
    predicate: (request) => request.url() === endpoint && request.method() === "POST",
  });
  await page.getByRole("button", { name: "清空画布", exact: true }).click();
  const failedRequest = await aborted;
  assert.match(failedRequest.failure().errorText, /ABORTED/);
  release();
  await fulfilled;
  await page.getByRole("button", { name: "恢复原查询图", exact: true }).click();
  await count(0, 1);
  await page.unroute(endpoint, held);
  await panel().getByLabel("路径起点", { exact: true }).selectOption(a);
  await panel().getByLabel("路径终点", { exact: true }).selectOption(b);
  const update = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=1`,
    { headers, data: schema },
  );
  assert.equal(update.status(), 200, await update.text());
  await run();
  await panel()
    .getByRole("alert")
    .filter({ hasText: "映射版本已变化" })
    .waitFor();
  await count(0, 1);
  console.log(
    "通过：清空画布阻止在途路径迟到追加，旧版本端点拒绝继续查询并保留原画布",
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
