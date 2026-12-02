-- Optimistic locking for mentor session edits.
-- Without a version column two browser tabs could edit the same session and the
-- second save silently discarded the first. Existing rows start at 0.
ALTER TABLE sessions
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
