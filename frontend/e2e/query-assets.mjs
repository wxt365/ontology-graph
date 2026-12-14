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
  username = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && username && password, "需要独立测试服务及HTTP账号");
const graph = "queries-" + Date.now().toString(36),
  base = origin + `/workbench/api/graphs/${graph}/`;
const headers = {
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
async function read(path) {
  const r = await page.request.get(path, { headers });
  assert.equal(r.status(), 200, await r.text());
  return r.json();
}
async function put(path, data) {
  const r = await page.request.put(path, { headers, data });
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
  await page.goto(origin + "/workbench/");
  await login();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  const library = page.getByRole("region", { name: "保存查询资产" });
  await closeWorkspace(page);
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill(
      "MATCH (n:person) WHERE n.name IN $names RETURN n.name ORDER BY n.name",
    );
  await closeWorkspace(page);
  await queryParameters(page);
  await page.getByLabel("查询参数", { exact: true }).fill("{}");
  await openLibrary(page);
  await library.getByLabel("保存查询名称").fill("人员名单");
  await openLibrary(page);
  await library.getByLabel("查询参数定义").fill(
    JSON.stringify({
      names: {
        type: "STRING_LIST",
        required: true,
        defaultJson: '["marko","josh"]',
      },
    }),
  );
  // 服务端完成保存后丢弃响应，确认新UUID仍能恢复，不能再次静默创建。
  await page.route(
    base + "queries/*",
    async (route) => {
      if (route.request().method() !== "PUT") return route.continue();
      const saved = await route.fetch();
      assert.equal(saved.status(), 200);
      await route.abort("failed");
    },
    { times: 1 },
  );
  await openLibrary(page);
  await library
    .getByRole("button", { name: "保存为查询", exact: true })
    .click();
  await openLibrary(page);
  await library.getByRole("alert").waitFor();
  assert.equal(
    await library
      .getByRole("button", { name: "保存为查询", exact: true })
      .isDisabled(),
    true,
  );
  await openLibrary(page);
  await library
    .getByRole("button", { name: "读取本次保存结果", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "已载入 revision 1 · 最新 revision 1" })
    .waitFor();
  assert.equal((await read(base + "queries")).items.length, 1);
  console.log("通过：首次保存响应丢失后按原UUID恢复，不重复创建查询资产");
  const first = (await read(base + "queries")).items[0],
    path = base + "queries/" + first.id;
  await closeWorkspace(page);
  await queryParameters(page);
  await page.getByLabel("查询参数", { exact: true }).fill("{}");
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await page
    .locator(".results .version")
    .filter({ hasText: "version 1 · 2 行" })
    .waitFor();
  assert.deepEqual(
    JSON.parse(await page.getByLabel("查询参数", { exact: true }).inputValue())
      .names,
    ["marko", "josh"],
  );
  // 结果先显示，随后仍会读取执行映射；等整个操作解锁后检查转卡片入口。
  await page
    .locator("button:not([disabled])")
    .filter({ hasText: /^添加到看板$/ })
    .waitFor();
  assert.equal(
    await page
      .getByRole("button", { name: "添加到看板", exact: true })
      .isEnabled(),
    true,
  );
  await closeWorkspace(page);
  await queryParameters(page);
  await page
    .getByLabel("查询参数", { exact: true })
    .fill('{"names":["vadas"]}');
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await page
    .locator(".results .version")
    .filter({ hasText: "version 1 · 1 行" })
    .waitFor();
  await openLibrary(page);
  await library.getByLabel("保存查询名称").fill("人员名单第二版");
  await openLibrary(page);
  await library
    .getByRole("button", { name: "保存新修订", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "查询已保存 · revision 2" })
    .waitFor();
  assert.equal((await read(path + "?revision=1")).content.name, "人员名单");
  await openLibrary(page);
  await library.locator("summary").filter({ hasText: "查询修订历史" }).click();
  await openLibrary(page);
  await library.getByRole("button", { name: /^载入 revision 1 ·/ }).click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "已载入 revision 1 · 最新 revision 2" })
    .waitFor();
  await openLibrary(page);
  await library.getByLabel("保存查询名称").fill("历史内容新修订");
  await openLibrary(page);
  await library
    .getByRole("button", { name: "保存新修订", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "查询已保存 · revision 3" })
    .waitFor();
  console.log(
    "通过：参数默认值/输入覆盖、保存与不可变历史、旧修订恢复后递增保存",
  );
  const current = await read(path);
  await put(path, {
    expectedRevision: 3,
    mappingVersion: 1,
    content: { ...current.content, name: "外部新修订" },
  });
  await openLibrary(page);
  await library.getByLabel("保存查询名称").fill("本地冲突保留");
  await openLibrary(page);
  await library
    .getByRole("button", { name: "保存新修订", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("alert")
    .filter({ hasText: "查询资产已变化" })
    .waitFor();
  assert.equal(
    await library.getByLabel("保存查询名称").inputValue(),
    "本地冲突保留",
  );
  await openLibrary(page);
  await library
    .getByRole("button", { name: "刷新查询列表", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("button", { name: "外部新修订 · revision 4", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "已载入 revision 4" })
    .waitFor();
  console.log("通过：并发保存返回冲突并保留本地编辑，显式重读最新资产");
  // 同一逻辑点改用另一来源，保留键和属性类型，必须核对口径才能试跑。
  schema.vertices.person = {
    table: "software",
    id: "software_id",
    properties: { name: "title", age: "lang" },
  };
  // 当前查询只引用name，未引用age的类型变化不应影响该查询的兼容性。
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=1`, schema);
  await openLibrary(page);
  await library
    .getByRole("button", { name: "执行保存修订", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByLabel("查询映射检查")
    .getByText(/REVIEW_REQUIRED/)
    .waitFor();
  await openLibrary(page);
  await library
    .getByRole("button", { name: "已核对口径，按当前映射试跑", exact: true })
    .click();
  await page
    .locator(".results .version")
    .filter({ hasText: "version 2 · 0 行" })
    .waitFor();
  delete schema.vertices.person.properties.name;
  await put(`${origin}/graphs/${graph}/schema?expectedVersion=2`, schema);
  await openLibrary(page);
  await library
    .getByRole("button", { name: "检查当前映射", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByLabel("查询映射检查")
    .getByText(/NEEDS_REPAIR/)
    .waitFor();
  console.log("通过：实际表列绑定变化须核对试跑；引用删除显示需要修复");
  await page.reload();
  await login();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await openLibrary(page);
  await library
    .getByRole("button", { name: "外部新修订 · revision 4", exact: true })
    .click();
  await openLibrary(page);
  await library
    .getByRole("status")
    .filter({ hasText: "已载入 revision 4" })
    .waitFor();
  assert.equal(
    await library.getByLabel("保存查询名称").inputValue(),
    "外部新修订",
  );
  assert.deepEqual(errors, []);
  console.log("查询资产浏览器验收通过：页面重开回读完整定义，无未处理页面异常");
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT,
      fullPage: true,
    });
} finally {
  await browser.close();
}
