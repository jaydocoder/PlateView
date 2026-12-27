-- 默认只允许 SUPER_ADMIN 读取账号与操作审计；保留显式用户覆盖，不改动其他角色。
DELETE FROM role_permissions
WHERE role_code <> 'SUPER_ADMIN'
  AND permission_code IN ('admin.users.read', 'admin.users.manage', 'admin.audit.read');

INSERT INTO role_permissions (role_code, permission_code)
SELECT 'SUPER_ADMIN', permission.code
FROM permissions AS permission
WHERE permission.code IN ('admin.users.read', 'admin.users.manage', 'admin.audit.read')
ON CONFLICT (role_code, permission_code) DO NOTHING;
