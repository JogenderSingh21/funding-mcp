package com.example.funding.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Synthetic fixture data for two nonprofits (NFR-2, SPEC §6). Fixed ids so tests, docs and the
 * demo can refer to them. No assistance requests are seeded, so every fund starts with
 * committed = paid = 0.
 */
public final class Seed {

    public static final String CB = "np_cb";
    public static final String RR = "np_rr";

    private Seed() {
    }

    static void apply(Connection c) throws SQLException {
        insert(c, "INSERT INTO nonprofit (id, name) VALUES (?, ?)",
                new Object[][] {
                    {CB, "Community Bridge"},
                    {RR, "Riverside Relief"},
                });
        insert(c, "INSERT INTO staff (id, nonprofit_id, display_name, role, active) VALUES (?, ?, ?, ?, ?)",
                new Object[][] {
                    {"cb-cw-1", CB, "Casey Caseworker", "CASE_WORKER", 1},
                    {"cb-pm-1", CB, "Morgan Manager", "PROGRAM_MANAGER", 1},
                    {"cb-fin-1", CB, "Frankie Finance", "FINANCE", 1},
                    {"cb-cw-inactive", CB, "Inactive Caseworker", "CASE_WORKER", 0},
                    {"rr-cw-1", RR, "Riley Caseworker", "CASE_WORKER", 1},
                    {"rr-pm-1", RR, "Rowan Manager", "PROGRAM_MANAGER", 1},
                    {"rr-fin-1", RR, "Reese Finance", "FINANCE", 1},
                });
        insert(c, "INSERT INTO participant (id, nonprofit_id, display_name) VALUES (?, ?, ?)",
                new Object[][] {
                    {"cb-p-001", CB, "Avery Example"},
                    {"cb-p-002", CB, "Blake Sample"},
                    {"cb-p-003", CB, "Cameron Testcase"},
                    {"rr-p-001", RR, "Dakota Fixture"},
                    {"rr-p-002", RR, "Emerson Synthetic"},
                });
        insert(c, "INSERT INTO fund (id, nonprofit_id, name, allocation_cents) VALUES (?, ?, ?, ?)",
                new Object[][] {
                    {"cb-fund-housing", CB, "Housing Assistance Grant", 1_000_000L},
                    {"cb-fund-utilities", CB, "Utilities Relief Grant", 50_000L},
                    {"cb-fund-transport", CB, "Transportation Grant", 200_000L},
                    {"rr-fund-rent", RR, "Rent Support Fund", 500_000L},
                    {"rr-fund-food", RR, "Food Security Fund", 100_000L},
                });
    }

    private static void insert(Connection c, String sql, Object[][] rows) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (Object[] row : rows) {
                for (int i = 0; i < row.length; i++) {
                    ps.setObject(i + 1, row[i]);
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }
}
