-- 人工裁决与账务变更同事务提交，每笔结算仅允许一个裁决。
CREATE TABLE gateway_settlement_reviews (
    settlement_id VARCHAR(32) PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('FINALIZE', 'RELEASE')),
    reason VARCHAR(500) NOT NULL,
    evidence TEXT NOT NULL,
    charged BIGINT NOT NULL CHECK (charged >= 0),
    cost BIGINT NOT NULL CHECK (cost >= 0),
    created_at BIGINT NOT NULL DEFAULT (extract(epoch FROM now()) * 1000)::bigint
);

INSERT INTO system_menus (name, permission, type, parent_id, path, component, icon, sort, status, created_at, updated_at)
SELECT '人工结算裁决', 'gateway:settlement:resolve', 3, id, '', NULL, '', 2, 1,
       (extract(epoch FROM now()) * 1000)::bigint, (extract(epoch FROM now()) * 1000)::bigint
FROM system_menus WHERE component = 'gateway/settlement/index' AND type = 2;

INSERT INTO system_role_menus (role_id, menu_id, created_at)
SELECT r.id, m.id, (extract(epoch FROM now()) * 1000)::bigint
FROM system_roles r CROSS JOIN system_menus m
WHERE r.code = 'finance' AND m.permission = 'gateway:settlement:resolve';

CREATE TABLE gateway_settlement_recovery (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    last_scan_at BIGINT NOT NULL
);

-- V031 已把预置角色转到用户余额页面，清理这两个角色在停用钱包菜单上的旧关联。
DELETE FROM system_role_menus rm USING system_menus m, system_roles r
WHERE rm.menu_id = m.id AND rm.role_id = r.id AND r.code IN ('finance','readonly')
  AND m.status = 0 AND (m.permission LIKE 'pay:wallet:%' OR m.permission LIKE 'pay:wallet-recharge-package:%');
