-- ============================================================================
-- Mentorly local performance seed  (ITEM 0.3)
--
-- Creates ~22,000 users (20,000 APPROVED mentors + 2,000 learners), their
-- sessions, COMPLETED bookings and reviews.
--
-- NEVER run this against production, staging or any shared database.
-- It only INSERTs; it never drops or alters schema. Run it against a throwaway
-- schema that Flyway has already migrated:
--
--   mysql -u root -p -e "DROP DATABASE IF EXISTS mentorly_perf;
--                        CREATE DATABASE mentorly_perf CHARACTER SET utf8mb4
--                        COLLATE utf8mb4_unicode_ci;"
--   cd backend && TEST_MYSQL_URL='jdbc:mysql://localhost:3306/mentorly_perf?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC' \
--     mvn test -Pmysql-tests -Dtest=MySqlSchemaValidationTest      # runs Flyway from V1
--   mysql -u root -p mentorly_perf < scripts/perf/seed_mentors.sql
--
-- It is safe to re-run after dropping and re-creating the schema. Re-running on a
-- populated schema fails on the unique email/username keys by design.
--
-- Skill text deliberately includes SHORT tokens ("Go", "C", "R", "AI", "C++")
-- because innodb_ft_min_token_size = 3 makes FULLTEXT ignore two-character words —
-- that is the reason the search query needs a LIKE fallback (ITEM 3).
-- ============================================================================

SET SESSION cte_max_recursion_depth = 100000;

-- ── Learners first ──
-- NOTE: ids are NOT contiguous. Earlier migrations (V9, V39, V43) already seeded users,
-- so learner ids start wherever AUTO_INCREMENT had reached. Every mapping below is by
-- role and row number, never by arithmetic on the id.
INSERT INTO users (email, password_hash, role, full_name, enabled, created_at, last_active_at,
                   about_me, skills, company, headline, years_of_experience,
                   username, username_lower, profile_completed, verification_status,
                   email_verified, mentor_verified, message_privacy)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 2000)
SELECT CONCAT('perf.learner', n, '@example.test'),
       '$2a$10$perfseedperfseedperfseuJ8QdQ0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0',
       'LEARNER',
       CONCAT('Perf Learner ', n),
       1,
       NOW() - INTERVAL (n % 400) DAY,
       NOW() - INTERVAL (n % 30) DAY,
       CONCAT('Learner ', n, ' learning backend engineering, react and data structures.'),
       ELT(1 + (n % 4), 'Java, SQL', 'React, TypeScript', 'Python', 'Go, Docker'),
       NULL,
       CONCAT('Aspiring engineer #', n),
       1 + (n % 6),
       CONCAT('perf.learner', n),
       CONCAT('perf.learner', n),
       1, 'NOT_SUBMITTED', 1, 0, 'ANYONE'
FROM seq;

-- ── 20,000 APPROVED mentors ──
INSERT INTO users (email, password_hash, role, full_name, enabled, created_at, last_active_at,
                   about_me, skills, company, headline, years_of_experience,
                   username, username_lower, profile_completed, verification_status,
                   email_verified, mentor_verified, message_privacy, country)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 20000)
SELECT CONCAT('perf.mentor', n, '@example.test'),
       '$2a$10$perfseedperfseedperfseuJ8QdQ0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0',
       'MENTOR',
       CONCAT('Perf Mentor ', n),
       1,
       NOW() - INTERVAL (n % 700) DAY,
       NOW() - INTERVAL (n % 45) DAY,
       CONCAT('Mentor ', n,
              ' is a senior engineer with hands-on experience in distributed systems, ',
              'API design and data pipelines. I have mentored dozens of engineers in ',
              'java, spring boot, react developer workflows and cloud deployments.'),
       ELT(1 + (n % 8),
           'Go',
           'C',
           'C++',
           'R',
           'AI',
           'Java, Spring Boot, MySQL',
           'React, TypeScript, Node.js',
           'Python, Django, PostgreSQL'),
       ELT(1 + (n % 4), 'Acme Corp', 'Globex', 'Initech', 'Umbrella Labs'),
       CONCAT('Senior engineer and mentor #', n),
       3 + (n % 18),
       CONCAT('perf.mentor', n),
       CONCAT('perf.mentor', n),
       1, 'APPROVED', 1, 1, 'ANYONE',
       ELT(1 + (n % 5), 'IN', 'US', 'DE', 'GB', 'BR')
FROM seq;

-- ── Two sessions per mentor, at deliberately different prices ──
-- Cheap session: 20..139 ; premium session: 300..1299 . A mentor therefore owns
-- sessions on both sides of any mid-range price filter, which is exactly the
-- shape that exposes the two-EXISTS price-range bug (ITEM 2).
INSERT INTO sessions (mentor_id, title, description, session_type, start_time, end_time,
                      price_amount, status, session_status)
SELECT u.id,
       CONCAT('Intro session - mentor ', u.id),
       'A 60 minute introductory session covering goals and a learning plan.',
       'PUBLIC',
       NOW() + INTERVAL (u.id % 20) DAY,
       NOW() + INTERVAL (u.id % 20) DAY + INTERVAL 60 MINUTE,
       ROUND(20 + (u.id % 120), 2),
       'ACCEPTED',
       'SCHEDULED'
FROM users u
WHERE u.role = 'MENTOR';

INSERT INTO sessions (mentor_id, title, description, session_type, start_time, end_time,
                      price_amount, status, session_status)
SELECT u.id,
       CONCAT('Deep dive - mentor ', u.id),
       'A 90 minute deep dive with code review and a written follow-up.',
       'PUBLIC',
       NOW() + INTERVAL (u.id % 25) DAY,
       NOW() + INTERVAL (u.id % 25) DAY + INTERVAL 90 MINUTE,
       ROUND(300 + (u.id % 1000), 2),
       'PENDING',
       'SCHEDULED'
FROM users u
WHERE u.role = 'MENTOR';

-- ── One COMPLETED booking per session ──
SET @learner_count = (SELECT COUNT(*) FROM users WHERE role = 'LEARNER');

INSERT INTO bookings (session_id, learner_id, booking_status, payment_status)
SELECT s.id,
       l.id,
       'COMPLETED',
       'PAID'
FROM sessions s
JOIN users m ON m.id = s.mentor_id AND m.role = 'MENTOR'
JOIN (SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn
      FROM users WHERE role = 'LEARNER') l
  ON l.rn = 1 + ((s.mentor_id + s.id) % @learner_count);

-- ── Reviews for 90% of the mentors (10% have none, so the "no reviews"
--    default of 0.0 / 0 stays covered by the golden data) ──
INSERT INTO mentor_reviews (booking_id, mentor_id, learner_id, rating, comment, status)
SELECT DISTINCT b.id, s.mentor_id, b.learner_id, 1 + (b.id % 5),
       'Clear explanations and practical examples.', 'APPROVED'
FROM bookings b
JOIN sessions s ON s.id = b.session_id
WHERE s.mentor_id % 10 <> 0;

-- ── Result ──
SELECT 'users' AS entity, COUNT(*) AS rows_created FROM users
UNION ALL SELECT 'sessions', COUNT(*) FROM sessions
UNION ALL SELECT 'bookings', COUNT(*) FROM bookings
UNION ALL SELECT 'mentor_reviews', COUNT(*) FROM mentor_reviews;
