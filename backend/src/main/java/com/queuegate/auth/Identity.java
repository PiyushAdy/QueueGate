package com.queuegate.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.io.Serializable;
import java.security.Principal;
import java.util.UUID;

public record Identity(UUID id, String email, String role) implements Serializable, Principal {
    @Override
    @JsonIgnore
    public String getName() {
        return id.toString();
    }
}
