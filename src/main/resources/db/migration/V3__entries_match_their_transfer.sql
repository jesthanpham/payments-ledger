-- V1 only checked that a transfer has two entries that sum to zero. They must also be the transfer's own: minus the
-- amount on the sender and plus the amount on the receiver. The triggers from V1 keep using this function.
-- It checks new rows only. GET /integrity applies the same rule to rows that were already there.
CREATE OR REPLACE FUNCTION check_transfer_balanced() RETURNS trigger AS $$
DECLARE
    tid      uuid;
    n        int;
    s        bigint;
    matching int;
BEGIN
    IF TG_TABLE_NAME = 'transfers' THEN tid := NEW.id; ELSE tid := NEW.transfer_id; END IF;
    SELECT count(*), COALESCE(sum(e.amount_minor), 0),
           count(*) FILTER (WHERE (e.account_id = t.from_account_id AND e.amount_minor = -t.amount_minor)
                               OR (e.account_id = t.to_account_id AND e.amount_minor = t.amount_minor))
      INTO n, s, matching
      FROM entries e JOIN transfers t ON t.id = e.transfer_id
     WHERE e.transfer_id = tid;
    IF n <> 2 OR s <> 0 THEN
        RAISE EXCEPTION 'transfer % must have exactly two entries summing to zero (has %, sum %)', tid, n, s;
    END IF;
    IF matching <> 2 THEN
        RAISE EXCEPTION 'the entries of transfer % do not match its accounts and amount', tid;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
