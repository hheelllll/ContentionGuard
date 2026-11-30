package io.contentionguard.server.config;

import java.util.Map;

public record ServerConfig(String host, int port, String dbHost, int dbPort, String dbName,
                           String dbUser, String dbPassword, int poolSize) {
    public static ServerConfig from(Map<String, String> env) {
        String password = env.get("DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("DB_PASSWORD is required");
        }
        return new ServerConfig(host(env, "SERVER_HOST"), number(env, "SERVER_PORT", 8080, 65535),
                host(env, "DB_HOST"), number(env, "DB_PORT", 5432, 65535),
                value(env, "DB_NAME", "contentionguard"), value(env, "DB_USER", "contentionguard"),
                password, number(env, "DB_POOL_MAX_SIZE", 4, 128));
    }

    private static String host(Map<String, String> env, String key) {
        String host = value(env, key, "127.0.0.1");
        if (!host.matches("[a-zA-Z0-9.:-]+")) {
            throw new IllegalArgumentException(key + " must be a hostname or IP address");
        }
        return host;
    }

    private static String value(Map<String, String> env, String key, String fallback) {
        String value = env.getOrDefault(key, fallback);
        if (value.isBlank() || !value.equals(value.strip()) || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(key + " must contain a nonblank value without surrounding whitespace");
        }
        return value;
    }

    private static int number(Map<String, String> env, String key, int fallback, int maximum) {
        try {
            int value = Integer.parseInt(env.getOrDefault(key, Integer.toString(fallback)));
            if (value >= 1 && value <= maximum) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Use the same diagnostic for malformed and out-of-range input.
        }
        throw new IllegalArgumentException(key + " must be an integer between 1 and " + maximum);
    }

    @Override
    public String toString() {
        return "ServerConfig[host=" + host + ", port=" + port + ", poolSize=" + poolSize + "]";
    }
}
