import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { editBoard } from "./workspace-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立认证服务与Modern真实Doris夹具");
const graph = "reachability-assets-" + Date.now().toString(36),
  base = `${origin}/workbench/api/graphs/${graph}/`,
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
page.on("pageerror", (error) => errors.push(error.message));
page.on("dialog", (dialog) => dialog.accept());
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
}
async function read(path) {
  const response = await page.request.get(path, { headers });
  assert.equal(response.status(), 200, await response.text());
  return response.json();
}
try {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  const publication = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: schema },
  );
  assert.equal(publication.status(), 200, await publication.text());
  await page.goto(origin + "/workbench/");
  await login();
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (a:person)-[r:created]->(b:software) RETURN a,r,b");
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await page
    .locator(".results .version")
    .filter({ hasText: "version 1 · 4 行" })
    .waitFor();
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page.getByRole("button", { name: /^多起点影响范围（/ }).click();
  const drawer = page.getByRole("dialog", {
    name: "多起点影响范围",
    exact: true,
  });
  for (const name of ["选择起点 person · v1", "选择起点 person · v4"])
    await drawer.getByRole("checkbox", { name, exact: true }).check();
  await drawer.getByLabel("影响范围最大跳数", { exact: true }).fill("2");
  await drawer
    .getByRole("button", { name: "分析影响范围", exact: true })
    .click();
  await drawer
    .getByRole("heading", { name: "可达节点 5 个", exact: true })
    .waitFor();
  await drawer.getByLabel("影响范围最大跳数", { exact: true }).fill("0");
  await drawer
    .getByRole("button", { name: "打开为可保存查询", exact: true })
    .click();
  const library = page.getByRole("region", { name: "保存查询资产" });
  await library
    .getByLabel("保存查询名称", { exact: true })
    .fill("协作影响范围");
  await library
    .getByRole("button", { name: "从当前参数生成影响范围定义", exact: true })
    .click();
  const definition = JSON.parse(
    await library.getByLabel("查询参数定义", { exact: true }).inputValue(),
  );
  assert.equal(definition.options.type, "REACHABILITY_OPTIONS");
  assert.equal(
    JSON.parse(definition.options.defaultJson).maxHops,
    2,
    "沿用实际执行参数，不取后来修改的表单",
  );
  const savedResponse = page.waitForResponse(
    (response) =>
      response.url().startsWith(base + "queries/") &&
      response.request().method() === "PUT",
  );
  await library
    .getByRole("button", { name: "保存为查询", exact: true })
    .click();
  const response = await savedResponse;
  assert.equal(response.status(), 200, await response.text());
  const asset = await response.json();
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await page
    .locator(".results .version")
    .filter({ hasText: "version 1 · 5 行" })
    .waitFor();
  await page
    .locator("button:not([disabled])")
    .filter({ hasText: /^添加到看板$/ })
    .waitFor();
  await page.getByRole("button", { name: "添加到看板", exact: true }).click();
  const card = page.locator(".dashboard-card").first();
  await card.getByLabel("卡片标题", { exact: true }).fill("影响范围");
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  const board = await read(base + "dashboard"),
    savedCard = board.content.cards[0];
  assert.equal(savedCard.queryId, asset.id);
  assert.equal(savedCard.queryRevision, 1);
  assert.equal(JSON.parse(savedCard.parameters).options.maxHops, 2);
  await editBoard(page);
  await card.getByRole("button", { name: "编辑", exact: true }).click();
  await card
    .getByRole("button", { name: "刷新 影响范围", exact: true })
    .click();
  await page.getByText("刷新完成 · 成功 1 · 失败 0", { exact: true }).waitFor();
  assert.equal(await card.locator(".card-result tbody tr").count(), 5);
  console.log(
    "通过：真实Doris画布参数转资产、专用声明、固定修订执行与看板刷新；保留原执行参数",
  );
  await page.reload();
  await login();
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await card
    .getByRole("button", { name: "刷新 影响范围", exact: true })
    .click();
  await page.getByText("刷新完成 · 成功 1 · 失败 0", { exact: true }).waitFor();
  assert.equal(await card.locator(".card-result tbody tr").count(), 5);
  const updated = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=1`,
    { headers, data: schema },
  );
  assert.equal(updated.status(), 200, await updated.text());
  await card
    .getByRole("button", { name: "刷新 影响范围", exact: true })
    .click();
  await page.getByText("刷新完成 · 成功 0 · 失败 0 · 待修复 1", { exact: true }).waitFor();
  assert.equal(
    JSON.parse((await read(base + "dashboard")).content.cards[0].parameters)
      .options.mappingVersion,
    1,
  );
  assert.equal(
    await card.locator(".card-result tbody tr").count(),
    5,
    "失败保留上次成功数据并提示旧结果",
  );
  console.log(
    "通过：页面重开后固定修订仍可刷新；映射版本变化不静默更新options或覆盖旧结果",
  );
  assert.deepEqual(errors, []);
} catch (failure) {
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(
        /\.png$/,
        "-assets-failure.png",
      ),
      fullPage: true,
    });
  throw failure;
} finally {
  await browser.close();
}
