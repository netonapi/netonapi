-- No rewrite of existing orders, usage rows or the Finance ledger.
CREATE TABLE gateway_meter_evidence (
 sid varchar(32) PRIMARY KEY REFERENCES gateway_settlements(settlement_id),
 log_id bigint UNIQUE REFERENCES gateway_usage_logs(id),
 protocol text, upstream_ref varchar(128), usage_source text,
 usage_received boolean, terminal_received boolean,
 upstream_bytes bigint CHECK(upstream_bytes>=0), downstream_bytes bigint CHECK(downstream_bytes>=0),
 disconnect_origin text, failure_stage text
);
CREATE TABLE gateway_meter_decisions (
 id bigserial PRIMARY KEY, sid varchar(32) NOT NULL REFERENCES gateway_settlements(settlement_id),
 actor_id bigint NOT NULL, decision text NOT NULL CHECK(decision IN ('ACK_LOSS','ACK_UNKNOWN','ESTIMATED','RECONCILED')),
 reason varchar(500) NOT NULL CHECK(length(trim(reason))>0),
 amount bigint CHECK(amount>=0), legacy_log_id bigint UNIQUE REFERENCES gateway_usage_logs(id),
 created_at bigint NOT NULL DEFAULT (extract(epoch FROM now())*1000)::bigint,
 UNIQUE(sid,decision),
 CHECK((decision IN ('ESTIMATED','RECONCILED'))=(amount IS NOT NULL))
);
CREATE INDEX gateway_meter_decision_recent ON gateway_meter_decisions(sid,id DESC);
CREATE VIEW gateway_meter_report AS
SELECT s.id,s.settlement_id sid,s.user_id,s.token_id,s.channel_id,s.request_model,s.created_at,
 s.status,s.outcome,s.charged,s.cost original_cost,s.reserved_amount,
 coalesce(e.log_id,h.legacy_log_id) log_id,e.protocol,e.upstream_ref,e.usage_source,e.usage_received,
 e.terminal_received,e.upstream_bytes,e.downstream_bytes,e.disconnect_origin,e.failure_stage,
 d.decision,d.reason,d.actor_id,d.created_at decided_at,
 CASE WHEN d.decision IN ('ESTIMATED','RECONCILED') THEN d.decision
      WHEN s.status='FINALIZED' AND s.outcome='partial' AND s.charged=0 AND s.cost=0 AND
        s.prompt_tokens=0 AND s.completion_tokens=0 AND s.cache_read_tokens=0 AND s.cache_write_tokens=0 THEN 'UNKNOWN'
      WHEN s.status='FINALIZED' OR (s.status='RELEASED' AND s.outcome='undelivered')
        THEN CASE WHEN e.usage_source='REQUEST_ESTIMATE' THEN 'ESTIMATED' ELSE 'METERED' END
      WHEN s.status='RELEASED' AND (s.channel_id IS NULL OR e.failure_stage='REJECTED') THEN 'NOT_INCURRED'
      ELSE 'UNKNOWN' END cost_status,
 coalesce(d.amount,s.cost) cost
FROM gateway_settlements s
LEFT JOIN gateway_meter_evidence e ON e.sid=s.settlement_id
LEFT JOIN gateway_meter_decisions h ON h.sid=s.settlement_id AND h.legacy_log_id IS NOT NULL
LEFT JOIN LATERAL (SELECT * FROM gateway_meter_decisions WHERE sid=s.settlement_id ORDER BY id DESC LIMIT 1) d ON true;
