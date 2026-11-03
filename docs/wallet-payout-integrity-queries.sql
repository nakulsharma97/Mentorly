-- Read-only integrity queries for wallet payouts.
--
-- Run these before adding any UNIQUE guard to wallet_ledger_entries. Nothing in
-- this file writes or deletes data. Tested against MySQL 8 syntax; the LAG
-- query also runs on H2 in MySQL mode.
--
-- Why no unique index is shipped by default: a unique guard on
-- (reference_type, reference_id) or on gateway_transfer_id fails at migration
-- time if even one duplicate already exists. MySQL has no partial indexes, so
-- the only supported shape is a generated column that is NULL for every row the
-- guard should ignore. That migration must not be applied blind to a database
-- whose state we have not inspected.

-- 1. More than one PAYOUT_REVERSAL for the same original ledger entry.
SELECT user_id,
       reference_id AS original_ledger_entry_id,
       COUNT(*)     AS reversal_count,
       MIN(id)      AS keep_candidate_id
FROM wallet_ledger_entries
WHERE reference_type = 'PAYOUT_REVERSAL'
GROUP BY user_id, reference_id
HAVING COUNT(*) > 1;

-- 2. One gateway transfer id attached to more than one ledger row.
SELECT gateway_transfer_id,
       COUNT(*)  AS rows,
       MIN(id)   AS first_id,
       MAX(id)   AS last_id
FROM wallet_ledger_entries
WHERE gateway_transfer_id IS NOT NULL
GROUP BY gateway_transfer_id
HAVING COUNT(*) > 1;

-- 3. ledger chain violations: balance_after must equal the previous
--    balance_after plus amount, per user, ordered by (created_at, id).
SELECT id, user_id, created_at, amount, balance_after,
       previous_balance_after,
       previous_balance_after + amount AS expected_balance_after
FROM (
    SELECT id, user_id, created_at, amount, balance_after,
           LAG(balance_after, 1, 0) OVER (
               PARTITION BY user_id ORDER BY created_at, id) AS previous_balance_after
    FROM wallet_ledger_entries
) chained
WHERE balance_after <> previous_balance_after + amount;

-- 4. Payouts stuck in a non-terminal state (candidates for reconciliation).
--    `minutes_stuck` should be compared against the gateway's settlement window;
--    the threshold here (60 minutes) is only a starting point.
SELECT id, user_id, amount, payout_status, gateway_transfer_id, created_at
FROM wallet_ledger_entries
WHERE type = 'WITHDRAWAL'
  AND payout_status IN ('PENDING', 'PROCESSING')
  AND created_at < (NOW() - INTERVAL 60 MINUTE)
ORDER BY created_at;

-- 5. Withdrawals whose reversal has no matching withdrawal row (orphans).
SELECT r.id, r.user_id, r.reference_id, r.amount, r.created_at
FROM wallet_ledger_entries r
LEFT JOIN wallet_ledger_entries w ON w.id = r.reference_id
WHERE r.reference_type = 'PAYOUT_REVERSAL'
  AND (w.id IS NULL OR w.type <> 'WITHDRAWAL');

-- Generated-column guard, only after queries 1 and 2 return zero rows:
--
--   ALTER TABLE wallet_ledger_entries
--       ADD COLUMN payout_reversal_of BIGINT
--           GENERATED ALWAYS AS (
--               CASE WHEN reference_type = 'PAYOUT_REVERSAL' THEN reference_id END
--           ) STORED,
--       ADD CONSTRAINT uk_wallet_ledger_payout_reversal UNIQUE (payout_reversal_of);
--
-- MySQL allows many NULLs in a unique index, so only reversal rows participate.
-- A second reversal for the same original entry then fails with a duplicate-key
-- error instead of silently double-crediting the wallet.
