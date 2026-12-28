-- Neton 1.2 的存储配置控制器不再提供删除接口。保留菜单和角色关联以便审计。
UPDATE system_menus
SET status = 0, updated_at = (extract(epoch FROM now()) * 1000)::bigint
WHERE permission = 'infra:file-config:delete' AND status = 1;
