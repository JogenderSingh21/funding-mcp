package com.example.funding.service;

import com.example.funding.domain.RequestStatus;
import java.util.List;

/** Read models returned by {@link FundingService}. Money is in cents; the MCP layer formats it. */
public final class Views {

    private Views() {
    }

    public record Participant(String participantId, String name) {
    }

    public record FundInfo(String fundId, String name, long allocationCents) {
    }

    public record FundBalance(String fundId, String name, long allocationCents, long committedCents, long paidCents) {
        public long availableCents() {
            return allocationCents - committedCents - paidCents;
        }
    }

    public record Totals(long allocationCents, long committedCents, long paidCents) {
        public long availableCents() {
            return allocationCents - committedCents - paidCents;
        }
    }

    public record Payment(String paymentId, String paymentReference, long amountCents, String paidBy, String paidAt) {
    }

    public record Request(String requestId, String participantId, String fundId, String purpose, long amountCents,
            RequestStatus status, String createdBy, String createdAt, String decidedBy, String decidedAt,
            String decisionNote, Payment payment) {
    }

    public record Page<T>(List<T> items, int total, int limit, int offset) {
    }

    public record Decision(Request request, FundBalance fund) {
    }

    public record PaymentResult(Request request, FundBalance fund, boolean replayed) {
    }

    public record Summary(List<FundBalance> funds, Totals totals) {
    }

    public record RequestFilter(RequestStatus status, String participantId, String fundId) {
    }
}
