CREATE TABLE users (
    user_id BIGSERIAL PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    -- Format: pbkdf2-sha256$<iterations>$<base64_salt>$<base64_hash>
    password_hash VARCHAR(255) NOT NULL,
    full_name VARCHAR(100) NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('STUDENT', 'ADMIN')),
    tel VARCHAR(30),
    max_credits INT NOT NULL DEFAULT 18 CHECK (max_credits > 0),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE registration_periods (
    period_id SERIAL PRIMARY KEY,
    term_name VARCHAR(50) NOT NULL UNIQUE,
    start_at TIMESTAMPTZ NOT NULL,
    end_at TIMESTAMPTZ NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    CHECK (start_at < end_at)
);

CREATE TABLE courses (
    course_id VARCHAR(20) PRIMARY KEY,
    period_id INT NOT NULL REFERENCES registration_periods(period_id) ON DELETE RESTRICT,
    title VARCHAR(150) NOT NULL,
    day_of_week SMALLINT NOT NULL CHECK (day_of_week BETWEEN 1 AND 7),
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    location VARCHAR(100) NOT NULL,
    credits INT NOT NULL CHECK (credits > 0 AND credits <= 12),
    capacity INT NOT NULL CHECK (capacity > 0),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    CHECK (start_time < end_time)
);

CREATE TABLE course_applications (
    application_id BIGSERIAL PRIMARY KEY,
    student_id BIGINT NOT NULL REFERENCES users(user_id) ON DELETE RESTRICT,
    course_id VARCHAR(20) NOT NULL REFERENCES courses(course_id) ON DELETE RESTRICT,
    status VARCHAR(20) NOT NULL DEFAULT 'Pending'
        CHECK (status IN ('Pending', 'Confirmed', 'Rejected', 'Dropped')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    decided_at TIMESTAMPTZ,
    decided_by BIGINT REFERENCES users(user_id) ON DELETE RESTRICT
);

CREATE UNIQUE INDEX uq_active_student_course
    ON course_applications (student_id, course_id)
    WHERE status IN ('Pending', 'Confirmed');
