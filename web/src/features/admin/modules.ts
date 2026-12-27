export const adminModules = [
  { title: "车辆档案", tone: "green", primary: false },
  { title: "账号管理", tone: "teal", primary: false },
  { title: "导入中心", tone: "amber", primary: false },
  { title: "审计日志", tone: "slate", primary: false },
  { title: "排班规划", tone: "teal", primary: true },
  { title: "微信同步", tone: "green", primary: true },
  { title: "数据访问控制", tone: "amber", primary: true },
] as const;

export type AdminReadAccess = { canReadUsers?: boolean; canReadAudit?: boolean };

export const visibleAdminModules = (primary: boolean, access: AdminReadAccess | null) => adminModules.filter(module => {
  if (module.title === "账号管理") return access?.canReadUsers === true;
  if (module.title === "审计日志") return access?.canReadAudit === true;
  return !module.primary || primary;
});
