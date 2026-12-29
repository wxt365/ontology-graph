import assert from "node:assert/strict";
import { confirmPublication } from "./publication-review-helper.mjs";
import { modelTool, closeWorkspace } from "./workspace-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern样例库和认证测试服务");
const graph = "source-" + Date.now().toString(36);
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
page.on("pageerror", (e) => errors.push(e.message));
let acceptDialogs = true;
page.on("dialog", (dialog) =>
  acceptDialogs ? dialog.accept() : dialog.dismiss(),
);
const button = (name) => page.getByRole("button", { name, exact: true });
const drawer = () => page.getByRole("dialog");
async function source(kind, table) {
  await button(kind === "vertices" ? "从表添加顶点" : "从表添加边").click();
  await drawer().getByLabel("源表名前缀", { exact: true }).fill(table);
  await drawer().getByRole("button", { name: "查找源表", exact: true }).click();
  await drawer()
    .getByRole("group", { name: "Doris源表和视图" })
    .getByRole("button", {
      name: `${table} ${table === "people_mirror" ? "视图" : "表"}`,
      exact: true,
    })
    .click();
  await drawer().getByRole("button", { name: "配置映射", exact: true }).click();
}
async function id(column) {
  await drawer()
    .getByRole("button", { name: "添加身份键列", exact: true })
    .click();
  await drawer()
    .getByLabel("身份键第1列", { exact: true })
    .selectOption(column);
}
async function add() {
  await drawer()
    .getByRole("button", { name: "检查本次配置", exact: true })
    .click();
  await drawer()
    .getByRole("button", { name: "添加到草稿", exact: true })
    .click();
  await drawer().waitFor({ state: "hidden" });
}
async function document() {
  const r = await page.request.get(
    `${origin}/workbench/api/graphs/${graph}/draft`,
    { headers },
  );
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
try {
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await button("连接工作台").click();
  await page.getByLabel("建图标识", { exact: true }).fill("Invalid");
  await button("开始建图").click();
  await page.getByRole("alert").filter({ hasText: "图标识须" }).waitFor();
  await page.getByLabel("建图标识", { exact: true }).fill(graph);
  await button("开始建图").click();
  await button("从表添加顶点").waitFor();
  assert.equal(await button("从表添加边").isEnabled(), false);
  let failList = true;
  await page.route("**/workbench/api/catalog/tables?*", async (route) => {
    if (failList) {
      failList = false;
      await route.fulfill({
        status: 503,
        json: { code: "TEST_CATALOG", message: "目录读取模拟失败" },
      });
    } else await route.continue();
  });
  await button("从表添加顶点").click();
  await drawer()
    .getByRole("alert")
    .filter({ hasText: "目录读取模拟失败" })
    .waitFor();
  await drawer()
    .getByRole("button", { name: "重试目录读取", exact: true })
    .click();
  await drawer()
    .getByRole("button", { name: "people 表", exact: true })
    .waitFor();
  await page.unroute("**/workbench/api/catalog/tables?*");
  let release, held;
  let failColumns = true;
  await page.route(
    "**/workbench/api/catalog/tables/software/columns?*",
    async (route) => {
      if (failColumns) {
        failColumns = false;
        await route.fulfill({
          status: 503,
          json: { code: "TEST_COLUMNS", message: "字段读取模拟失败" },
        });
      } else await route.continue();
    },
  );
  await page.route(
    "**/workbench/api/catalog/tables/people/columns?*",
    async (route) => {
      held = true;
      await new Promise((resolve) => {
        release = resolve;
      });
      await route.continue();
    },
  );
  await drawer()
    .getByRole("button", { name: "people 表", exact: true })
    .click();
  await drawer()
    .getByRole("status")
    .filter({ hasText: "正在读取字段" })
    .waitFor();
  assert.equal(
    await drawer()
      .getByRole("button", { name: "配置映射", exact: true })
      .isEnabled(),
    false,
  );
  await drawer()
    .getByRole("button", { name: "software 表", exact: true })
    .click();
  await drawer()
    .getByRole("alert")
    .filter({ hasText: "字段读取模拟失败" })
    .waitFor();
  assert.equal(
    await drawer()
      .getByRole("button", { name: "配置映射", exact: true })
      .isEnabled(),
    false,
  );
  await drawer()
    .getByRole("button", { name: "重试字段读取", exact: true })
    .click();
  await drawer().getByRole("button", { name: "配置映射", exact: true }).click();
  assert.ok(held);
  const response = page.waitForResponse(
    "**/workbench/api/catalog/tables/people/columns?*",
  );
  release();
  await response;
  await page.unroute("**/workbench/api/catalog/tables/people/columns?*");
  await page.unroute("**/workbench/api/catalog/tables/software/columns?*");
  assert.equal(
    await drawer().getByLabel("映射标签", { exact: true }).inputValue(),
    "software",
  );
  await drawer().getByLabel("映射属性 lang", { exact: true }).waitFor();
  assert.equal(
    await drawer().getByLabel("映射属性 full_name", { exact: true }).count(),
    0,
  );
  await drawer()
    .getByRole("button", { name: "检查本次配置", exact: true })
    .click();
  await drawer().getByRole("alert").filter({ hasText: "身份键" }).waitFor();
  await id("software_id");
  await drawer().getByLabel("属性别名 title", { exact: true }).fill("name");
  await closeWorkspace(page);
  await page
    .getByText("有尚未添加到草稿的顶点配置", { exact: false })
    .waitFor();
  acceptDialogs = false;
  await page.getByLabel("新图名称", { exact: true }).fill("discard-" + graph);
  await button("创建图空间").click();
  assert.equal(await page.locator(".page-header .eyebrow").innerText(), graph);
  assert.equal(
    await page.getByLabel("新图名称", { exact: true }).inputValue(),
    "discard-" + graph,
  );
  acceptDialogs = true;
  await button("继续配置映射").click();
  assert.equal(
    await drawer().getByLabel("身份键第1列", { exact: true }).inputValue(),
    "software_id",
  );
  assert.equal(
    await drawer().getByLabel("属性别名 title", { exact: true }).inputValue(),
    "name",
  );
  await add();
  let r = await page.request.get(
    `${origin}/workbench/api/graphs/${graph}/draft`,
    { headers },
  );
  assert.equal(r.status(), 404, "确认添加不自动保存或发布");
  console.log(
    "通过：首次建图入口、目录失败重试、字段读取门禁、迟到字段隔离、身份必填及抽屉收起保留；添加仅修改本地草稿",
  );

  await source("vertices", "people");
  await drawer().getByLabel("映射标签", { exact: true }).fill("person");
  await id("person_id");
  await drawer().getByLabel("属性别名 full_name", { exact: true }).fill("name");
  await add();
  await source("edges", "created");
  await id("edge_id");
  await drawer()
    .getByLabel("映射源顶点", { exact: true })
    .selectOption("person");
  await drawer()
    .getByLabel("源端点第1列", { exact: true })
    .selectOption("source_id");
  await drawer()
    .getByLabel("映射目标顶点", { exact: true })
    .selectOption("software");
  await drawer()
    .getByLabel("目标端点第1列", { exact: true })
    .selectOption("target_id");
  await add();
  await button("保存草稿").click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  const saved = await document();
  assert.equal(saved.content.schema.vertices.person.table, "people");
  assert.deepEqual(saved.content.schema.edges.created.srcColumns, [
    "source_id",
  ]);
  assert.equal(saved.content.schema.edges.created.to, "software");
  await button("校验并发布").click();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: "映射已发布 · version 1" })
    .waitFor();
  await button("Cypher 查询").click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (p:person)-[r:created]->(s:software) RETURN count(r)");
  await button("执行查询").click();
  await page
    .locator(".query-main > .results")
    .getByText("4", { exact: true })
    .waitFor();
  console.log(
    "通过：真实表构建两类顶点及一类边，字段别名、身份及端点条件保存，原发布确认流程生效，真实Doris查询返回4条创建关系",
  );

  await button("模型与映射").click();
  await modelTool(page, "更多操作");
  await button("启用独立逻辑模型").click();
  await button("保存草稿").click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  const logical = (await document()).content.logical;
  await source("vertices", "people_mirror");
  await drawer().getByLabel("映射标签", { exact: true }).fill("PersonCopy");
  await id("person_id");
  await add();
  await button("保存草稿").click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  const updated = (await document()).content;
  for (const [id, element] of Object.entries(logical.vertices))
    assert.deepEqual(updated.logical.vertices[id], element);
  assert.deepEqual(updated.logical.edges, logical.edges);
  assert.equal(updated.schema.vertices.PersonCopy.table, "people_mirror");

  await source("vertices", "people");
  await drawer().getByLabel("映射标签", { exact: true }).fill("person");
  await id("person_id");
  await drawer()
    .getByRole("button", { name: "检查本次配置", exact: true })
    .click();
  await drawer()
    .getByRole("button", { name: "添加到草稿", exact: true })
    .click();
  await drawer().getByRole("alert").filter({ hasText: "已存在" }).waitFor();
  assert.deepEqual((await document()).content, updated);
  await drawer()
    .getByRole("button", { name: "放弃本次配置", exact: true })
    .click();
  await drawer().waitFor({ state: "hidden" });
  console.log(
    "通过：视图可作为来源，逻辑模型新增映射保留原UUID/端点/声明；重复标签拒绝且原草稿不变，显式放弃不留待处理状态",
  );

  await page.setViewportSize({ width: 390, height: 844 });
  await button("从表添加顶点").click();
  assert.ok((await drawer().boundingBox()).width <= 390);
  await page.keyboard.press("Escape");
  await drawer().waitFor({ state: "hidden" });
  assert.deepEqual(errors, []);
  console.log("通过：窄窗口及Escape可关闭，无未处理页面异常");
} finally {
  await browser.close();
}
