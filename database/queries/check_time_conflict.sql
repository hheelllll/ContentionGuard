-- JDBC parameters: 1 = student_id (bigint), 2 = target course_id (varchar).
SELECT EXISTS (
    SELECT 1
    FROM course_applications AS a
    JOIN courses AS c_existing ON c_existing.course_id = a.course_id
    JOIN courses AS c_target ON c_target.period_id = c_existing.period_id
    WHERE a.student_id = ?
      AND c_target.course_id = ?
      AND c_existing.course_id <> c_target.course_id
      AND a.status = 'Confirmed'
      AND c_existing.day_of_week = c_target.day_of_week
      AND c_existing.start_time < c_target.end_time
      AND c_target.start_time < c_existing.end_time
) AS has_conflict;
