import { readCypher } from "./cypher-editor-helper.mjs";
import assert from "node:assert/strict";
import { selectGraph } from "./graph-picker-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL;
assert.ok(origin, "需要工作台静态入口；图列表使用隔离替身，不写服务端模型");
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1905, height: 825 } }),
  errors = [];
page.on("pageerror", (error) => errors.push(error.message));
const picker = () =>
  page.getByRole("combobox", { name: "当前图", exact: true });
const list = () => page.getByRole("listbox", { name: "可用图", exact: true });
async function position() {
  const trigger = await picker().boundingBox(),
    menu = await list().boundingBox();
  assert.ok(trigger && menu);
  assert.ok(Math.abs(trigger.x - menu.x) < 2);
  assert.ok(Math.abs(trigger.width - menu.width) < 2);
  assert.ok(
    menu.y >= trigger.y + trigger.height || menu.y + menu.height <= trigger.y,
  );
  assert.ok(menu.y >= 0 && menu.y + menu.height <= page.viewportSize().height);
}
try {
  // 菜单合同只依赖可控列表，不能被其他端到端脚本创建的m前缀图影响。
  await page.route(origin + "/workbench/api/graphs?limit=100", route => route.fulfill({ json: {
    items: ["modern", "staff"].map(graph => ({graph, publishedVersion: 1, draftRevision: 0, draftBaseVersion: null, dashboardRevision: 0})),
    nextAfter: null,
  }}));
  await page.goto(origin + "/workbench/");
  await page.getByRole("button", { name: "连接工作台", exact: true }).or(picker()).waitFor();
  if (await page.getByLabel("服务账号", { exact: true }).count()) {
    await page
      .getByLabel("服务账号", { exact: true })
      .fill(process.env.WORKBENCH_E2E_USER);
    await page
      .getByLabel("密码", { exact: true })
      .fill(process.env.WORKBENCH_E2E_PASSWORD);
    await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  }
  await picker().click();
  await position();
  await picker().press("Escape");
  await list().waitFor({ state: "detached" });
  await picker().press("m");
  const active = await picker().getAttribute("aria-activedescendant");
  assert.equal(
    await page.locator(`[id=${JSON.stringify(active)}]`).innerText(),
    "modern",
  );
  await picker().press("Enter");
  assert.equal(await picker().innerText(), "modern");
  await picker().press("ArrowDown");
  await position();
  await picker().press("Home");
  await picker().press("End");
  await picker().press("Escape");
  assert.equal(await picker().innerText(), "modern");
  await picker().click();
  await page.getByRole("heading", { name: "模型与映射", exact: true }).click();
  await list().waitFor({ state: "detached" });
  await selectGraph(page, "staff");
  assert.equal(await picker().innerText(), "staff");
  // 图切换取消时保留本地编辑及已选图，不能让菜单自行先改写value。
  await page.getByRole("button", { name: "Cypher 查询", exact: true }).click();
  await page
    .getByLabel("Cypher 查询", { exact: true })
    .fill("MATCH (n) RETURN count(n)");
  page.once("dialog", (dialog) => dialog.dismiss());
  await selectGraph(page, "modern");
  assert.equal(await picker().innerText(), "staff");
  assert.equal(await readCypher(page), "MATCH (n) RETURN count(n)");
  await picker().click();
  await picker().press("Tab");
  await list().waitFor({ state: "detached" });
  // 大列表与小窗口只模拟图列表读取，不创建图或修改源数据。
  await page.route(origin + "/workbench/api/graphs?limit=100", (route) =>
    route.fulfill({
      json: {
        items: Array.from({ length: 80 }, (_, i) => ({
          graph: `graph-${i}`,
          publishedVersion: 1,
          draftRevision: 0,
          draftBaseVersion: null,
          dashboardRevision: 0,
        })),
        nextAfter: null,
      },
    }),
  );
  await page.getByRole("button", { name: "刷新图列表", exact: true }).click();
  await page.setViewportSize({ width: 390, height: 700 });
  await picker().click();
  await position();
  await picker().press("End");
  const last = await picker().getAttribute("aria-activedescendant");
  await page.locator(`[id=${JSON.stringify(last)}]`).waitFor();
  assert.ok(await list().evaluate((el) => el.scrollTop > 0));
  await picker().press("Escape");
  assert.deepEqual(errors, []);
  console.log(
    "通过：页面内菜单跟随控件、鼠标/键盘/前缀选择、Escape/Tab/外部关闭、取消切图保留编辑、小窗口与长列表滚动",
  );
} finally {
  await browser.close();
}
