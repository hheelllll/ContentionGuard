CREATE INDEX idx_applications_course_status ON course_applications (course_id, status);
CREATE INDEX idx_applications_student_status ON course_applications (student_id, status);
