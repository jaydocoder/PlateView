import { useEffect, useState } from "react";
import { getProfile, type Profile } from "../api";

const badgeByState: Record<string, [string, string]> = {
  ONLINE_HEALTHY: ["微信正常", "healthy"],
  ONLINE_SYNCING: ["微信同步中", "degraded"],
  ONLINE_ERROR: ["微信异常", "abnormal"],
  OFFLINE: ["微信离线", "degraded"],
};

export function WechatHealthBadge({ profile }: { profile: Profile }) {
  const [health, setHealth] = useState(profile.wechatSyncHealth);
  const allowed = profile.wechatSyncHealth != null || profile.wechatWorkOrderAccessEnabled === true;
  useEffect(() => {
    setHealth(profile.wechatSyncHealth);
    if (!allowed) return;
    const controller = new AbortController();
    let pending = false;
    const refresh = async () => {
      if (document.hidden || pending) return;
      pending = true;
      try {
        const current = await getProfile(controller.signal);
        if (!controller.signal.aborted) setHealth(current.id === profile.id ? current.wechatSyncHealth ?? null : null);
      } catch {
        if (!controller.signal.aborted) setHealth(previous => previous === null ? null : undefined);
      } finally { pending = false; }
    };
    const timer = window.setInterval(refresh, 30_000);
    window.addEventListener("focus", refresh);
    document.addEventListener("visibilitychange", refresh);
    return () => {
      controller.abort();
      window.clearInterval(timer);
      window.removeEventListener("focus", refresh);
      document.removeEventListener("visibilitychange", refresh);
    };
  }, [allowed, profile.id, profile.wechatSyncHealth]);

  if (!allowed || health === null) return null;
  const [label, tone] = badgeByState[health?.state ?? ""] ?? ["微信待确认", "degraded"];
  return <span className={`status-pill wechat-status ${tone}`} role="status"><span className="status-dot" aria-hidden="true" />{label}</span>;
}
