-- JDBC parameter 1: course IDs (varchar[]). SQL NULL selects all, an empty array selects none.
SELECT c.course_id, c.title, c.capacity,
       COUNT(a.application_id) FILTER (WHERE a.status = 'Confirmed') AS confirmed_count,
       COUNT(a.application_id) FILTER (WHERE a.status = 'Pending') AS pending_count
FROM courses AS c
CROSS JOIN (VALUES (CAST(? AS varchar[]))) AS filter(course_ids)
LEFT JOIN course_applications AS a ON a.course_id = c.course_id
WHERE filter.course_ids IS NULL OR c.course_id = ANY (filter.course_ids)
GROUP BY c.course_id, c.title, c.capacity
ORDER BY c.course_id;
