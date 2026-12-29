import { expect, test } from "@playwright/test";

test("微信徽标使用授权汇总，读取失败不误报且可恢复", async ({ page }) => {
  const profile = { id: 1, username: "健康验收", role: "USER", wechatWorkOrderAccessEnabled: true };
  let state: string | null = "ONLINE_HEALTHY";
  let detailCalls = 0;
  let expired = false;
  let refreshCalls = 0;
  await page.route("**/auth/web-refresh", route => {
    refreshCalls++;
    return route.fulfill({ json: { accessToken: `fixture-${refreshCalls}` } });
  });
  await page.route("**/auth/profile", route => {
    if (expired && refreshCalls < 2) return route.fulfill({ status: 401, json: {} });
    if (state === null) return route.fulfill({ status: 503, json: {} });
    return route.fulfill({ json: { ...profile, wechatSyncHealth: { state, lastHeartbeatAt: null, lastSuccessfulSyncAt: null } } });
  });
  await page.route("**/work-orders/status", route => { detailCalls++; return route.fulfill({ status: 403, json: {} }); });

  await page.goto("search");
  const badge = page.locator(".wechat-status");
  await expect(badge).toHaveText("微信正常");
  state = null;
  await page.evaluate(() => window.dispatchEvent(new Event("focus")));
  await expect(badge).toHaveText("微信待确认");
  state = "ONLINE_ERROR";
  await page.evaluate(() => window.dispatchEvent(new Event("focus")));
  await expect(badge).toHaveText("微信异常");
  state = "ONLINE_HEALTHY";
  expired = true;
  await page.evaluate(() => window.dispatchEvent(new Event("focus")));
  await expect(badge).toHaveText("微信正常");
  expect(refreshCalls).toBe(2);
  expect(detailCalls).toBe(0);
});

test("未授权账号不显示微信采集徽标", async ({ page }) => {
  await page.route("**/auth/web-refresh", route => route.fulfill({ json: { accessToken: "fixture" } }));
  await page.route("**/auth/profile", route => route.fulfill({ json: {
    id: 2, username: "未授权验收", role: "USER", wechatWorkOrderAccessEnabled: false, wechatSyncHealth: null,
  } }));
  await page.route("**/work-orders/status", route => route.fulfill({ status: 403, json: {} }));
  await page.goto("search");
  await expect(page.locator(".home-fixed-tools .search-box")).toBeVisible();
  await expect(page.locator(".wechat-status")).toHaveCount(0);
});
