package com.example.funding.auth;

import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;

/** Role check (SEC-2). Called by the MCP layer before arguments are parsed, and again by the service. */
public final class Authorizer {

    private Authorizer() {
    }

    public static void require(Caller caller, Permission permission) {
        if (!permission.allows(caller.role())) {
            throw new AppException(ErrorCode.FORBIDDEN,
                    "role " + caller.role() + " is not permitted to perform " + permission);
        }
    }
}
