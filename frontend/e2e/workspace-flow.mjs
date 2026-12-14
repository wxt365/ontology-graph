import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
import {
  openLibrary,
  closeWorkspace,
  modelTool,
  editBoard,
  cardTools,
  executionDetails,
} from "./workspace-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin, "需要独立modern样例验收服务");
const graph = "flow-" + Date.now().toString(36),
  base = `${origin}/workbench/api/graphs/${graph}/`;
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
const page = await browser.newPage({ viewport: { width: 1540, height: 1000 } }),
  errors = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
async function call(method, url, data) {
  const r = await page.request.fetch(url, {
    method,
    headers,
    ...(data === undefined ? {} : { data }),
  });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function run(cypher) {
  await page.getByLabel("Cypher 查询", { exact: true }).fill(cypher);
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await page
    .locator(".query-main > .execution-control")
    .getByRole("status")
    .filter({ hasText: "服务端已成功结束" })
    .waitFor();
}
try {
  await call(
    "PUT",
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    JSON.parse(
      fs.readFileSync(
        new URL("../../examples/modern/schema.json", import.meta.url),
        "utf8",
      ),
    ),
  );
  await call("PUT", base + "dashboard", {
    expectedRevision: 0,
    content: {
      title: "验收概览",
      cards: [
        {
          id: "count",
          title: "人员总数",
          graph,
          cypher: "MATCH (n:person) RETURN count(n)",
          parameters: "{}",
          view: "text",
          span: 6,
          height: 160,
        },
      ],
    },
  });
  await page.goto(origin + "/workbench/");
  if (user) {
    await page.getByLabel("服务账号", { exact: true }).fill(user);
    await page.getByLabel("密码", { exact: true }).fill(password);
    await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  }
  await selectGraph(page, graph);
  const canvas = page.getByLabel("模型关系图", { exact: true });
  await canvas.waitFor();
  assert.ok((await canvas.boundingBox()).y < 400);
  assert.equal(
    await page
      .locator(
        ".draft-review:visible,.publication-history:visible,.draft-reconciliation:visible",
      )
      .count(),
    0,
  );
  await modelTool(page, "检查与预览");
  await page.getByRole("button", { name: "校验草稿", exact: true }).waitFor();
  await closeWorkspace(page);
  await page
    .getByRole("button", { name: "person person", exact: true })
    .click();
  await page.getByText("显示名称与说明", { exact: true }).click();
  await page.getByLabel("显示名称", { exact: true }).fill("本地人员");
  await modelTool(page, "版本历史");
  await page
    .getByRole("button", { name: "读取映射历史", exact: true })
    .waitFor();
  await closeWorkspace(page);
  assert.equal(
    await page.getByLabel("显示名称", { exact: true }).inputValue(),
    "本地人员",
  );
  console.log(
    "通过：模型画布在首屏，检查与历史从工具抽屉进入，关闭后本地编辑保留",
  );
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  assert.equal(
    await page.getByLabel("查询参数", { exact: true }).isVisible(),
    false,
  );
  await run("MATCH (n:person) RETURN count(n)");
  assert.equal(
    await page.getByRole("region", { name: "保存查询资产" }).isVisible(),
    false,
  );
  assert.ok(
    (await page.locator(".query-main > .results").boundingBox()).y < 650,
  );
  const execution = page.locator(".query-main > .execution-control");
  assert.equal(
    await execution
      .getByRole("button", { name: "读取本次执行摘要", exact: true })
      .isVisible(),
    false,
  );
  await executionDetails(execution);
  await execution
    .getByRole("button", { name: "读取本次执行摘要", exact: true })
    .click();
  await execution.getByLabel("本次查询执行摘要", { exact: true }).waitFor();
  await openLibrary(page);
  const library = page.getByRole("region", { name: "保存查询资产" });
  await library.getByLabel("保存查询名称", { exact: true }).fill("人员计数");
  await closeWorkspace(page);
  await openLibrary(page);
  assert.equal(
    await library.getByLabel("保存查询名称", { exact: true }).inputValue(),
    "人员计数",
  );
  await library
    .getByRole("button", { name: "保存为查询", exact: true })
    .click();
  await library.getByRole("status").filter({ hasText: "已保存" }).waitFor();
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await page.getByRole("dialog").waitFor({ state: "hidden" });
  await page
    .locator(".query-main > .results")
    .getByText("4", { exact: true })
    .waitFor();
  await page.getByRole("button", { name: /^最近执行/ }).click();
  await page
    .getByRole("dialog", { name: "最近执行", exact: true })
    .getByText(/MATCH \(n:person\)/)
    .first()
    .waitFor();
  await closeWorkspace(page);
  console.log(
    "通过：结果紧跟编辑器，参数/保存/历史/执行详情按需打开，保存表单关闭保留，执行资产后回到结果",
  );
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  const card = page.locator(".dashboard-card").first();
  assert.equal(
    await page.getByLabel("看板名称", { exact: true }).isVisible(),
    false,
  );
  assert.equal(
    await card.getByLabel("本次参数 人员总数", { exact: true }).isVisible(),
    false,
  );
  assert.equal(
    await page
      .getByRole("button", { name: "添加卡片", exact: true })
      .isVisible(),
    false,
  );
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await card.locator(".scalar").getByText("4", { exact: true }).waitFor();
  await cardTools(card);
  await card
    .getByLabel("本次参数 人员总数", { exact: true })
    .fill('{"review":1}');
  await card.locator(".card-tools > summary").click();
  await cardTools(card);
  assert.match(
    await card.getByLabel("本次参数 人员总数", { exact: true }).inputValue(),
    /review/,
  );
  await editBoard(page);
  await page.getByLabel("看板名称", { exact: true }).fill("已修改的概览");
  await page.getByRole("button", { name: "完成编辑", exact: true }).click();
  await page.getByText("看板配置尚未保存", { exact: false }).waitFor();
  await page
    .getByRole("button", { name: "继续编辑并保存", exact: true })
    .click();
  assert.equal(
    await page.getByLabel("看板名称", { exact: true }).inputValue(),
    "已修改的概览",
  );
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 2", { exact: true }).waitFor();
  await page.getByRole("button", { name: "完成编辑", exact: true }).click();
  const board = await call("GET", base + "dashboard");
  assert.equal(board.content.title, "已修改的概览");
  console.log(
    "通过：看板默认看数、配置与参数按需打开，退出编辑保留未保存内容并明确提醒，显式保存后持久化",
  );
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await openLibrary(page);
  assert.ok(
    (
      await page
        .getByRole("dialog", { name: "查询库与保存", exact: true })
        .boundingBox()
    ).width <= 390,
  );
  await page.keyboard.press("Escape");
  await page.getByRole("dialog").waitFor({ state: "hidden" });
  assert.deepEqual(errors, []);
  console.log("通过：窄窗口抽屉不超屏、Escape关闭，无未处理页面异常");
} finally {
  await browser.close();
}
