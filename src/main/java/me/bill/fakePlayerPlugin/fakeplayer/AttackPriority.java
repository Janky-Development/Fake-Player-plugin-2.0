package me.bill.fakePlayerPlugin.fakeplayer;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.jetbrains.annotations.Nullable;

/** Which of several possible targets a fighting bot goes for first. */
public enum AttackPriority {
    /** The closest target. */
    NEAREST("nearest"),
    /** The weakest target: finish what is almost dead. */
    LOWEST_HEALTH("lowest-health"),
    /** The toughest target first. */
    HIGHEST_HEALTH("highest-health"),
    /** Mobs that are currently after the bot, then the closest. */
    THREAT("threat");

    private final String id;

    AttackPriority(String id) {
        this.id = id;
    }

    /** The name used in commands, config and storage. */
    public String id() {
        return id;
    }

    public AttackPriority next() {
        return values()[(ordinal() + 1) % values().length];
    }

    /** Exact lookup by {@link #id()}; null if there is no such priority. */
    public static @Nullable AttackPriority byId(@Nullable String raw) {
        if (raw == null) return null;
        String wanted = raw.trim().toLowerCase(Locale.ROOT);
        for (AttackPriority p : values()) if (p.id.equals(wanted)) return p;
        return null;
    }

    /** Lenient lookup for stored/config values: anything unknown means {@link #NEAREST}. */
    public static AttackPriority fromStored(@Nullable String raw) {
        AttackPriority p = byId(raw);
        return p != null ? p : NEAREST;
    }

    public static List<String> ids() {
        return Arrays.stream(values()).map(AttackPriority::id).toList();
    }
}
