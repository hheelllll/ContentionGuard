package io.contentionguard.server.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.contentionguard.common.ApiDtos.*;
import io.contentionguard.common.ErrorResponse;
import io.contentionguard.server.authentication.Sessions;
import io.contentionguard.server.exception.ApiFailure;
import io.contentionguard.server.exception.ApiFailure.Code;
import io.contentionguard.server.service.AccountService;
import io.contentionguard.server.service.SelectionService;
import io.contentionguard.server.transaction.JdbcTransactions;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import org.postgresql.util.PSQLException;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.SQLException;

import static io.contentionguard.server.exception.ApiFailure.Code.*;

public final class ApiRoutes {
    private static final JsonMapper INPUT = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final Sessions sessions = new Sessions();
    private final AccountService accounts;
    private final SelectionService selection;

    private ApiRoutes(DataSource source) {
        var transactions = new JdbcTransactions(source);
        accounts = new AccountService(transactions);
        selection = new SelectionService(transactions);
    }

    public static void register(Javalin app, DataSource source) {
        new ApiRoutes(source).register(app);
    }

    private void register(Javalin app) {
        app.exception(ApiFailure.class, (failure, ctx) -> sendError(ctx, failure.code()));
        app.exception(SQLException.class, ApiRoutes::sqlError);

        app.post("/api/users/register", ctx -> {
            var user = accounts.register(body(ctx, Registration.class));
            ctx.status(201).json(user);
        });
        app.post("/api/auth/login", ctx -> {
            var user = accounts.login(body(ctx, Credentials.class));
            ctx.json(new Login(sessions.issue(user), user));
        });
        app.patch("/api/me", ctx -> {
            long user = session(ctx).userId();
            ctx.json(accounts.updateTel(user, body(ctx, ProfileUpdate.class).tel()));
        });
        app.get("/api/courses", ctx -> {
            session(ctx);
            var period = ctx.queryParam("periodId");
            ctx.json(selection.courses(period == null ? null : periodId(period)));
        });
        app.get("/api/courses/{courseId}", ctx -> {
            session(ctx);
            ctx.json(selection.course(courseId(ctx.pathParam("courseId"))));
        });
        app.post("/api/applications", ctx -> {
            long student = authorized(ctx, Role.STUDENT);
            var request = body(ctx, ApplicationRequest.class);
            var application = selection.apply(student, courseId(request.courseId()));
            ctx.status(201).json(application);
        });
        app.get("/api/me/applications", ctx ->
                ctx.json(selection.applications(authorized(ctx, Role.STUDENT), null, status(ctx))));
        app.post("/api/applications/{applicationId}/drop", ctx ->
                ctx.json(selection.drop(authorized(ctx, Role.STUDENT), applicationId(ctx))));

        app.get("/api/admin/applications", ctx -> {
            authorized(ctx, Role.ADMIN);
            var course = ctx.queryParam("courseId");
            ctx.json(selection.applications(null, course == null ? null : courseId(course), status(ctx)));
        });
        app.post("/api/admin/applications/{applicationId}/decision", ctx -> {
            long admin = authorized(ctx, Role.ADMIN);
            var decision = body(ctx, DecisionRequest.class).decision();
            if (decision == null) {
                throw new ApiFailure(INVALID_REQUEST);
            }
            ctx.json(selection.decide(admin, applicationId(ctx), decision));
        });
        app.post("/api/admin/courses", ctx -> {
            authorized(ctx, Role.ADMIN);
            var request = body(ctx, CourseRequest.class);
            courseId(request.courseId());
            var course = selection.addCourse(request);
            ctx.status(201).json(course);
        });
        app.patch("/api/admin/courses/{courseId}", ctx -> {
            authorized(ctx, Role.ADMIN);
            ctx.json(selection.editCourse(courseId(ctx.pathParam("courseId")), coursePatch(ctx)));
        });
        app.delete("/api/admin/courses/{courseId}", ctx -> {
            authorized(ctx, Role.ADMIN);
            selection.deleteCourse(courseId(ctx.pathParam("courseId")));
            ctx.status(204);
        });
        app.get("/api/admin/enrollment-statistics", ctx -> {
            authorized(ctx, Role.ADMIN);
            ctx.json(selection.statistics(ctx.queryParams("courseId").stream().map(ApiRoutes::courseId).toList()));
        });
    }

    private Sessions.Session session(Context ctx) {
        return sessions.authenticate(ctx.header("Authorization"));
    }

    private long authorized(Context ctx, Role role) {
        var session = session(ctx);
        session.require(role);
        return session.userId();
    }

    private static <T> T body(Context ctx, Class<T> type) {
        try {
            T value = INPUT.readerFor(type).with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .readValue(ctx.body());
            if (value != null) {
                return value;
            }
        } catch (JsonProcessingException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        throw new ApiFailure(INVALID_REQUEST);
    }

    private static CoursePatch coursePatch(Context ctx) {
        try {
            var fields = INPUT.readTree(ctx.body());
            if (!fields.isObject() || fields.isEmpty()) {
                throw new ApiFailure(INVALID_REQUEST);
            }
            for (var field : fields) {
                if (field.isNull()) {
                    throw new ApiFailure(INVALID_REQUEST);
                }
            }
            return INPUT.treeToValue(fields, CoursePatch.class);
        } catch (JsonProcessingException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
    }

    private static String courseId(String value) {
        if (value == null || value.isBlank() || value.length() > 20) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        return value;
    }

    private static int periodId(String value) {
        try {
            int id = Integer.parseInt(value);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        throw new ApiFailure(INVALID_REQUEST);
    }

    private static long applicationId(Context ctx) {
        try {
            long id = Long.parseLong(ctx.pathParam("applicationId"));
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        throw new ApiFailure(INVALID_REQUEST);
    }

    private static Status status(Context ctx) {
        var value = ctx.queryParam("status");
        try {
            return value == null ? null : Status.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(INVALID_REQUEST);
        }
    }

    private static void sendError(Context ctx, Code code) {
        ctx.status(code.status).json(new ErrorResponse(code.name()));
    }

    private static void sqlError(SQLException error, Context ctx) {
        String constraint = "";
        if (error instanceof PSQLException postgres && postgres.getServerErrorMessage() != null
                && postgres.getServerErrorMessage().getConstraint() != null) {
            constraint = postgres.getServerErrorMessage().getConstraint();
        }
        Code code = switch (error.getSQLState()) {
            case "23505" -> switch (constraint) {
                case "users_username_key" -> DUPLICATE_USERNAME;
                case "courses_pkey" -> DUPLICATE_COURSE;
                case "uq_active_student_course" -> DUPLICATE_APPLICATION;
                default -> null;
            };
            case "23503" -> switch (constraint) {
                case "courses_period_id_fkey" -> INVALID_REQUEST;
                case "course_applications_course_id_fkey" ->
                        ctx.method() == HandlerType.DELETE ? COURSE_IN_USE : null;
                default -> null;
            };
            case "23514", "23502", "22001", "22021" -> INVALID_REQUEST;
            case null, default -> null;
        };
        if (code != null) {
            sendError(ctx, code);
        } else {
            LoggerFactory.getLogger(ApiRoutes.class).error("Database request failed (SQLSTATE {})", error.getSQLState());
            ctx.status(500).json(new ErrorResponse("INTERNAL_ERROR"));
        }
    }
}
