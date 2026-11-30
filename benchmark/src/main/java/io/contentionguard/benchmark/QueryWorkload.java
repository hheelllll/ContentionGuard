package io.contentionguard.benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

final class QueryWorkload {
    static final ObjectMapper JSON = new ObjectMapper();

    enum Query {
        Q1("check_time_conflict.sql", "student_id", "course_id"),
        Q2("student_applications.sql", "student_id"),
        Q3("course_pending_applications.sql", "course_id"),
        Q4("enrollment_statistics.sql", "course_ids"),
        Q5("student_confirmed_credits.sql", "student_id", "period_id"),
        Q6("course_confirmed_students.sql", "course_id");

        private final String file;
        private final String[] fields;

        Query(String file, String... fields) {
            this.file = file;
            this.fields = fields;
        }
    }

    record Scenario(Query query, String name, String sql, Object... args) {
        String parameters() throws IOException {
            var bindings = new LinkedHashMap<String, Object>();
            for (int i = 0; i < args.length; i++) bindings.put(query.fields[i], args[i]);
            return JSON.writeValueAsString(bindings);
        }

        void bind(PreparedStatement statement) throws SQLException {
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof String[] ids) {
                    var array = statement.getConnection().createArrayOf("varchar", ids);
                    try {
                        statement.setArray(i + 1, array);
                    } finally {
                        array.free();
                    }
                } else {
                    statement.setObject(i + 1, args[i]);
                }
            }
        }
    }

    record Result(long rows, String sha256, String scalar) {}

    private QueryWorkload() {
    }

    static List<Scenario> scenarios(Connection db, SyntheticData.Scale scale) throws SQLException, IOException {
        var byStudent = LabDatabase.list(db, """
                SELECT student_id FROM course_applications GROUP BY student_id ORDER BY count(*), student_id
                """, r -> r.getLong(1));
        var byPending = coursesByStatus(db, "Pending");
        var byConfirmed = coursesByStatus(db, "Confirmed");
        String empty = LabDatabase.list(db, """
                SELECT c.course_id FROM courses AS c LEFT JOIN course_applications AS a USING (course_id)
                WHERE a.application_id IS NULL ORDER BY c.course_id LIMIT 1
                """, r -> r.getString(1)).getFirst();
        var credits = LabDatabase.list(db, """
                SELECT a.student_id FROM course_applications AS a JOIN courses AS c USING (course_id)
                WHERE a.status = 'Confirmed' AND c.period_id = ?
                GROUP BY a.student_id ORDER BY sum(c.credits), a.student_id
                """, r -> r.getLong(1), scale.periods);

        var sql = new LinkedHashMap<Query, String>();
        for (var query : Query.values()) sql.put(query, LabDatabase.sql("queries/" + query.file));
        var cases = new ArrayList<Scenario>();
        cases.add(new Scenario(Query.Q1, "conflict", sql.get(Query.Q1), 1L, SyntheticData.courseId(2 * scale.periods)));
        cases.add(new Scenario(Query.Q1, "clear", sql.get(Query.Q1), 1L, SyntheticData.courseId(3 * scale.periods)));
        cases.add(new Scenario(Query.Q2, "typical", sql.get(Query.Q2), median(byStudent)));
        cases.add(new Scenario(Query.Q2, "heavy", sql.get(Query.Q2), byStudent.getLast()));
        cases.add(new Scenario(Query.Q3, "typical", sql.get(Query.Q3), median(byPending)));
        cases.add(new Scenario(Query.Q3, "hot", sql.get(Query.Q3), byPending.getLast()));
        cases.add(new Scenario(Query.Q4, "single", sql.get(Query.Q4), (Object) new String[]{byPending.getLast()}));
        cases.add(new Scenario(Query.Q4, "empty", sql.get(Query.Q4), (Object) new String[]{empty}));
        cases.add(new Scenario(Query.Q4, "all", sql.get(Query.Q4), (Object) null));
        cases.add(new Scenario(Query.Q5, "typical", sql.get(Query.Q5), median(credits), scale.periods));
        cases.add(new Scenario(Query.Q5, "heavy", sql.get(Query.Q5), credits.getLast(), scale.periods));
        cases.add(new Scenario(Query.Q6, "typical", sql.get(Query.Q6), median(byConfirmed)));
        cases.add(new Scenario(Query.Q6, "hot", sql.get(Query.Q6), byConfirmed.getLast()));
        return List.copyOf(cases);
    }

    private static List<String> coursesByStatus(Connection db, String status) throws SQLException {
        return LabDatabase.list(db, """
                SELECT course_id FROM course_applications WHERE status = ?
                GROUP BY course_id ORDER BY count(*), course_id
                """, r -> r.getString(1), status);
    }

    private static <T> T median(List<T> ordered) {
        return ordered.get((ordered.size() - 1) / 2);
    }

    static Result select(Connection db, Scenario scenario) throws SQLException, IOException, NoSuchAlgorithmException {
        var digest = MessageDigest.getInstance("SHA-256");
        long count = 0;
        String scalar = "";
        try (var statement = db.prepareStatement(scenario.sql());
             var hash = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            scenario.bind(statement);
            try (var rows = statement.executeQuery()) {
                int columns = rows.getMetaData().getColumnCount();
                hash.writeInt(columns);
                while (rows.next()) {
                    count++;
                    for (int i = 1; i <= columns; i++) {
                        String value = rows.getString(i);
                        hash.writeBoolean(value != null);
                        if (value != null) hash.writeUTF(value);
                    }
                    if (scenario.query() == Query.Q1) scalar = Boolean.toString(rows.getBoolean(1));
                    if (scenario.query() == Query.Q5) scalar = rows.getString(1);
                }
            }
        }
        return new Result(count, HexFormat.of().formatHex(digest.digest()), scalar);
    }
}
