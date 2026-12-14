import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { readCypher } from "./cypher-editor-helper.mjs";
import {
  queryParameters,
  openLibrary,
  closeWorkspace,
} from "./workspace-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern样例服务和认证环境");
const graph = "editor-" + Date.now().toString(36),
  other = graph + "-other";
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
const page = await browser.newPage({ viewport: { width: 1440, height: 960 } }),
  errors = [];
page.on("pageerror", (error) => errors.push(error.message));
page.on("dialog", (dialog) => dialog.accept());
const editor = () =>
  page.getByRole("textbox", { name: "Cypher 查询", exact: true });
const button = (name) => page.getByRole("button", { name, exact: true });
const options = () => page.locator(".cm-tooltip-autocomplete [role=option]");
async function call(method, path, data) {
  const response = await page.request.fetch(origin + path, {
    method,
    headers,
    ...(data ? { data } : {}),
  });
  assert.equal(response.status(), 200, await response.text());
  return response.json();
}
async function seed(name, alternative = false) {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  if (alternative) {
    schema.vertices = { worker: schema.vertices.person };
    schema.edges = {};
  }
  const content = {
    baseVersion: 0,
    schema,
    editor: {
      vertices: {
        [alternative ? "worker" : "person"]: {
          displayName: alternative ? "员工" : "人员",
          properties: { name: { displayName: "姓名" } },
        },
      },
      edges: alternative ? {} : { created: { displayName: "创建" } },
    },
  };
  const base = `/workbench/api/graphs/${name}`,
    id = crypto.randomUUID();
  const draft = await call("PUT", base + "/draft", {
    expectedRevision: 0,
    content,
  });
  const intent = await call("POST", base + `/publications/${id}/prepare`, {
    draftRevision: draft.revision,
  });
  const review = await call("POST", base + `/publications/${id}/review`, {
    modelRevision: intent.modelRevision,
  });
  assert.equal(review.report.canCommit, true);
  await call("POST", base + `/publications/${id}`, {
    modelRevision: intent.modelRevision,
    reviewDigest: review.digest,
    acknowledgeImpact: true,
  });
}
async function complete(text) {
  await editor().fill(text);
  await button("补全").click();
  await options().first().waitFor();
}
async function accept(name) {
  await options()
    .filter({ has: page.locator(".cm-completionLabel", { hasText: name }) })
    .click();
}
try {
  await seed(graph);
  await seed(other, true);
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await button("连接工作台").click();
  await selectGraph(page, graph);
  await button("Cypher 查询").click();
  await page
    .locator(".cypher-editor-help")
    .getByText("补全基于已发布 version 1", { exact: true })
    .waitFor();
  await complete("MATCH (p:人");
  await options().filter({ hasText: "人员" }).waitFor();
  await accept("person");
  assert.equal(await readCypher(page), "MATCH (p:person");
  await complete("MATCH (p:person)-[r:创");
  await accept("created");
  assert.equal(await readCypher(page), "MATCH (p:person)-[r:created");
  await complete("MATCH (p:person) RETURN p.");
  const attributes = await options().allTextContents();
  assert.ok(attributes.some((text) => text.includes("age")));
  assert.ok(attributes.some((text) => text.includes("姓名")));
  assert.ok(!attributes.some((text) => text.includes("lang")));
  await accept("name");
  assert.equal(await readCypher(page), "MATCH (p:person) RETURN p.name");
  await complete("MATCH (p:person)-[r:created]->(s:software) RETURN r.");
  assert.equal(await options().count(), 1);
  await accept("weight");
  await queryParameters(page);
  await page
    .getByLabel("查询参数", { exact: true })
    .fill('{"minAge":27,"limit":5}');
  await complete("MATCH (p:person) WHERE p.age >= $min");
  await accept("$minAge");
  assert.equal(
    await readCypher(page),
    "MATCH (p:person) WHERE p.age >= $minAge",
  );
  console.log(
    "通过：中文搜索插入英文技术名，点/边/变量属性/参数按上下文补全，候选不混入其他类型属性",
  );

  const cypher =
    "MATCH (p:person)\nWHERE p.age >= $minAge\nRETURN p.name\nLIMIT 5";
  await editor().fill(cypher);
  assert.equal(
    await page
      .locator(".cm-lineNumbers .cm-gutterElement")
      .filter({ hasText: /^4$/ })
      .count(),
    1,
  );
  await editor().press("End");
  await editor().press("!");
  await editor().press("ControlOrMeta+z");
  assert.equal(await readCypher(page), cypher);
  let executions = 0;
  page.on("request", (request) => {
    if (
      request.method() === "POST" &&
      request.url() === `${origin}/graphs/${graph}/query`
    )
      executions++;
  });
  await editor().press("Control+Enter");
  await page
    .locator(".query-main > .results")
    .getByText("marko", { exact: false })
    .waitFor();
  assert.equal(executions, 1);
  assert.equal(await readCypher(page), cypher);
  console.log(
    "通过：多行行号、撤销与快捷执行；查询仅提交一次，语句及参数保持原值",
  );

  // 元数据失败仅关闭模型候选，不丢编辑内容，也不使查询执行区失效。
  await page.route(`**/graphs/${graph}/schema`, (route) =>
    route.fulfill({
      status: 503,
      json: { code: "TEST_METADATA", message: "模拟映射不可用" },
    }),
  );
  await button("刷新补全").click();
  await page
    .getByText("映射读取失败或尚未发布，当前仅补全语法和参数", { exact: true })
    .waitFor();
  assert.equal(await readCypher(page), cypher);
  await complete("mat");
  await accept("MATCH");
  assert.equal(await readCypher(page), "MATCH");
  await page.unroute(`**/graphs/${graph}/schema`);
  await button("刷新补全").click();
  await page
    .locator(".cypher-editor-help")
    .getByText("补全基于已发布 version 1", { exact: true })
    .waitFor();
  await complete("MATCH (p:人");
  await editor().press("Escape");
  await page.locator(".cm-tooltip-autocomplete").waitFor({ state: "hidden" });

  // 旧图版本说明迟到后，不能污染切换后的图。
  let release;
  await page.route(
    `**/workbench/api/graphs/${graph}/versions/1/model`,
    async (route) => {
      await new Promise((resolve) => {
        release = resolve;
      });
      await route.continue();
    },
  );
  const requested = page.waitForRequest(
    `**/workbench/api/graphs/${graph}/versions/1/model`,
  );
  await button("刷新补全").click();
  await requested;
  await selectGraph(page, other);
  await page
    .locator(".cypher-editor-help")
    .getByText("补全基于已发布 version 1", { exact: true })
    .waitFor();
  const response = page.waitForResponse(
    `**/workbench/api/graphs/${graph}/versions/1/model`,
  );
  release();
  await response;
  await complete("MATCH (w:");
  assert.equal(await options().count(), 1);
  await accept("worker");
  assert.equal(await readCypher(page), "MATCH (w:worker");
  await page.unroute(`**/workbench/api/graphs/${graph}/versions/1/model`);
  console.log(
    "通过：映射失败降级保留文本、显式刷新恢复、旧图元数据迟到隔离，Escape关闭补全",
  );

  await editor().fill("MATCH (w:worker) RETURN count(w)");
  await button("执行查询").click();
  await page
    .locator(".query-main > .results")
    .getByText("4", { exact: true })
    .waitFor();
  await openLibrary(page);
  const library = page.getByRole("region", { name: "保存查询资产" });
  await library.getByLabel("保存查询名称", { exact: true }).fill("编辑器回归");
  await library
    .getByRole("button", { name: "保存为查询", exact: true })
    .click();
  await library.getByRole("status").filter({ hasText: "已保存" }).waitFor();
  await closeWorkspace(page);
  await editor().fill("MATCH (w:worker) RETURN w LIMIT 1");
  await button("最近执行 · 1").click();
  await page
    .getByRole("dialog", { name: "最近执行", exact: true })
    .getByRole("button")
    .filter({ hasText: "RETURN count(w)" })
    .click();
  assert.equal(await readCypher(page), "MATCH (w:worker) RETURN count(w)");
  await page.setViewportSize({ width: 390, height: 844 });
  await complete("MATCH (w:wor");
  const popup = await page.locator(".cm-tooltip-autocomplete").boundingBox();
  assert.ok(
    popup.x >= 0 && popup.x + popup.width <= 391,
    JSON.stringify(popup),
  );
  await editor().press("Escape");
  assert.deepEqual(errors, []);
  console.log(
    "通过：保存查询与会话载入同步编辑器，窄窗口补全不溢出，无未处理页面异常",
  );
} finally {
  await browser.close();
}
