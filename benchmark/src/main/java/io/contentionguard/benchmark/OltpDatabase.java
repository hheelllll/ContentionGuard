package io.contentionguard.benchmark;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.contentionguard.verifier.HistoryVerifier;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

final class OltpDatabase implements AutoCloseable {
    static final LocalDate BASE_DATE = LocalDate.of(2026, 11, 25);
    private static final OffsetDateTime WINDOW_START = OffsetDateTime.parse("2026-11-01T00:00:00Z");
    private static final OffsetDateTime WINDOW_END = OffsetDateTime.parse("2100-01-01T00:00:00Z");
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-11-25T00:00:00Z");

    record Totals(long confirmed, long pending, long applications) {}
    record Stats(long commits, long rollbacks, long deadlocks) {
        Stats after(Stats previous) {
            return new Stats(commits - previous.commits, rollbacks - previous.rollbacks, deadlocks - previous.deadlocks);
        }
    }

    final Connection db;
    final String schema;
    final boolean keep;
    final OltpWorkload workload;

    OltpDatabase(OltpWorkload workload, boolean keep, int phase) throws SQLException {
        schema = "cg_phase" + phase + "_run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.workload = workload;
        this.keep = keep;
        db = LabDatabase.source("contentionguard-phase6-control").getConnection();
        try {
            LabDatabase.execute(db, "CREATE SCHEMA " + schema);
            db.setSchema(schema);
        } catch (SQLException failure) {
            db.close();
            throw failure;
        }
    }

    String load(SyntheticData.Scale scale, long seed, Path output) throws Exception {
        LabDatabase.execute(db, "SET TIME ZONE 'UTC'; SET DateStyle TO 'ISO, YMD'");
        long started = System.nanoTime();
        db.setAutoCommit(false);
        try {
            LabDatabase.execute(db, LabDatabase.sql("schema/001_schema.sql"));
            SyntheticData.load(db, scale, seed, BASE_DATE);
            var background = DatasetAudit.counts(db);
            if (background.students() != scale.students || background.courses() != scale.courses
                    || background.applications() != scale.applications) {
                throw new IllegalStateException("Unexpected Phase 4 background scale " + background);
            }
            seedActive(scale.periods + 1);
            LabDatabase.execute(db, LabDatabase.sql("indexes/create_group_a.sql"));
            verifyIndexes();
            LabDatabase.execute(db, """
                    CREATE TABLE phase6_initial_applications AS
                        SELECT application_id, status, decided_at, decided_by
                        FROM course_applications WHERE application_id > %d;
                    ALTER TABLE phase6_initial_applications ADD PRIMARY KEY (application_id);
                    CREATE TABLE phase6_initial_students AS
                        SELECT user_id, version FROM users WHERE user_id <= %d;
                    ALTER TABLE phase6_initial_students ADD PRIMARY KEY (user_id);
                    CREATE TABLE phase6_initial_courses AS
                        SELECT course_id, version FROM courses WHERE starts_with(course_id, 'P6_');
                    ALTER TABLE phase6_initial_courses ADD PRIMARY KEY (course_id);
                    """.formatted(scale.applications, workload.lastStudent));
            resetSequence();
            db.commit();
        } catch (Exception error) {
            db.rollback();
            throw error;
        } finally {
            db.setAutoCommit(true);
        }
        long loadNanos = System.nanoTime() - started;
        vacuum();
        String fingerprint = DatasetAudit.fingerprint(db);
        var counts = DatasetAudit.counts(db);
        try (var csv = new Csv(output, "dataset.csv", "scale,seed,base_date,schema,fingerprint,load_seconds,"
                + "background_students,background_courses,background_applications,total_students,total_admins,total_courses,"
                + "total_periods,total_applications,pending,confirmed,rejected,dropped,active_courses,active_seed_pending,"
                + "active_seed_confirmed,write_student_slice,window_start,window_end")) {
            long confirmed = workload.seeds.stream().filter(OltpWorkload.Seed::confirmed).count();
            csv.row(scale, seed, BASE_DATE, schema, fingerprint, loadNanos / 1e9, scale.students, scale.courses,
                    scale.applications, counts.students(), counts.admins(), counts.courses(), counts.periods(),
                    counts.applications(), counts.pending(), counts.confirmed(), counts.rejected(), counts.dropped(),
                    workload.courses.size(), workload.seeds.size() - confirmed, confirmed, workload.lastStudent,
                    WINDOW_START, WINDOW_END);
        }
        return fingerprint;
    }

    private void seedActive(int period) throws SQLException {
        try (var insert = db.prepareStatement("""
                INSERT INTO registration_periods (period_id, term_name, start_at, end_at, is_active)
                VALUES (?, 'Phase 6 active term', ?, ?, true)
                """)) {
            insert.setInt(1, period);
            insert.setObject(2, WINDOW_START);
            insert.setObject(3, WINDOW_END);
            insert.executeUpdate();
        }
        try (var insert = db.prepareStatement("""
                INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time, location, credits, capacity)
                VALUES (?, ?, ?, ?, ?, ?, 'Phase 6 Lab', ?, ?)
                """)) {
            for (var course : workload.courses.values()) {
                insert.setString(1, course.id());
                insert.setInt(2, period);
                insert.setString(3, course.id());
                insert.setInt(4, course.day());
                insert.setObject(5, course.start());
                insert.setObject(6, course.end());
                insert.setInt(7, course.credits());
                insert.setInt(8, course.capacity());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (var insert = db.prepareStatement("""
                INSERT INTO course_applications
                    (application_id, student_id, course_id, status, created_at, decided_at, decided_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            for (var row : workload.seeds) {
                insert.setLong(1, row.id());
                insert.setLong(2, row.student());
                insert.setString(3, row.course());
                insert.setString(4, row.confirmed() ? "Confirmed" : "Pending");
                insert.setObject(5, CREATED);
                insert.setObject(6, row.confirmed() ? CREATED.plusSeconds(1) : null);
                insert.setObject(7, row.confirmed() ? workload.admin : null);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        LabDatabase.execute(db, """
                SELECT setval(pg_get_serial_sequence('registration_periods','period_id'),
                              (SELECT max(period_id) FROM registration_periods))
                """);
    }

    void reset() throws SQLException {
        db.setAutoCommit(false);
        try {
            LabDatabase.execute(db, """
                    DELETE FROM course_applications WHERE application_id > %d;
                    UPDATE course_applications target SET status = baseline.status, decided_at = baseline.decided_at,
                        decided_by = baseline.decided_by
                    FROM phase6_initial_applications baseline
                    WHERE target.application_id = baseline.application_id
                      AND (target.status, target.decided_at, target.decided_by)
                          IS DISTINCT FROM (baseline.status, baseline.decided_at, baseline.decided_by);
                    UPDATE users target SET version = baseline.version
                    FROM phase6_initial_students baseline
                    WHERE target.user_id = baseline.user_id AND target.version <> baseline.version;
                    UPDATE courses target SET version = baseline.version
                    FROM phase6_initial_courses baseline
                    WHERE target.course_id = baseline.course_id AND target.version <> baseline.version;
                    """.formatted(workload.lastApplication));
            resetSequence();
            db.commit();
        } catch (SQLException error) {
            db.rollback();
            throw error;
        } finally {
            db.setAutoCommit(true);
        }
        vacuum();
        verifyIndexes();
    }

    private void resetSequence() throws SQLException {
        LabDatabase.execute(db, "SELECT setval(pg_get_serial_sequence('course_applications','application_id'), "
                + workload.lastApplication + ")");
    }

    private void vacuum() throws SQLException {
        LabDatabase.execute(db, "VACUUM (ANALYZE) courses, users, course_applications");
    }

    void verifyIndexes() throws SQLException {
        var actual = DatasetAudit.indexes(db).stream().map(DatasetAudit.Index::name)
                .filter(name -> name.startsWith("idx_applications_") || name.equals("uq_active_student_course"))
                .sorted().toList();
        if (!actual.equals(List.of("idx_applications_course_status", "idx_applications_student_status",
                "uq_active_student_course"))) {
            throw new IllegalStateException("Expected IDX1 plus active uniqueness, got " + actual);
        }
    }

    Totals totals() throws SQLException {
        return LabDatabase.list(db, """
                SELECT count(*) FILTER (WHERE status = 'Confirmed'), count(*) FILTER (WHERE status = 'Pending'), count(*)
                FROM course_applications
                """, rs -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3))).getFirst();
    }

    Stats stats() throws SQLException {
        return LabDatabase.list(db,
                "SELECT xact_commit, xact_rollback, deadlocks FROM pg_stat_database WHERE datname = current_database()",
                rs -> new Stats(rs.getLong(1), rs.getLong(2), rs.getLong(3))).getFirst();
    }

    static HikariDataSource pool(String schema, int size) {
        var configuration = new HikariConfig();
        var source = LabDatabase.source("contentionguard-phase6-worker");
        source.setCurrentSchema(schema);
        configuration.setDataSource(source);
        configuration.setPoolName("oltp-" + schema);
        configuration.setMaximumPoolSize(size);
        configuration.setMinimumIdle(0);
        configuration.setConnectionTimeout(10_000);
        configuration.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        return new HikariDataSource(configuration);
    }

    @Override
    public void close() throws SQLException {
        try (db) {
            if (!keep) {
                db.setSchema("pg_catalog");
                LabDatabase.execute(db, "DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    boolean conserved(Totals actual, Totals initial, HistoryVerifier.Counts counts) {
        return actual.confirmed() == initial.confirmed() + counts.committedApprovals() - counts.committedDrops()
                && actual.pending() == initial.pending() + counts.committedApplies() - counts.committedApprovals()
                - counts.committedRejections()
                && actual.applications() == initial.applications() + counts.committedApplies();
    }
}
