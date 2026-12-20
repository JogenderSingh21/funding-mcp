package com.example.funding.domain;

/** Stable error codes returned to MCP clients (SPEC §4 "Errors"). */
public enum ErrorCode {
    UNAUTHENTICATED,
    FORBIDDEN,
    VALIDATION_ERROR,
    NOT_FOUND,
    INVALID_STATE,
    INSUFFICIENT_FUNDS,
    INTERNAL
}
