-- Per-ACCOUNT failed-login throttling.
--
-- login_attempts (V32) counts failures per IP only, so an attacker who rotates
-- IPs can keep guessing one account indefinitely. This table adds a second,
-- independent bucket keyed by the account itself:
--
--   u:<user id>            an identifier that resolves to an account (email and
--                          username share one bucket, so both entry points are
--                          throttled together)
--   i:<normalized string>  an identifier that does not resolve to any account
--
-- Both kinds are recorded and locked identically, so the throttle never reveals
-- whether an account exists. Rows are reused per identifier (unique key), so the
-- table grows with the number of distinct identifiers attacked, not with the
-- number of attempts.
--
-- Hosted MySQL runs with sql_require_primary_key=ON, so an explicit surrogate
-- primary key is declared (never CREATE TABLE ... AS SELECT).

CREATE TABLE account_login_attempts (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    identifier VARCHAR(255) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    lock_count INT NOT NULL DEFAULT 0,
    last_attempt_at DATETIME(6) NOT NULL,
    locked_until DATETIME(6),
    UNIQUE KEY uk_account_login_attempts_identifier (identifier)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
