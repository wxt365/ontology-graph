/** 首次发布明确经过报告确认；无效报告保留在页面，不尝试绕过。 */
export async function confirmPublication(page) {
  const review = page.getByRole("region", { name: "发布差异与资产影响确认" });
  await review.waitFor();
  await page.locator('.publication-review[aria-busy="false"]').waitFor();
  const checkbox = review.getByRole("checkbox");
  if (await checkbox.count()) await checkbox.check();
  const button = review.getByRole("button", {
    name: "确认发布此修订",
    exact: true,
  });
  if (await button.isEnabled()) await button.click();
}
