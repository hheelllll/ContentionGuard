-- CSC3170 Test Set, p. 6.
INSERT INTO users (username, password_hash, full_name, role, created_at)
SELECT fixture.username, fixture.password_hash, fixture.full_name, fixture.role,
       ((:'base_date'::date - 2)::timestamp AT TIME ZONE 'Asia/Shanghai')
FROM (VALUES
    ('jia001', 'pbkdf2-sha256$100000$T2NAbcggLL/tkzBIIisagw==$blOC+Uxc74qla6Dz0sGn9dMJBoOze1MdgdNV93R9qw0=', 'Laoshi Jia', 'ADMIN'),
    ('zhen001', 'pbkdf2-sha256$100000$TcEYn0j3XayM5+uvzmXbLA==$edhdteEnfwKgwuvt0ECpL++aYoIceBQ/PvZzB97Tmp4=', 'Xuesheng Zhen', 'STUDENT'),
    ('seed_s1', 'pbkdf2-sha256$100000$Myd/bpykYO8nM61vwQRmXQ==$kJyTu94jdFC1yK5ZrdLMT+HM4jgRwIrZ2STEUy/WVJY=', 'Seed Student 1', 'STUDENT'),
    ('seed_s2', 'pbkdf2-sha256$100000$YCS8AVVPjAxTZ9wZO6yCFQ==$r1BAiPK6hg+ab2q84Tcsis13jWKx/ekul8up98MdtQ4=', 'Seed Student 2', 'STUDENT'),
    ('seed_s3', 'pbkdf2-sha256$100000$qGb23QB7EItUAKawpIF5Iw==$KmPi/6J+w675KF6czOY85Zft6goz2rQgie68yv9s0RE=', 'Seed Student 3', 'STUDENT')
) AS fixture(username, password_hash, full_name, role)
ORDER BY fixture.username;

WITH period AS (
    INSERT INTO registration_periods (term_name, start_at, end_at)
    VALUES ('Demo Test Set',
            ((:'base_date'::date - INTERVAL '1 day')::timestamp AT TIME ZONE 'Asia/Shanghai'),
            ((:'base_date'::date + INTERVAL '8 days')::timestamp AT TIME ZONE 'Asia/Shanghai'))
    RETURNING period_id
)
INSERT INTO courses (course_id, period_id, title, day_of_week, start_time, end_time, location, credits, capacity)
SELECT fixture.course_id, period.period_id, fixture.title, fixture.day_of_week,
       fixture.start_time, fixture.end_time, fixture.location, 3, fixture.capacity
FROM (VALUES
    ('C201', 'Database Systems', 1, TIME '09:00', TIME '10:30', 'Teaching Building 201', 3),
    ('C202', 'Cloud Computing', 1, TIME '10:00', TIME '11:30', 'Teaching Building 202', 3),
    ('C203', 'Computer Networks', 2, TIME '14:00', TIME '15:30', 'Teaching Building 203', 3),
    ('C204', 'Operating Systems', 3, TIME '09:00', TIME '10:30', 'Teaching Building 204', 2)
) AS fixture(course_id, title, day_of_week, start_time, end_time, location, capacity)
CROSS JOIN period;

INSERT INTO course_applications (student_id, course_id, status, created_at, decided_at, decided_by)
SELECT student.user_id, fixture.course_id, 'Confirmed',
       ((:'base_date'::date - 1 + TIME '09:00') AT TIME ZONE 'Asia/Shanghai'),
       ((:'base_date'::date - 1 + TIME '09:05') AT TIME ZONE 'Asia/Shanghai'),
       admin.user_id
FROM (VALUES ('zhen001', 'C201'), ('seed_s1', 'C201'), ('seed_s1', 'C204')) AS fixture(username, course_id)
JOIN users AS student ON student.username = fixture.username
CROSS JOIN users AS admin
WHERE admin.username = 'jia001'
ORDER BY fixture.course_id, fixture.username;

-- A501 was submitted while C204 still had one available seat.
INSERT INTO course_applications (application_id, student_id, course_id, status, created_at)
SELECT 501, user_id, 'C204', 'Pending',
       ((:'base_date'::date - 1 + TIME '09:10') AT TIME ZONE 'Asia/Shanghai')
FROM users
WHERE username = 'seed_s3';

INSERT INTO course_applications (student_id, course_id, status, created_at, decided_at, decided_by)
SELECT student.user_id, 'C204', 'Confirmed',
       ((:'base_date'::date - 1 + TIME '09:15') AT TIME ZONE 'Asia/Shanghai'),
       ((:'base_date'::date - 1 + TIME '09:20') AT TIME ZONE 'Asia/Shanghai'),
       admin.user_id
FROM users AS student
CROSS JOIN users AS admin
WHERE student.username = 'seed_s2' AND admin.username = 'jia001';

SELECT setval(pg_get_serial_sequence('course_applications', 'application_id'),
              (SELECT MAX(application_id) FROM course_applications));
