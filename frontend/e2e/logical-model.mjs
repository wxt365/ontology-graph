import { modelTool, closeWorkspace, editBoard } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import { confirmPublication } from "./publication-review-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立modern测试服务");
const graph = "logical-" + Date.now().toString(36),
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
const editor = () => page.getByLabel("独立逻辑模型编辑器", { exact: true });
async function read(path) {
  const r = await page.request.get(origin + path, { headers });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function draft() {
  return read(`/workbench/api/graphs/${graph}/draft`);
}
async function save() {
  const response = page.waitForResponse(
    (r) =>
      r.url() === origin + `/workbench/api/graphs/${graph}/draft` &&
      r.request().method() === "PUT",
  );
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  const result = await response;
  assert.equal(result.status(), 200, await result.text());
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  return result.json();
}
async function publish(version) {
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: `映射已发布 · version ${version}` })
    .waitFor();
}
async function choose(id) {
  await editor()
    .locator(".model-list .model-item")
    .filter({ hasText: id.slice(0, 8) })
    .click();
}
try {
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await page.getByLabel("新图名称").fill(graph);
  await page.getByRole("button", { name: "创建图空间", exact: true }).click();
  await modelTool(page, "更多操作");
  await page
    .getByRole("button", { name: "启用独立逻辑模型", exact: true })
    .click();
  await closeWorkspace(page);
  await editor().waitFor();
  await editor()
    .getByRole("button", { name: "添加未命名元素", exact: true })
    .click();
  await editor()
    .getByRole("button", { name: "添加未命名属性", exact: true })
    .click();
  let saved = await save();
  const vertex = Object.keys(saved.content.logical.vertices)[0],
    property = Object.keys(
      saved.content.logical.vertices[vertex].properties,
    )[0];
  assert.equal(Object.keys(saved.content.schema.vertices).length, 0);
  await modelTool(page, "检查与预览");
  await page.getByRole("button", { name: "校验草稿", exact: true }).click();
  await page
    .getByLabel("草稿校验报告")
    .getByText(/草稿校验未通过/)
    .waitFor();
  assert.ok(
    (await draft()).content.logical.vertices[vertex].properties[property],
  );
  console.log(
    "通过：无技术名称和未映射属性可保存并回读，校验按逻辑UUID报告问题，不生成占位查询标签",
  );
  await closeWorkspace(page);
  await editor().getByLabel("逻辑技术名称", { exact: true }).fill("Person");
  await editor().getByLabel("逻辑显示名称", { exact: true }).fill("人员");
  await editor()
    .getByLabel("逻辑Doris表或视图", { exact: true })
    .fill("people");
  await editor()
    .getByLabel("逻辑身份键列（按顺序逗号分隔）", { exact: true })
    .fill("person_id");
  await editor()
    .getByLabel(`逻辑属性 ${property} 技术名称`, { exact: true })
    .fill("name");
  await editor()
    .getByLabel(`逻辑属性 ${property} 源列`, { exact: true })
    .fill("full_name");
  await editor()
    .getByLabel(`逻辑属性 ${property} 期望类型`, { exact: true })
    .selectOption("enum");
  await editor()
    .getByLabel(`逻辑属性 ${property} 枚举成员`, { exact: true })
    .fill("marko\njosh");
  await editor()
    .getByLabel(`逻辑属性 ${property} 说明`, { exact: true })
    .fill("人员姓名声明");
  await editor()
    .getByLabel(`逻辑属性 ${property} 显示名称`, { exact: true })
    .fill("姓名");
  await editor()
    .getByLabel(`逻辑属性 ${property} 单位`, { exact: true })
    .fill("人");
  await editor()
    .getByRole("button", { name: "添加候选业务键", exact: true })
    .click();
  const key = (
    await editor().getByLabel("所选候选业务键").locator("option").all()
  ).length;
  assert.equal(key, 2);
  const candidate = await editor()
    .getByLabel("所选候选业务键")
    .locator("option")
    .last()
    .getAttribute("value");
  await editor()
    .getByLabel(`候选键 ${candidate} 名称`, { exact: true })
    .fill("人员编号");
  await editor()
    .getByLabel(`候选键 ${candidate} 列`, { exact: true })
    .fill("person_id");
  await editor().getByLabel("所选候选业务键").selectOption(candidate);
  await editor().getByRole("button", { name: "布局", exact: true }).click();
  saved = await save();
  assert.ok(saved.content.logical.vertices[vertex].properties[property]);
  const originalPosition = {
    x: saved.content.logical.vertices[vertex].details.x,
    y: saved.content.logical.vertices[vertex].details.y,
  };
  assert.equal(typeof originalPosition.x, "number");
  assert.equal(typeof originalPosition.y, "number");
  assert.equal(
    saved.content.editor.vertices.Person.properties.name.displayName,
    "姓名",
  );
  assert.equal(saved.content.logical.vertices[vertex].selectedKey, candidate);
  await publish(1);
  const query = await page.request.post(origin + `/graphs/${graph}/query`, {
    headers,
    data: { cypher: "MATCH (n:Person) RETURN count(n)" },
  });
  assert.equal(query.status(), 200, await query.text());
  assert.equal(
    (await query.json()).rows[0][0],
    4,
    "枚举声明不应过滤未声明姓名",
  );
  console.log(
    "通过：补齐绑定、属性说明/单位/枚举和候选键后发布；数据仍按实际Doris内容查询，未将声明冒充数据约束",
  );
  await editor()
    .getByRole("button", { name: "添加未命名元素", exact: true })
    .click();
  await editor().getByLabel("逻辑技术名称", { exact: true }).fill("Staff");
  await editor()
    .getByLabel("逻辑Doris表或视图", { exact: true })
    .fill("people");
  await editor()
    .getByLabel("逻辑身份键列（按顺序逗号分隔）", { exact: true })
    .fill("person_id");
  await editor().getByLabel("逻辑继承说明父元素").selectOption(vertex);
  await editor().getByLabel("逻辑共享身份主元素").selectOption(vertex);
  saved = await save();
  const staff = Object.keys(saved.content.logical.vertices).find(
    (id) => id !== vertex,
  );
  assert.equal(saved.content.logical.vertices[staff].inherits, vertex);
  await editor().getByLabel("逻辑元素种类").selectOption("edges");
  await editor()
    .getByRole("button", { name: "添加未命名元素", exact: true })
    .click();
  await editor().getByLabel("逻辑技术名称", { exact: true }).fill("R");
  await editor().getByLabel("逻辑Doris表或视图", { exact: true }).fill("knows");
  await editor()
    .getByLabel("逻辑身份键列（按顺序逗号分隔）", { exact: true })
    .fill("edge_id");
  await editor().getByLabel("逻辑源顶点").selectOption(vertex);
  await editor().getByLabel("逻辑目标顶点").selectOption(staff);
  await editor().getByLabel("逻辑源端点键列").fill("source_id");
  await editor().getByLabel("逻辑目标端点键列").fill("target_id");
  saved = await save();
  const relation = Object.keys(saved.content.logical.edges)[0];
  await choose(vertex);
  await editor().getByLabel("逻辑技术名称", { exact: true }).fill("Human");
  await editor()
    .getByLabel(`逻辑属性 ${property} 技术名称`, { exact: true })
    .fill("fullName");
  await page.getByRole("button", { name: "撤销", exact: true }).click();
  assert.equal(
    await editor()
      .getByLabel(`逻辑属性 ${property} 技术名称`, { exact: true })
      .inputValue(),
    "name",
  );
  await page.getByRole("button", { name: "重做", exact: true }).click();
  saved = await save();
  assert.equal(saved.content.logical.edges[relation].from, vertex);
  assert.equal(saved.content.schema.edges.R.from, "Human");
  assert.deepEqual(
    {
      x: saved.content.logical.vertices[vertex].details.x,
      y: saved.content.logical.vertices[vertex].details.y,
    },
    originalPosition,
  );
  assert.equal(saved.content.schema.identityLabels.Staff, "Human");
  assert.equal(saved.content.logical.vertices[staff].inherits, vertex);
  assert.equal(
    saved.content.schema.vertices.Human.properties.fullName,
    "full_name",
  );
  await publish(2);
  console.log(
    "通过：改名和撤销/重做保留元素/属性UUID，关系/继承/共享身份引用不丢失，发布差异显示稳定逻辑标识",
  );
  const history = page.locator(".publication-history");
  if (!(await history.evaluate((element) => element.open)))
    await modelTool(page, "版本历史");
  await history
    .getByRole("button", { name: "读取映射历史", exact: true })
    .click();
  await history.getByRole("button", { name: /^version 1/ }).click();
  await history
    .getByRole("button", { name: "恢复为编辑草稿", exact: true })
    .click();
  await page
    .getByRole("status")
    .filter({ hasText: "已恢复 version 1" })
    .waitFor();
  await choose(vertex);
  assert.equal(
    await editor().getByLabel("逻辑技术名称", { exact: true }).inputValue(),
    "Person",
  );
  assert.equal(
    await editor()
      .getByLabel(`逻辑属性 ${property} 技术名称`, { exact: true })
      .inputValue(),
    "name",
  );
  saved = await save();
  assert.equal(saved.content.baseVersion, 2);
  assert.equal(Object.keys(saved.content.logical.vertices).length, 1);
  assert.ok(saved.content.logical.vertices[vertex].candidateKeys[candidate]);
  await page.reload();
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await editor().waitFor();
  await choose(vertex);
  assert.equal(
    await editor()
      .getByLabel(`逻辑属性 ${property} 说明`, { exact: true })
      .inputValue(),
    "人员姓名声明",
  );
  assert.equal(
    await editor()
      .getByLabel(`逻辑属性 ${property} 显示名称`, { exact: true })
      .inputValue(),
    "姓名",
  );
  console.log(
    "通过：历史恢复与页面重开保留原逻辑UUID、候选键、枚举和属性说明；恢复使用当前发布版本为新基准",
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
