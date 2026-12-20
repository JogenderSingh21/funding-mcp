package com.example.funding.auth;

import com.example.funding.domain.Caller;

/**
 * Resolves the caller of the current tool call (SEC-1). Locally this is a fixture identity from
 * the launcher's environment; in production it would be an OAuth-token-based provider (SPEC §8).
 */
public interface IdentityProvider {

    /** @throws com.example.funding.domain.AppException UNAUTHENTICATED if there is no valid, active caller */
    Caller currentCaller();
}
