package com.queuegate.auth;

import com.queuegate.core.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final HttpSessionSecurityContextRepository sessions;
    private final SessionAuthenticationStrategy loginSessionStrategy;
    private final String dummyPasswordHash;

    public AuthController(
        JdbcClient jdbc, PasswordEncoder passwords, HttpSessionSecurityContextRepository sessions,
        SessionAuthenticationStrategy loginSessionStrategy
    ) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.sessions = sessions;
        this.loginSessionStrategy = loginSessionStrategy;
        this.dummyPasswordHash = passwords.encode(UUID.randomUUID().toString());
    }

    public record Credentials(@NotBlank @Email @Size(max = 254) String email,
                              @NotBlank @Size(min = 8, max = 72) String password) {}

    public record Csrf(String token, String headerName) {}

    @GetMapping("/csrf")
    Csrf csrf(CsrfToken csrf) {
        return new Csrf(csrf.getToken(), csrf.getHeaderName());
    }

    @GetMapping("/me")
    Identity me(@AuthenticationPrincipal Identity identity) {
        return identity;
    }

    @PostMapping("/register")
    Identity register(@Valid @RequestBody Credentials input, HttpServletRequest request, HttpServletResponse response) {
        if (input.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "The password is too long.");
        }
        Identity identity = new Identity(UUID.randomUUID(), normalizeEmail(input.email()), "PARTICIPANT");
        int inserted = jdbc.sql("""
            INSERT INTO users (id, email, password_hash, role)
            VALUES (:id, :email, :hash, :role) ON CONFLICT (email) DO NOTHING
            """).param("id", identity.id()).param("email", identity.email())
            .param("hash", passwords.encode(input.password())).param("role", identity.role()).update();
        if (inserted == 0) {
            throw DomainException.conflict("REGISTRATION_FAILED", "Registration could not be completed.");
        }
        return authenticate(identity, request, response);
    }

    @PostMapping("/login")
    Identity login(@Valid @RequestBody Credentials input, HttpServletRequest request, HttpServletResponse response) {
        if (input.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw invalidCredentials();
        }
        var account = jdbc.sql("SELECT id, email, role, password_hash FROM users WHERE email = :email")
            .param("email", normalizeEmail(input.email()))
            .query((row, index) -> new Account(
                new Identity(row.getObject("id", UUID.class), row.getString("email"), row.getString("role")),
                row.getString("password_hash"))).optional();
        boolean valid = passwords.matches(input.password(), account.map(Account::passwordHash).orElse(dummyPasswordHash));
        if (!valid || account.isEmpty()) {
            throw invalidCredentials();
        }
        return authenticate(account.get().identity(), request, response);
    }

    private DomainException invalidCredentials() {
        return new DomainException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect.");
    }

    static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private Identity authenticate(Identity identity, HttpServletRequest request, HttpServletResponse response) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
            identity, null, List.of(new SimpleGrantedAuthority("ROLE_" + identity.role())));
        loginSessionStrategy.onAuthentication(authentication, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        sessions.saveContext(context, request, response);
        return identity;
    }

    private record Account(Identity identity, String passwordHash) {}
}
