package me.leoko.advancedban.utils;

/** Stand-in for one AdvancedBan punishment: it has no address getter, only the uuid column. */
public class Punishment {

    private final String name;
    private final String uuid;
    private final PunishmentType type;
    private final long start;
    private final long end;

    public Punishment(String name, String uuid, PunishmentType type, long start, long end) {
        this.name = name;
        this.uuid = uuid;
        this.type = type;
        this.start = start;
        this.end = end;
    }

    public String getName() {
        return name;
    }

    public String getUuid() {
        return uuid;
    }

    public String getReason() {
        return "grief";
    }

    public String getOperator() {
        return "Admin";
    }

    public PunishmentType getType() {
        return type;
    }

    public long getStart() {
        return start;
    }

    public long getEnd() {
        return end;
    }
}
