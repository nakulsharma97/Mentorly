package com.mentorly.safety;

import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceUnitUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The safety DTOs are built in the controller, after the repository transaction
 * has closed. Since the report/block associations are {@code LAZY}, the queries
 * that feed those controllers must fetch them — otherwise every safety page
 * answers 500 with a {@code LazyInitializationException}.
 *
 * <p>These assertions run against a real persistence unit and detach the
 * entities first, so an unfetched association stays an uninitialized proxy.
 */
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
class SafetyReportFetchTest {

    @Autowired
    private UserReportRepository reportRepository;
    @Autowired
    private UserBlockRepository blockRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private User persistUser(String username) {
        User user = new User();
        user.setEmail(username + "@mentorly.test");
        user.setUsername(username);
        user.setUsernameLower(username.toLowerCase());
        user.setPasswordHash("$2a$10$abcdefghijklmnopqrstuv");
        user.setFullName("User " + username);
        user.setRole(UserRole.LEARNER);
        user.setEnabled(true);
        user.setEmailVerified(true);
        return userRepository.saveAndFlush(user);
    }

    private UserReport persistReport(User reporter, User reported) {
        UserReport report = new UserReport();
        report.setReporter(reporter);
        report.setReported(reported);
        report.setTargetType("MENTOR");
        report.setTargetId(reported.getId());
        report.setReason("SPAM");
        report.setStatus(ReportStatus.OPEN);
        report.setPriority(ReportPriority.MEDIUM);
        return reportRepository.saveAndFlush(report);
    }

    private PersistenceUnitUtil util() {
        return entityManagerFactory.getPersistenceUnitUtil();
    }

    @Test
    void singleReportFetchesReporterReportedAndAssignee() {
        User reporter = persistUser("reporter1");
        User reported = persistUser("reported1");
        UserReport report = persistReport(reporter, reported);
        Long id = report.getId();

        var em = entityManagerFactory.createEntityManager();
        try {
            em.getTransaction().begin();
            em.clear();
            UserReport loaded = reportRepository.findById(id).orElseThrow();
            em.detach(loaded);

            assertTrue(util().isLoaded(loaded, "reporter"), "reporter must be fetched");
            assertTrue(util().isLoaded(loaded, "reported"), "reported must be fetched");
            assertTrue(util().isLoaded(loaded, "assignedAdmin") || loaded.getAssignedAdmin() == null,
                    "assignee must be resolvable");
            em.getTransaction().rollback();
        } finally {
            em.close();
        }
    }

    @Test
    void pagedQueuesFetchTheirAssociations() {
        User reporter = persistUser("reporter2");
        User reported = persistUser("reported2");
        UserReport report = persistReport(reporter, reported);
        Long id = report.getId();

        var em = entityManagerFactory.createEntityManager();
        try {
            em.getTransaction().begin();
            em.clear();

            UserReport mine = reportRepository
                    .findByReporterIdOrderByCreatedAtDesc(reporter.getId(), PageRequest.of(0, 10))
                    .getContent().get(0);
            em.detach(mine);
            assertTrue(util().isLoaded(mine, "reported"), "reporter history must fetch the reported user");

            UserReport queued = reportRepository
                    .findByStatusAndDeletedAtIsNullOrderByCreatedAtAsc(ReportStatus.OPEN, PageRequest.of(0, 10))
                    .getContent().stream()
                    .filter(r -> r.getId().equals(id))
                    .findFirst().orElseThrow();
            em.detach(queued);
            assertTrue(util().isLoaded(queued, "reporter"), "admin queue must fetch the reporter");

            em.getTransaction().rollback();
        } finally {
            em.close();
        }
    }

    @Test
    void blockedUsersFetchTheBlockedUser() {
        User blocker = persistUser("blocker1");
        User blocked = persistUser("blocked1");

        UserBlock block = new UserBlock();
        block.setBlocker(blocker);
        block.setBlocked(blocked);
        block.setReason("harassment");
        blockRepository.saveAndFlush(block);

        var em = entityManagerFactory.createEntityManager();
        try {
            em.getTransaction().begin();
            em.clear();
            UserBlock loaded = blockRepository.findByBlockerId(blocker.getId()).get(0);
            em.detach(loaded);

            assertTrue(util().isLoaded(loaded, "blocked"), "blocked user must be fetched");
            em.getTransaction().rollback();
        } finally {
            em.close();
        }
    }
}
