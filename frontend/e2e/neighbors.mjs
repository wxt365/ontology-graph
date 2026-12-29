import { location } from "./fixture-schema.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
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
const graph = "neighbors-" + Date.now().toString(36),
  headers = {
    Authorization:
      "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
  };
const person = {
  ...location,
  table: "people",
  id: "person_id",
  properties: { name: "full_name", age: "age" },
};
const mapping = (table) => ({
  ...location,
  table,
  id: "edge_id",
  from: "person",
  to: "person",
  src: "source_id",
  dst: "target_id",
  properties: { weight: "weight" },
});
const schema = {
  vertices: { person },
  edges: { R: mapping("explore_parallel"), All: mapping("explore_edges") },
};
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } }),
  errors = [], neighborResponses = [], reservations = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("response", (response) => {
  if(response.url().endsWith("/exploration/neighbors") && response.request().method()==="POST") neighborResponses.push(response);
});
page.on("request", (request) => {
  if(request.method()==="PUT" && request.url().includes("/executions/")) reservations.push(request);
});
const stats = () => page.getByLabel("探索画布统计");
async function count(nodes, edges, batches) {
  await stats()
    .getByText(`画布 ${nodes} 个点 · ${edges} 条边 · ${batches} 个批次`, {
      exact: false,
    })
    .waitFor();
}
try {
  const publish = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: schema },
  );
  assert.equal(publish.status(), 200, await publish.text());
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (n:person {name:'marko'}) RETURN n");
  const response = page.waitForResponse(
    (r) =>
      r.url() === origin + `/graphs/${graph}/query` &&
      r.request().method() === "POST",
  );
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const original = await (await response).json(),
    root = original.rows[0][0].elementId;
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await count(1, 0, 1);
  await page.getByLabel("查看图元素").selectOption("v:" + root);
  await page.getByRole("button", { name: "固定节点位置", exact: true }).click();
  await page
    .getByRole("button", { name: "解除固定位置", exact: true })
    .waitFor();
  await page.getByLabel("邻居关系类型").fill("R");
  await page.getByLabel("邻居方向").selectOption("OUT");
  await page.getByLabel("邻居每页边数").fill("2");
  await page.getByRole("button", { name: "展开一跳邻居", exact: true }).click();
  await count(2, 2, 2);
  const issuer=(await neighborResponses[0].json()).instanceId;
  assert.equal(typeof issuer,"string","第一页应返回签发实例提示");
  await page.getByRole("button", { name: "继续加载邻居", exact: true }).click();
  await count(2, 3, 3);
  const continuation=neighborResponses[1].request(), continuationHeaders=await continuation.allHeaders();
  assert.equal(continuationHeaders["x-ontograph-execution-instance"],issuer,"续页执行必须携带签发实例");
  const reservation=reservations.find(request=>request.url().endsWith("/executions/"+continuationHeaders["x-ontograph-execution-id"]));
  assert.ok(reservation,"续页必须先预留执行");
  assert.equal((await reservation.allHeaders())["x-ontograph-execution-instance"],issuer,"续页预留必须使用相同签发实例");
  await page.getByText("本次范围已无后续页", { exact: true }).waitFor();
  assert.equal(
    await page
      .getByRole("button", { name: "继续加载邻居", exact: true })
      .count(),
    0,
  );
  await page
    .getByRole("button", { name: "解除固定位置", exact: true })
    .waitFor();
  await page
    .getByLabel("元素批次来源")
    .getByText(/当前属性/)
    .waitFor();
  console.log(
    "通过：两页追加三条平行边、一个去重邻居，末页终止；批次来源和固定位置在增量更新中保留",
  );
  await page
    .getByText("本次展开已取得 3 条边 · 1 个去重邻居", { exact: true })
    .waitFor();
  await page.getByRole("button", { name: "适配", exact: true }).click();
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(
        /\.png$/,
        "-expanded.png",
      ),
      fullPage: true,
    });
  await page.getByRole("button", { name: "隐藏选中元素", exact: true }).click();
  await count(1, 0, 3);
  await page
    .getByRole("button", { name: "显示隐藏元素（1）", exact: true })
    .click();
  await count(2, 3, 3);
  await page.getByRole("button", { name: "原始 JSON", exact: true }).click();
  assert.deepEqual(
    JSON.parse(await page.locator(".results > .json-view").innerText()),
    original,
  );
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await count(2, 3, 3);
  await page.getByLabel("画布批次").locator("summary").first().click();
  await page
    .locator(".canvas-batch")
    .filter({ has: page.locator("strong", { hasText: "一跳邻居" }) })
    .getByRole("button", { name: "移除此批次", exact: true })
    .click();
  await count(2, 1, 2);
  await page
    .locator(".canvas-batch")
    .filter({ has: page.locator("strong", { hasText: "邻居续页" }) })
    .getByRole("button", { name: "移除此批次", exact: true })
    .click();
  await count(1, 0, 1);
  console.log(
    "通过：隐藏节点同步隐藏关联边；移除批次仅移除其独占元素；切换表格/原始结果不丢探索批次，原结果未改写",
  );
  await page.getByLabel("查看图元素").selectOption("v:" + root);
  await page.getByLabel("邻居关系类型").fill("All");
  await page.getByLabel("邻居方向").selectOption("BOTH");
  await page.getByLabel("邻居每页边数").fill("100");
  await page.getByRole("button", { name: "展开一跳邻居", exact: true }).click();
  await count(2, 5, 2);
  let release, signal;
  const gate = new Promise((resolve) => (release = resolve)),
    arrived = new Promise((resolve) => (signal = resolve));
  const held = async (route) => {
    const response = await route.fetch();
    assert.equal(response.status(), 200);
    signal();
    await gate;
    await route.fulfill({ response });
  };
  const endpoint =
    origin + `/workbench/api/graphs/${graph}/exploration/neighbors`;
  await page.route(endpoint, held);
  await page.getByRole("button", { name: "展开一跳邻居", exact: true }).click();
  await arrived;
  await page
    .locator(".canvas-batch")
    .filter({ has: page.locator("strong", { hasText: "一跳邻居" }) })
    .getByRole("button", { name: "移除此批次", exact: true })
    .click();
  release();
  await page
    .getByRole("alert")
    .filter({ hasText: "本次迟到结果未追加" })
    .waitFor();
  await count(1, 0, 1);
  assert.equal(
    await page
      .getByRole("button", { name: "继续加载邻居", exact: true })
      .count(),
    0,
  );
  await page.unroute(endpoint, held);
  await page.getByRole("button", { name: "展开一跳邻居", exact: true }).click();
  await count(2, 5, 2);
  console.log(
    "通过：移除批次后拒绝旧在途响应追加，不推进游标；显式重试后才追加新批次",
  );
  const update = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=1`,
    { headers, data: schema },
  );
  assert.equal(update.status(), 200, await update.text());
  await page.getByRole("button", { name: "展开一跳邻居", exact: true }).click();
  await page.getByRole("alert").filter({ hasText: "映射版本已变化" }).waitFor();
  await count(2, 5, 2);
  await page.getByRole("button", { name: "清空画布", exact: true }).click();
  await count(0, 0, 0);
  await page.getByRole("button", { name: "恢复原查询图", exact: true }).click();
  await count(1, 0, 1);
  console.log(
    "通过：双向展开自环只绘制一次，入向边保持真实方向；版本变化不追加混合版本数据，画布可清空和恢复原查询",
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
