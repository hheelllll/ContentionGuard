-- JDBC parameters: 1 = student_id (bigint), 2 = course_id (varchar),
-- 3 = database window-validation time (timestamptz).
INSERT INTO course_applications (student_id, course_id, status, created_at)
VALUES (?, ?, 'Pending', ?)
RETURNING application_id, status, created_at;
