package me.leoko.advancedban.manager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import me.leoko.advancedban.utils.Punishment;
import me.leoko.advancedban.utils.PunishmentType;
import me.leoko.advancedban.utils.SQLQuery;

/** Stand-in for AdvancedBan's manager, with a "database" and the cache of online players apart. */
public class PunishmentManager {

    /** Test steering: the {@code Punishments} table, or {@code null} for a failed query. */
    public static List<Punishment> table = new ArrayList<Punishment>();

    private static final PunishmentManager INSTANCE = new PunishmentManager();

    public static synchronized PunishmentManager get() {
        return INSTANCE;
    }

    public List<Punishment> getPunishments(String target, PunishmentType put, boolean current) {
        return Collections.emptyList();
    }

    /** A failed query leaves AdvancedBan with no result set, which it then dereferences. */
    public List<Punishment> getPunishments(SQLQuery sqlQuery, Object... parameters) {
        if (sqlQuery != SQLQuery.SELECT_ALL_PUNISHMENTS) {
            throw new IllegalArgumentException(String.valueOf(sqlQuery));
        }
        return new ArrayList<Punishment>(table);
    }

    /** Nobody is online, so nothing is cached. */
    public Set<Punishment> getLoadedPunishments(boolean checkExpired) {
        return new HashSet<Punishment>();
    }
}
