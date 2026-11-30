package io.contentionguard.server.service;

import io.contentionguard.common.ApiDtos.Credentials;
import io.contentionguard.common.ApiDtos.Registration;
import io.contentionguard.common.ApiDtos.User;
import io.contentionguard.server.authentication.Passwords;
import io.contentionguard.server.exception.ApiFailure;
import io.contentionguard.server.repository.UserRepository;
import io.contentionguard.server.transaction.JdbcTransactions;

import java.sql.SQLException;

import static io.contentionguard.server.exception.ApiFailure.Code.INVALID_CREDENTIALS;
import static io.contentionguard.server.exception.ApiFailure.Code.INVALID_REQUEST;
import static io.contentionguard.server.exception.ApiFailure.Code.NOT_FOUND;

public final class AccountService {
    private final JdbcTransactions transactions;

    public AccountService(JdbcTransactions transactions) {
        this.transactions = transactions;
    }

    public User register(Registration request) throws SQLException {
        requireCredentials(request.username(), request.password());
        if (request.fullName() == null || request.fullName().isBlank()) {
            throw new ApiFailure(INVALID_REQUEST);
        }
        String hash = Passwords.hash(request.password());
        return transactions.write(db -> UserRepository.register(db, request.username(), hash, request.fullName()));
    }

    public User login(Credentials request) throws SQLException {
        requireCredentials(request.username(), request.password());
        var account = transactions.read(db -> UserRepository.account(db, request.username()));
        if (account == null || !Passwords.matches(request.password(), account.passwordHash())) {
            throw new ApiFailure(INVALID_CREDENTIALS);
        }
        return account.user();
    }

    public User updateTel(long userId, String tel) throws SQLException {
        return transactions.write(db -> {
            var user = UserRepository.updateTel(db, userId, tel);
            if (user == null) {
                throw new ApiFailure(NOT_FOUND);
            }
            return user;
        });
    }

    private static void requireCredentials(String username, String password) {
        if (username == null || username.isBlank() || username.length() > 50
                || password == null || password.isBlank()) {
            throw new ApiFailure(INVALID_REQUEST);
        }
    }
}
