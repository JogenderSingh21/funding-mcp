package com.example.funding.auth;

import com.example.funding.domain.Role;
import java.util.EnumSet;
import java.util.Set;

/** Permission matrix (SPEC §5). */
public enum Permission {
    READ(EnumSet.allOf(Role.class)),
    CREATE_REQUEST(EnumSet.of(Role.CASE_WORKER)),
    DECIDE_REQUEST(EnumSet.of(Role.PROGRAM_MANAGER)),
    RECORD_PAYMENT(EnumSet.of(Role.FINANCE));

    private final Set<Role> roles;

    Permission(Set<Role> roles) {
        this.roles = roles;
    }

    public boolean allows(Role role) {
        return roles.contains(role);
    }
}
