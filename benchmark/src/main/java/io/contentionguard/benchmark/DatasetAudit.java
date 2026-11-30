package io.contentionguard.benchmark;

import org.postgresql.PGConnection;

import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

final class DatasetAudit {
    record Counts(long students, long admins, long courses, long periods, long applications, long pending,
                  long confirmed, long rejected, long dropped, long studentsWithApplications) {}
    record Distribution(long emptyCourses, long min, long median, long p95, long max) {}
    record Checks(long capacity, long timetable, long credits, long activeUnique, long window, long decisionFields) {}
    record Relation(String table, long heapBytes, long indexBytes, long totalBytes) {}
    record Index(String table, String name, long bytes) {}

    private DatasetAudit() {
    }

    static Counts counts(Connection db) throws SQLException {
        return LabDatabase.list(db, """
                SELECT (SELECT count(*) FROM users WHERE role = 'STUDENT'),
                       (SELECT count(*) FROM users WHERE role = 'ADMIN'),
                       (SELECT count(*) FROM courses),
                       (SELECT count(*) FROM registration_periods),
                       count(*), count(*) FILTER (WHERE status = 'Pending'),
                       count(*) FILTER (WHERE status = 'Confirmed'), count(*) FILTER (WHERE status = 'Rejected'),
                       count(*) FILTER (WHERE status = 'Dropped'), count(DISTINCT student_id)
                FROM course_applications
                """, r -> new Counts(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5),
                r.getLong(6), r.getLong(7), r.getLong(8), r.getLong(9), r.getLong(10))).getFirst();
    }

    static Distribution distribution(Connection db) throws SQLException {
        return LabDatabase.list(db, """
                SELECT count(*) FILTER (WHERE n = 0), min(n), percentile_disc(0.5) WITHIN GROUP (ORDER BY n),
                       percentile_disc(0.95) WITHIN GROUP (ORDER BY n), max(n)
                FROM (SELECT count(a.application_id) AS n
                      FROM courses AS c LEFT JOIN course_applications AS a USING (course_id)
                      GROUP BY c.course_id) AS counts
                """, r -> new Distribution(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5))).getFirst();
    }

    static Checks validate(Connection db, SyntheticData.Scale scale, Counts counts, Distribution distribution)
            throws SQLException {
        if (counts.students() != scale.students || counts.admins() != scale.admins || counts.courses() != scale.courses
                || counts.periods() != scale.periods || counts.applications() != scale.applications) {
            throw new IllegalStateException(scale + " record counts differ: " + counts);
        }
        if (counts.pending() == 0 || counts.confirmed() == 0 || counts.rejected() == 0 || counts.dropped() == 0
                || distribution.emptyCourses() == 0 || distribution.max() <= distribution.median()) {
            throw new IllegalStateException(scale + " lacks the expected range of states or course activity");
        }
        var checks = LabDatabase.list(db, """
                WITH confirmed AS MATERIALIZED (
                    SELECT a.application_id, a.student_id, c.course_id, c.period_id, c.capacity, c.credits,
                           c.day_of_week, c.start_time, c.end_time
                    FROM course_applications AS a JOIN courses AS c USING (course_id)
                    WHERE a.status = 'Confirmed'
                )
                SELECT
                    (SELECT count(*) FROM (SELECT course_id FROM confirmed
                         GROUP BY course_id, capacity HAVING count(*) > capacity) AS over_capacity),
                    (SELECT count(*) FROM confirmed AS a JOIN confirmed AS b
                         ON a.student_id = b.student_id AND a.period_id = b.period_id
                         AND a.day_of_week = b.day_of_week AND a.application_id < b.application_id
                         AND a.start_time < b.end_time AND b.start_time < a.end_time),
                    (SELECT count(*) FROM (SELECT a.student_id, a.period_id FROM confirmed AS a
                         JOIN users AS u ON u.user_id = a.student_id GROUP BY a.student_id, a.period_id, u.max_credits
                         HAVING sum(a.credits) > u.max_credits) AS over_credits),
                    (SELECT count(*) FROM (SELECT student_id, course_id FROM course_applications
                         WHERE status IN ('Pending', 'Confirmed') GROUP BY student_id, course_id
                         HAVING count(*) > 1) AS active_duplicates),
                    (SELECT count(*) FROM course_applications AS a JOIN courses AS c USING (course_id)
                         JOIN registration_periods AS p USING (period_id)
                         WHERE NOT p.is_active OR a.created_at < p.start_at OR a.created_at >= p.end_at
                         OR a.decided_at < p.start_at OR a.decided_at >= p.end_at),
                    (SELECT count(*) FROM course_applications AS a JOIN users AS s ON s.user_id = a.student_id
                         LEFT JOIN users AS d ON d.user_id = a.decided_by
                         WHERE s.role <> 'STUDENT' OR a.created_at < s.created_at
                         OR (a.status = 'Pending' AND (a.decided_at IS NOT NULL OR a.decided_by IS NOT NULL))
                         OR (a.status <> 'Pending' AND
                             (a.decided_at IS NULL OR a.decided_at <= a.created_at OR d.role IS DISTINCT FROM 'ADMIN'
                              OR a.decided_at < d.created_at)))
                """, r -> new Checks(r.getLong(1), r.getLong(2), r.getLong(3),
                r.getLong(4), r.getLong(5), r.getLong(6))).getFirst();
        if (!checks.equals(new Checks(0, 0, 0, 0, 0, 0))) {
            throw new IllegalStateException(scale + " synthetic data violations: " + checks);
        }
        boolean sequences = LabDatabase.list(db, """
                SELECT (SELECT last_value FROM users_user_id_seq) = (SELECT max(user_id) FROM users)
                   AND (SELECT last_value FROM registration_periods_period_id_seq) = (SELECT max(period_id) FROM registration_periods)
                   AND (SELECT last_value FROM course_applications_application_id_seq) = (SELECT max(application_id) FROM course_applications)
                """, row -> row.getBoolean(1)).getFirst();
        if (!sequences) throw new IllegalStateException(scale + " sequences do not match the synthetic keys");
        return checks;
    }

    static String fingerprint(Connection db) throws SQLException, IOException, NoSuchAlgorithmException {
        var digest = MessageDigest.getInstance("SHA-256");
        var copy = db.unwrap(PGConnection.class).getCopyAPI();
        try (var out = new DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
            for (String[] table : new String[][]{
                    {"users", "user_id"}, {"registration_periods", "period_id"},
                    {"courses", "course_id"}, {"course_applications", "application_id"}}) {
                out.write((table[0] + "\n").getBytes(UTF_8));
                copy.copyOut("COPY (SELECT * FROM " + table[0] + " ORDER BY " + table[1] + ") TO STDOUT", out);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static List<Relation> relations(Connection db) throws SQLException {
        return LabDatabase.list(db, """
                SELECT c.relname, pg_relation_size(c.oid), pg_indexes_size(c.oid), pg_total_relation_size(c.oid)
                FROM pg_class AS c JOIN pg_namespace AS n ON n.oid = c.relnamespace
                WHERE c.relkind = 'r' AND n.nspname = current_schema() ORDER BY c.relname
                """, r -> new Relation(r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4)));
    }

    static List<Index> indexes(Connection db) throws SQLException {
        return LabDatabase.list(db, """
                SELECT t.relname, i.relname, pg_relation_size(i.oid)
                FROM pg_index AS x JOIN pg_class AS t ON t.oid = x.indrelid
                JOIN pg_class AS i ON i.oid = x.indexrelid JOIN pg_namespace AS n ON n.oid = t.relnamespace
                WHERE n.nspname = current_schema() ORDER BY t.relname, i.relname
                """, r -> new Index(r.getString(1), r.getString(2), r.getLong(3)));
    }
}
