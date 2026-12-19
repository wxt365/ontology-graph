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
const graph = "weighted-path-" + Date.now().toString(36),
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
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } }),
  errors = [];
page.on("pageerror", (error) => errors.push(error.message));
page.on("dialog", (dialog) => dialog.accept());
const form = page.getByLabel("两点最短路径", { exact: true });
async function run() {
  const response = page.waitForResponse(
    (value) => value.url() === endpoint && value.request().method() === "POST",
  );
  await form
    .getByRole("button", { name: "查询两点最短路径", exact: true })
    .click();
  const value = await response;
  assert.equal(value.status(), 200, await value.text());
  const result = await value.json();
  await form.getByLabel("两点路径结果").waitFor();
  return result;
}
try {
  schema.edges.weighted = {
    ...schema.edges.knows,
    table: "weighted_knows",
    properties: { cost: "cost" },
  };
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
  await editor.fill("MATCH (n) RETURN n LIMIT 20");
  const response = page.waitForResponse(
    (value) => value.url() === endpoint && value.request().method() === "POST",
  );
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  const original = await (await response).json();
  const ids = new Map(
    original.rows.map((row) => [row[0].id, row[0].elementId]),
  );
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await form.getByLabel("路径目标").selectOption("cost");
  await form
    .getByLabel("路径起点", { exact: true })
    .selectOption(ids.get("v1"));
  await form
    .getByLabel("路径终点", { exact: true })
    .selectOption(ids.get("v2"));
  await form.getByLabel("加权关系").selectOption("weighted");
  await form.getByLabel("成本属性").selectOption("cost");
  await form.getByLabel("路径方向").selectOption("IN");
  assert.equal((await run()).rows[0][2], false);
  await form.locator("p").filter({hasText:/不可达，未追加批次/}).waitFor();
  await form.getByLabel("路径方向").selectOption("OUT");
  const path = await run();
  assert.equal(path.rows[0][1], "0.5");
  assert.equal(path.rows[0][0].vertices[0].elementId, ids.get("v1"));
  await form.locator("p").filter({hasText:/最低总成本 0.5/}).waitFor();
  await form
    .getByRole("button", { name: "交给查询编辑器保存", exact: true })
    .click();
  assert.equal(
    await editor.innerText(),
    "CALL algo.weightedShortestPath($options)",
  );
  // 交给编辑器后以公共查询入口执行，并检查专用资产定义的生成和保存。
  await page
    .getByRole("dialog", { name: "查询库与保存", exact: true })
    .waitFor();
  const library = page.getByLabel("保存查询资产", { exact: true });
  await library
    .getByRole("button", { name: "从当前参数生成算法定义", exact: true })
    .click();
  assert.ok(
    (await library.getByLabel("查询参数定义").inputValue()).includes(
      "WEIGHTED_PATH_OPTIONS",
    ),
  );
  await library.getByLabel("保存查询名称").fill("最低成本路径");
  const saved = page.waitForResponse(
    (value) =>
      /\/queries\/[^/]+$/.test(value.url()) &&
      value.request().method() === "PUT",
  );
  await library
    .getByRole("button", { name: "保存为查询", exact: true })
    .click();
  const savedResponse = await saved;
  assert.equal(savedResponse.status(), 200, await savedResponse.text());
  console.log("通过：真实加权路径与不可达、交给编辑器、专用定义生成及资产保存");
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
