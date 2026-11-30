-- JDBC parameter 1: course_id (varchar).
SELECT a.*, u.full_name AS student_name, c.title AS course_title
FROM course_applications AS a
JOIN users AS u ON u.user_id = a.student_id
JOIN courses AS c ON c.course_id = a.course_id
WHERE a.course_id = ? AND a.status = 'Confirmed'
ORDER BY a.application_id;
