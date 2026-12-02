package com.mentorly.admin;

import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The full reset must clear every user-data table. Enumerating them by hand rots
 * as soon as a new entity is added, so this guard derives the table names from
 * the JPA entities themselves.
 */
class AdminResetServiceTableCoverageTest {

    /** System configuration that a full reset deliberately keeps. */
    private static final Set<String> PRESERVED = Set.of(
            "skills", "admin_settings", "admin_notif_preferences");

    @Test
    void everyEntityTableIsClearedUnlessExplicitlyPreserved() throws Exception {
        Set<String> entityTables = entityTableNames();
        Set<String> cleared = resetTableNames();

        List<String> forgotten = entityTables.stream()
                .filter(table -> !PRESERVED.contains(table) && !cleared.contains(table))
                .sorted()
                .toList();

        assertTrue(forgotten.isEmpty(),
                "AdminResetService does not clear these entity tables: " + forgotten);
    }

    @Test
    void resetListHasNoDuplicates() throws Exception {
        List<String> tables = resetTableNamesInOrder();
        Set<String> unique = new TreeSet<>(tables);

        assertTrue(unique.size() == tables.size(),
                "AdminResetService repeats a table: " + tables);
    }

    private Set<String> entityTableNames() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(jakarta.persistence.Entity.class));

        Set<String> names = new TreeSet<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("com.mentorly")) {
            Class<?> entity = Class.forName(definition.getBeanClassName());
            Table table = entity.getAnnotation(Table.class);
            if (table != null && !table.name().isBlank()) {
                names.add(table.name());
            }
        }
        assertTrue(!names.isEmpty(), "No @Entity @Table classes were discovered");
        return names;
    }

    private Set<String> resetTableNames() throws Exception {
        return new TreeSet<>(resetTableNamesInOrder());
    }

    @SuppressWarnings("unchecked")
    private List<String> resetTableNamesInOrder() throws Exception {
        Field field = AdminResetService.class.getDeclaredField("ALL_TABLES_IN_DELETION_ORDER");
        field.setAccessible(true);
        return Arrays.asList((String[]) field.get(null));
    }
}
