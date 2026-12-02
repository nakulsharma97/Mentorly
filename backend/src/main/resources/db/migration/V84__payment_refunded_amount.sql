-- Cancellations can be partial (late learner cancellation keeps a percentage for
-- the mentor). Record how much was actually returned so the amount is auditable,
-- retries can be idempotent, and the mentor's retained share is explainable.
ALTER TABLE payments
    ADD COLUMN refunded_amount DECIMAL(12, 2) NULL;
