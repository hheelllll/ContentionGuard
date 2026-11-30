package io.contentionguard.server.service;

import io.contentionguard.common.ApiDtos.Application;
import io.contentionguard.common.ApiDtos.Course;
import io.contentionguard.common.ApiDtos.CoursePatch;
import io.contentionguard.common.ApiDtos.CourseRequest;
import io.contentionguard.common.ApiDtos.CreatedApplication;
import io.contentionguard.common.ApiDtos.Decision;
import io.contentionguard.common.ApiDtos.Enrollment;
import io.contentionguard.common.ApiDtos.Status;
import io.contentionguard.server.exception.ApiFailure;
import io.contentionguard.server.repository.ApplicationRepository;
import io.contentionguard.server.repository.CourseRepository;
import io.contentionguard.server.repository.CourseRepository.Offering;
import io.contentionguard.server.repository.UserRepository;
import io.contentionguard.server.transaction.JdbcTransactions;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;

import static io.contentionguard.server.exception.ApiFailure.Code.*;

public final class SelectionService {
    private final JdbcTransactions transactions;

    public SelectionService(JdbcTransactions transactions) {
        this.transactions = transactions;
    }

    public List<Course> courses(Integer period) throws SQLException {
        return transactions.read(db -> CourseRepository.list(db, period));
    }

    public Course course(String courseId) throws SQLException {
        return transactions.read(db -> found(CourseRepository.details(db, courseId)));
    }

    public List<Application> applications(Long studentId, String courseId, Status status) throws SQLException {
        return transactions.read(db -> ApplicationRepository.list(db, studentId, courseId, status));
    }

    public List<Enrollment> statistics(List<String> courseIds) throws SQLException {
        return transactions.read(db -> CourseRepository.statistics(db, courseIds));
    }

    public CreatedApplication apply(long studentId, String courseId) throws SQLException {
        var resources = new JdbcTransactions.Resources(courseId, studentId);
        return transactions.select(resources, db -> resources,
                (db, target, attempt) -> {
            var course = found(CourseRepository.offering(db, courseId));
            var window = requireWindow(db, course, attempt);
            if (ApplicationRepository.activeExists(db, studentId, courseId)) {
                throw new ApiFailure(DUPLICATE_APPLICATION);
            }
            checkAdmission(db, course, studentId);
            return write -> {
                attempt.updating();
                var created = ApplicationRepository.create(write, studentId, courseId, window.checked());
                attempt.after(created);
                return created;
            };
        });
    }

    public Application decide(long adminId, long id, Decision decision) throws SQLException {
        return transactions.select(null, db -> target(db, id), (db, target, attempt) -> {
            var before = found(ApplicationRepository.state(db, id));
            attempt.before(before);
            requireState(before.status() == Status.Pending);
            var course = found(CourseRepository.offering(db, target.course()));
            var window = requireWindow(db, course, attempt);
            if (decision == Decision.APPROVE) checkAdmission(db, course, target.student());
            var status = decision == Decision.APPROVE ? Status.Confirmed : Status.Rejected;
            return write -> {
                attempt.updating();
                requireState(ApplicationRepository.decide(write, id, status, adminId, window.checked()) == 1);
                return result(write, id, attempt);
            };
        });
    }

    public Application drop(long studentId, long id) throws SQLException {
        return transactions.select(null, db -> {
            var target = target(db, id);
            if (target.student() != studentId) throw new ApiFailure(FORBIDDEN);
            return target;
        }, (db, target, attempt) -> {
            requireWindow(db, found(CourseRepository.offering(db, target.course())), attempt);
            var before = found(ApplicationRepository.state(db, id));
            attempt.before(before);
            requireState(before.status() == Status.Confirmed);
            return write -> {
                attempt.updating();
                requireState(ApplicationRepository.drop(write, id) == 1);
                return result(write, id, attempt);
            };
        });
    }

    private static JdbcTransactions.Resources target(Connection db, long id) throws SQLException {
        var target = found(ApplicationRepository.target(db, id));
        return new JdbcTransactions.Resources(target.courseId(), target.studentId());
    }

    private static Application result(Connection db, long id, JdbcTransactions.Attempt attempt) throws SQLException {
        attempt.readingResult();
        var row = ApplicationRepository.details(db, id);
        attempt.after(row);
        return row;
    }

    public Course addCourse(CourseRequest request) throws SQLException {
        var course = new Offering(request.courseId(), request.periodId(), text(request.title()), request.dayOfWeek(),
                time(request.startTime()), time(request.endTime()), text(request.location()),
                request.credits(), request.capacity());
        return transactions.write(db -> {
            CourseRepository.insert(db, course);
            return CourseRepository.details(db, course.courseId());
        });
    }

    public Course editCourse(String courseId, CoursePatch edit) throws SQLException {
        return transactions.write(db -> {
            lockCourse(db, courseId);
            var previous = CourseRepository.offering(db, courseId);
            var course = patched(previous, edit);
            boolean affectsStudents = course.dayOfWeek() != previous.dayOfWeek()
                    || !course.startTime().equals(previous.startTime()) || !course.endTime().equals(previous.endTime())
                    || course.credits() != previous.credits();
            var students = affectsStudents ? UserRepository.lockConfirmedStudents(db, courseId) : List.<Long>of();

            // Check the candidate against the shared timetable and credit queries in this transaction.
            CourseRepository.update(db, course);
            if (ApplicationRepository.countConfirmed(db, courseId) > course.capacity()) {
                throw new ApiFailure(COURSE_FULL);
            }
            for (long student : students) {
                checkTimeAndCredits(db, course, student, 0);
            }
            return CourseRepository.details(db, courseId);
        });
    }

    public void deleteCourse(String courseId) throws SQLException {
        transactions.write(db -> {
            lockCourse(db, courseId);
            CourseRepository.delete(db, courseId);
            return null;
        });
    }

    private static Offering patched(Offering current, CoursePatch edit) {
        return new Offering(current.courseId(), current.periodId(),
                edit.title() == null ? current.title() : text(edit.title()),
                edit.dayOfWeek() == null ? current.dayOfWeek() : edit.dayOfWeek(),
                edit.startTime() == null ? current.startTime() : time(edit.startTime()),
                edit.endTime() == null ? current.endTime() : time(edit.endTime()),
                edit.location() == null ? current.location() : text(edit.location()),
                edit.credits() == null ? current.credits() : edit.credits(),
                edit.capacity() == null ? current.capacity() : edit.capacity());
    }

    private static void checkAdmission(Connection db, Offering course, long student) throws SQLException {
        if (ApplicationRepository.countConfirmed(db, course.courseId()) >= course.capacity()) {
            throw new ApiFailure(COURSE_FULL);
        }
        checkTimeAndCredits(db, course, student, course.credits());
    }

    private static void checkTimeAndCredits(Connection db, Offering course, long student, int additionalCredits)
            throws SQLException {
        if (ApplicationRepository.conflicts(db, student, course.courseId())) {
            throw new ApiFailure(TIME_CONFLICT);
        }
        if (ApplicationRepository.confirmedCredits(db, student, course.periodId()) + additionalCredits
                > UserRepository.maxCredits(db, student)) {
            throw new ApiFailure(CREDIT_LIMIT_EXCEEDED);
        }
    }

    private static void lockCourse(Connection db, String courseId) throws SQLException {
        if (!CourseRepository.lock(db, courseId)) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private static CourseRepository.Window requireWindow(Connection db, Offering course, JdbcTransactions.Attempt attempt)
            throws SQLException {
        var window = CourseRepository.window(db, course.periodId());
        attempt.window(window);
        if (!window.open()) throw new ApiFailure(WINDOW_CLOSED);
        return window;
    }

    private static void requireState(boolean valid) {
        if (!valid) {
            throw new ApiFailure(INVALID_STATE);
        }
    }

    private static <T> T found(T item) {
        if (item == null) {
            throw new ApiFailure(NOT_FOUND);
        }
        return item;
    }

    private static String text(String value) {
        if (value == null || value.isBlank()) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        return value;
    }

    private static LocalTime time(String value) {
        try {
            return LocalTime.parse(text(value));
        } catch (DateTimeParseException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
    }
}
