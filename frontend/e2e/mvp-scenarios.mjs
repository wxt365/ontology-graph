import { readCypher } from "./cypher-editor-helper.mjs";
import {
  openLibrary,
  closeWorkspace,
  editBoard,
  cardTools,
  queryParameters,
} from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要已加载workbench-mvp夹具的独立服务");
const graph = "mvp-staff-" + Date.now().toString(36),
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
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
async function call(method, url, data) {
  const response = await page.request.fetch(url, {
    method,
    headers,
    ...(data === undefined ? {} : { data }),
  });
  assert.equal(response.status(), 200, await response.text());
  return response.json();
}
try {
  const published = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    {
      headers,
      data: JSON.parse(
        fs.readFileSync(
          new URL("../../examples/workbench-mvp/people.json", import.meta.url),
          "utf8",
        ),
      ),
    },
  );
  assert.equal(published.status(), 200, await published.text());
  const sales = "mvp-sales-" + Date.now().toString(36),
    root = `${origin}/workbench/api/graphs/${sales}/`,
    queryId = crypto.randomUUID();
  const saleSchema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/workbench-mvp/sales.json", import.meta.url),
      "utf8",
    ),
  );
  await call(
    "PUT",
    `${origin}/graphs/${sales}/schema?expectedVersion=0`,
    saleSchema,
  );
  await call("PUT", root + "queries/" + queryId, {
    expectedRevision: 0,
    mappingVersion: 1,
    content: {
      name: "销售额",
      description: "同类型金额列的口径变更",
      cypher: "MATCH (s:Sale) RETURN sum(s.amount)",
      parameters: {},
    },
  });
  await call("PUT", root + "dashboard", {
    expectedRevision: 0,
    content: {
      title: "销售概览",
      cards: [
        {
          id: "sales",
          title: "含税销售额",
          graph: sales,
          cypher: null,
          parameters: "{}",
          view: "text",
          span: 6,
          height: 160,
          queryId,
          queryRevision: 1,
        },
      ],
    },
  });
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await closeWorkspace(page);
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await editBoard(page);
  await page.getByRole("button", { name: "生成默认概览", exact: true }).click();
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 1", { exact: true }).waitFor();
  await page.locator(".overview-definition > summary").click();
  assert.ok(
    (
      await page.getByLabel("默认概览统计口径", { exact: true }).innerText()
    ).includes("标签分项可能重叠"),
  );
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await page.getByText("刷新完成 · 成功 4 · 失败 0", { exact: true }).waitFor();
  const card = (title) =>
    page
      .locator(".dashboard-card")
      .filter({ has: page.getByRole("heading", { name: title, exact: true }) });
  for (const [title, value] of [
    ["顶点总数", "100"],
    ["边总数", "0"],
    ["Person", "100"],
    ["Employee", "20"],
  ])
    await card(title)
      .locator(".card-result")
      .getByText(value, { exact: true })
      .waitFor();
  console.log(
    "通过：默认概览真实Doris返回总点100、Person100、Employee20、边0，页面明确分项可重叠",
  );
  let release, notify;
  const held = new Promise((r) => {
      release = r;
    }),
    observed = new Promise((r) => {
      notify = r;
    });
  const endpoint = `${origin}/graphs/${graph}/query`;
  await page.route(endpoint, async (route) => {
    const cypher = route.request().postDataJSON().cypher;
    if (cypher === "MATCH (n) RETURN count(DISTINCT n)") {
      const response = await route.fetch();
      assert.equal(response.status(), 200);
      notify();
      await held;
      await route.fulfill({ response });
    } else {
      await held;
      await route.continue();
    }
  });
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await observed;
  await call(
    "PUT",
    `${origin}/graphs/${graph}/schema?expectedVersion=1`,
    JSON.parse(
      fs.readFileSync(
        new URL("../../examples/workbench-mvp/people.json", import.meta.url),
        "utf8",
      ),
    ),
  );
  release();
  await page.getByText("刷新完成 · 成功 4 · 失败 0", { exact: true }).waitFor();
  await page.getByText(/本次结果使用了不同映射版本（.*）/).waitFor();
  await card("顶点总数")
    .getByText(/version 1 ·/)
    .first()
    .waitFor();
  await card("边总数")
    .getByText(/version 2 ·/)
    .first()
    .waitFor();
  await page.unroute(endpoint);
  console.log(
    "通过：整板刷新期间发布新映射，各卡片显示真实版本，整板明确提示混合版本",
  );
  await card("顶点总数")
    .getByRole("button", { name: "编辑", exact: true })
    .click();
  await card("顶点总数")
    .getByRole("button", { name: "在查询页打开", exact: true })
    .click();
  assert.equal(await readCypher(page), "MATCH (n) RETURN count(DISTINCT n)");
  await page.getByRole("button", { name: "执行查询", exact: true }).click();
  await page
    .getByLabel("服务端执行状态", { exact: true })
    .first()
    .getByRole("status")
    .filter({ hasText: "服务端已成功结束" })
    .waitFor();
  await page
    .locator(".results")
    .getByText("100", { exact: true })
    .first()
    .waitFor();
  const saved = await page.request.get(
    `${origin}/workbench/api/graphs/${graph}/dashboard`,
    { headers },
  );
  assert.equal(saved.status(), 200);
  const board = await saved.json();
  assert.equal(
    board.content.cards.find((c) => c.title === "Employee").cypher,
    "MATCH (n:Employee) RETURN count(DISTINCT n)",
  );
  assert.deepEqual(errors, []);
  console.log(
    "通过：从卡片打开同口径Cypher再执行仍为100，保存的标签查询使用唯一成员统计，无未处理页面异常",
  );
  await selectGraph(page, sales);
  await closeWorkspace(page);
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  const saleCard = () =>
    page.locator(".dashboard-card").filter({
      has: page.getByRole("heading", { name: /^(含税|不含税)销售额$/ }),
    });
  await saleCard()
    .locator(".scalar")
    .getByText(/^360(?:\.0+)?$/)
    .waitFor();
  saleSchema.vertices.Sale.properties.amount = "net_amount";
  await call(
    "PUT",
    `${origin}/graphs/${sales}/schema?expectedVersion=1`,
    saleSchema,
  );
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await saleCard()
    .getByText(/待确认口径，已暂停刷新/)
    .waitFor();
  await saleCard()
    .locator(".scalar")
    .getByText(/^360(?:\.0+)?$/)
    .waitFor();
  await saleCard()
    .getByText(/version 1 ·/)
    .first()
    .waitFor();
  await editBoard(page);
  await saleCard().getByRole("button", { name: "编辑", exact: true }).click();
  await saleCard()
    .getByRole("button", { name: "在查询页打开", exact: true })
    .click();
  const library = page.getByRole("region", {
    name: "保存查询资产",
    exact: true,
  });
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("button", { name: "已核对口径，按当前映射试跑", exact: true })
    .click();
  await page
    .locator(".results td")
    .getByText(/^300(?:\.0+)?$/)
    .first()
    .waitFor();
  const unchanged = await call("GET", root + "dashboard");
  assert.equal(unchanged.revision, 1);
  assert.ok(unchanged.content.cards[0].confirmedVersion == null);
  await closeWorkspace(page);
  await page.getByRole("button", { name: "数据看板", exact: true }).click();
  // 修改指标名称与确认口径均须用户明确操作，试跑不能顺带改变卡片。
  await saleCard().getByLabel("卡片标题", { exact: true }).fill("不含税销售额");
  await page.getByRole("button", { name: "保存布局", exact: true }).click();
  await page.getByText("已保存 · revision 2", { exact: true }).waitFor();
  await editBoard(page);
  await saleCard().getByRole("button", { name: "编辑", exact: true }).click();
  await cardTools(saleCard());
  await saleCard().locator(".bound-card-panel > summary").click();
  await saleCard()
    .getByRole("button", { name: "检查绑定与更新", exact: true })
    .click();
  const confirmation = page.waitForResponse(
    (r) =>
      r.url() === root + "dashboards/default/cards/sales/confirm" &&
      r.request().method() === "POST",
  );
  await saleCard()
    .getByRole("button", { name: "已核对本卡片口径并确认", exact: true })
    .click();
  assert.equal((await confirmation).status(), 200);
  await page.getByRole("button", { name: "刷新看板", exact: true }).click();
  await saleCard()
    .locator(".scalar")
    .getByText(/^300(?:\.0+)?$/)
    .waitFor();
  const confirmed = await call("GET", root + "dashboard");
  assert.equal(confirmed.content.cards[0].confirmedVersion, 2);
  assert.equal(confirmed.content.cards[0].title, "不含税销售额");
  assert.deepEqual(errors, []);
  console.log(
    "通过：含税360改绑为同类型不含税列后暂停刷新并保留旧版本值，显式试跑300不改卡片，校正标题并单卡确认后恢复刷新300",
  );
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
