import { modelTool, closeWorkspace, editBoard } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern工作台测试服务");
const graph = "comparison-" + Date.now().toString(36),
  base = `${origin}/workbench/api/graphs/${graph}/`;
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
async function publish(revision, content) {
  const saved = await call("PUT", base + "draft", {
    expectedRevision: revision,
    content,
  });
  const id = crypto.randomUUID();
  const intent = await call("POST", base + `publications/${id}/prepare`, {
    draftRevision: saved.revision,
  });
  const report = await call("POST", base + `publications/${id}/review`, {
    modelRevision: intent.modelRevision,
  });
  assert.equal(
    report.report.canCommit,
    true,
    JSON.stringify(report.report.validation),
  );
  await call("POST", base + `publications/${id}`, {
    modelRevision: intent.modelRevision,
    reviewDigest: report.digest,
    acknowledgeImpact: true,
  });
  return saved.revision;
}
const panel = () =>
  page.getByRole("region", { name: "历史版本差异", exact: true });
async function compare(from, to) {
  await panel()
    .getByLabel("历史对照基准版本", { exact: true })
    .fill(String(from));
  await panel()
    .getByLabel("历史对照目标版本", { exact: true })
    .fill(String(to));
  const response = page.waitForResponse(
    (r) =>
      r.url() ===
      base + `versions/comparison?fromVersion=${from}&toVersion=${to}`,
  );
  await panel()
    .getByRole("button", { name: "比较历史版本", exact: true })
    .click();
  assert.equal((await response).status(), 200);
  await panel()
    .getByText(new RegExp(`version ${from} → version ${to} · 共`))
    .waitFor();
}
try {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  await call(
    "PUT",
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    schema,
  );
  // 同一物理列的不同图属性用于生成超过一页的真实历史差异，不改源数据。
  for (let i = 0; i < 55; i++)
    schema.vertices.person.properties[`review${i}`] =
      schema.vertices.person.properties.name;
  const content = {
    baseVersion: 1,
    schema,
    editor: {
      vertices: {
        person: { displayName: "历史人员二", description: "第二版说明" },
      },
      edges: {},
    },
  };
  let revision = await publish(0, content);
  content.baseVersion = 2;
  content.editor.vertices.person.description = "第三版说明";
  revision = await publish(revision, content);
  content.baseVersion = 3;
  content.editor.vertices.person.description = "未发布的新草稿";
  await call("PUT", base + "draft", { expectedRevision: revision, content });
  const draft = await call("GET", base + "draft"),
    current = await call("GET", `${origin}/graphs/${graph}/schema`);
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  const history = page.locator(".publication-history");
  await modelTool(page, "版本历史");
  await history
    .getByRole("button", { name: "读取映射历史", exact: true })
    .click();
  await history.getByRole("button", { name: "version 1", exact: true }).click();
  await panel().getByLabel("历史对照目标版本", { exact: true }).waitFor();
  assert.equal(
    await panel().getByLabel("历史对照目标版本", { exact: true }).inputValue(),
    "3",
  );
  await compare(1, 3);
  assert.ok((await panel().innerText()).includes("仅Schema，未记录模型说明"));
  assert.ok(!(await panel().innerText()).includes("未发布的新草稿"));
  assert.equal(await panel().locator("tbody tr").count(), 50);
  await panel()
    .getByRole("button", { name: "下一页差异", exact: true })
    .click();
  await panel()
    .getByText(/第 2 \/ 2 页/)
    .waitFor();
  assert.ok((await panel().locator("tbody tr").count()) > 0);
  console.log(
    "通过：历史Schema-only版本与完整模型只读比较，明确缺失说明，真实差异按50项分页，不混入最新草稿",
  );
  await compare(2, 3);
  const rows = await panel().locator("tbody").innerText();
  assert.ok(rows.includes("第二版说明") && rows.includes("第三版说明"));
  await compare(3, 2);
  const row = panel()
    .getByRole("row")
    .filter({ hasText: "editor.vertices.person.description" });
  assert.ok(
    (await row.locator("td").nth(2).innerText()).includes("第三版说明"),
  );
  assert.ok(
    (await row.locator("td").nth(3).innerText()).includes("第二版说明"),
  );
  await compare(3, 3);
  await panel()
    .getByText("两个版本的映射和模型声明无差异。", { exact: true })
    .waitFor();
  const endpoint = base + "versions/comparison?fromVersion=3&toVersion=3";
  await page.route(endpoint, (route) =>
    route.fulfill({
      status: 500,
      contentType: "application/json",
      body: JSON.stringify({
        code: "IO_ERROR",
        message: "测试模拟历史暂不可读",
      }),
    }),
  );
  await panel()
    .getByRole("button", { name: "比较历史版本", exact: true })
    .click();
  await panel()
    .getByRole("alert")
    .filter({ hasText: "上次对照仍保留，仅作参考" })
    .waitFor();
  await panel()
    .getByText("两个版本的映射和模型声明无差异。", { exact: true })
    .waitFor();
  await page.unroute(endpoint);
  console.log(
    "通过：反向比较保留基准/目标语义，同版无差异；读取失败保留旧报告并明确标识",
  );
  let release, notify;
  const held = new Promise((r) => {
      release = r;
    }),
    observed = new Promise((r) => {
      notify = r;
    });
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    notify();
    await held;
    await route.fulfill({ response });
  });
  await panel()
    .getByRole("button", { name: "比较历史版本", exact: true })
    .click();
  await observed;
  await history.getByRole("button", { name: "version 2", exact: true }).click();
  await history
    .getByRole("heading", { name: "version 2 模型", exact: true })
    .waitFor();
  const late = page.waitForResponse((r) => r.url() === endpoint);
  release();
  await late;
  assert.equal(
    await panel().getByLabel("历史对照基准版本", { exact: true }).inputValue(),
    "2",
  );
  assert.equal(
    await panel()
      .getByText(/version 3 → version 3/)
      .count(),
    0,
  );
  await compare(2, 3);
  assert.deepEqual(await call("GET", base + "draft"), draft);
  assert.deepEqual(
    await call("GET", `${origin}/graphs/${graph}/schema`),
    current,
  );
  assert.deepEqual(errors, []);
  console.log(
    "通过：选择另一历史模型后隔离旧比较迟到响应；草稿与当前版本均未改变，无未处理页面异常",
  );
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
