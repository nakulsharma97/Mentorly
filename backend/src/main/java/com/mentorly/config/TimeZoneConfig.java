package com.mentorly.config;

import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;

import java.util.TimeZone;

/**
 * Pins the JVM default zone to UTC.
 *
 * <p>Every timestamp the application persists is a UTC instant (the JDBC URLs
 * also pass {@code serverTimezone=UTC}), but the code calls
 * {@link java.time.OffsetDateTime#now()} in hundreds of places. On a host whose
 * system zone is not UTC, those values carry a local offset: instant comparisons
 * stay correct, yet anything that derives a calendar day or month from them —
 * analytics buckets, "today" counters, month labels — is attributed to the
 * wrong day near midnight and to the wrong month near a month boundary.
 *
 * <p>Instantiating this configuration inside Spring (rather than only in
 * {@code main}) makes tests and any embedding runtime behave identically.
 */
@Configuration
public class TimeZoneConfig {

    @PostConstruct
    void pinDefaultZoneToUtc() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }
}
