CREATE INDEX idx_applications_confirmed_student ON course_applications (student_id, course_id)
WHERE status = 'Confirmed';
CREATE INDEX idx_applications_pending_course ON course_applications (course_id)
WHERE status = 'Pending';
