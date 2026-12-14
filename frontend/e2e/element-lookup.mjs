import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立测试服务及HTTP账号");
const graph = "lookup-" + Date.now().toString(36);
const headers = {
  Authorization:
    "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
};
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
page.on("pageerror", (e) => errors.push(e.message));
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
    .fill(
      "MATCH (a:person {name:'marko'})-[r:knows]->(b:person) RETURN r LIMIT 1",
    );
  const response = page.waitForResponse(
    (r) =>
      r.url() === origin + `/graphs/${graph}/query` &&
      r.request().method() === "POST",
  );
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const original = await (await response).json(),
    edge = original.rows[0][0];
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page.getByLabel("查看图元素").selectOption("e:" + edge.elementId);
  assert.equal(
    await page
      .getByRole("button", { name: "加载当前节点属性", exact: true })
      .count(),
    0,
  );
  await page.getByLabel("查看图元素").selectOption("v:" + edge.source);
  await page
    .getByRole("button", { name: "加载当前节点属性", exact: true })
    .click();
  await page.getByLabel("节点当前属性").getByText(/marko/).waitFor();
  await page
    .getByText(/服务端已成功结束/)
    .last()
    .waitFor();
  assert.match(await page.getByLabel("节点当前属性").innerText(), /独立读取/);
  await page.getByRole("button", { name: "原始 JSON", exact: true }).click();
  assert.deepEqual(
    JSON.parse(await page.locator(".results > .json-view").innerText()),
    original,
  );
  console.log(
    "通过：只返回边时按占位端点身份加载当前属性，不公开身份键、不覆盖原查询结果；边详情不显示节点定位操作",
  );
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page.getByLabel("查看图元素").selectOption("v:" + edge.source);
  const updated = await page.request.put(
    origin + `/graphs/${graph}/schema?expectedVersion=1`,
    { headers, data: schema },
  );
  assert.equal(updated.status(), 200, await updated.text());
  await page
    .getByRole("button", { name: "加载当前节点属性", exact: true })
    .click();
  await page.getByRole("alert").filter({ hasText: "映射版本已变化" }).waitFor();
  assert.equal(await page.getByLabel("节点当前属性").count(), 0);
  console.log("通过：映射版本变化拒绝旧画布继续定位，保留原结果并提示重新查询");
  assert.deepEqual(errors, []);
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
