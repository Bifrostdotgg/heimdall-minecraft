package com.heimdall.module.punishments;

import com.heimdall.core.http.model.PunishmentImportRow;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.punish.PunishmentParser;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads every current punishment from AdvancedBan's database, through its own query method.
 * No-ops when AdvancedBan is absent.
 *
 * <p>Never {@code getLoadedPunishments}: that is AdvancedBan's cache of the players who are online,
 * and somebody banned is not. Where the query method is missing or fails, {@link Result#error} is
 * set and the run is refused, because a short list looks exactly like a complete one.
 *
 * <p>AdvancedBan keeps the banned address of an IP ban in its {@code uuid} column. It goes into the
 * row's scratch {@code ip} field, which is hashed before anything is sent, and nowhere else.
 */
final class AdvancedBanImporter {

    private static final String MANAGER = "me.leoko.advancedban.manager.PunishmentManager";
    private static final String QUERY = "me.leoko.advancedban.utils.SQLQuery";
    /** Selects the whole {@code Punishments} table: what is in force, without the history. */
    private static final String ALL_CURRENT = "SELECT_ALL_PUNISHMENTS";

    /** What a read found. */
    static final class Result {
        final List<PunishmentImportRow> rows = new ArrayList<PunishmentImportRow>();
        /**
         * Rows that name neither a player UUID nor an address. AdvancedBan stores the player's name
         * in place of the UUID on an offline-mode server, backends behind a proxy included.
         */
        int unusable;
        /** Why AdvancedBan is here but could not be read, or {@code null}. */
        String error;
    }

    private AdvancedBanImporter() {
    }

    static Result read(HeimdallLogger logger) {
        Result out = new Result();
        Class<?> managerClass;
        try {
            managerClass = Class.forName(MANAGER);
        } catch (ClassNotFoundException absent) {
            logger.debug(() -> "AdvancedBan is not on the classpath");
            return out;
        } catch (Throwable broken) {
            return failed(logger, broken);
        }
        try {
            Class<?> queryClass = Class.forName(QUERY, true, managerClass.getClassLoader());
            Object query = queryClass.getField(ALL_CURRENT).get(null);
            Method list = managerClass.getMethod("getPunishments", queryClass, Object[].class);
            Object manager = managerClass.getMethod("get").invoke(null);
            Object found = list.invoke(manager, query, new Object[0]);
            if (!(found instanceof Iterable<?>)) {
                throw new IllegalStateException("getPunishments returned no list");
            }
            for (Object punishment : (Iterable<?>) found) {
                add(punishment, out);
            }
            logger.info("AdvancedBan -> " + out.rows.size() + " rows"
                    + (out.unusable > 0 ? ", " + out.unusable + " without a player UUID left out" : ""));
            return out;
        } catch (InvocationTargetException thrown) {
            return failed(logger, thrown.getCause() == null ? thrown : thrown.getCause());
        } catch (Throwable broken) {
            return failed(logger, broken);
        }
    }

    /** Whatever was read before the failure is dropped with it: part of a list is not a list. */
    private static Result failed(HeimdallLogger logger, Throwable cause) {
        logger.error("AdvancedBan import failed", cause);
        Result out = new Result();
        out.error = cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        return out;
    }

    private static void add(Object punishment, Result out) throws ReflectiveOperationException {
        if (punishment == null) return;
        String type = mapType(String.valueOf(call(punishment, "getType")));
        // Notes, which Heimdall has no equivalent of.
        if (type == null) return;
        PunishmentImportRow row = new PunishmentImportRow();
        row.type = type;
        String name = string(call(punishment, "getName"));
        // An address ban typed as an address has it for a name too.
        row.targetName = isAddress(name) ? "" : name;
        row.reason = string(call(punishment, "getReason"));
        row.issuedByName = string(call(punishment, "getOperator"));
        row.issuedAtMillis = LiteBansImporter.longOf(call(punishment, "getStart"), 0L);
        row.active = true;
        String target = string(call(punishment, "getUuid"));
        if ("ipban".equals(type)) {
            if (!isAddress(target)) {
                out.unusable++;
                return;
            }
            row.ip = target;
            // From the digest, never the address: the bot stores the id and shows it back.
            row.importProviderIdIpPrefix = "advancedban:ipban:" + row.issuedAtMillis + ":";
        } else {
            row.targetUuid = LiteBansImporter.uuidOf(target);
            if (row.targetUuid == null) {
                out.unusable++;
                return;
            }
            // The UUID as AdvancedBan spells it, as earlier versions sent it, so a repeat import
            // still recognises rows that are already in.
            row.importProviderId = "advancedban:" + type + ":" + target + ":" + row.issuedAtMillis;
        }
        long until = LiteBansImporter.longOf(call(punishment, "getEnd"), 0L);
        if (until > 0L && row.issuedAtMillis > 0L && until > row.issuedAtMillis) {
            long seconds = Math.max(1L, (until - row.issuedAtMillis) / 1000L);
            // Past the bot's ceiling it would refuse the row; permanent, as for LiteBans.
            if (seconds <= PunishmentParser.MAX_ISSUE_SECONDS) {
                row.durationSeconds = Long.valueOf(seconds);
                row.durationMinutes = Integer.valueOf((int) ((seconds + 59L) / 60L));
            }
        }
        out.rows.add(row);
    }

    private static String mapType(String typeName) {
        String t = typeName.toUpperCase(Locale.ROOT);
        if (t.contains("IP")) return "ipban";
        if (t.contains("BAN")) return "ban";
        if (t.contains("MUTE")) return "mute";
        if (t.contains("WARN")) return "warn";
        if (t.contains("KICK")) return "kick";
        return null;
    }

    /** The separator is required: {@code Abe} is all hex digits and is a player. */
    private static boolean isAddress(String value) {
        return value.matches("^[0-9a-fA-F:.]+$")
                && (value.indexOf('.') >= 0 || value.indexOf(':') >= 0);
    }

    /** A getter that is missing or throws fails the import: it would be missing from every row. */
    private static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
