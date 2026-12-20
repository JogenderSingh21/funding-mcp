package com.example.funding.domain;

/**
 * The authenticated caller as resolved server-side from trusted configuration (SEC-1).
 * Nothing in tool arguments, prompts or stored text can construct or alter one.
 */
public record Caller(String staffId, String name, Role role, String nonprofitId, String nonprofitName) {
}
