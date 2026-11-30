-- JDBC parameters: 1 = student_id (bigint), 2 = period_id (integer).
SELECT COALESCE(SUM(c.credits), 0) AS confirmed_credits
FROM course_applications AS a
JOIN courses AS c USING (course_id)
WHERE a.student_id = ? AND c.period_id = ? AND a.status = 'Confirmed';
