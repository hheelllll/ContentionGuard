package io.contentionguard.server.authentication;

import io.contentionguard.common.ApiDtos.Role;
import io.contentionguard.common.ApiDtos.User;
import io.contentionguard.server.exception.ApiFailure;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;

import static io.contentionguard.server.exception.ApiFailure.Code.FORBIDDEN;
import static io.contentionguard.server.exception.ApiFailure.Code.UNAUTHENTICATED;

public final class Sessions {
    public record Session(long userId, Role role) {
        public void require(Role allowed) {
            if (role != allowed) {
                throw new ApiFailure(FORBIDDEN);
            }
        }
    }

    private static final String PREFIX = "Bearer ";
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();

    public String issue(User user) {
        var session = new Session(user.userId(), user.role());
        var bytes = new byte[32];
        String token;
        do {
            random.nextBytes(bytes);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } while (sessions.putIfAbsent(token, session) != null);
        return token;
    }

    public Session authenticate(String header) {
        if (header != null && header.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            var session = sessions.get(header.substring(PREFIX.length()));
            if (session != null) {
                return session;
            }
        }
        throw new ApiFailure(UNAUTHENTICATED);
    }
}
