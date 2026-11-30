package io.contentionguard.verifier;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;

public final class InvariantChecker {
    private InvariantChecker() {}

    /** All six checks share the PostgreSQL snapshot of one SQL statement. */
    public static InvariantReport check(Connection db, String schema) throws SQLException {
        String prefix = Database.identifier(schema) + ".";
        return new InvariantReport(Database.list(db, """
                WITH confirmed AS MATERIALIZED (
                    SELECT a.application_id, a.student_id, c.course_id, c.capacity,
                           c.period_id, c.credits, c.day_of_week, c.start_time, c.end_time
                    FROM %1$scourse_applications AS a JOIN %1$scourses AS c USING (course_id)
                    WHERE a.status = 'Confirmed'
                ), violations AS MATERIALIZED (
                    SELECT 'I1' AS invariant, course_id::text AS sample_key
                    FROM confirmed GROUP BY course_id, capacity HAVING count(*) > capacity
                    UNION ALL
                    SELECT 'I2', concat_ws('/', a.student_id, a.period_id, a.course_id, b.course_id,
                                           a.application_id, b.application_id)
                    FROM confirmed AS a JOIN confirmed AS b
                      ON a.student_id = b.student_id AND a.period_id = b.period_id
                      AND a.day_of_week = b.day_of_week AND a.course_id <> b.course_id
                      AND a.application_id < b.application_id
                      AND a.start_time < b.end_time AND b.start_time < a.end_time
                    UNION ALL
                    SELECT 'I3', concat_ws('/', a.student_id, a.period_id)
                    FROM confirmed AS a JOIN %1$susers AS u ON u.user_id = a.student_id
                    GROUP BY a.student_id, a.period_id, u.max_credits HAVING sum(a.credits) > u.max_credits
                    UNION ALL
                    SELECT 'I4', concat_ws('/', student_id, course_id)
                    FROM %1$scourse_applications WHERE status IN ('Pending', 'Confirmed')
                    GROUP BY student_id, course_id HAVING count(*) > 1
                    UNION ALL
                    SELECT 'I5', a.application_id::text
                    FROM %1$scourse_applications AS a JOIN %1$scourses AS c USING (course_id)
                    JOIN %1$sregistration_periods AS p USING (period_id)
                    WHERE a.created_at < p.start_at OR a.created_at >= p.end_at
                       OR a.decided_at < p.start_at OR a.decided_at >= p.end_at
                    UNION ALL
                    SELECT 'I6', a.application_id::text
                    FROM %1$scourse_applications AS a JOIN %1$susers AS s ON s.user_id = a.student_id
                    LEFT JOIN %1$susers AS d ON d.user_id = a.decided_by
                    WHERE s.role <> 'STUDENT'
                       OR (a.status = 'Pending' AND (a.decided_at IS NOT NULL OR a.decided_by IS NOT NULL))
                       OR (a.status IN ('Confirmed', 'Rejected', 'Dropped')
                           AND (a.decided_at IS NULL OR a.decided_at < a.created_at OR d.role IS DISTINCT FROM 'ADMIN'))
                )
                SELECT i.invariant, (SELECT count(*) FROM violations AS v WHERE v.invariant = i.invariant),
                    ARRAY(SELECT v.sample_key FROM violations AS v WHERE v.invariant = i.invariant
                          ORDER BY v.sample_key COLLATE "C" LIMIT 10)
                FROM (VALUES ('I1'), ('I2'), ('I3'), ('I4'), ('I5'), ('I6')) AS i(invariant)
                ORDER BY i.invariant
                """.formatted(prefix), row -> {
            var samples = row.getArray(3);
            try {
                return new InvariantReport.Check(row.getString(1), row.getLong(2),
                        Arrays.asList((String[]) samples.getArray()));
            } finally {
                samples.free();
            }
        }));
    }
}
