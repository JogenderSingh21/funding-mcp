package com.example.funding.mcp;

import com.example.funding.domain.Money;
import com.example.funding.service.Views.FundBalance;
import com.example.funding.service.Views.Payment;
import com.example.funding.service.Views.Request;
import com.example.funding.service.Views.Totals;
import java.util.LinkedHashMap;
import java.util.Map;

/** Maps read models to structured tool output. Money is always a 2-decimal string; nulls are omitted. */
final class Json {

    private Json() {
    }

    static Map<String, Object> request(Request r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", r.requestId());
        m.put("participantId", r.participantId());
        m.put("fundId", r.fundId());
        m.put("purpose", r.purpose());
        m.put("amount", Money.format(r.amountCents()));
        m.put("status", r.status().name());
        m.put("createdBy", r.createdBy());
        m.put("createdAt", r.createdAt());
        putIfPresent(m, "decidedBy", r.decidedBy());
        putIfPresent(m, "decidedAt", r.decidedAt());
        putIfPresent(m, "decisionNote", r.decisionNote());
        if (r.payment() != null) {
            m.put("payment", payment(r.payment()));
        }
        return m;
    }

    static Map<String, Object> payment(Payment p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("paymentId", p.paymentId());
        m.put("paymentReference", p.paymentReference());
        m.put("amount", Money.format(p.amountCents()));
        m.put("paidBy", p.paidBy());
        m.put("paidAt", p.paidAt());
        return m;
    }

    static Map<String, Object> fund(FundBalance f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fundId", f.fundId());
        m.put("name", f.name());
        m.put("allocation", Money.format(f.allocationCents()));
        m.put("committed", Money.format(f.committedCents()));
        m.put("paid", Money.format(f.paidCents()));
        m.put("available", Money.format(f.availableCents()));
        return m;
    }

    static Map<String, Object> totals(Totals t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("allocation", Money.format(t.allocationCents()));
        m.put("committed", Money.format(t.committedCents()));
        m.put("paid", Money.format(t.paidCents()));
        m.put("available", Money.format(t.availableCents()));
        return m;
    }

    private static void putIfPresent(Map<String, Object> m, String key, String value) {
        if (value != null) {
            m.put(key, value);
        }
    }
}
