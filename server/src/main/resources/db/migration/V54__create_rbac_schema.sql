CREATE TABLE permissions (
    code VARCHAR(100) PRIMARY KEY,
    description TEXT NOT NULL,
    category VARCHAR(64) NOT NULL
);

CREATE TABLE roles (
    code VARCHAR(32) PRIMARY KEY,
    is_system_role BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE role_permissions (
    role_code VARCHAR(32) NOT NULL,
    permission_code VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_role_permissions PRIMARY KEY (role_code, permission_code),
    CONSTRAINT fk_role_permissions_role FOREIGN KEY (role_code) REFERENCES roles (code),
    CONSTRAINT fk_role_permissions_permission FOREIGN KEY (permission_code) REFERENCES permissions (code)
);

CREATE TABLE user_roles (
    user_id BIGINT NOT NULL,
    role_code VARCHAR(32) NOT NULL,
    assigned_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    assigned_by BIGINT,
    CONSTRAINT pk_user_roles PRIMARY KEY (user_id),
    CONSTRAINT fk_user_roles_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_user_roles_role FOREIGN KEY (role_code) REFERENCES roles (code),
    CONSTRAINT fk_user_roles_assigned_by FOREIGN KEY (assigned_by) REFERENCES users (id)
);

CREATE TABLE user_permission_overrides (
    user_id BIGINT NOT NULL,
    permission_code VARCHAR(100) NOT NULL,
    effect VARCHAR(8) NOT NULL,
    changed_by BIGINT,
    changed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_user_permission_overrides PRIMARY KEY (user_id, permission_code),
    CONSTRAINT ck_user_permission_overrides_effect CHECK (effect IN ('ALLOW', 'DENY')),
    CONSTRAINT fk_user_permission_overrides_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_user_permission_overrides_permission FOREIGN KEY (permission_code) REFERENCES permissions (code),
    CONSTRAINT fk_user_permission_overrides_changed_by FOREIGN KEY (changed_by) REFERENCES users (id)
);

CREATE INDEX idx_role_permissions_permission ON role_permissions (permission_code);
CREATE INDEX idx_user_roles_role ON user_roles (role_code);
CREATE INDEX idx_user_permission_overrides_permission_effect ON user_permission_overrides (permission_code, effect);

INSERT INTO permissions (code, description, category) VALUES
    ('admin.dashboard.read', '读取管理员工作台概览', 'ADMIN'),
    ('admin.vehicles.read', '读取管理端车辆', 'ADMIN'),
    ('admin.vehicles.write', '维护管理端车辆', 'ADMIN'),
    ('admin.imports.manage', '管理导入批次', 'ADMIN'),
    ('admin.audit.read', '读取管理审计记录', 'ADMIN'),
    ('admin.users.read', '读取账号信息', 'ADMIN'),
    ('admin.users.manage', '管理账号及授权', 'ADMIN'),
    ('schedule.read', '读取排班', 'SCHEDULE'),
    ('schedule.manage', '管理排班配置', 'SCHEDULE'),
    ('workorder.read', '读取工单', 'WORKORDER'),
    ('workorder.rebuild', '执行工单重构及维护', 'WORKORDER'),
    ('vehicle.long_term.read', '读取长期车辆数据', 'VEHICLE'),
    ('vehicle.resident_remarks.read', '读取居民备注', 'VEHICLE'),
    ('statistics.read_all', '读取全员统计', 'STATISTICS'),
    ('client_policy.manage', '管理客户端运行策略', 'CLIENT');

INSERT INTO roles (code, is_system_role) VALUES
    ('USER', TRUE),
    ('ADMIN', TRUE),
    ('SUPER_ADMIN', TRUE);
