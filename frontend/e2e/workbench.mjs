import { modelTool, closeWorkspace, editBoard } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { confirmPublication } from "./publication-review-helper.mjs";
import fs from "node:fs";
import assert from "node:assert/strict";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
// 仅对已装入 modern 示例的独立测试服务运行；测试会保存草稿、映射及看板。
const origin = process.env.WORKBENCH_E2E_URL;
const username = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(
  origin && username && password,
  "需要 WORKBENCH_E2E_URL/USER/PASSWORD",
);
const graph = "e2e-" + Date.now().toString(36);
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1040 } });
const errors = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
const auth =
  "Basic " + Buffer.from(`${username}:${password}`).toString("base64");
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await page.getByLabel("当前图", { exact: true }).waitFor();
}
try {
  const response = await page.goto(origin + "/workbench/");
  assert.equal(response.status(), 200);
  await login();
  await page.getByLabel("新图名称").fill(graph);
  await page.getByRole("button", { name: "创建图空间", exact: true }).click();
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  const draft = {
    baseVersion: 0,
    schema: JSON.parse(
      fs.readFileSync(
        new URL("../../examples/modern/schema.json", import.meta.url),
        "utf8",
      ),
    ),
    editor: {
      vertices: {
        person: {
          displayName: "人员",
          description: "Doris people 表",
          color: "#126e65",
          x: 160,
          y: 180,
        },
        software: { displayName: "软件", color: "#526a9b", x: 440, y: 360 },
      },
      edges: {
        knows: { displayName: "认识" },
        created: { displayName: "创建" },
      },
    },
  };
  await page.getByLabel("草稿 JSON").fill(JSON.stringify(draft, null, 2));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page.getByRole("status").filter({ hasText: "映射已发布" }).waitFor();

  console.log("通过：登录、创建图、JSON映射应用、草稿保存和条件发布");
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH p=(a:person)-[r:created]->(b:software) RETURN p LIMIT 20");
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await page.getByRole("button", { name: "实例图", exact: true }).waitFor();
  await page.getByRole("button", { name: "实例图", exact: true }).click();
  await page.getByText("画布 5 个点", { exact: false }).waitFor();

  console.log("通过：真实Cypher执行、路径结果图、执行映射读取");
  await page.getByRole("button", { name: "添加到看板", exact: true }).click();
  await page.getByLabel("卡片标题", { exact: true }).fill("创建关系");
  await page.getByLabel("卡片展示", { exact: true }).selectOption("graph");
  await page.getByRole("button", { name: "编辑", exact: true }).click();
  await page.getByRole("button", { name: "添加卡片", exact: true }).click();
  await page.getByLabel("卡片标题", { exact: true }).fill("失败查询");
  await page.getByLabel("卡片查询", { exact: true }).fill("CREATE (n)");
  await page.getByRole("button", { name: "编辑", exact: true }).last().click();
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await page.getByText("刷新完成 · 成功 1 · 失败 1", { exact: true }).waitFor();

  console.log("通过：查询转卡片、持久化布局、独立成功与错误、并发刷新");
  await page.reload();
  await login();
  // 显式控制草稿读取的在途与失败状态，验证不会把初始空模型当作已加载模型。
  let releaseDraft;
  const gate = new Promise((resolve) => {
    releaseDraft = resolve;
  });
  const draftUrl = origin + `/workbench/api/graphs/${graph}/draft`;
  const unavailable = async (route) => {
    await gate;
    await route.fulfill({
      status: 500,
      contentType: "application/json",
      body: '{"code":"IO_ERROR","message":"测试模拟草稿读取失败"}',
    });
  };
  await page.route(draftUrl, unavailable);
  const pendingDraft = page.waitForRequest(
    (request) => request.url() === draftUrl && request.method() === "GET",
  );
  await selectGraph(page, graph);
  await pendingDraft;
  assert.equal(
    await page
      .getByRole("button", { name: "完整 JSON", exact: true })
      .isDisabled(),
    true,
  );
  assert.equal(
    await page
      .getByRole("button", { name: "保存草稿", exact: true })
      .isDisabled(),
    true,
  );
  releaseDraft();
  await page
    .getByRole("alert")
    .filter({ hasText: "测试模拟草稿读取失败" })
    .waitFor();
  assert.equal(
    await page
      .getByRole("button", { name: "完整 JSON", exact: true })
      .isDisabled(),
    true,
  );
  await page.unroute(draftUrl, unavailable);
  await modelTool(page, "更多操作");
  await page.getByRole("button", { name: "重读草稿", exact: true }).click();
  await closeWorkspace(page);
  console.log("通过：加载中与读取失败时禁止编辑和保存，重读后恢复真实草稿");
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await page.getByRole("heading", { name: "创建关系", exact: true }).waitFor();
  await page.getByRole("heading", { name: "失败查询", exact: true }).waitFor();
  console.log("通过：刷新页面重新认证、草稿及卡片配置回读");
  await page.getByRole("button", { name: "模型与映射", exact: true }).click();
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  const broken = JSON.parse(await page.getByLabel("草稿 JSON").inputValue());
  broken.schema.vertices.person.table = "absent_table";
  await page.getByLabel("草稿 JSON").fill(JSON.stringify(broken));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page.getByRole("alert").filter({ hasText: "本地编辑已保留" }).waitFor();
  const published = await page.request.get(origin + `/graphs/${graph}/schema`, {
    headers: { Authorization: auth },
  });
  assert.equal((await published.json()).version, 1);
  const active = await page.request.get(
    origin + `/workbench/api/graphs/${graph}/draft`,
    { headers: { Authorization: auth } },
  );
  const document = await active.json();
  assert.equal(document.content.schema.vertices.person.table, "absent_table");
  const external = await page.request.put(
    origin + `/workbench/api/graphs/${graph}/draft`,
    {
      headers: { Authorization: auth },
      data: { expectedRevision: document.revision, content: document.content },
    },
  );
  assert.equal(external.status(), 200);
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await page.getByRole("alert").filter({ hasText: "revision" }).waitFor();
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  assert.ok(
    (await page.getByLabel("草稿 JSON").inputValue()).includes("absent_table"),
  );
  console.log("通过：发布失败保留草稿与原映射，外部更新后CAS冲突保留本地编辑");
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await editBoard(page);
  await page.getByRole("button", { name: "生成默认概览", exact: true }).click();
  await page
    .getByText("默认概览已生成，手动刷新取得真实数据", { exact: true })
    .waitFor();
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await page.getByText("刷新完成 · 成功 5 · 失败 0", { exact: true }).waitFor();
  const cards = page.locator(".dashboard-card");
  assert.equal(await cards.nth(0).locator(".scalar").innerText(), "6");
  assert.equal(await cards.nth(1).locator(".scalar").innerText(), "6");
  console.log("通过：默认概览五张卡片及实际点边计数");
  assert.deepEqual(errors, []);
  console.log("浏览器验证完成，无未处理页面异常");
} finally {
  await browser.close();
}
