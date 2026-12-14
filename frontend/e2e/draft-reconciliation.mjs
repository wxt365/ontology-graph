import { modelTool, closeWorkspace, editBoard } from "./workspace-helper.mjs";
import { selectGraph } from "./graph-picker-helper.mjs";
import assert from "node:assert/strict";
import { emptyLogicalElement } from "../src/model/logical.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要独立工作台验收服务");
const graph = "merge-" + Date.now().toString(36),
  target = graph + "-copy",
  existing = graph + "-existing";
const vertex = "00000000-0000-4000-8000-000000000001";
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
const path = (name) => `${origin}/workbench/api/graphs/${name}/draft`;
const editor = () => page.getByLabel("独立逻辑模型编辑器", { exact: true });
const panel = () => page.getByLabel("草稿冲突处理与副本", { exact: true });
async function read(name = graph) {
  const r = await page.request.get(path(name), { headers });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function write(name, revision, content) {
  const r = await page.request.put(path(name), {
    headers,
    data: { expectedRevision: revision, content },
  });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function external(change) {
  const doc = await read();
  change(doc.content.logical);
  return write(graph, doc.revision, {
    baseVersion: doc.content.baseVersion,
    logical: doc.content.logical,
  });
}
async function save(status = 200) {
  await closeWorkspace(page);
  const response = page.waitForResponse(
    (r) => r.url() === path(graph) && r.request().method() === "PUT",
  );
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  const r = await response;
  assert.equal(r.status(), status, await r.text());
  if (status === 200)
    await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  else
    await page
      .getByRole("alert")
      .filter({ hasText: "并发编辑与草稿副本" })
      .waitFor();
}
async function compare() {
  await modelTool(page, "冲突与副本");
  await panel()
    .getByRole("button", { name: "读取服务端草稿并对照", exact: true })
    .click();
  await panel().getByLabel("草稿三方差异").waitFor();
  assert.equal(
    await page
      .locator(".model-toolbar button")
      .filter({ hasText: "保存草稿" })
      .isEnabled(),
    false,
  );
}
try {
  const element = emptyLogicalElement();
  element.details.name = "Person";
  element.details.description = "共同基线";
  element.table = "people";
  element.idColumns = ["person_id"];
  await write(graph, 0, {
    baseVersion: 0,
    logical: { formatVersion: 1, vertices: { [vertex]: element }, edges: {} },
  });
  await page.goto(origin + "/workbench/");
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await editor().locator(".model-item").click();
  await editor().getByLabel("逻辑元素说明", { exact: true }).fill("本地说明");
  await external((m) => {
    m.vertices[vertex].details.displayName = "服务端名称";
  });
  await save(409);
  await modelTool(page, "冲突与副本");
  await compare();
  assert.ok(
    (await panel().getByLabel("草稿三方差异").innerText()).includes(
      "0 项冲突待选择",
    ),
  );
  await panel()
    .getByRole("button", { name: "应用合并候选", exact: true })
    .click();
  assert.equal(
    (await read()).content.logical.vertices[vertex].details.description,
    "共同基线",
    "应用候选不能隐式保存",
  );
  await editor().locator(".model-item").click();
  assert.equal(
    await editor().getByLabel("逻辑元素说明", { exact: true }).inputValue(),
    "本地说明",
  );
  assert.equal(
    await editor().getByLabel("逻辑显示名称", { exact: true }).inputValue(),
    "服务端名称",
  );
  await save();
  console.log(
    "通过：真实CAS冲突保留本地编辑，独立字段三方合并，应用候选不自动保存，显式保存同时保留两方修改",
  );

  await editor()
    .getByLabel("逻辑元素说明", { exact: true })
    .fill("本地冲突说明");
  await external((m) => {
    m.vertices[vertex].details.description = "服务端冲突说明";
  });
  await save(409);
  await compare();
  const conflictPath = `/logical/vertices/${vertex}/details/description`;
  const entry = panel()
    .getByLabel("草稿三方差异")
    .locator("details")
    .filter({ hasText: conflictPath });
  await entry.locator("summary").click();
  assert.equal(
    await panel()
      .getByRole("button", { name: "应用合并候选", exact: true })
      .isEnabled(),
    false,
  );
  await panel()
    .getByLabel(`冲突选择 ${conflictPath}`, { exact: true })
    .selectOption("local");
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
  await external((m) => {
    m.vertices[vertex].details.description = "对照后服务端再次修改";
  });
  await panel()
    .getByRole("button", { name: "应用合并候选", exact: true })
    .click();
  await save(409);
  assert.equal(
    (await read()).content.logical.vertices[vertex].details.description,
    "对照后服务端再次修改",
  );
  console.log(
    "通过：同字段冲突必须明确选择；对照后服务端再次更新，应用旧候选仍被CAS拒绝，未覆盖较新内容",
  );

  await write(existing, 0, (await read()).content);
  await modelTool(page, "冲突与副本");
  await panel().getByLabel("副本图标识").fill(existing);
  await panel()
    .getByRole("button", { name: "另存本地草稿副本", exact: true })
    .click();
  await panel()
    .getByRole("alert")
    .filter({ hasText: "未覆盖目标草稿" })
    .waitFor();
  assert.equal((await read(existing)).revision, 1);
  assert.equal(
    (await read(existing)).content.logical.vertices[vertex].details.description,
    "对照后服务端再次修改",
  );
  await panel().getByLabel("副本图标识").fill(target);
  let writes = 0;
  await page.route(path(target), async (route) => {
    if (route.request().method() !== "PUT") return route.continue();
    writes++;
    const r = await route.fetch();
    assert.equal(r.status(), 200);
    await route.abort("failed");
  });
  await panel()
    .getByRole("button", { name: "另存本地草稿副本", exact: true })
    .click();
  await panel()
    .getByRole("alert")
    .filter({ hasText: "副本结果未知" })
    .waitFor();
  assert.equal(
    await panel()
      .getByRole("button", { name: "另存本地草稿副本", exact: true })
      .isEnabled(),
    false,
  );
  await panel()
    .getByRole("button", { name: "核对副本保存状态", exact: true })
    .click();
  await panel()
    .getByRole("status")
    .filter({ hasText: "草稿可读取且与本次副本快照一致" })
    .waitFor();
  assert.equal(writes, 1);
  const copied = await read(target);
  assert.equal(copied.revision, 1);
  assert.equal(copied.content.baseVersion, 0);
  assert.equal(
    copied.content.logical.vertices[vertex].details.description,
    "本地冲突说明",
  );
  assert.equal(
    (await read()).content.logical.vertices[vertex].details.description,
    "对照后服务端再次修改",
  );
  assert.equal(
    (
      await page.request.get(`${origin}/graphs/${target}/schema`, { headers })
    ).status(),
    404,
  );
  console.log(
    "通过：另存不覆盖目标草稿，副本保留原UUID和本地未保存内容；响应丢失后只读核对、不重复写入，原图和发布映射保持原状态",
  );
  let release, notify;
  const held = new Promise((resolve) => {
    release = resolve;
  });
  const observed = new Promise((resolve) => {
    notify = resolve;
  });
  await page.route(path(graph), async (route) => {
    if (route.request().method() !== "GET") return route.continue();
    const response = await route.fetch();
    notify();
    await held;
    await route.fulfill({ response });
  });
  await panel()
    .getByRole("button", { name: "读取服务端草稿并对照", exact: true })
    .click();
  await observed;
  await closeWorkspace(page);
  await selectGraph(page, target);
  await editor().waitFor();
  const late = page.waitForResponse(
    (r) => r.url() === path(graph) && r.request().method() === "GET",
  );
  release();
  await late;
  assert.equal(
    await page
      .getByRole("combobox", { name: "当前图", exact: true })
      .innerText(),
    target,
  );
  assert.equal(await panel().getByLabel("草稿三方差异").count(), 0);
  await editor().locator(".model-item").click();
  assert.equal(
    await editor().getByLabel("逻辑元素说明", { exact: true }).inputValue(),
    "本地冲突说明",
  );
  console.log(
    "通过：读取对照在途时切换图，旧图迟到响应不追加到新图，也不改写新图内容",
  );
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
