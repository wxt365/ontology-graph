import { readCypher } from "./cypher-editor-helper.mjs";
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
const graph = "boards-" + Date.now().toString(36),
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
  return r.json();
}
async function read(path) {
  const r = await page.request.get(path, { headers });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await page.getByLabel("当前图").waitFor();
}
try {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=0`, schema);
  const content = {
    name: "绑定人员查询",
    description: "测试",
    cypher: "MATCH (n:person {name:$name}) RETURN n.name",
    parameters: {
      name: { type: "STRING", required: true, defaultJson: '"marko"' },
    },
  };
  await put(base + "queries/" + q, {
    expectedRevision: 0,
    mappingVersion: 1,
    content,
  });
  await page.goto(origin + "/workbench/");
  await login();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  const library = page.getByRole("region", { name: "保存查询资产" });
  await openLibrary(page);
  await library
    .getByRole("button", { name: "绑定人员查询 · revision 1", exact: true })
    .click();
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
  await card.getByLabel("卡片标题", { exact: true }).fill("绑定人员");
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  let doc = await read(base + "dashboard");
  assert.equal(doc.content.cards[0].queryId, q);
  assert.equal(doc.content.cards[0].queryRevision, 1);
  assert.equal(doc.content.cards[0].cypher, null);
  await editBoard(page);
  await card.getByRole("button", { name: "编辑", exact: true }).click();
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await card
    .locator(".card-result")
    .getByText("marko", { exact: true })
    .waitFor();
  await put(base + "queries/" + q, {
    expectedRevision: 1,
    mappingVersion: 1,
    content: {
      ...content,
      name: "绑定年龄查询",
      cypher: "MATCH (n:person {name:$name}) RETURN n.age",
    },
  });
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await cardTools(card);
  await card.getByText(/有新修订 2/).waitFor();
  assert.equal(
    (await read(base + "dashboard")).content.cards[0].queryRevision,
    1,
  );
  await editBoard(page);
  await card.getByRole("button", { name: "编辑", exact: true }).click();
  await card.getByRole("button", { name: "在查询页打开", exact: true }).click();
  await openLibrary(page);
  await library
    .getByText(/已载入卡片查询 · revision 1 · 最新 revision 2/)
    .waitFor();
  assert.match(await readCypher(page), /RETURN n.name$/);
  await closeWorkspace(page);
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await editBoard(page);
  await card.getByRole("button", { name: "编辑", exact: true }).click();
  await cardTools(card);
  await card.locator(".bound-card-panel > summary").click();
  await card
    .getByRole("button", { name: "检查绑定与更新", exact: true })
    .click();
  await card.getByLabel("候选修订 绑定人员", { exact: true }).fill("2");
  await card.getByRole("button", { name: "预览候选修订", exact: true }).click();
  await card.getByRole("button", { name: "试跑候选修订", exact: true }).click();
  await card
    .locator(".bound-card-panel .results")
    .getByText("29", { exact: true })
    .waitFor();
  assert.equal(
    (await read(base + "dashboard")).content.cards[0].queryRevision,
    1,
  );
  await card
    .getByRole("button", { name: "明确采用候选修订", exact: true })
    .click();
  await cardTools(card);
  await card.getByText(/固定查询 revision 2/).waitFor();
  assert.equal(
    (await read(base + "dashboard")).content.cards[0].queryRevision,
    2,
  );
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await card.locator(".card-result").getByText("29", { exact: true }).waitFor();
  console.log(
    "通过：Query UI转卡片绑定固定查询修订，最新修订仅提示；打开卡片保留旧修订；候选试跑不改变绑定，显式采用后生效",
  );
  await page.locator(".board-more > summary").click();
  await page.getByRole("button", { name: "新建看板", exact: true }).click();
  await page.getByLabel("看板名称", { exact: true }).fill("第二看板");
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  const boards = (await read(base + "dashboards")).items,
    second = boards.find((b) => b.title === "第二看板");
  assert.ok(second && second.id !== "default");
  assert.equal(
    (await read(base + "dashboards/" + second.id)).content.cards.length,
    0,
  );
  await page.getByLabel("选择看板", { exact: true }).selectOption("default");
  await cardTools(card);
  await card.getByText(/固定查询 revision 2/).waitFor();
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await card.locator(".card-result").getByText("29", { exact: true }).waitFor();
  schema.vertices.person.table = "people_mirror";
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=1`, schema);
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await card.getByText(/待确认口径，已暂停刷新/).waitFor();
  await card.locator(".card-result").getByText("29", { exact: true }).waitFor();
  await cardTools(card);
  await card.locator(".bound-card-panel > summary").click();
  await card
    .getByRole("button", { name: "已核对本卡片口径并确认", exact: true })
    .click();
  await card
    .getByRole("button", { name: "刷新 绑定人员", exact: true })
    .click();
  await card.locator(".card-result").getByText("29", { exact: true }).waitFor();
  await page.getByText("刷新完成 · 成功 1 · 失败 0", { exact: true }).waitFor();
  doc = await read(base + "dashboard");
  assert.equal(doc.content.cards[0].confirmedVersion, 2);
  assert.equal((await read(base + "dashboards/" + second.id)).revision, 1);
  console.log(
    "通过：多看板独立保存；映射口径变化暂停刷新并保留上次数据；单卡确认后恢复执行",
  );
  await page.reload();
  await login();
  await selectGraph(page, graph);
  await closeWorkspace(page);
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await page.getByLabel("选择看板", { exact: true }).selectOption(second.id);
  // 选择项已切换时文档仍在读取，等命名看板的实际标题加载完成。
  await page.waitForFunction(
    () => document.querySelector(".board-title input")?.value === "第二看板",
  );
  assert.equal(
    await page.getByLabel("看板名称", { exact: true }).inputValue(),
    "第二看板",
  );
  await page.getByLabel("选择看板", { exact: true }).selectOption("default");
  await cardTools(card);
  await card.getByText(/固定查询 revision 2/).waitFor();
  assert.deepEqual(errors, []);
  console.log(
    "多看板与绑定卡片浏览器验收通过，页面重开可回读；无未处理页面异常",
  );
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
