package com.queuegate.auth;

import com.queuegate.core.ApiErrors;
import jakarta.servlet.DispatcherType;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;

@Configuration
public class SecurityConfiguration {
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    HttpSessionSecurityContextRepository contextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    CsrfTokenRepository csrfTokenRepository() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    SessionAuthenticationStrategy loginSessionStrategy(CsrfTokenRepository csrf) {
        return new CompositeSessionAuthenticationStrategy(
            List.of(new ChangeSessionIdAuthenticationStrategy(), new CsrfAuthenticationStrategy(csrf)));
    }

    @Bean
    SecurityFilterChain security(
        HttpSecurity http, HttpSessionSecurityContextRepository repository, CsrfTokenRepository csrf,
        ApiErrors errors, Environment environment
    ) {
        AccessDeniedHandler denied = (request, response, failure) -> errors.write(
            response, HttpStatus.FORBIDDEN, "FORBIDDEN", "The request was denied.");
        return http
            .authorizeHttpRequests(authorize -> authorize
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers(request -> request.getLocalPort() ==
                        environment.getProperty("local.management.port", Integer.class, -1)
                        && "/actuator/prometheus".equals(request.getServletPath())).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/events", "/api/events/{id}", "/api/auth/csrf",
                    "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login", "/api/auth/register").permitAll()
                .requestMatchers("/api/organizer/**").hasRole("ORGANIZER")
                .requestMatchers(HttpMethod.POST, "/api/events", "/api/events/{id}/publish", "/api/events/{id}/close")
                    .hasRole("ORGANIZER")
                .requestMatchers(HttpMethod.PATCH, "/api/events/{id}").hasRole("ORGANIZER")
                .requestMatchers("/api/**").authenticated()
                .anyRequest().denyAll())
            .securityContext(context -> context.securityContextRepository(repository))
            .csrf(configuration -> configuration.csrfTokenRepository(csrf))
            .requestCache(cache -> cache.disable())
            .logout(logout -> logout.logoutUrl("/api/auth/logout")
                .deleteCookies("QUEUEGATE_SESSION")
                .logoutSuccessHandler((request, response, authentication) ->
                    response.setStatus(HttpStatus.NO_CONTENT.value())))
            .exceptionHandling(handler -> handler
                .authenticationEntryPoint((request, response, failure) -> errors.write(
                    response, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue."))
                .accessDeniedHandler(denied))
            .build();
    }
}
