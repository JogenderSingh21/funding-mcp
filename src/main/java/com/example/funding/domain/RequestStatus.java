package com.example.funding.domain;

/** Request lifecycle (BR-1). Only the transitions encoded in {@link #canMoveTo} exist. */
public enum RequestStatus {
    PENDING,
    APPROVED,
    REJECTED,
    PAID;

    public boolean canMoveTo(RequestStatus target) {
        return switch (this) {
            case PENDING -> target == APPROVED || target == REJECTED;
            case APPROVED -> target == PAID;
            case REJECTED, PAID -> false;
        };
    }
}
