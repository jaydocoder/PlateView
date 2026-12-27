import { expect, test } from "@playwright/test";

const fixture = async (page: import("@playwright/test").Page) => {
  await page.route("**/auth/web-refresh", route => route.fulfill({ json: { accessToken: "test-token" } }));
  await page.route("**/auth/profile", route => route.fulfill({ json: { id: 1, username: "材质测试", role: "USER" } }));
  await page.route("**/work-orders/status", route => route.fulfill({ json: { sources: [] } }));
};

test("移动导航命中区稳定，且支持减少动效", async ({ page }, info) => {
  test.skip(info.project.name !== "移动端", "移动导航专用断言");
  await page.emulateMedia({ reducedMotion: "reduce" });
  await fixture(page);
  await page.goto("search");
  const avatar = page.getByRole("button", { name: "打开我的" });
  await expect(avatar).toBeVisible();
  await page.screenshot({ path: info.outputPath("移动首页.png") });
  const bounds = await avatar.boundingBox();
  expect(bounds?.width).toBeGreaterThanOrEqual(44);
  expect(bounds?.height).toBeGreaterThanOrEqual(44);
  const navigation = page.locator(".bottom-nav");
  await expect(navigation.locator('[aria-current="page"]')).toHaveCount(1);
  await expect(avatar).toHaveCSS("transition-duration", "0s");
  await avatar.click();
  await expect(page).toHaveURL(/profile$/);
});

test("搜索栏保持实色，强制色彩时仍可操作", async ({ page }) => {
  await fixture(page);
  await page.goto("search");
  const search = page.locator(".home-fixed-tools .search-box");
  await expect(search).toHaveCSS("backdrop-filter", "none");
  await expect(search).toBeVisible();
  await page.emulateMedia({ forcedColors: "active" });
  await expect(search).toHaveCSS("backdrop-filter", "none");
  await expect(search).toHaveCSS("background-color", "rgb(255, 255, 255)");
  await page.screenshot({ path: test.info().outputPath("搜索实色降级.png") });
  await expect(search.locator("input")).toBeEditable();
});

test("车辆表单支持键盘关闭并恢复打开按钮的焦点", async ({ page }) => {
  await fixture(page);
  await page.route("**/auth/profile", route => route.fulfill({ json: { id: 1, username: "材质管理员", role: "ADMIN" } }));
  await page.route("**/admin/dashboard-summary", route => route.fulfill({ json: {} }));
  await page.route("**/admin/vehicles/creation-capabilities", route => route.fulfill({ json: { creatableCategories: ["RESIDENT"] } }));
  await page.route("**/admin/vehicles?*", route => route.fulfill({ json: { items: [], total: 0 } }));
  await page.goto("admin");
  await page.locator(".admin-tabs").getByRole("button", { name: "车辆档案", exact: true }).click();
  const opener = page.getByRole("button", { name: "+ 新增车辆", exact: true });
  await opener.focus();
  await opener.press("Enter");
  const dialog = page.getByRole("dialog", { name: "新增车辆" });
  await expect(dialog).toBeVisible();
  await page.screenshot({ path: test.info().outputPath("车辆表单.png") });
  await expect(dialog.getByRole("button", { name: "关闭车辆表单" })).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  await expect(opener).toBeFocused();
});

test("首页在四种视口放大根字号后仍可操作", async ({ page }, info) => {
  await fixture(page);
  for (const width of [320, 390, 768, 1440]) {
    await page.setViewportSize({ width, height: 844 });
    await page.goto("search");
    await page.addStyleTag({ content: "html { font-size: 200%; }" });
    const search = page.locator(".home-fixed-tools .search-box input");
    await expect(search).toBeEditable();
    await search.click({ trial: true });
    if (width <= 760) await page.getByRole("button", { name: "打开我的" }).click({ trial: true });
    const geometry = await page.evaluate(() => ({
      viewport: document.documentElement.clientWidth,
      content: document.documentElement.scrollWidth,
    }));
    expect(geometry.content).toBeLessThanOrEqual(geometry.viewport);
    if (width === 320 || width === 1440) await page.screenshot({ path: info.outputPath(`首页放大-${width}.png`) });
  }
});
