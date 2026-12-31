-- 保护模式迁移前暂停所有派发并等在途请求结束，确认两池均不再上报 Pod IP 后执行
-- psql -v conversation_id=已核实的会话UUID -v old_endpoint=该池旧Pod直连地址 -f clear-protected-sticky.sql
-- 逐会话核对旧地址，防止 Pod IP 重用误清其他池；仅清路由，不改变 UNKNOWN 或任何执行状态
UPDATE conversation_pool_state
SET sticky_replica_id = NULL,
    sticky_endpoint = NULL,
    sticky_updated_at = NULL,
    updated_at = CURRENT_TIMESTAMP
WHERE conversation_id = :'conversation_id'::uuid
  AND sticky_endpoint = :'old_endpoint'
RETURNING conversation_id;
