import assert from "node:assert/strict";
import fs from "node:fs";
import { selectGraph } from "./graph-picker-helper.mjs";
const { chromium } = await import(
  process.env.WORKBENCH_PLAYWRIGHT_MODULE || "playwright"
);
const origin = process.env.WORKBENCH_E2E_URL,
  user = process.env.WORKBENCH_E2E_USER,
  password = process.env.WORKBENCH_E2E_PASSWORD;
assert.ok(origin && user && password, "需要现有Doris的独立Modern夹具");
const headers = {
  Authorization:
    "Basic " + Buffer.from(`${user}:${password}`).toString("base64"),
};
const graph = "wcc-" + Date.now().toString(36);
const schema = JSON.parse(
  fs.readFileSync(
    new URL("../../examples/modern/schema.json", import.meta.url),
    "utf8",
  ),
);
const browser = await chromium.launch({
  headless: true,
  ...(process.env.WORKBENCH_CHROMIUM_PATH
    ? { executablePath: process.env.WORKBENCH_CHROMIUM_PATH }
    : {}),
});
const page = await browser.newPage({ viewport: { width: 1540, height: 1100 } }),
  errors = [];
await page.addInitScript(() =>
  Object.defineProperty(window, "showSaveFilePicker", { value: undefined }),
);
page.on("pageerror", (error) => errors.push(error.message));
page.on("dialog", (dialog) => dialog.accept());
async function login() {
  await page.getByLabel("服务账号", { exact: true }).fill(user);
  await page.getByLabel("密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "连接工作台", exact: true }).click();
  await selectGraph(page, graph);
  await page.getByRole("button", { name: "图分析作业", exact: true }).click();
}
try {
  const published = await page.request.put(
    `${origin}/graphs/${graph}/schema?expectedVersion=0`,
    { headers, data: schema },
  );
  assert.equal(published.status(), 200, await published.text());
  await page.goto(origin + "/workbench/");
  await login();
  await page.getByText("新建分析作业", { exact: true }).click();
  for (const label of ["person", "software"])
    await page.getByLabel(`WCC顶点 ${label}`, { exact: true }).check();
  for (const label of ["knows", "created"])
    await page.getByLabel(`WCC关系 ${label}`, { exact: true }).check();
  const submitted = page.waitForResponse(
    (value) =>
      value.request().method() === "PUT" &&
      value.url().includes(`/graphs/${graph}/analysis/local/`),
  );
  await page.getByRole("button", { name: "提交WCC作业", exact: true }).click();
  const response = await submitted;
  assert.equal(response.status(), 202, await response.text());
  const receipt = await response.json();
  await page.getByRole("heading", { name: "成功", exact: true }).waitFor();
  await page
    .getByRole("button", { name: "查看结果第一页", exact: true })
    .click();
  const result = page.getByLabel("WCC结果页", { exact: true });
  await result.getByRole("table").waitFor();
  assert.equal(await result.getByRole("row").count(), 7);
  // 所有Modern节点属于同一个弱连通分量，结果按服务端完整身份而非画布可见点计算。
  assert.equal(
    await result
      .locator("tbody tr td:nth-child(3)")
      .allTextContents()
      .then((values) => values.every((value) => value.trim() === "6")),
    true,
  );
  const download = page.waitForEvent("download");
  await page
    .getByRole("button", { name: "导出完整WCC结果 JSONL", exact: true })
    .click();
  const exported = fs
    .readFileSync(await (await download).path(), "utf8")
    .trim()
    .split("\n")
    .map((line) => JSON.parse(line));
  assert.equal(exported[0].job.id, receipt.id);
  assert.equal(exported.at(-1).completed, true);
  assert.equal(exported.at(-1).rows, 6);
  assert.equal(exported.length, 8);
  console.log(
    "通过：独立WCC页面、明确投影、真实Doris后台作业、完整分页与JSONL导出",
  );
  await page.getByLabel("WCC不使用关系", { exact: true }).check();
  const isolatedSubmit = page.waitForResponse(
    (value) =>
      value.request().method() === "PUT" &&
      value.url().includes(`/graphs/${graph}/analysis/local/`),
  );
  await page.getByRole("button", { name: "提交WCC作业", exact: true }).click();
  const isolatedResponse = await isolatedSubmit;
  assert.equal(isolatedResponse.status(), 202);
  const isolatedReceipt = await isolatedResponse.json();
  assert.deepEqual(isolatedReceipt.projection.relationshipTypes, []);
  await page
    .getByText("完整结果 6 个节点 · 6 个弱连通分量", { exact: true })
    .waitFor();
  console.log("通过：明确选择不使用关系时，全部6个顶点各自独立成分量");
  await page.reload();
  await login();
  await page
    .getByRole("button")
    .filter({ hasText: receipt.id })
    .first()
    .click();
  await page.getByRole("heading", { name: "成功", exact: true }).waitFor();
  await page
    .getByRole("button", { name: "查看结果第一页", exact: true })
    .click();
  await result.getByRole("table").waitFor();
  assert.equal(await result.getByRole("row").count(), 7);
  await page
    .getByRole("button", { name: "删除作业及结果", exact: true })
    .click();
  await page
    .getByRole("heading", { name: "成功", exact: true })
    .waitFor({ state: "hidden" });
  const deleted = await page.request.get(
    `${origin}/workbench/api/graphs/${graph}/analysis/local/${receipt.id}`,
    { headers },
  );
  assert.equal(deleted.status(), 404);
  const replay = await page.request.put(
    `${origin}/workbench/api/graphs/${graph}/analysis/local/${receipt.id}`,
    { headers, data: receipt.projection },
  );
  assert.equal(replay.status(), 410, "删除凭据不能被旧PUT重放");
  console.log("通过：页面重开回读持久结果、显式删除和旧标识重放拒绝");
  await page.getByText("新建分析作业", { exact: true }).click();
  for (const label of ["person", "software"])
    await page.getByLabel(`WCC顶点 ${label}`, { exact: true }).check();
  for (const label of ["knows", "created"])
    await page.getByLabel(`WCC关系 ${label}`, { exact: true }).check();
  let lostId,
    submittedCount = 0;
  const pattern = `**/workbench/api/graphs/${graph}/analysis/local/*`;
  const loseResponse = async (route) => {
    if (route.request().method() !== "PUT") return route.continue();
    submittedCount++;
    lostId = route.request().url().split("/").at(-1);
    const accepted = await route.fetch();
    assert.equal(accepted.status(), 202);
    await route.abort();
  };
  // 让旧作业的状态在新提交丢失回执后才到达。
  const oldJob = page
    .getByRole("button")
    .filter({ hasText: isolatedReceipt.id });
  const oldUrl =
    origin +
    "/workbench/api/graphs/" +
    graph +
    "/analysis/local/" +
    isolatedReceipt.id;
  let notifyHeld, release;
  const held = new Promise((resolve) => {
    notifyHeld = resolve;
  });
  const released = new Promise((resolve) => {
    release = resolve;
  });
  await page.route(
    oldUrl,
    async (route) => {
      const response = await route.fetch();
      notifyHeld();
      await released;
      await route.fulfill({ response });
    },
    { times: 1 },
  );
  await oldJob.click();
  await held;
  await page.route(pattern, loseResponse);
  await page.getByRole("button", { name: "提交WCC作业", exact: true }).click();
  await page.getByRole("alert").filter({ hasText: "提交结果未确认" }).waitFor();
  assert.equal(await page.getByLabel("恢复WCC作业标识").inputValue(), lostId);
  const late = page.waitForResponse(oldUrl);
  release();
  await (await late).finished();
  await page.evaluate(
    () =>
      new Promise((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(resolve)),
      ),
  );
  assert.equal(await oldJob.isDisabled(), true);
  assert.equal(await page.getByLabel("恢复WCC作业标识").inputValue(), lostId);
  await page.unroute(pattern, loseResponse);
  await page.getByRole("button", { name: "读取原作业", exact: true }).click();
  await page.getByRole("heading", { name: "成功", exact: true }).waitFor();
  assert.equal(submittedCount, 1);
  console.log("通过（响应丢失注入）：已接收的作业按原UUID恢复，未自动重放提交");
  const updated = await page.request.put(
    origin + "/graphs/" + graph + "/schema?expectedVersion=1",
    { headers, data: schema },
  );
  assert.equal(updated.status(), 200, await updated.text());
  const submit = page.getByRole("button", { name: "提交WCC作业", exact: true });
  await submit.click();
  await page.getByRole("alert").filter({ hasText: "映射版本已变化" }).waitFor();
  assert.equal(await page.getByLabel("恢复WCC作业标识").inputValue(), "");
  assert.equal(await submit.isDisabled(), true);
  await page.getByLabel("WCC顶点 person", { exact: true }).check();
  await page.getByLabel("WCC不使用关系", { exact: true }).check();
  await submit.click();
  await page.getByRole("heading", { name: "成功", exact: true }).waitFor();
  console.log("通过：旧响应未覆盖待确认标识，版本冲突后重新选择投影并提交成功");
  assert.deepEqual(errors, []);
} catch (failure) {
  if (process.env.WORKBENCH_E2E_SCREENSHOT)
    await page.screenshot({
      path: process.env.WORKBENCH_E2E_SCREENSHOT.replace(
        /\.png$/,
        "-failure.png",
      ),
      fullPage: true,
    });
  throw failure;
} finally {
  await browser.close();
}
