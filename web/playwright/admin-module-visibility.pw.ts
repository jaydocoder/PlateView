import { test, expect } from "@playwright/test";

for (const [label, role, grants, status] of [
  ["普通用户", "USER", {}, 200],
  ["普通管理员", "ADMIN", { canReadUsers: false, canReadAudit: false }, 200],
  ["旧响应", "ADMIN", {}, 200],
  ["仅账号", "ADMIN", { canReadUsers: true }, 200],
  ["仅审计", "ADMIN", { canReadAudit: true }, 200],
  ["超级管理员", "SUPER_ADMIN", { canReadUsers: true, canReadAudit: true }, 200],
  ["权限读取失败", "SUPER_ADMIN", {}, 503],
] as const) {
  test(`工作台入口按有效权限显示：${label}`, async ({ page }) => {
    await page.route("**/auth/web-refresh", route => route.fulfill({ json: { accessToken: "test" } }));
    await page.route("**/auth/profile", route => route.fulfill({ json: { id: 1, username: "admin", role } }));
    const requests: string[] = [];
    await page.route("http://127.0.0.1:4175/admin/**", route => {
      const path = new URL(route.request().url()).pathname;
      requests.push(path);
      return path === "/admin/dashboard-summary" ? route.fulfill({ status, json: grants }) : route.fulfill({ json: { items: [], total: 0 } });
    });
    const summary = role === "USER" ? null : page.waitForResponse(r => new URL(r.url()).pathname === "/admin/dashboard-summary");
    await page.goto("admin");
    await expect(page.locator(".app-shell")).toBeVisible();
    if (!summary) {
      await expect(page.locator(".admin-page")).toHaveCount(0);
      expect(requests).toEqual([]);
      return;
    }
    await summary;
    const modules = ["车辆档案", ...("canReadUsers" in grants && grants.canReadUsers ? ["账号管理"] : []), "导入中心", ...("canReadAudit" in grants && grants.canReadAudit ? ["审计日志"] : []), ...(role === "SUPER_ADMIN" ? ["排班规划", "微信同步", "数据访问控制"] : [])];
    await expect(page.locator(".admin-module-card strong")).toHaveText(modules);
    await expect(page.locator(".admin-tabs button")).toHaveText(["概览", ...modules]);
    expect(requests.filter(path => path !== "/admin/dashboard-summary")).toEqual([]);
    for (const [name, path] of [["账号管理", "/admin/users"], ["审计日志", "/admin/audit"]]) {
      if (!modules.includes(name)) continue;
      await page.locator(".admin-module-card").filter({ hasText: name }).click();
      await expect.poll(() => requests.includes(path)).toBe(true);
      await page.locator(".admin-tabs").getByRole("button", { name: "概览" }).click();
    }
  });
}
