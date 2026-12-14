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
const graph = "publication-" + Date.now().toString(36),
  base = `${origin}/workbench/api/graphs/${graph}/`;
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1080 } }),
  errors = [];
await page.addInitScript(() =>
  Object.defineProperty(globalThis.crypto, "randomUUID", {
    value: undefined,
    configurable: true,
  }),
);
page.on("pageerror", (e) => errors.push(e.message));
page.on("dialog", (d) => d.accept());
const headers = {
  Authorization:
    "Basic " + Buffer.from(`${username}:${password}`).toString("base64"),
};
async function read(path) {
  const response = await page.request.get(path, { headers });
  assert.equal(response.status(), 200, await response.text());
  return response.json();
}
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(username);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await page.getByLabel("当前图", { exact: true }).waitFor();
}
async function editModel(change) {
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  const field = page.getByLabel("草稿 JSON");
  const value = JSON.parse(await field.inputValue());
  change(value);
  await field.fill(JSON.stringify(value, null, 2));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
}
async function published(version) {
  await page
    .getByRole("status")
    .filter({ hasText: `映射已发布 · version ${version}` })
    .waitFor();
  assert.equal(
    (await read(`${origin}/graphs/${graph}/schema`)).version,
    version,
  );
}
async function history() {
  const details = page.locator(".publication-history");
  if (!(await details.evaluate((e) => e.open)))
    await modelTool(page, "版本历史");
  return details;
}
try {
  await page.goto(origin + "/workbench/");
  await login();
  await page.getByLabel("新图名称").fill(graph);
  await page.getByRole("button", { name: "创建图空间", exact: true }).click();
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
          displayName: "人员一",
          description: "首版模型",
          color: "#126e65",
          x: 160,
          y: 180,
        },
      },
      edges: {},
    },
  };
  await page.getByRole("button", { name: "完整 JSON", exact: true }).click();
  await page.getByLabel("草稿 JSON").fill(JSON.stringify(draft));
  await page.getByRole("button", { name: "应用 JSON", exact: true }).click();
  await page.getByRole("button", { name: "布局", exact: true }).click();
  await page.getByRole("button", { name: "保存草稿", exact: true }).click();
  await page.getByRole("status").filter({ hasText: "草稿已保存" }).waitFor();
  let lost = false,
    firstId = "";
  const lostAck = async (route) => {
    const url = route.request().url();
    if (
      !lost &&
      route.request().method() === "POST" &&
      /\/publications\/[a-f0-9-]{36}$/.test(url)
    ) {
      firstId = url.split("/").at(-1);
      const response = await route.fetch();
      assert.equal(response.status(), 200);
      lost = true;
      // 服务端已提交，浏览器收不到成功响应；不能用超时后另发新标识来“恢复”。
      await route.abort("connectionreset");
    } else await route.continue();
  };
  await page.route("**/workbench/api/graphs/*/publications/*", lostAck);
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await page.getByRole("alert").filter({ hasText: "本地编辑已保留" }).waitFor();
  assert.ok(lost && firstId);
  assert.equal(
    (await read(base + "publications/" + firstId)).status,
    "COMMITTED",
  );
  await page
    .locator(".publication-recovery")
    .getByRole("button", { name: "按原标识重试", exact: true })
    .click();
  await published(1);
  await page.unroute("**/workbench/api/graphs/*/publications/*", lostAck);
  assert.equal((await read(base + "draft")).content.baseVersion, 1);
  console.log(
    "通过：提交响应丢失后按原标识重试，只产生 version 1，并同步草稿基准",
  );
  const positioned = await read(base + "versions/1/model");
  for (const label of ["person", "software"]) {
    assert.equal(typeof positioned.content.editor.vertices[label].x, "number");
    assert.equal(typeof positioned.content.editor.vertices[label].y, "number");
  }
  console.log("通过：模型布局操作批量保存所有节点坐标，冻结修订保留布局");
  await editModel((value) => {
    value.editor.vertices.person.displayName = "人员二";
    value.editor.vertices.person.description = "第二版模型";
    value.editor.vertices.person.color = "#526a9b";
  });
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await published(2);
  await page.reload();
  await login();
  await selectGraph(page, graph);
  const details = await history();
  const first = details.getByRole("row").filter({ hasText: firstId });
  await first
    .getByRole("button", { name: "按原标识重试", exact: true })
    .click();
  await page
    .getByRole("status")
    .filter({ hasText: "已确认原提交 version 1" })
    .waitFor();
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 2);
  assert.equal(
    (await read(base + "draft")).content.editor.vertices.person.displayName,
    "人员二",
  );
  console.log(
    "通过：页面重开后找回发布记录；当前版本前进后旧标识仍返回原版本，不覆盖较新草稿",
  );
  await history();
  await first.getByRole("button", { name: "查看模型", exact: true }).click();
  await details
    .getByRole("button", { name: "恢复为编辑草稿", exact: true })
    .click();
  await page
    .getByRole("status")
    .filter({ hasText: "尚未保存或发布" })
    .waitFor();
  assert.equal(
    (await read(base + "draft")).content.editor.vertices.person.displayName,
    "人员二",
  );
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await confirmPublication(page);
  await published(3);
  const restored = await read(base + "versions/3/model");
  assert.equal(restored.content.editor.vertices.person.displayName, "人员一");
  assert.equal(restored.content.editor.vertices.person.color, "#126e65");
  assert.equal(
    (await read(base + "versions/2/model")).content.editor.vertices.person
      .displayName,
    "人员二",
  );
  console.log(
    "通过：历史说明与布局恢复后重新发布为 version 3，旧版本模型保持不可变",
  );
  const records = await read(base + "publications");
  const third = records.items.find((value) => value.version === 3);
  assert.ok(third);
  let unavailable = false;
  const hideModel = async (route) => {
    unavailable = true;
    await route.fulfill({
      status: 500,
      contentType: "application/json",
      body: '{"code":"IO_ERROR","message":"测试模拟模型暂时不可读"}',
    });
  };
  await page.route(`**/models/${third.modelRevision}`, hideModel);
  await page
    .locator(".publication-recovery")
    .getByRole("button", { name: "查询原提交结果", exact: true })
    .click();
  await page.getByRole("alert").filter({ hasText: "模型记录待恢复" }).waitFor();
  assert.ok(unavailable);
  await page.unroute(`**/models/${third.modelRevision}`, hideModel);
  await page
    .locator(".publication-recovery")
    .getByRole("button", { name: "查询原提交结果", exact: true })
    .click();
  await page
    .getByRole("status")
    .filter({ hasText: "已确认原提交 version 3" })
    .waitFor();
  console.log("通过：已提交但模型暂不可读时显示部分成功，模型恢复后可再次确认");
  let preparedId = "";
  const losePrepare = async (route) => {
    preparedId = route.request().url().split("/").at(-2);
    const response = await route.fetch();
    assert.equal(response.status(), 200);
    await route.abort("connectionreset");
  };
  await page.route("**/publications/*/prepare", losePrepare);
  await page.getByRole("button", { name: "校验并发布", exact: true }).click();
  await page.getByRole("alert").filter({ hasText: "本地编辑已保留" }).waitFor();
  await page.unroute("**/publications/*/prepare", losePrepare);
  assert.ok(preparedId);
  assert.equal(
    (await read(base + "publications/" + preparedId)).status,
    "PREPARED",
  );
  const external = await read(base + "draft");
  external.content.editor.vertices.person.displayName = "外部新草稿";
  const saved = await page.request.put(base + "draft", {
    headers,
    data: { expectedRevision: external.revision, content: external.content },
  });
  assert.equal(saved.status(), 200);
  await page.reload();
  await login();
  await selectGraph(page, graph);
  const reopened = await history();
  const prepared = reopened.getByRole("row").filter({ hasText: preparedId });
  await prepared
    .getByRole("button", { name: "按原标识重试", exact: true })
    .click();
  await confirmPublication(page);
  await page
    .getByRole("status")
    .filter({ hasText: "已确认原提交 version 4" })
    .waitFor();
  assert.equal((await read(`${origin}/graphs/${graph}/schema`)).version, 4);
  assert.equal(
    (await read(base + "versions/4/model")).content.editor.vertices.person
      .displayName,
    "人员一",
  );
  assert.equal(
    (await read(base + "draft")).content.editor.vertices.person.displayName,
    "外部新草稿",
  );
  console.log(
    "通过：准备响应丢失且最新草稿已被外部修改，重开后仍发布原冻结修订并保留外部草稿",
  );
  const active = await read(`${origin}/graphs/${graph}/schema`);
  const externalMapping = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=4`,
    { headers, data: active.schema },
  );
  assert.equal(externalMapping.status(), 200);
  await page.reload();
  await login();
  await selectGraph(page, graph);
  await page
    .getByRole("status")
    .filter({ hasText: "映射版本已变化：当前 version 5，草稿基准 version 3" })
    .waitFor();
  console.log("通过：外部映射发布后重开页面提示版本变化，不自动推进草稿基准");
  assert.deepEqual(errors, []);
  console.log("发布恢复浏览器验收完成，无未处理页面异常");
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
