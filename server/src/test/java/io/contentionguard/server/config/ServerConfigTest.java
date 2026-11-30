package io.contentionguard.server.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ServerConfigTest {
    @Test
    void validatesRequiredSecretAndRedactsDiagnostics() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of()));
        String secret = UUID.randomUUID().toString();
        var config = ServerConfig.from(Map.of("DB_PASSWORD", secret));
        assertEquals(8080, config.port());
        assertEquals(5432, config.dbPort());
        assertEquals(4, config.poolSize());
        assertFalse(config.toString().contains(secret));
    }

    @ParameterizedTest
    @CsvSource({"SERVER_PORT,0", "DB_PORT,65536", "DB_PORT,abc", "DB_POOL_MAX_SIZE,-1",
            "DB_HOST,http://bad", "SERVER_HOST,a/b", "DB_NAME,''", "DB_USER,''", "DB_PASSWORD,''"})
    void rejectsInvalidValueWithSettingName(String key, String value) {
        var env = new HashMap<>(Map.of("DB_PASSWORD", UUID.randomUUID().toString()));
        env.put(key, value);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(env))
                .getMessage().contains(key));
    }
}
