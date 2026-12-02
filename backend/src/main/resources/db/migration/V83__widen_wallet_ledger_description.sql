-- Wallet ledger descriptions are built from session titles ("Session booking: "
-- + title, "Session payout: " + title + " (after N% platform fee)") and from
-- withdrawal notes. A 255-character title therefore overflowed the previous
-- VARCHAR(255) column, which made accepting a booking / releasing escrow fail
-- with a database error. Widen the column and keep the application-side
-- truncation (LedgerText) as the invariant.
ALTER TABLE wallet_ledger_entries
    MODIFY COLUMN description VARCHAR(500) NOT NULL;
