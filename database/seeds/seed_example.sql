-- CSC3170 Example Set, pp. 8–9. zhen001 is registered in C01.
INSERT INTO users (username, password_hash, full_name, role, created_at)
SELECT fixture.username, fixture.password_hash, fixture.full_name, fixture.role,
       ((:'base_date'::date - 2)::timestamp AT TIME ZONE 'Asia/Shanghai')
FROM (VALUES
    ('jia001', 'pbkdf2-sha256$100000$T2NAbcggLL/tkzBIIisagw==$blOC+Uxc74qla6Dz0sGn9dMJBoOze1MdgdNV93R9qw0=', 'Laoshi Jia', 'ADMIN'),
    ('seed_s1', 'pbkdf2-sha256$100000$Myd/bpykYO8nM61vwQRmXQ==$kJyTu94jdFC1yK5ZrdLMT+HM4jgRwIrZ2STEUy/WVJY=', 'Seed Student 1', 'STUDENT')
) AS fixture(username, password_hash, full_name, role)
ORDER BY fixture.username;

WITH period AS (
    INSERT INTO registration_periods (term_name, start_at, end_at)
    VALUES ('Example Set',
            ((:'base_date'::date - INTERVAL '1 day')::timestamp AT TIME ZONE 'Asia/Shanghai'),
            ((:'base_date'::date + INTERVAL '8 days')::timestamp AT TIME ZONE 'Asia/Shanghai'))
    RETURNING period_id
)
INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time, location, credits, capacity)
SELECT fixture.course_id, period.period_id, fixture.title, fixture.day_of_week,
       fixture.start_time, fixture.end_time, fixture.location, 3, fixture.capacity
FROM (VALUES
    ('C101', 'Database Systems', 1, TIME '09:00', TIME '10:30', 'Teaching Building 101', 2),
    ('C102', 'Cloud Computing', 1, TIME '10:00', TIME '11:30', 'Teaching Building 102', 3),
    ('C103', 'Computer Networks', 2, TIME '14:00', TIME '15:30', 'Teaching Building 103', 3),
    ('C104', 'Operating Systems', 3, TIME '09:00', TIME '10:30', 'Teaching Building 104', 1)
) AS fixture(course_id, title, day_of_week, start_time, end_time, location, capacity)
CROSS JOIN period;

INSERT INTO course_applications (student_id, course_id, status, created_at, decided_at, decided_by)
SELECT student.user_id, fixture.course_id, 'Confirmed',
       ((:'base_date'::date - 1 + TIME '09:00') AT TIME ZONE 'Asia/Shanghai'),
       ((:'base_date'::date - 1 + TIME '09:05') AT TIME ZONE 'Asia/Shanghai'),
       admin.user_id
FROM (VALUES ('C101'), ('C104')) AS fixture(course_id)
CROSS JOIN users AS student
CROSS JOIN users AS admin
WHERE student.username = 'seed_s1' AND admin.username = 'jia001'
ORDER BY fixture.course_id;
