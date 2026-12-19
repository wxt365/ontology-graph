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
const graph = "local-analysis-" + Date.now().toString(36),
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
const form = page.getByLabel("局部关系分析", { exact: true });
async function run() {
  const response = page.waitForResponse(
    (value) => value.url() === endpoint && value.request().method() === "POST",
  );
  await form.getByRole("button", { name: "执行局部分析", exact: true }).click();
  const value = await response;
  assert.equal(value.status(), 200, await value.text());
  const result = await value.json();
  await form
    .getByRole("button", { name: "导出当前结果 JSON", exact: true })
    .waitFor();
  return result;
}
try {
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
  assert.equal(
    await form.getByLabel("局部分析任务").count(),
    0,
    "默认不展开表单或读取目录",
  );
  await form
    .getByText("共同邻居 / Jaccard · 依赖判环", { exact: true })
    .click();
  await form.getByLabel("左端点", { exact: true }).selectOption(ids.get("v1"));
  await form.getByLabel("右端点", { exact: true }).selectOption(ids.get("v4"));
  await form.getByRole("checkbox", { name: "created", exact: true }).check();
  const similarity = await run();
  assert.equal(similarity.rows[0][4], 1);
  assert.equal(similarity.rows[0][5], 2);
  assert.equal(similarity.rows[0][6], 0.5);
  const download = page.waitForEvent("download");
  await form
    .getByRole("button", { name: "导出当前结果 JSON", exact: true })
    .click();
  const exported = JSON.parse(
    fs.readFileSync(await (await download).path(), "utf8"),
  );
  assert.deepEqual(exported.rows, similarity.rows);
  assert.deepEqual(exported.columns, similarity.columns);
  assert.equal(exported.source.graph, graph);
  assert.equal(exported.source.cypher, "CALL algo.jaccard($options)");
  console.log("通过：按需Jaccard表单、真实Doris计数及冻结结果导出");

  await form
    .getByLabel("局部分析任务", { exact: true })
    .selectOption("cycleDetection");
  await form.getByRole("checkbox", { name: "created", exact: true }).uncheck();
  await form.getByRole("checkbox", { name: "knows", exact: true }).check();
  // 选择所有当前可见节点；Modern的knows有向诱导图无环，包括孤立软件节点。
  const choices = form.locator(".analysis-vertex-list input");
  for (let i = 0; i < (await choices.count()); i++)
    await choices.nth(i).check();
  const dag = await run();
  assert.equal(dag.rows[0][0], false);
  assert.equal(dag.rows[0][2].length, original.rows.length);
  assert.match(dag.rows[0][3], /^v1:[0-9a-f]{64}$/);
  await form
    .getByRole("button", { name: "交给查询编辑器保存", exact: true })
    .click();
  assert.equal(await editor.innerText(), "CALL algo.cycleDetection($options)");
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
      "CYCLE_OPTIONS",
    ),
  );
  await library.getByLabel("保存查询名称").fill("3C依赖分析");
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
  console.log("通过：真实诱导图拓扑结果、交给编辑器、专用定义生成及资产保存");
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
