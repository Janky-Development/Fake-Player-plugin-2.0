package me.bill.fakePlayerPlugin.fakeplayer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.Animals;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.jetbrains.annotations.Nullable;

/**
 * The target list of a fighting bot: what the entries mean, how they are typed, and which entity they
 * match. Shared by {@code /fpp attack}, the settings GUI and {@link PveController}, so all three agree.
 *
 * <p>A list is a set of upper-case tokens (the bot's persisted mob-type set):
 * <ul>
 *   <li>an entity type ({@code ZOMBIE}, {@code ARMOR_STAND}) - always fought, even if it would be spared</li>
 *   <li>a group: {@link #HOSTILE}, {@link #ANIMALS} or {@link #ANY}</li>
 *   <li>{@code !TYPE} - never fought, whatever else the list says</li>
 * </ul>
 * With no type or group in it, the list means {@link #HOSTILE}. Armor stands and mannequins are in no
 * group: they are only fought when named.
 */
public final class AttackTargets {

    /** Any living, non-player, non-bot mob. */
    public static final String ANY = "ALL";

    public static final String HOSTILE = "HOSTILE";
    public static final String ANIMALS = "ANIMALS";

    private static final String IGNORE_PREFIX = "!";

    private AttackTargets() {}

    // ── Parsing ─────────────────────────────────────────────────────────────

    /** Turns what a user typed into a list token, or null if it names nothing that can be attacked. */
    public static @Nullable String parse(String raw) {
        String name = normalize(raw);
        return switch (name) {
            case "ALL", "ANY" -> ANY;
            case "HOSTILE", "HOSTILES", "MONSTERS" -> HOSTILE;
            case "ANIMAL", "ANIMALS" -> ANIMALS;
            default -> parseType(name);
        };
    }

    /** Like {@link #parse} but for single entity types only (no groups). */
    public static @Nullable String parseType(String raw) {
        String name = normalize(raw);
        if (name.equals("ARMORSTAND")) name = "ARMOR_STAND";
        try {
            return isAttackable(EntityType.valueOf(name)) ? name : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalize(String raw) {
        String name = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return name.startsWith("MINECRAFT:") ? name.substring("MINECRAFT:".length()) : name;
    }

    private static boolean isAttackable(EntityType type) {
        return type.isAlive() && type != EntityType.PLAYER;
    }

    /** Lower-case names of every type that can be listed, for tab completion. */
    public static List<String> typeNames() {
        List<String> out = new ArrayList<>();
        for (EntityType t : EntityType.values()) {
            if (isAttackable(t)) out.add(t.name().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    // ── List editing ────────────────────────────────────────────────────────

    /** Combines what to fight with what to ignore into one list. */
    public static Set<String> of(Set<String> wanted, Set<String> ignored) {
        Set<String> out = new LinkedHashSet<>(wanted);
        for (String type : ignored) out.add(IGNORE_PREFIX + type);
        return out;
    }

    /** The types and groups to fight; empty means the default, all hostile mobs. */
    public static Set<String> wanted(Set<String> list) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : list) if (!s.startsWith(IGNORE_PREFIX)) out.add(s);
        return out;
    }

    /** The types never to fight. */
    public static Set<String> ignored(Set<String> list) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : list) if (s.startsWith(IGNORE_PREFIX)) out.add(s.substring(IGNORE_PREFIX.length()));
        return out;
    }

    /** Human-readable form, e.g. {@code hostile, armor_stand (not creeper)}. */
    public static String describe(Set<String> list) {
        Set<String> wanted = wanted(list);
        Set<String> ignored = ignored(list);
        String text;
        if (wanted.isEmpty()) text = "hostile";
        else text = String.join(", ", wanted).toLowerCase(Locale.ROOT).replaceFirst("^all\\b", "any mob");
        return ignored.isEmpty()
                ? text
                : text + " (not " + String.join(", ", ignored).toLowerCase(Locale.ROOT) + ")";
    }

    // ── Matching ────────────────────────────────────────────────────────────

    /**
     * Whether the list says to fight this entity.
     *
     * @param spareFriendlies keep tamed pets and villagers out of the groups (never affects named types)
     */
    public static boolean matches(Set<String> list, LivingEntity entity, boolean spareFriendlies) {
        if (entity instanceof Player) return false;
        String type = entity.getType().name();
        if (list.contains(IGNORE_PREFIX + type)) return false;
        if (list.contains(type)) return true;

        if (isDecoration(entity)) return false;
        if (spareFriendlies
                && (entity instanceof AbstractVillager || (entity instanceof Tameable tame && tame.isTamed()))) {
            return false;
        }
        if (list.contains(ANY)) return true;
        if (list.contains(ANIMALS) && entity instanceof Animals) return true;
        return entity instanceof Enemy
                && (list.contains(HOSTILE) || wanted(list).isEmpty());
    }

    /** Living entities that are furniture rather than mobs. */
    public static boolean isDecoration(LivingEntity entity) {
        // Mannequins only exist on newer versions, so they are recognised by name.
        return entity instanceof ArmorStand || entity.getType().name().equals("MANNEQUIN");
    }
}
