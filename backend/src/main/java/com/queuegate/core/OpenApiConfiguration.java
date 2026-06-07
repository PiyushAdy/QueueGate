package com.queuegate.core;

import java.util.List;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class OpenApiConfiguration {
    private static final String SESSION = "session";
    private static final String CSRF = "csrf";

    @Bean
    OpenAPI queueGateApi() {
        return new OpenAPI().info(new Info().title("QueueGate API").version("1.0.0").description("""
                Free general-admission reservations. Fetch /api/auth/csrf before each new session
                and refresh the token after signing in. Retry uncertain confirmations with the
                original hold and Idempotency-Key. Treat SSE status messages as hints to fetch
                the participant's current snapshot.
                """))
                .components(new Components()
                        .addSecuritySchemes(SESSION, new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.COOKIE).name("QUEUEGATE_SESSION")
                                .description("Same-origin session issued by login or registration."))
                        .addSecuritySchemes(CSRF, new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER).name("X-CSRF-TOKEN")
                                .description("Token returned by GET /api/auth/csrf."))
                        .addSchemas("ApiError", new ObjectSchema().required(List.of("code", "message"))
                                .addProperty("code", new StringSchema())
                                .addProperty("message", new StringSchema())
                                .addProperty("fieldErrors", new ObjectSchema().additionalProperties(new StringSchema()))))
                .path("/api/auth/logout", new PathItem().post(new Operation()
                        .operationId("logout").summary("End the current session")
                        .responses(new ApiResponses().addApiResponse("204", new ApiResponse()
                                .description("Session ended.")))));
    }

    @Bean
    OpenApiCustomizer queueGateResponses() {
        return api -> {
            if (api.getPaths() == null) {
                return;
            }
            api.getPaths().forEach((path, item) -> {
                if (!path.startsWith("/api/")) {
                    return;
                }
                item.readOperationsMap().forEach((method, operation) -> {
                    boolean write = method != PathItem.HttpMethod.GET;
                    boolean publicRoute = path.equals("/api/auth/csrf")
                            || write && (path.equals("/api/auth/login") || path.equals("/api/auth/register"))
                            || !write && (path.equals("/api/events") || path.equals("/api/events/{id}"));
                    var security = new SecurityRequirement();
                    if (!publicRoute) {
                        security.addList(SESSION);
                    }
                    if (write) {
                        security.addList(CSRF);
                    }
                    if (!security.isEmpty()) {
                        operation.addSecurityItem(security);
                    }
                    var responses = operation.getResponses();
                    if (write || path.contains("{")) {
                        responses.putIfAbsent("400", error("Invalid input. Field validation can return fieldErrors."));
                    }
                    if (!publicRoute || path.equals("/api/auth/login")) {
                        responses.putIfAbsent("401", error("Missing session or invalid credentials."));
                    }
                    if (!publicRoute || write) {
                        responses.putIfAbsent("403", error("The caller lacks permission or the CSRF token is invalid."));
                    }
                    if (path.contains("{")) {
                        responses.putIfAbsent("404", error("The resource is unavailable to the caller."));
                    }
                    if (write) {
                        responses.putIfAbsent("409", error("The event or reservation state conflicts with the operation."));
                    }
                    if (path.endsWith("/queue") || path.contains("/me/") || path.endsWith("}/me")) {
                        responses.putIfAbsent("429", retry(error("The caller exceeded the request or connection limit.")));
                    }
                    responses.putIfAbsent("503", retry(error("A dependency is unavailable. Back off before retrying.")));
                    responses.values().forEach(response -> response.addHeaderObject("X-Request-ID",
                            new Header().description("Server-generated correlation identifier.").schema(new StringSchema())));
                });
            });
        };
    }

    private ApiResponse error(String explanation) {
        return new ApiResponse().description(explanation)
                .content(new Content().addMediaType("application/json", new MediaType()
                        .schema(new Schema<>().$ref("#/components/schemas/ApiError"))));
    }

    private ApiResponse retry(ApiResponse response) {
        return response.addHeaderObject("Retry-After",
                new Header().description("Seconds to wait before retrying.").schema(new IntegerSchema()));
    }
}
