import {
  openLibrary,
  closeWorkspace,
  editBoard,
  cardTools,
  queryParameters,
} from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import fs from "node:fs";
import assert from "node:assert/strict";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立测试服务及HTTP账号");
const graph = "export-" + Date.now().toString(36),
  q = crypto.randomUUID(),
  base = origin + `/workbench/api/graphs/${graph}/`;
const headers = {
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
async function put(path, data) {
  const r = await page.request.put(path, { headers, data });
  assert.equal(r.status(), 200, await r.text());
}
async function download(locator) {
  if (await locator.locator(":scope > .card-tools").count())
    await cardTools(locator);
  const event = page.waitForEvent("download");
  await locator
    .getByRole("button", { name: "导出当前结果 JSON", exact: true })
    .click();
  const item = await event;
  return JSON.parse(fs.readFileSync(await item.path(), "utf8"));
}
try {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=0`, schema);
  const cypher = "MATCH (n:person {name:$name}) RETURN n.name";
  await put(base + "queries/" + q, {
    expectedRevision: 0,
    mappingVersion: 1,
    content: {
      name: "可导出查询",
      description: "",
      cypher,
      parameters: {
        name: { type: "STRING", required: true, defaultJson: '"marko"' },
      },
    },
  });
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  const library = page.getByRole("region", { name: "保存查询资产" });
  await openLibrary(page);
  await library
    .getByRole("button", { name: "可导出查询 · revision 1", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  const results = page.locator(".query-main > .results");
  await results.getByText("marko", { exact: true }).waitFor();
  const first = await download(results);
  assert.equal(first.source.query.id, q);
  assert.equal(first.source.query.revision, 1);
  assert.equal(first.source.parameters.name, "marko");
  assert.equal(first.mappingVersion, 1);
  assert.equal(first.truncated, false);
  assert.equal(first.source.cypher, cypher);
  await closeWorkspace(page);
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (n) RETURN n LIMIT 1");
  const old = await download(results);
  assert.equal(old.source.cypher, cypher);
  assert.deepEqual(old.rows, first.rows);
  assert.equal(old.source.receivedAt, first.source.receivedAt);
  await closeWorkspace(page);
  await page.getByLabel("Cypher 查询", { exact: true }).fill(cypher);
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await page
    .locator("button:not([disabled])")
    .filter({ hasText: /^添加到看板$/ })
    .waitFor();
  await page.getByRole("button", { name: "添加到看板", exact: true }).click();
  const card = page.locator(".dashboard-card").first();
  await card.getByLabel("卡片标题", { exact: true }).fill("导出卡片");
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  await card.getByRole("button", { name: "编辑", exact: true }).click();
  await card
    .getByRole("button", { name: "刷新 导出卡片", exact: true })
    .click();
  await card.getByText("marko", { exact: true }).waitFor();
  const cardData = await download(card);
  assert.equal(cardData.source.origin.type, "CARD");
  assert.equal(cardData.source.origin.boardId, "default");
  assert.equal(cardData.source.query.revision, 1);
  await cardTools(card);
  await card
    .getByLabel("本次参数 导出卡片", { exact: true })
    .fill('{"name":null}');
  await card
    .getByRole("button", { name: "刷新 导出卡片", exact: true })
    .click();
  await card.getByText(/下方保留上次成功数据/).waitFor();
  const stale = await download(card);
  assert.equal(stale.source.parameters.name, "marko");
  assert.equal(stale.source.receivedAt, cardData.source.receivedAt);
  console.log(
    "通过：下载当前结果携带固定修订、实际参数/版本和时间；修改查询或失败后保留旧结果时不伪造新来源",
  );
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
