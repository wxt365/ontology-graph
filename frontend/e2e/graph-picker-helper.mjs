/** 使用用户可见的图选择菜单，兼容鼠标点击与取消未保存编辑确认。 */
export async function selectGraph(page, name) {
  await page.getByRole("combobox", { name: "当前图", exact: true }).click();
  await page
    .getByRole("listbox", { name: "可用图", exact: true })
    .getByRole("option", { name: name || "选择图", exact: true })
    .click();
}
