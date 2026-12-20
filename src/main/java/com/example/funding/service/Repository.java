package com.example.funding.service;

import com.example.funding.domain.RequestStatus;
import com.example.funding.service.Views.FundBalance;
import com.example.funding.service.Views.Participant;
import com.example.funding.service.Views.Payment;
import com.example.funding.service.Views.Request;
import com.example.funding.service.Views.RequestFilter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * SQL access. Every method takes the caller's {@code nonprofitId} and filters on it (SEC-3): there
 * is no unscoped finder, so a record of another nonprofit is simply "not found".
 * Writes are compare-and-set updates whose row count the service checks (BR-4).
 */
final class Repository {

    private Repository() {
    }

    private static final String REQUEST_COLUMNS =
            "r.id, r.participant_id, r.fund_id, r.purpose, r.amount_cents, r.status, r.created_by, r.created_at,"
                    + " r.decided_by, r.decided_at, r.decision_note,"
                    + " p.id, p.payment_reference, p.amount_cents, p.paid_by, p.paid_at";
    private static final String REQUEST_FROM =
            " FROM assistance_request r LEFT JOIN payment p ON p.request_id = r.id AND p.nonprofit_id = r.nonprofit_id";

    // ---- participants ---------------------------------------------------------------------

    static List<Participant> participants(Connection c, String np, String query, int limit, int offset)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id, display_name FROM participant"
                + " WHERE nonprofit_id = ? AND (? IS NULL OR display_name LIKE ? ESCAPE '\\' OR id LIKE ? ESCAPE '\\')"
                + " ORDER BY display_name, id LIMIT ? OFFSET ?")) {
            bindQuery(ps, np, query);
            ps.setInt(5, limit);
            ps.setInt(6, offset);
            List<Participant> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Participant(rs.getString(1), rs.getString(2)));
                }
            }
            return out;
        }
    }

    static int countParticipants(Connection c, String np, String query) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM participant"
                + " WHERE nonprofit_id = ? AND (? IS NULL OR display_name LIKE ? ESCAPE '\\' OR id LIKE ? ESCAPE '\\')")) {
            bindQuery(ps, np, query);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static void bindQuery(PreparedStatement ps, String np, String query) throws SQLException {
        String like = query == null ? null
                : "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        ps.setString(1, np);
        ps.setString(2, query);
        ps.setString(3, like);
        ps.setString(4, like);
    }

    static boolean participantExists(Connection c, String np, String participantId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM participant WHERE id = ? AND nonprofit_id = ?")) {
            ps.setString(1, participantId);
            ps.setString(2, np);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ---- funds ----------------------------------------------------------------------------

    static List<FundBalance> funds(Connection c, String np) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, allocation_cents, committed_cents, paid_cents FROM fund"
                        + " WHERE nonprofit_id = ? ORDER BY id")) {
            ps.setString(1, np);
            List<FundBalance> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(fund(rs));
                }
            }
            return out;
        }
    }

    static Optional<FundBalance> fund(Connection c, String np, String fundId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, allocation_cents, committed_cents, paid_cents FROM fund"
                        + " WHERE id = ? AND nonprofit_id = ?")) {
            ps.setString(1, fundId);
            ps.setString(2, np);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(fund(rs)) : Optional.empty();
            }
        }
    }

    private static FundBalance fund(ResultSet rs) throws SQLException {
        return new FundBalance(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5));
    }

    /** Reserve: succeeds (1 row) only if the fund still has at least {@code cents} available. */
    static int reserve(Connection c, String np, String fundId, long cents) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE fund SET committed_cents = committed_cents + ?"
                + " WHERE id = ? AND nonprofit_id = ? AND allocation_cents - committed_cents - paid_cents >= ?")) {
            ps.setLong(1, cents);
            ps.setString(2, fundId);
            ps.setString(3, np);
            ps.setLong(4, cents);
            return ps.executeUpdate();
        }
    }

    /** Settle: moves {@code cents} from committed to paid; 1 row only if that much is committed. */
    static int settle(Connection c, String np, String fundId, long cents) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE fund SET committed_cents = committed_cents - ?,"
                + " paid_cents = paid_cents + ? WHERE id = ? AND nonprofit_id = ? AND committed_cents >= ?")) {
            ps.setLong(1, cents);
            ps.setLong(2, cents);
            ps.setString(3, fundId);
            ps.setString(4, np);
            ps.setLong(5, cents);
            return ps.executeUpdate();
        }
    }

    // ---- requests -------------------------------------------------------------------------

    static void insertRequest(Connection c, String np, String id, String participantId, String fundId,
            String purpose, long amountCents, String createdBy, String createdAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO assistance_request"
                + " (id, nonprofit_id, participant_id, fund_id, purpose, amount_cents, status, created_by, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)")) {
            ps.setString(1, id);
            ps.setString(2, np);
            ps.setString(3, participantId);
            ps.setString(4, fundId);
            ps.setString(5, purpose);
            ps.setLong(6, amountCents);
            ps.setString(7, createdBy);
            ps.setString(8, createdAt);
            ps.executeUpdate();
        }
    }

    static Optional<Request> request(Connection c, String np, String requestId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT " + REQUEST_COLUMNS + REQUEST_FROM + " WHERE r.id = ? AND r.nonprofit_id = ?")) {
            ps.setString(1, requestId);
            ps.setString(2, np);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(request(rs)) : Optional.empty();
            }
        }
    }

    static List<Request> requests(Connection c, String np, RequestFilter f, int limit, int offset)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + REQUEST_COLUMNS + REQUEST_FROM + FILTER
                + " ORDER BY r.created_at DESC, r.rowid DESC LIMIT ? OFFSET ?")) {
            int i = bindFilter(ps, np, f);
            ps.setInt(i++, limit);
            ps.setInt(i, offset);
            List<Request> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(request(rs));
                }
            }
            return out;
        }
    }

    static int countRequests(Connection c, String np, RequestFilter f) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*)" + REQUEST_FROM + FILTER)) {
            bindFilter(ps, np, f);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static final String FILTER = " WHERE r.nonprofit_id = ? AND (? IS NULL OR r.status = ?)"
            + " AND (? IS NULL OR r.participant_id = ?) AND (? IS NULL OR r.fund_id = ?)";

    private static int bindFilter(PreparedStatement ps, String np, RequestFilter f) throws SQLException {
        String status = f.status() == null ? null : f.status().name();
        ps.setString(1, np);
        ps.setString(2, status);
        ps.setString(3, status);
        ps.setString(4, f.participantId());
        ps.setString(5, f.participantId());
        ps.setString(6, f.fundId());
        ps.setString(7, f.fundId());
        return 8;
    }

    private static Request request(ResultSet rs) throws SQLException {
        String paymentId = rs.getString(12);
        Payment payment = paymentId == null ? null
                : new Payment(paymentId, rs.getString(13), rs.getLong(14), rs.getString(15), rs.getString(16));
        return new Request(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                RequestStatus.valueOf(rs.getString(6)), rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), rs.getString(11), payment);
    }

    /** Compare-and-set status change for a decision; returns rows touched (1 = won, 0 = lost the race). */
    static int decide(Connection c, String np, String requestId, RequestStatus from, RequestStatus to,
            String decidedBy, String decidedAt, String note) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE assistance_request SET status = ?, decided_by = ?,"
                + " decided_at = ?, decision_note = ? WHERE id = ? AND nonprofit_id = ? AND status = ?")) {
            ps.setString(1, to.name());
            ps.setString(2, decidedBy);
            ps.setString(3, decidedAt);
            ps.setString(4, note);
            ps.setString(5, requestId);
            ps.setString(6, np);
            ps.setString(7, from.name());
            return ps.executeUpdate();
        }
    }

    /** Compare-and-set APPROVED -> PAID. */
    static int markPaid(Connection c, String np, String requestId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE assistance_request SET status = 'PAID'"
                + " WHERE id = ? AND nonprofit_id = ? AND status = 'APPROVED'")) {
            ps.setString(1, requestId);
            ps.setString(2, np);
            return ps.executeUpdate();
        }
    }

    static void insertPayment(Connection c, String np, String paymentId, String requestId, String reference,
            long amountCents, String paidBy, String paidAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO payment"
                + " (id, nonprofit_id, request_id, payment_reference, amount_cents, paid_by, paid_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, paymentId);
            ps.setString(2, np);
            ps.setString(3, requestId);
            ps.setString(4, reference);
            ps.setLong(5, amountCents);
            ps.setString(6, paidBy);
            ps.setString(7, paidAt);
            ps.executeUpdate();
        }
    }
}
