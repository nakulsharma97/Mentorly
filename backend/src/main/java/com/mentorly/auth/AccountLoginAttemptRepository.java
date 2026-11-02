package com.mentorly.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * Spring Data repository for {@code AccountLoginAttempt} persistence.
 */
public interface AccountLoginAttemptRepository extends JpaRepository<AccountLoginAttempt, Long> {

    /** One row per account / unresolvable identifier. */
    Optional<AccountLoginAttempt> findByIdentifier(String identifier);

    /** Clears the counter after a successful login. */
    @Modifying
    @Query("DELETE FROM AccountLoginAttempt a WHERE a.identifier = :identifier")
    int deleteByIdentifier(@Param("identifier") String identifier);
}
