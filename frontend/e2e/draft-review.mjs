import { modelTool, closeWorkspace, editBoard } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import { confirmPublication } from "./publication-review-helper.mjs";
import fs from "node:fs";
import assert from "node:assert/strict";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  username = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(
  origin && username && password,
  "需要 WORKBENCH_E2E_URL/USER/PASSWORD",
);
const graph = "draft-" + Date.now().toString(36),
  base = `${origin}/workbench/api/graphs/${graph}/`,
  headers = {
    Authorization:
      "Basic " + Buffer.from(`${username}:${password}`).toString("base64"),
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
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await page.getByLabel("当前图").waitFor();
}
async function read(path, status = 200) {
  const response = await page.request.get(path, { headers });
  assert.equal(response.status(), status, await response.text());
  return response.json();
}
async function edit(change) {
  await closeWorkspace(page);
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  const field = page.getByLabel("草稿 JSON");
  const value = JSON.parse(await field.inputValue());
  change(value);
  await field.fill(JSON.stringify(value, null, 2));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
  await modelTool(page, "检查与预览");
}
try {
  await page.goto(origin + "/workbench/");
  await login();
  await page.getByLabel("新图名称").fill(graph);
  await page.getByRole("button", { name: "创建图空间", exact: true }).click();
  const schema = JSON.parse(
    fs.readFileSync(
      new URL("../../examples/modern/schema.json", import.meta.url),
      "utf8",
    ),
  );
  await edit((value) => {
    value.schema = schema;
    value.editor = {
      vertices: {
        person: {
          displayName: "人员",
          properties: { age: { type: "integer" }, name: { type: "string" } },
        },
      },
      edges: {},
    };
  });
  const review = page.locator(".draft-review");
  await modelTool(page, "检查与预览");
  await review.getByRole("button", { name: "校验草稿", exact: true }).click();
  await review.getByText(/草稿校验通过/).waitFor();
  const first = await read(base + "draft");
  const firstReports = await read(
    base + `draft/review?draftRevision=${first.revision}`,
  );
  assert.ok(firstReports.validation.report.valid);
  assert.equal(
    (await read(`${origin}/graphs/${graph}/schema`, 404)).code,
    "GRAPH_NOT_FOUND",
  );
  await review.getByLabel("样例标签").selectOption("person");
  await review.getByLabel("样例上限").fill("1");
  await review.getByRole("button", { name: "预览样例", exact: true }).click();
  await review.getByText(/1 条样例.*样例已截断/).waitFor();
  await review.getByRole("button", { name: "映射来源", exact: true }).click();
  await review
    .locator(".draft-sample pre")
    .filter({ hasText: "people" })
    .waitFor();
  await review.getByLabel("样例对象").selectOption("EDGE");
  await review.getByLabel("样例标签").selectOption("created");
  await review.getByRole("button", { name: "预览样例", exact: true }).click();
  await review.getByText(/边及端点 created/).waitFor();
  await review.getByRole("button", { name: "样例实例图", exact: true }).click();
  await review.getByText("画布 2 个点", { exact: false }).waitFor();
  console.log(
    "通过：未发布模型的完整校验、顶点/边样例、真实端点方向、上限与映射来源",
  );
  await review
    .getByRole("button", { name: "检查草稿数据质量", exact: true })
    .click();
  await review.getByText(/所选质量规则通过/).waitFor();
  const stored = await read(
    base + `draft/review?draftRevision=${first.revision}`,
  );
  assert.ok(stored.quality.report.complete && stored.quality.report.valid);
  assert.equal(stored.validation.modelRevision, stored.quality.modelRevision);
  await page.reload();
  await login();
  await selectGraph(page, graph);
  await modelTool(page, "检查与预览");
  await review
    .getByRole("button", { name: "读取已保存报告", exact: true })
    .click();
  await review.getByText(/所选质量规则通过/).waitFor();
  await review.getByText(/草稿校验通过/).waitFor();
  console.log("通过：检查报告按冻结修订保存，页面重开回读相同范围与结论");
  await edit((value) => {
    value.schema.vertices.Unmapped = { table: "", id: "", properties: {} };
  });
  await review
    .getByText("当前编辑已变化，此结果仅供对照", { exact: false })
    .first()
    .waitFor();
  await review.getByRole("button", { name: "校验草稿", exact: true }).click();
  await review.getByText(/草稿校验未通过/).waitFor();
  await review.getByLabel("样例对象").selectOption("VERTEX");
  await review.getByLabel("样例标签").selectOption("person");
  // 刷新后样例选项回到默认值，检查当前明确设置的上限。
  await review.getByLabel("样例上限").fill("1");
  await review.getByRole("button", { name: "预览样例", exact: true }).click();
  await review.getByText(/顶点 person.*1 条样例/).waitFor();
  await review
    .getByLabel("质量检查范围与预算 JSON")
    .fill('{"vertices":["person"],"edges":[],"checks":["NULL_ID"]}');
  await review
    .getByRole("button", { name: "检查草稿数据质量", exact: true })
    .click();
  await review.getByText(/所选质量规则通过/).waitFor();
  console.log(
    "通过：未完成映射不阻止已映射部分的样例和指定范围质量检查，旧报告明确标记为对照",
  );
  await edit((value) => {
    delete value.schema.vertices.Unmapped;
    value.editor.vertices.person.properties.age.type = "string";
  });
  await review.getByRole("button", { name: "校验草稿", exact: true }).click();
  await review.getByText(/age 期望 string/).waitFor();
  await closeWorkspace(page);
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page.getByRole("alert").filter({ hasText: "期望 string" }).waitFor();
  await read(`${origin}/graphs/${graph}/schema`, 404);
  await edit((value) => {
    value.editor.vertices.person.properties.age.type = "integer";
    value.schema.vertices.software.id = "lang";
  });
  await review
    .getByLabel("质量检查范围与预算 JSON")
    .fill('{"vertices":["software"],"edges":[],"checks":["DUPLICATE_ID"]}');
  await review
    .getByRole("button", { name: "检查草稿数据质量", exact: true })
    .click();
  await review.getByText(/发现数据质量问题/).waitFor();
  await review.getByText("FAILED", { exact: true }).waitFor();
  console.log("通过：类型冲突阻止发布；重复身份键由 Doris 真实计数诊断");
  await edit((value) => {
    value.schema.vertices.software.id = "software_id";
  });
  await review.getByRole("button", { name: "校验草稿", exact: true }).click();
  await review.getByText(/草稿校验通过/).waitFor();
  const validated = await read(base + "draft");
  const reports = await read(
    base + `draft/review?draftRevision=${validated.revision}`,
  );
  await closeWorkspace(page);
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: "映射已发布 · version 1" })
    .waitFor();
  const published = await read(base + "versions/1/model");
  assert.equal(published.modelRevision, reports.modelRevision);
  const original = await read(
    base + "models/" + published.modelRevision + "/review",
  );
  assert.ok(original.validation.report.valid);
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 1);
  console.log(
    "通过：发布沿用已校验的完整模型修订并保留检查来源，查询映射只在明确发布后生成",
  );
  assert.deepEqual(errors, []);
  console.log("草稿检查与预览浏览器验收通过，无未处理页面异常");
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
