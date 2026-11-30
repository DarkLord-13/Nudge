/**
 * JPA mappings and database access for Nudge.
 *
 * <p>Flyway owns the schema; Hibernate only validates it. Repositories expose business-named
 * operations rather than leaking SQL into HTTP handlers. PostgreSQL-native queries are reserved
 * for conflict-safe inserts and atomic, skip-locked queue operations.
 */
package com.example.nudge.persistence;
