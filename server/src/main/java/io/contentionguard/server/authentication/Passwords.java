package io.contentionguard.server.authentication;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

public final class Passwords {
    private static final String FORMAT = "pbkdf2-sha256";
    private static final int ITERATIONS = 100_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Passwords() {
    }

    public static String hash(String password) {
        var salt = new byte[16];
        RANDOM.nextBytes(salt);
        var encoder = Base64.getEncoder();
        return FORMAT + "$" + ITERATIONS + "$" + encoder.encodeToString(salt)
                + "$" + encoder.encodeToString(derive(password, salt, ITERATIONS, 32));
    }

    public static boolean matches(String password, String stored) {
        String[] fields = stored.split("\\$", -1);
        if (fields.length != 4 || !FORMAT.equals(fields[0])) {
            throw new IllegalStateException("Unsupported stored password format");
        }
        var decoder = Base64.getDecoder();
        byte[] expected = decoder.decode(fields[3]);
        byte[] actual = derive(password, decoder.decode(fields[2]), Integer.parseInt(fields[1]), expected.length);
        return MessageDigest.isEqual(expected, actual);
    }

    private static byte[] derive(String password, byte[] salt, int iterations, int length) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, iterations, length * Byte.SIZE);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("PBKDF2 unavailable", failure);
        } finally {
            spec.clearPassword();
        }
    }
}
