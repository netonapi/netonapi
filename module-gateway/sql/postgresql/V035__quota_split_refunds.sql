-- payment 仅在累计全退时发布 PayOrderRefundedEvent。单次全退仍由原监听器处理。
-- 分次退款在支付事务内按累计值的差额扣回。上游在确认同步/异步退款前已锁定支付单。
CREATE FUNCTION gateway_apply_split_refund() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    recharge gateway_quota_recharges%ROWTYPE;
    total numeric;
    debit bigint;
    remaining bigint;
    ledger_ref text;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.status = 2 THEN RETURN NEW; END IF;
    IF NEW.refund_price = NEW.pay_price THEN RETURN NEW; END IF;

    SELECT r.* INTO recharge
      FROM gateway_quota_recharges r JOIN pay_orders o ON o.id = r.pay_order_id
     WHERE o.id = NEW.order_id AND o.merchant_order_id = 'gateway:quota:' || r.id
       FOR UPDATE OF r;
    IF NOT FOUND THEN RETURN NEW; END IF;

    SELECT sum(refund_price) INTO total FROM pay_refunds WHERE order_id = NEW.order_id AND status = 2;
    IF recharge.pay_status <> 1 OR recharge.price <> NEW.pay_price OR NEW.refund_price <= 0
       OR total > recharge.price OR recharge.price <= 0 THEN
        RAISE EXCEPTION 'inconsistent quota refund for recharge %', recharge.id;
    END IF;
    debit := div(recharge.amount_micro * total, recharge.price)
           - div(recharge.amount_micro * (total - NEW.refund_price), recharge.price);
    ledger_ref := 'refund:gateway:quota:' || recharge.id;
    IF total > NEW.refund_price THEN ledger_ref := ledger_ref || ':' || NEW.id; END IF;

    UPDATE pay_consumption_accounts SET balance = balance - debit, version = version + 1
     WHERE user_id = recharge.user_id RETURNING balance INTO STRICT remaining;
    INSERT INTO pay_consumption_transactions (user_id, type, amount, balance_after, ref, created_at)
    VALUES (recharge.user_id, 'refund', -debit, remaining, ledger_ref,
            (extract(epoch FROM clock_timestamp()) * 1000)::bigint);

    -- 全退通知随即到达，同事务内原监听器看到终态便不会再扣一次。
    IF total = recharge.price THEN
        UPDATE gateway_quota_recharges SET pay_status = 3 WHERE id = recharge.id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER gateway_split_refund AFTER INSERT OR UPDATE OF status ON pay_refunds
FOR EACH ROW WHEN (NEW.status = 2) EXECUTE FUNCTION gateway_apply_split_refund();
