package com.example.funding.auth;

import com.example.funding.db.Database;
import com.example.funding.domain.AppException;
import com.example.funding.domain.Caller;
import com.example.funding.domain.ErrorCode;
import com.example.funding.domain.Role;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Resolves a configured staff id (from {@code FUNDING_STAFF_ID}) against the staff table on every
 * call, so deactivating a staff member takes effect immediately. Role and nonprofit come only from
 * the database row, never from the client.
 */
public final class StaffIdentityProvider implements IdentityProvider {

    public static final String ENV_VAR = "FUNDING_STAFF_ID";
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final String configuredStaffId;
    private final Database db;

    public StaffIdentityProvider(String configuredStaffId, Database db) {
        this.configuredStaffId = configuredStaffId;
        this.db = db;
    }

    public static StaffIdentityProvider fromEnvironment(Database db) {
        return new StaffIdentityProvider(System.getenv(ENV_VAR), db);
    }

    @Override
    public Caller currentCaller() {
        String id = configuredStaffId == null ? "" : configuredStaffId.trim();
        if (!ID.matcher(id).matches()) {
            throw unauthenticated();
        }
        Optional<Caller> caller = db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT s.id, s.display_name, s.role, s.active, n.id, n.name"
                            + " FROM staff s JOIN nonprofit n ON n.id = s.nonprofit_id WHERE s.id = ?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getInt(4) != 1) {
                        return Optional.<Caller>empty();
                    }
                    return Optional.of(new Caller(rs.getString(1), rs.getString(2), Role.valueOf(rs.getString(3)),
                            rs.getString(5), rs.getString(6)));
                }
            }
        });
        return caller.orElseThrow(StaffIdentityProvider::unauthenticated);
    }

    private static AppException unauthenticated() {
        // Same message for missing, unknown and inactive identities: no account enumeration.
        return new AppException(ErrorCode.UNAUTHENTICATED,
                "no valid staff identity is configured for this server (set " + ENV_VAR + " in the client launcher)");
    }
}
