package de.empireblocks.invsync.storage;

import de.empireblocks.invsync.data.Codec;
import de.empireblocks.invsync.data.PlayerSnapshot;
import de.empireblocks.invsync.testing.EmbeddedDatabase;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VariableEnderChestCommitTest {

    @Test
    void nativeContentsAndPlayerDataCommitTogetherAcrossLeaseChanges() throws Exception {
        try (var lab = new EmbeddedDatabase()) {
            var settings = lab.settingsFor("semi", true);
            var db = new Database(settings);
            try {
                db.initialise();
                var semi = new PlayerStore(db, settings);
                var sword = new PlayerStore(db, lab.settingsFor("sword", true));
                UUID player = UUID.randomUUID();
                try (Connection sql = db.connection(); var statement = sql.createStatement()) {
                    statement.executeUpdate("""
                            CREATE TABLE enderchests (
                                UUID CHAR(36) PRIMARY KEY, `ROWS` INT NOT NULL,
                                CONTENTS VARCHAR(64) NOT NULL CHECK (CONTENTS <> 'reject')
                            ) ENGINE=InnoDB""");
                    semi.acquire(player, "Traveler");
                    var old = semi.reserveWrite(player, false);
                    var quit = semi.reserveWrite(player, true);
                    assertThrows(SQLException.class, () -> semi.save(player, "Traveler", profile("reject"), 1, quit));
                    assertEquals("semi", semi.holderOf(player));
                    assertEquals(0, semi.load(player).revision());
                    assertEquals(PlayerStore.SaveResult.APPLIED, semi.save(player, "Traveler", profile("first"), 1, quit));

                    assertEquals(PlayerStore.Ownership.TAKEN, sword.acquire(player, "Traveler"));
                    var write = sword.reserveWrite(player, false);
                    assertEquals(PlayerStore.SaveResult.APPLIED, sword.save(player, "Traveler", profile("second"), 1, write));
                    assertEquals(PlayerStore.SaveResult.SUPERSEDED, semi.save(player, "Traveler", profile("stale"), 1, old));
                    assertEquals(PlayerStore.SaveResult.ALREADY_APPLIED, sword.save(player, "Traveler", profile("second"), 1, write));
                    assertEquals(2, sword.load(player).revision());

                    try (var query = sql.prepareStatement("SELECT `ROWS`,CONTENTS FROM enderchests WHERE UUID=?")) {
                        query.setString(1, player.toString());
                        try (var rows = query.executeQuery()) {
                            assertTrue(rows.next());
                            assertEquals(6, rows.getInt(1));
                            assertEquals("second", rows.getString(2));
                        }
                    }
                }
            } finally {
                db.close();
            }
        }
    }

    private static byte[] profile(String value) throws Exception {
        var snapshot = new PlayerSnapshot();
        snapshot.variableEnderRows = 6;
        snapshot.variableEnderchest = value.getBytes(StandardCharsets.UTF_8);
        return Codec.encodeSnapshot(snapshot);
    }
}
