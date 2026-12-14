/** 浏览器脚本从用户可见的工具入口进入，不绕过折叠或直接修改页面状态。 */
export async function closeWorkspace(page) {
  const dialog = page.getByRole("dialog");
  if (await dialog.isVisible())
    await dialog.getByRole("button", { name: /^关闭/ }).first().click();
}
export async function openLibrary(page) {
  if (
    !(await page
      .getByRole("dialog", { name: "查询库与保存", exact: true })
      .isVisible())
  )
    await page.getByRole("button", { name: "打开查询库", exact: true }).click();
}
export async function modelTool(page, title) {
  await closeWorkspace(page);
  await page.getByRole("button", { name: title, exact: true }).click();
  await page.getByRole("dialog", { name: title, exact: true }).waitFor();
}
export async function editBoard(page) {
  await page.locator('.task-dashboard[aria-busy="false"]').waitFor();
  const button = page.getByRole("button", { name: "编辑看板", exact: true });
  if (await button.isVisible()) await button.click();
}
export async function cardTools(card) {
  const options = card.locator(":scope > .card-tools");
  if (!(await options.evaluate((el) => el.open)))
    await options.locator(":scope > summary").click();
}
export async function executionDetails(control) {
  const details = control.locator(":scope > .execution-details");
  if (!(await details.evaluate((el) => el.open)))
    await details.locator(":scope > summary").click();
}
export async function queryParameters(page) {
  const details = page.locator(".query-parameters");
  if (!(await details.evaluate((el) => el.open)))
    await details.locator(":scope > summary").click();
}
