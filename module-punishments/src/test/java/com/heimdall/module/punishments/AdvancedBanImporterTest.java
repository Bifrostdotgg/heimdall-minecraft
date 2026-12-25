package com.heimdall.module.punishments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.model.PunishmentImportRow;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.punish.PunishmentIp;
import com.heimdall.core.testing.FakeCommandSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import me.leoko.advancedban.manager.PunishmentManager;
import me.leoko.advancedban.utils.Punishment;
import me.leoko.advancedban.utils.PunishmentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** AdvancedBan's import, against stand-ins with its real method signatures. */
class AdvancedBanImporterTest {

    private static final String PLAIN = "11111111222233334444555555555555";
    private static final String DASHED = "11111111-2222-3333-4444-555555555555";
    private static final long START = 1_700_000_000_000L;

    @TempDir
    Path root;

    @AfterEach
    void emptyTheTable() {
        PunishmentManager.table = new ArrayList<Punishment>();
    }

    private static void row(String name, String uuid, PunishmentType type, long end) {
        PunishmentManager.table.add(new Punishment(name, uuid, type, START, end));
    }

    private static AdvancedBanImporter.Result read() {
        return AdvancedBanImporter.read(new RecordingLogger(true));
    }

    @Test
    @DisplayName("a banned player who is offline is read, with a dashed UUID")
    void readsOfflinePlayers() {
        row("Steve", PLAIN, PunishmentType.BAN, -1L);
        row("Steve", PLAIN, PunishmentType.TEMP_MUTE, START + 90_000L);
        row("Steve", PLAIN, PunishmentType.NOTE, -1L);

        AdvancedBanImporter.Result out = read();

        assertNull(out.error);
        assertEquals(2, out.rows.size(), "the ban and the mute; a note is not a punishment");
        PunishmentImportRow ban = out.rows.get(0);
        assertEquals("ban", ban.type);
        assertEquals(DASHED, ban.targetUuid);
        assertEquals("Steve", ban.targetName);
        assertEquals("advancedban:ban:" + PLAIN + ":" + START, ban.importProviderId);
        assertNull(ban.durationSeconds, "-1 is permanent");
        assertEquals("mute", out.rows.get(1).type);
        assertEquals(Long.valueOf(90L), out.rows.get(1).durationSeconds);
        assertEquals(Integer.valueOf(2), out.rows.get(1).durationMinutes);
    }

    @Test
    @DisplayName("an IP ban is matched by digest, and the address is in no field that is sent")
    void ipBans() {
        row("203.0.113.9", "203.0.113.9", PunishmentType.IP_BAN, -1L);
        row("Steve", "2001:db8::1", PunishmentType.TEMP_IP_BAN, START + 60_000L);

        AdvancedBanImporter.Result out = read();
        PunishmentImportRow.hashIps(out.rows, "salt");

        PunishmentImportRow typed = out.rows.get(0);
        String digest = PunishmentIp.hash("203.0.113.9", "salt");
        assertEquals("ipban", typed.type);
        assertEquals(digest, typed.ipDigest);
        assertEquals("advancedban:ipban:" + START + ":" + digest, typed.importProviderId);
        assertNull(typed.targetUuid);
        assertEquals("", typed.targetName);
        assertNull(typed.ip);
        assertEquals("Steve", out.rows.get(1).targetName);
        assertNotNull(out.rows.get(1).ipDigest);
    }

    @Test
    @DisplayName("a row with a name where the UUID belongs is counted, not sent")
    void namesInPlaceOfUuids() {
        row("Abe", "abe", PunishmentType.BAN, -1L);
        row("Abe", "abe", PunishmentType.IP_BAN, -1L);

        AdvancedBanImporter.Result out = read();

        assertTrue(out.rows.isEmpty());
        assertEquals(2, out.unusable);
    }

    @Test
    @DisplayName("a length past the bot's ceiling is permanent rather than refused")
    void veryLongIsPermanent() {
        row("Steve", PLAIN, PunishmentType.TEMP_BAN, START + 100L * 365L * 86_400_000L);

        assertNull(read().rows.get(0).durationSeconds);
        assertNull(read().rows.get(0).durationMinutes);
    }

    @Test
    @DisplayName("AdvancedBan that cannot be read stops the run instead of finishing without it")
    void unreadableStopsTheRun() throws Exception {
        PunishmentManager.table = null;
        Files.write(root.resolve("banned-players.json"),
                ("[{\"uuid\":\"" + DASHED + "\",\"name\":\"Steve\"}]").getBytes("UTF-8"));
        Path data = Files.createDirectories(root.resolve("plugins").resolve("Heimdall"));
        try (ScriptedPunishApi bot = new ScriptedPunishApi();
                PunishmentsHarness harness = PunishmentsHarness
                        .withApi(data, ServerRole.STANDALONE, bot.baseUrl())
                        .enableReplace()) {
            FakeCommandSource console = FakeCommandSource.console();

            harness.module.onStaffCommand(console, "import", Collections.<String>emptyList());
            long deadline = System.currentTimeMillis() + 10_000L;
            while (!console.wasTold("Import failed") && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }

            assertTrue(console.wasTold("AdvancedBan is installed but its punishments could not be read"),
                    console.messageText().toString());
            assertFalse(console.wasTold("Import finished"), console.messageText().toString());
            assertEquals(0, bot.countSuffix("/punishments/import"), "nothing was sent");
        }
    }
}
