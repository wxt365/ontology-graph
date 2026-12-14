import { selectGraph } from "./graph-picker-helper.mjs";
import fs from "node:fs";
import assert from "node:assert/strict";
import { confirmPublication } from "./publication-review-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立测试服务及HTTP账号");
const graph = "review-" + Date.now().toString(36),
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
try {
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=0`, schema);
  const content = {
    name: "受影响人员查询",
    description: "测试",
    cypher: "MATCH (n:person) RETURN n.name",
    parameters: {},
  };
  await put(base + "queries/" + q, {
    expectedRevision: 0,
    mappingVersion: 1,
    content,
  });
  await put(base + "dashboard", {
    expectedRevision: 0,
    content: {
      title: "受影响看板",
      cards: [
        {
          id: "affected",
          title: "人员卡片",
          graph,
          cypher: null,
          queryId: q,
          queryRevision: 1,
          parameters: "{}",
          view: "table",
          span: 6,
          height: 320,
        },
      ],
    },
  });
  await put(base + "draft", {
    expectedRevision: 0,
    content: { baseVersion: 1, schema, editor: { vertices: {}, edges: {} } },
  });
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  const value = JSON.parse(await page.getByLabel("草稿 JSON").inputValue());
  value.schema.vertices.person.table = "people_mirror";
  await page.getByLabel("草稿 JSON").fill(JSON.stringify(value));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  const review = page.getByRole("region", { name: "发布差异与资产影响确认" });
  await review.waitFor();
  await review
    .getByText("schema.vertices.person.table", { exact: false })
    .first()
    .waitFor();
  await review.getByText("受影响人员查询", { exact: false }).waitFor();
  await review.getByText("人员卡片", { exact: false }).waitFor();
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 1);
  assert.equal(
    await review
      .getByRole("button", { name: "确认发布此修订", exact: true })
      .isDisabled(),
    true,
  );
  await put(base + "queries/" + q, {
    expectedRevision: 1,
    mappingVersion: 1,
    content: { ...content, name: "报告后新增修订" },
  });
  await confirmPublication(page);
  await page
    .getByRole("alert")
    .filter({ hasText: "查询资产或看板已变化" })
    .waitFor();
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 1);
  await page
    .locator(".publication-recovery")
    .getByRole("button", { name: "按原标识重试", exact: true })
    .click();
  await review.getByText("报告后新增修订", { exact: false }).waitFor();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: "映射已发布 · version 2" })
    .waitFor();
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 2);
  console.log(
    "通过：发布前显示表列/查询/卡片影响；风险须确认；报告后资产变化拒绝提交；按原冻结修订重读完整报告后发布",
  );
  assert.deepEqual(errors, []);
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
