package io.contentionguard.common;

public final class ApiDtos {
    private ApiDtos() {
    }

    public enum Role { STUDENT, ADMIN }
    public enum Status { Pending, Confirmed, Rejected, Dropped }
    public enum Decision { APPROVE, REJECT }

    public record Registration(String username, String password, String fullName) {}
    public record Credentials(String username, String password) {}
    public record ProfileUpdate(String tel) {}
    public record ApplicationRequest(String courseId) {}
    public record DecisionRequest(Decision decision) {}

    public record CourseRequest(String courseId, int periodId, String title, int dayOfWeek,
                                String startTime, String endTime, String location, int credits, int capacity) {}

    public record CoursePatch(String title, Integer dayOfWeek, String startTime, String endTime,
                              String location, Integer credits, Integer capacity) {}

    public record User(long userId, String username, String fullName, Role role, String tel) {}
    public record Login(String token, User user) {}

    public record Course(String courseId, int periodId, String title, int dayOfWeek, String startTime, String endTime,
                         String location, int credits, int capacity, long confirmedCount, long pendingCount) {}

    public record CreatedApplication(long applicationId, Status status, String createdAt) {}
    public record Application(long applicationId, long studentId, String studentName, String courseId,
                              String courseTitle, Status status, String createdAt, String decidedAt, Long decidedBy) {}

    public record Enrollment(String courseId, String title, int capacity, long confirmedCount, long pendingCount) {}
}
