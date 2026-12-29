import assert from "node:assert/strict";
import { confirmPublication } from "./publication-review-helper.mjs";

const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin, "需要独立测试服务及多库验收夹具");
const { DB_A = "db_a", DB_B = "db_b", DB_C = "db_c" } = process.env;
const graph = "source-" + Date.now().toString(36);
const headers = user
  ? {
      Authorization:
        "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
    }
  : {};
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1440, height: 960 } }),
  errors = [];
page.on("pageerror", (e) => errors.push(e.message));
page.setDefaultTimeout(12000);
page.on("dialog", (dialog) => dialog.accept());
const button = (name) => page.getByRole("button", { name, exact: true });
const drawer = () => page.getByRole("dialog");
async function source(kind, table, database) {
  await button(kind === "vertices" ? "从表添加顶点" : "从表添加边").click();
  const catalog = drawer().getByLabel("来源 Catalog");
  const databases = drawer().getByLabel("来源数据库");
  await drawer()
    .locator(
      'select[aria-label="来源 Catalog"], select[aria-label="来源数据库"]:enabled',
    )
    .first()
    .waitFor({ state: "attached" });
  if (await catalog.count()) await catalog.selectOption("internal");
  // 在同名表的字段请求尚未返回时换库，迟到的 A 响应不能启用 B 的配置。
  if (database === DB_B) {
    await page.setViewportSize({ width: 390, height: 844 });
    await databases.selectOption(DB_A);
    let release;
    const paused = new Promise((resolve) => {
      release = resolve;
    });
    const match = (url) =>
      url.pathname.endsWith("/tables/entity/columns") &&
      url.searchParams.get("database") === DB_A;
    await page.route(
      match,
      async (route) => {
        const response = await route.fetch();
        await paused;
        await route.fulfill({ response });
      },
      { times: 1 },
    );
    const started = page.waitForRequest((req) => match(new URL(req.url())));
    await drawer()
      .getByRole("button", { name: "entity 表", exact: true })
      .click();
    await started;
    await databases.selectOption(DB_B);
    release();
    await drawer()
      .getByRole("button", { name: "entity 表", exact: true })
      .waitFor();
    assert.equal(
      await drawer()
        .getByRole("button", { name: "配置映射", exact: true })
        .isEnabled(),
      false,
    );
    assert.equal(await databases.inputValue(), DB_B);
    assert.equal(
      await page
        .locator(".source-picker")
        .first()
        .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
      true,
    );
    await page.setViewportSize({ width: 1440, height: 960 });
  } else {
    await databases.selectOption(database);
  }
  await drawer().getByLabel("源表名前缀", { exact: true }).fill(table);
  await drawer().getByRole("button", { name: "查找源表", exact: true }).click();
  await drawer()
    .getByRole("group", { name: "Doris源表和视图" })
    .getByRole("button", {
      name: `${table} 表`,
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

try {
  await page.goto(origin + "/workbench/");
  if (user) {
    await page.getByLabel("服务账号", { exact: true }).fill(user);
    await page.getByLabel("密码", { exact: true }).fill(password);
    await button("连接工作台").click();
  }
  await page.getByLabel("新图名称", { exact: true }).fill(graph);
  await button("创建图空间").click();
  for (const [database, label] of [
    [DB_A, "Origin"],
    [DB_B, "Target"],
  ]) {
    await source("vertices", "entity", database);
    await drawer().getByLabel("映射标签", { exact: true }).fill(label);
    await id("id");
    await add();
  }
  await source("edges", "links", DB_C);
  await drawer().getByLabel("映射标签", { exact: true }).fill("LINKS");
  await id("edge_id");
  for (const [field, value] of [
    ["映射源顶点", "Origin"],
    ["源端点第1列", "origin_id"],
    ["映射目标顶点", "Target"],
    ["目标端点第1列", "target_id"],
  ])
    await drawer().getByLabel(field, { exact: true }).selectOption(value);
  await add();
  await button("保存草稿").click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  const base = origin + "/graphs/" + graph;
  const saved = await page.request.get(
    origin + "/workbench/api/graphs/" + graph + "/draft",
    { headers },
  );
  assert.equal(saved.status(), 200);
  const draft = (await saved.json()).content.schema;
  assert.equal(draft.vertices.Origin.database, DB_A);
  assert.equal(draft.vertices.Target.database, DB_B);
  assert.equal(draft.edges.LINKS.database, DB_C);
  await button("校验并发布").click();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: "映射已发布 · version 1" })
    .waitFor();
  const published = await page.request.get(base + "/schema", { headers });
  assert.deepEqual((await published.json()).schema, draft);
  const result = await page.request.post(base + "/query", {
    headers,
    data: {
      cypher: "MATCH (a:Origin)-[r:LINKS]->(b:Target) RETURN a.name,b.name",
    },
  });
  assert.deepEqual((await result.json()).rows, [["A", "B"]]);
  assert.deepEqual(errors, []);
  console.log("通过三库建图、草稿保存、确认发布、位置回读和交叉查询", graph);
} catch (e) {
  console.error(errors, (await page.locator("body").innerText()).slice(-700));
  throw e;
} finally {
  await browser.close();
}
