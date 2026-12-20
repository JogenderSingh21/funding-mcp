package com.example.funding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.funding.db.Database;
import com.example.funding.domain.AppException;
import com.example.funding.domain.ErrorCode;
import com.example.funding.service.FundingService;
import java.nio.file.Path;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** NFR-1, NFR-2, AC-19 and the database-level constraints of SPEC §3. */
class DatabaseTest {

    @TempDir
    Path dir;

    @Test
    void resetIsRepeatableAndRestoresSeedExactly() {
        Database db = TestSupport.freshDb(dir);
        String seed = TestSupport.dump(db);
        new FundingService(db).createRequest(TestSupport.caller(db, "cb-cw-1"), "cb-p-001", "cb-fund-housing",
                "rent", 30_000);
        assertEquals(1, TestSupport.count(db, "assistance_request"));
        db.reset();
        assertEquals(seed, TestSupport.dump(db));
        db.reset();
        assertEquals(seed, TestSupport.dump(db));
    }

    @Test
    void seedHasTwoNonprofitsWithStaffParticipantsAndFunds() {
        Database db = TestSupport.freshDb(dir);
        assertEquals(2, TestSupport.count(db, "nonprofit"));
        assertEquals(7, TestSupport.count(db, "staff"));
        assertEquals(5, TestSupport.count(db, "participant"));
        assertEquals(5, TestSupport.count(db, "fund"));
        assertEquals(0, TestSupport.count(db, "assistance_request"));
        TestSupport.assertInvariants(db);
    }

    @Test
    void dataSurvivesReopening() {
        Database db = TestSupport.freshDb(dir);
        String id = new FundingService(db).createRequest(TestSupport.caller(db, "cb-cw-1"), "cb-p-001",
                "cb-fund-housing", "rent", 30_000).requestId();
        Database reopened = new Database(dir.resolve("test.db"));
        assertTrue(reopened.isInitialized());
        assertEquals(id, new FundingService(reopened).getRequest(TestSupport.caller(reopened, "cb-pm-1"), id)
                .requestId());
    }

    @Test
    void startupCheckDoesNotCreateOrSeed() {
        Database missing = new Database(dir.resolve("absent.db"));
        assertFalse(missing.isInitialized());
        assertFalse(dir.resolve("absent.db").toFile().exists(), "isInitialized must not create the file");
    }

    @Test
    void compositeForeignKeyRejectsCrossNonprofitRequest() {
        Database db = TestSupport.freshDb(dir);
        // A Community Bridge request pointing at a Riverside Relief participant, inserted directly.
        AppException e = assertThrows(AppException.class, () -> db.write(c -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO assistance_request (id, nonprofit_id, participant_id, fund_id, purpose,"
                        + " amount_cents, status, created_by, created_at) VALUES ('x', 'np_cb', 'rr-p-001',"
                        + " 'cb-fund-housing', 'p', 100, 'PENDING', 'cb-cw-1', '2026-01-01T00:00:00.000Z')");
            }
            return null;
        }));
        assertEquals(ErrorCode.INTERNAL, e.code());
        assertEquals(0, TestSupport.count(db, "assistance_request"));
    }

    @Test
    void checkConstraintRejectsOverCommitment() {
        Database db = TestSupport.freshDb(dir);
        String before = TestSupport.dump(db);
        assertThrows(AppException.class, () -> db.write(c -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE fund SET committed_cents = 50001 WHERE id = 'cb-fund-utilities'");
            }
            return null;
        }));
        assertEquals(before, TestSupport.dump(db));
    }
}
