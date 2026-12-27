package me.bill.fakePlayerPlugin.fakeplayer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import me.bill.fakePlayerPlugin.FakePlayerPlugin;
import me.bill.fakePlayerPlugin.api.event.FppBotAttackEvent;
import me.bill.fakePlayerPlugin.api.event.FppBotTaskEvent;
import me.bill.fakePlayerPlugin.api.impl.FppApiImpl;
import me.bill.fakePlayerPlugin.api.impl.FppBotImpl;
import me.bill.fakePlayerPlugin.config.Config;
import me.bill.fakePlayerPlugin.util.FppScheduler;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * The bot's fighting brain. Combat itself is the vanilla client's: the bot looks at its target, the
 * crosshair pick ({@link BotClient#pick}) decides what is really in reach and in sight, and the attack
 * goes out through {@link BotClient#startAttack} - the same attack-charge gating, miss delay, swing and
 * {@code ServerboundAttackPacket} a player's mouse click produces. Nothing here damages an entity
 * directly, so reach, cooldown, weapon enchantments, shields, armor and every Bukkit event are the
 * server's own.
 *
 * <p>What this class adds is the <em>decision</em> layer a human would supply: which mob to fight
 * ({@link AttackTargets}), in what order ({@link AttackPriority}), whether to stand and hold a farm
 * position or chase through the shared pathfinder and return to post afterwards, which weapon to hold,
 * and an optional falling-strike critical.
 */
public final class PveController {

    private static final long SUPERVISOR_PERIOD_TICKS = 20L;

    /** Re-path when the chased target strayed this far from where we planned to go. */
    private static final double CHASE_RECALC_DISTANCE = 2.5;

    /** How long a target the pathfinder could not reach is ignored. */
    private static final int UNREACHABLE_IGNORE_TICKS = 100;

    private static final int WEAPON_CHECK_TICKS = 20;

    /** A chasing bot that stands next to its target this long without a clear hit gives up on it. */
    private static final int STALL_TICKS = 60;

    /** Longest ignore of a target that turned out unreachable several times in a row. */
    private static final int MAX_UNREACHABLE_IGNORE_TICKS = 400;

    /** How often a bot whose way to hit is blocked by another bot or mob looks for a free side. */
    private static final int FLANK_SEARCH_TICKS = 10;

    /** A bot further than this from its post walks back to it. */
    private static final double POST_TOLERANCE = 1.5;

    /** How long a target is left alone after another plugin cancelled the attack on it. */
    private static final int CANCELLED_IGNORE_TICKS = 20;

    /** Longest wait for a falling strike before hitting normally (low ceiling, honey, cobweb…). */
    private static final int CRITICAL_WAIT_TICKS = 20;

    /** Vanilla breaks an armor stand when two hits land within 5 ticks; stay clear of that window. */
    private static final int ARMOR_STAND_HIT_GAP_TICKS = 7;

    private final FakePlayerPlugin plugin;
    private final FakePlayerManager manager;
    private final PathfindingService pathfinding;

    private final Map<UUID, Integer> combatTasks = new ConcurrentHashMap<>();
    private final Map<UUID, Fight> fights = new ConcurrentHashMap<>();
    /** Bots that should disable themselves after their first landed attack ({@code /fpp attack --once}). */
    private final Set<UUID> once = ConcurrentHashMap.newKeySet();
    /** World time of the last hit on each armor stand, shared so several bots can work on one stand. */
    private final Map<UUID, Long> armorStandHits = new ConcurrentHashMap<>();

    private int supervisorTaskId = -1;

    /** Per-bot fight state. */
    private static final class Fight {
        UUID target;
        Location post;
        int scanIn;
        int idleTicks;
        int weaponIn;
        long tick;
        final Map<UUID, Long> ignoredUntil = new ConcurrentHashMap<>();
        boolean engaged;
        /** Target the running chase walks to. */
        UUID chasing;

        int stalledTicks;
        /** Free side of the target the bot is walking to, and where the target stood when it was picked. */
        volatile Location flank;

        Location flankedTarget;
        int flankIn;
        /** How often in a row each target turned out unreachable. */
        final Map<UUID, Integer> gaveUp = new ConcurrentHashMap<>();

        int criticalWait;
        int hits;
        /** Highest point since the bot last stood on the ground, and its height on the previous tick. */
        double apexY = Double.NEGATIVE_INFINITY;

        double lastY;
        int groundTicks;

        /** Follows a jump or fall, so {@link #fallen} knows how far the bot has come down. */
        void trackFall(double y, boolean onGround) {
            // Faster than anything can fall: a teleport, not a fall.
            boolean moved = Math.abs(y - lastY) > 4.0;
            apexY = onGround || moved ? y : Math.max(apexY, y);
            lastY = y;
            groundTicks = onGround ? groundTicks + 1 : 0;
        }

        double fallen() {
            return Math.max(0.0, apexY - lastY);
        }

        void ignore(UUID entity, int ticks) {
            ignoredUntil.put(entity, tick + ticks);
            if (entity.equals(target)) target = null;
        }

        /** Leaves an unreachable target alone, longer each time, so the bot does not keep running up to it. */
        void giveUp(UUID entity) {
            if (gaveUp.size() > 64) gaveUp.clear();
            int times = gaveUp.merge(entity, 1, Integer::sum);
            ignore(entity, Math.min(MAX_UNREACHABLE_IGNORE_TICKS, UNREACHABLE_IGNORE_TICKS << Math.min(times - 1, 4)));
        }

        boolean ignores(UUID entity) {
            Long until = ignoredUntil.get(entity);
            return until != null && until > tick;
        }
    }

    public PveController(FakePlayerPlugin plugin, FakePlayerManager manager, PathfindingService pathfinding) {
        this.plugin = plugin;
        this.manager = manager;
        this.pathfinding = pathfinding;
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────

    /** Starts the supervisor that attaches/detaches combat tasks as bots toggle PVE. */
    public void start() {
        if (supervisorTaskId >= 0) return;
        supervisorTaskId = FppScheduler.runSyncRepeatingWithId(
                plugin, this::superviseAll, SUPERVISOR_PERIOD_TICKS, SUPERVISOR_PERIOD_TICKS);
    }

    public void shutdown() {
        if (supervisorTaskId >= 0) {
            FppScheduler.cancelTask(supervisorTaskId);
            supervisorTaskId = -1;
        }
        combatTasks.keySet().forEach(this::stopCombat);
    }

    /** Immediate reaction to a toggle/option change instead of waiting for the next supervisor sweep. */
    public void refresh(@NotNull FakePlayer fp) {
        UUID uuid = fp.getUuid();
        if (!fp.isPveEnabled()) {
            stopCombat(uuid);
            once.remove(uuid);
            return;
        }
        Fight f = fights.get(uuid);
        if (f != null) {
            // The options may have changed: pick a target again from scratch, right away.
            f.target = null;
            f.scanIn = 0;
            f.weaponIn = 0;
            f.ignoredUntil.clear();
            f.gaveUp.clear();
            stopChase(uuid);
        }
        startCombat(fp);
    }

    /**
     * Puts a bot on duty where it stands now ({@code /fpp attack}): its current position becomes the post
     * it returns to.
     *
     * @param single turn PVE off again right after the next attack ({@code --once})
     */
    public void deploy(@NotNull FakePlayer fp, boolean single) {
        if (single) once.add(fp.getUuid());
        else once.remove(fp.getUuid());
        refresh(fp);
        Fight f = fights.get(fp.getUuid());
        Player bot = fp.getPlayer();
        if (f != null && bot != null) f.post = bot.getLocation().clone();
    }

    /** Despawn cleanup - called from the shared bot-removal path. */
    public void cleanupBot(@NotNull UUID botUuid) {
        stopCombat(botUuid);
        once.remove(botUuid);
    }

    /** True while this bot has an acquired PVE target (used by the nametag activity line). */
    public boolean isEngaged(@NotNull UUID botUuid) {
        Fight f = fights.get(botUuid);
        return f != null && f.engaged;
    }

    public boolean isActive(@NotNull UUID botUuid) {
        return combatTasks.containsKey(botUuid);
    }

    /** Attacks sent since the bot went on duty. */
    public int hits(@NotNull UUID botUuid) {
        Fight f = fights.get(botUuid);
        return f != null ? f.hits : 0;
    }

    /** The living target currently being fought, if any. */
    public @Nullable LivingEntity currentTarget(@NotNull UUID botUuid) {
        Fight f = fights.get(botUuid);
        if (f == null || f.target == null) return null;
        return Bukkit.getEntity(f.target) instanceof LivingEntity le && le.isValid() ? le : null;
    }

    private void superviseAll() {
        for (FakePlayer fp : manager.getActivePlayers()) {
            if (fp.isPveEnabled() && !combatTasks.containsKey(fp.getUuid())) {
                startCombat(fp);
            }
        }
    }

    private void startCombat(FakePlayer fp) {
        UUID uuid = fp.getUuid();
        if (combatTasks.containsKey(uuid)) return;
        Player bot = fp.getPlayer();
        if (bot == null || !bot.isOnline()) return;

        Fight fight = new Fight();
        fight.post = bot.getLocation().clone();
        fights.put(uuid, fight);

        Config.debugPathfinding("event=PVE_START bot='" + fp.getName() + "' mode=" + fp.getPveSmartAttackMode()
                + " range=" + fp.getPveRange());
        int taskId = FppScheduler.runAtEntityRepeatingWithId(plugin, bot, () -> tick(fp), 0L, 1L);
        combatTasks.put(uuid, taskId);
    }

    private void stopCombat(UUID uuid) {
        Integer taskId = combatTasks.remove(uuid);
        if (taskId != null) FppScheduler.cancelTask(taskId);
        fights.remove(uuid);
        if (pathfinding.isNavigating(uuid, PathfindingService.Owner.ATTACK)) {
            pathfinding.cancel(uuid);
        }
    }

    // ── Per-tick brain ──────────────────────────────────────────────────────

    private void tick(FakePlayer fp) {
        UUID uuid = fp.getUuid();
        Player bot = fp.getPlayer();
        Fight f = fights.get(uuid);
        if (bot == null || !bot.isOnline() || !fp.isPveEnabled() || f == null) {
            stopCombat(uuid);
            return;
        }
        if (fp.isFrozen() || fp.isAuthPending() || fp.isInventoryOpen() || fp.isActionsPaused()) return;
        if (!bot.isValid() || bot.isDead()) return;

        f.tick++;
        ServerPlayer nms = ((CraftPlayer) bot).getHandle();
        BotClient client = BotClient.of(nms);
        client.endTick();
        f.trackFall(nms.getY(), nms.onGround());

        // An explicit /fpp move relocates the bot: where it ends up is its new post.
        if (pathfinding.getOwner(uuid) == PathfindingService.Owner.MOVE)
            f.post = bot.getLocation().clone();

        // ── target acquisition ──
        LivingEntity target = validTarget(fp, bot, f);
        if (target == null && --f.scanIn <= 0) {
            f.scanIn = Config.attackScanIntervalTicks();
            target = scan(fp, bot, f, !moves(fp));
            setTarget(f, target);
        }

        if (target == null) {
            f.engaged = false;
            idle(fp, bot, f);
            return;
        }
        f.engaged = true;
        f.idleTicks = 0;

        // ── weapon ──
        if (Config.attackAutoWeapon() && --f.weaponIn <= 0) {
            f.weaponIn = WEAPON_CHECK_TICKS;
            // Stands take no damage worth optimising: keep whatever weapon the owner put in the bot's hand.
            boolean keepHeld = AttackTargets.isDecoration(target)
                    && BotWeaponSelector.isWeapon(bot.getInventory().getItemInMainHand());
            if (!nms.isUsingItem() && !keepHeld) BotWeaponSelector.equipBestWeapon(bot, target);
        }

        // ── look at it, then let the client pick decide what is really there ──
        // No visible part of its hitbox: don't aim at it at all (chase mode walks to a better angle).
        boolean hittable = false;
        HitResult hit = null;
        float walkYaw = nms.getYRot();
        float walkPitch = nms.getXRot();
        if (aimAt(bot, nms, target)) {
            client.continueAttack(nms, null, false, 5); // attack key is a click, never held
            hit = BotClient.pick(nms);
            hittable = hit instanceof EntityHitResult ehr
                    && isWantedTarget(fp, ehr.getEntity().getBukkitEntity());
        }

        // A walking bot moves where it looks: turn back, or it would run at the target instead of along its path.
        if (!hittable && pathfinding.isNavigating(uuid)) {
            nms.absSnapRotationTo(walkYaw, walkPitch);
            NmsPlayerSpawner.setHeadYaw(bot, walkYaw);
        }

        // Stuck with a target it can't hit, or hitting something that never dies: look for a better one.
        if ((!hittable || AttackTargets.isDecoration(target)) && --f.scanIn <= 0) {
            f.scanIn = Config.attackScanIntervalTicks();
            LivingEntity better = scan(fp, bot, f, true);
            if (better != null && rank(bot, nms, better) < rank(bot, nms, target)) {
                setTarget(f, better); // aimed at from the next tick on
                return;
            }
        }

        if (hittable) {
            f.stalledTicks = 0;
            f.flank = null;
            f.gaveUp.remove(target.getUniqueId());
            stopChase(uuid);
            strike(fp, bot, nms, client, f, hit);
            return;
        }

        // Not hittable from here: walk to it in chase mode, otherwise hold the post and wait.
        if (moves(fp)) {
            Entity blocker =
                    hit instanceof EntityHitResult ehr ? ehr.getEntity().getBukkitEntity() : null;
            chase(fp, bot, nms, target, f, hit != null, blocker);
        } else if (hit == null) {
            f.target = null; // hidden from a standing bot: let the next scan pick something it can see
        }
    }

    private static boolean moves(FakePlayer fp) {
        return fp.getPveSmartAttackMode().movesWhileAttacking();
    }

    private static void setTarget(Fight f, @Nullable LivingEntity target) {
        UUID id = target != null ? target.getUniqueId() : null;
        if (id != null && !id.equals(f.target)) {
            f.weaponIn = 0; // the best weapon depends on the target
            f.stalledTicks = 0;
            f.flank = null;
            f.flankIn = 0;
        }
        f.target = id;
    }

    /** The current target if it is still worth fighting, else null. */
    private @Nullable LivingEntity validTarget(FakePlayer fp, Player bot, Fight f) {
        if (f.target == null) return null;
        // Grace factor so a target stepping just outside range isn't dropped mid-fight.
        double range = Math.max(1.0, fp.getPveRange()) * 1.5;
        if (Bukkit.getEntity(f.target) instanceof LivingEntity living
                && living.getWorld() == bot.getWorld()
                && living.getLocation().distanceSquared(bot.getLocation()) <= range * range
                && isWantedTarget(fp, living)
                && withinLeash(fp, f, living, 4.0)) {
            return living;
        }
        f.target = null;
        return null;
    }

    /** Whether going after this target keeps a chasing bot close enough to its post. */
    private static boolean withinLeash(FakePlayer fp, Fight f, LivingEntity living, double grace) {
        double leash = Config.attackChaseLeash();
        if (leash <= 0.0 || !moves(fp) || f.post == null || f.post.getWorld() != living.getWorld()) return true;
        double max = leash + grace;
        return living.getLocation().distanceSquared(f.post) <= max * max;
    }

    /**
     * The best target around, or null.
     *
     * @param reachFirst prefer what can be hit from here over the bot's configured priority
     */
    private @Nullable LivingEntity scan(FakePlayer fp, Player bot, Fight f, boolean reachFirst) {
        double range = Math.max(1.0, fp.getPveRange());
        ServerPlayer nms = ((CraftPlayer) bot).getHandle();
        AttackPriority priority = AttackPriority.fromStored(fp.getPvePriority());

        record Candidate(LivingEntity entity, int rank, double score, double distSq) {}
        List<Candidate> candidates = new ArrayList<>();
        for (Entity entity : bot.getNearbyEntities(range, range, range)) {
            if (!(entity instanceof LivingEntity living)) continue;
            if (f.ignores(living.getUniqueId()) || !isWantedTarget(fp, living)) continue;
            double distSq = living.getLocation().distanceSquared(bot.getLocation());
            if (distSq > range * range || !withinLeash(fp, f, living, 0.0)) continue;
            int rank = reachFirst ? rank(bot, nms, living) : AttackTargets.isDecoration(living) ? 1 : 0;
            candidates.add(new Candidate(living, rank, score(priority, bot, living), distSq));
        }
        candidates.sort(Comparator.comparingInt(Candidate::rank)
                .thenComparingDouble(Candidate::score)
                .thenComparingDouble(Candidate::distSq));

        // Sight is the expensive check, so it runs last and stops at the first candidate that passes.
        // A bot that walks may pick a hidden mob; one that hits from where it stands only what it can see.
        boolean needsSight = reachFirst && (moves(fp) || Config.attackRequireLineOfSight());
        for (Candidate c : candidates) {
            if (!needsSight || exposedPoint(bot, c.entity()) != null) return c.entity();
        }
        return null;
    }

    /** Lower goes first within the same {@link #rank}. */
    private static double score(AttackPriority priority, Player bot, LivingEntity living) {
        return switch (priority) {
            case NEAREST -> 0.0; // ties are broken by distance
            case LOWEST_HEALTH -> living.getHealth();
            case HIGHEST_HEALTH -> -living.getHealth();
            case THREAT -> living instanceof Mob mob && bot.equals(mob.getTarget()) ? 0.0 : 1.0;
        };
    }

    /** How hittable a target is from where the bot stands: mobs in reach, stands in reach, then the rest. */
    private static int rank(Player bot, ServerPlayer nms, LivingEntity living) {
        return (inReach(bot, nms, living) ? 0 : 2) + (AttackTargets.isDecoration(living) ? 1 : 0);
    }

    private static boolean inReach(Player bot, ServerPlayer nms, LivingEntity living) {
        BoundingBox box = living.getBoundingBox();
        Location eye = bot.getEyeLocation();
        double dx = eye.getX() - Math.clamp(eye.getX(), box.getMinX(), box.getMaxX());
        double dy = eye.getY() - Math.clamp(eye.getY(), box.getMinY(), box.getMaxY());
        double dz = eye.getZ() - Math.clamp(eye.getZ(), box.getMinZ(), box.getMaxZ());
        double reach = nms.entityInteractionRange();
        return dx * dx + dy * dy + dz * dz < reach * reach;
    }

    /** Whether this entity is something the bot's configuration says to fight (and is safe to hit). */
    private boolean isWantedTarget(FakePlayer fp, Entity entity) {
        if (!(entity instanceof LivingEntity living) || living.isDead() || !living.isValid()) return false;
        if (living instanceof Player) return false; // PVE only - players and bots are never targets
        if (manager.getByUuid(living.getUniqueId()) != null) return false;
        if (living.isInvulnerable()) return false;
        if (living instanceof ArmorStand stand && stand.isMarker()) return false; // no hitbox to click
        return AttackTargets.matches(fp.getPveMobTypes(), living, Config.attackSpareFriendlies());
    }

    // ── Attacking (the client's own click) ──────────────────────────────────

    private void strike(FakePlayer fp, Player bot, ServerPlayer nms, BotClient client, Fight f, HitResult hit) {
        // A client cannot swing while it is eating/drinking/blocking.
        if (nms.isUsingItem()) return;
        if (nms.getAttackStrengthScale(0.0F) < 1.0F || nms.cannotAttackWithItem(nms.getMainHandItem(), 0)) return;
        if (!(((EntityHitResult) hit).getEntity().getBukkitEntity() instanceof LivingEntity living)) return;

        boolean protectedStand = living instanceof ArmorStand && Config.attackProtectArmorStands();
        if (protectedStand && !mayHitArmorStand(nms, living)) return;

        if (Config.attackCriticals() && !AttackTargets.isDecoration(living) && waitForCritical(bot, nms, f)) return;
        f.criticalWait = 0;

        FppBotAttackEvent event =
                new FppBotAttackEvent(new FppBotImpl(fp), living, nms.getAttributeValue(Attributes.ATTACK_DAMAGE));
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            f.ignore(living.getUniqueId(), CANCELLED_IGNORE_TICKS);
            return;
        }

        if (protectedStand) {
            armorStandHits.put(living.getUniqueId(), living.getWorld().getGameTime());
        }
        // The server counts a player's fall from its movement packets, which a bot does not send. Without
        // this no bot hit would ever be critical. Put back afterwards: fall damage is handled elsewhere.
        float fallDistance = bot.getFallDistance();
        bot.setFallDistance(Math.max(fallDistance, (float) f.fallen()));
        client.startAttack(nms, hit, 5);
        if (bot.getFallDistance() > 0.0F) bot.setFallDistance(fallDistance);
        f.hits++;
        if (once.remove(fp.getUuid())) {
            fp.setPveSmartAttackMode(FakePlayer.PveSmartAttackMode.OFF);
            // Defer: stopping from inside our own tick would cancel the task mid-run.
            FppScheduler.runSync(plugin, () -> {
                if (fp.isPveEnabled()) return; // put back on duty in the meantime
                refresh(fp);
                manager.persistBotSettings(fp);
                FppApiImpl.fireTaskEvent(fp, "attack", FppBotTaskEvent.Action.STOP);
            });
        }
    }

    /**
     * Whether a hit now leaves the armor stand standing. Fast weapons and bare fists recharge within the
     * window in which vanilla treats a second hit as breaking it, and creative players break it at once.
     */
    private boolean mayHitArmorStand(ServerPlayer nms, LivingEntity stand) {
        if (nms.gameMode.isCreative()) return false;
        long now = stand.getWorld().getGameTime();
        if (armorStandHits.size() > 256) {
            // Only recent hits matter; a time in the future belongs to another world or a changed clock.
            armorStandHits.values().removeIf(at -> Math.abs(now - at) > 200);
        }
        Long last = armorStandHits.get(stand.getUniqueId());
        return last == null || Math.abs(now - last) >= ARMOR_STAND_HIT_GAP_TICKS;
    }

    /**
     * Jumps and holds the hit back until the bot is falling, which is what makes a full-charge hit
     * critical. False when the bot should just hit: it is falling, or it can't land a critical here.
     */
    private boolean waitForCritical(Player bot, ServerPlayer nms, Fight f) {
        boolean impossible = nms.isInWater()
                || nms.isInLava()
                || nms.onClimbable()
                || nms.isPassenger()
                || nms.isSprinting()
                || bot.isFlying()
                || bot.hasPotionEffect(PotionEffectType.BLINDNESS)
                || bot.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || bot.hasPotionEffect(PotionEffectType.LEVITATION);
        if (impossible || ++f.criticalWait > CRITICAL_WAIT_TICKS) return false;
        if (nms.onGround()) {
            // Jump directly: the swim AI resets the jump key every tick on a bot that isn't walking.
            // Stay down for a tick first, so the fall damage tracker sees the landing. Otherwise it adds up
            // every jump of the fight and deals the sum as one deadly fall at the end.
            if (f.groundTicks >= 2) {
                manager.clearFallTracking(bot.getUniqueId());
                nms.jumpFromGround();
            }
            return true;
        }
        return f.fallen() <= 0.0;
    }

    /**
     * A point on the target's hitbox the bot can see without a block in the way: the centre if open, else
     * the feet / head / corners. Null if no part of the hitbox is exposed. Lets bots hit mobs that only
     * show their feet (slab/trapdoor farms) instead of locking onto an unreachable centre.
     */
    private static @Nullable Vector exposedPoint(Player bot, LivingEntity target) {
        BoundingBox box = target.getBoundingBox();
        Location eye = bot.getEyeLocation();
        Vector from = eye.toVector();
        double ix = Math.min(0.15, box.getWidthX() / 4), iz = Math.min(0.15, box.getWidthZ() / 4);
        double iy = Math.min(0.1, box.getHeight() / 4);
        double[] ys = {box.getCenterY(), box.getMinY() + iy, box.getMaxY() - iy};
        double[] xs = {box.getCenterX(), box.getMinX() + ix, box.getMaxX() - ix};
        double[] zs = {box.getCenterZ(), box.getMinZ() + iz, box.getMaxZ() - iz};
        for (double y : ys) {
            for (double x : xs) {
                for (double z : zs) {
                    Vector p = new Vector(x, y, z);
                    Vector dir = p.clone().subtract(from);
                    double dist = dir.length();
                    if (dist < 1e-6
                            || bot.getWorld().rayTraceBlocks(eye, dir, dist, FluidCollisionMode.NEVER, true) == null) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /** Turns the bot toward a visible part of the target's hitbox; false (and no turn) if none is visible. */
    private static boolean aimAt(Player bot, ServerPlayer nms, LivingEntity target) {
        Vector center = exposedPoint(bot, target);
        if (center == null) return false;
        Location eye = bot.getEyeLocation();
        double dx = center.getX() - eye.getX();
        double dy = center.getY() - eye.getY();
        double dz = center.getZ() - eye.getZ();
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        nms.absSnapRotationTo(yaw, pitch);
        NmsPlayerSpawner.setHeadYaw(bot, yaw);
        return true;
    }

    // ── Movement ────────────────────────────────────────────────────────────

    /**
     * @param visible whether the bot sees part of the target
     * @param blocker the bot, player or mob its crosshair is on instead of the target, if any
     */
    private void chase(
            FakePlayer fp,
            Player bot,
            ServerPlayer nms,
            LivingEntity target,
            Fight f,
            boolean visible,
            @Nullable Entity blocker) {
        UUID uuid = fp.getUuid();
        boolean chasing = pathfinding.isNavigating(uuid, PathfindingService.Owner.ATTACK);
        if (pathfinding.isNavigating(uuid) && !chasing) return; // never hijack another task's walk

        final UUID targetUuid = target.getUniqueId();
        if (f.flank != null && movedAway(f.flankedTarget, target)) {
            f.flank = null;
            stopChase(uuid);
            chasing = false;
        }
        boolean inReach = inReach(bot, nms, target);
        if (inReach || f.flank != null) {
            // Next to it but something is in the way (a fence, a pet, a wall): don't stand there forever.
            if (++f.stalledTicks > STALL_TICKS) {
                f.stalledTicks = 0;
                f.flank = null;
                stopChase(uuid);
                if (!(blocker instanceof Player)) {
                    f.giveUp(targetUuid);
                    return;
                }
                // Behind another bot with no free side: take another target, or else wait for its turn here.
                f.ignore(targetUuid, UNREACHABLE_IGNORE_TICKS);
                LivingEntity other = scan(fp, bot, f, false);
                if (other == null) f.ignoredUntil.remove(targetUuid);
                setTarget(f, other != null ? other : target);
                return;
            }
        } else {
            f.stalledTicks = 0;
        }
        if (f.flank != null && chasing) return;
        if (inReach && blocker != null) {
            // Someone stands in the line of fire: walk around them to a side the target can be hit from.
            stopChase(uuid);
            if (--f.flankIn <= 0) {
                f.flankIn = FLANK_SEARCH_TICKS;
                f.flank = flankSpot(fp, bot, nms, target);
                if (f.flank != null) {
                    f.flankedTarget = target.getLocation();
                    walkTo(fp, f.flank, 0.5, () -> f.flank = null);
                }
            }
            return;
        }
        f.flank = null;
        if (chasing && targetUuid.equals(f.chasing)) return; // the pathfinder follows a moving target itself

        f.chasing = targetUuid;
        double reach = nms.entityInteractionRange();
        pathfinding.navigate(
                fp,
                new PathfindingService.NavigationRequest(
                        PathfindingService.Owner.ATTACK,
                        () -> {
                            Entity live = Bukkit.getEntity(targetUuid);
                            return live != null && live.isValid() && live.getWorld() == bot.getWorld()
                                    ? live.getLocation()
                                    : null;
                        },
                        // Can't see it yet: stopping at arm's length would leave the obstacle in between.
                        visible ? Math.max(1.2, reach - 0.8) : 1.2,
                        CHASE_RECALC_DISTANCE,
                        10,
                        null,
                        null,
                        // Unreachable (caged, across water, in a wall): leave it alone for a while.
                        () -> f.giveUp(targetUuid),
                        null));
    }

    private static boolean movedAway(Location from, LivingEntity target) {
        Location now = target.getLocation();
        return from.getWorld() != now.getWorld() || from.distanceSquared(now) > 1.0;
    }

    /** The nearest free block from which the bot could hit the target with nobody in between, or null. */
    private @Nullable Location flankSpot(FakePlayer fp, Player bot, ServerPlayer nms, LivingEntity target) {
        double reach = nms.entityInteractionRange() - 0.5; // the walk ends up to half a block off
        BoundingBox box = target.getBoundingBox();
        Vector aim = box.getCenter();
        Location feet = target.getLocation();
        Location from = bot.getLocation();
        double eyeHeight = bot.getEyeHeight();

        List<BoundingBox> bodies = new ArrayList<>();
        for (Entity e : target.getNearbyEntities(reach + 1.0, reach + 1.0, reach + 1.0)) {
            // Hitting another wanted mob on the way is fine; anything else stops the hit.
            if (e.equals(bot) || !(e instanceof LivingEntity) || isWantedTarget(fp, e)) continue;
            if (e instanceof Player p && p.getGameMode() == GameMode.SPECTATOR) continue;
            bodies.add(e.getBoundingBox());
        }

        List<Location> spots = new ArrayList<>();
        int r = (int) Math.ceil(reach + box.getWidthX() / 2);
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    Location spot = feet.getBlock().getLocation().add(dx + 0.5, dy, dz + 0.5);
                    Vector eye = spot.toVector().setY(spot.getY() + eyeHeight);
                    Vector nearest = new Vector(
                            Math.clamp(eye.getX(), box.getMinX(), box.getMaxX()),
                            Math.clamp(eye.getY(), box.getMinY(), box.getMaxY()),
                            Math.clamp(eye.getZ(), box.getMinZ(), box.getMaxZ()));
                    if (nearest.distanceSquared(eye) >= reach * reach) continue;
                    BoundingBox body = BoundingBox.of(spot, 0.3, 0.0, 0.3).expand(0, 0, 0, 0, 1.8, 0);
                    if (body.overlaps(box) || isTaken(bot, spot, body, bodies)) continue;
                    spots.add(spot);
                }
            }
        }
        spots.sort(Comparator.comparingDouble(spot -> spot.distanceSquared(from)));
        for (Location spot : spots) {
            Block block = spot.getBlock();
            if (!block.isPassable()
                    || block.isLiquid()
                    || !block.getRelative(BlockFace.UP).isPassable()
                    || block.getRelative(BlockFace.DOWN).isPassable()) continue;
            Location eye = spot.clone().add(0, eyeHeight, 0);
            Vector dir = aim.clone().subtract(eye.toVector());
            double dist = dir.length();
            if (dist < 1e-6) continue;
            boolean blocked = bodies.stream()
                    .anyMatch(b -> b.clone().expand(0.1).rayTrace(eye.toVector(), dir.clone(), dist) != null);
            if (!blocked && bot.getWorld().rayTraceBlocks(eye, dir, dist, FluidCollisionMode.NEVER, true) == null) {
                return spot;
            }
        }
        return null;
    }

    /** Whether someone stands on this spot, or another fighting bot is already on its way there. */
    private boolean isTaken(Player bot, Location spot, BoundingBox body, List<BoundingBox> bodies) {
        for (BoundingBox other : bodies) {
            if (body.overlaps(other)) return true;
        }
        for (Map.Entry<UUID, Fight> e : fights.entrySet()) {
            if (!e.getKey().equals(bot.getUniqueId()) && spot.equals(e.getValue().flank)) return true;
        }
        return false;
    }

    private void walkTo(FakePlayer fp, Location spot, double arrival, Runnable onFailure) {
        pathfinding.navigate(
                fp,
                new PathfindingService.NavigationRequest(
                        PathfindingService.Owner.ATTACK, () -> spot, arrival, 0.0, 5, null, null, onFailure, null));
    }

    private void stopChase(UUID uuid) {
        if (pathfinding.isNavigating(uuid, PathfindingService.Owner.ATTACK)) {
            pathfinding.cancel(uuid);
        }
    }

    /** No target: hold position, or (chase mode) walk back to where the fight started. */
    private void idle(FakePlayer fp, Player bot, Fight f) {
        UUID uuid = fp.getUuid();
        f.idleTicks++;
        f.flank = null;
        f.ignoredUntil.values().removeIf(until -> until <= f.tick);

        boolean walking = pathfinding.isNavigating(uuid, PathfindingService.Owner.ATTACK);
        if (walking && f.idleTicks == 1) {
            pathfinding.cancel(uuid); // still running at the target it just lost
            walking = false;
        }
        if (!moves(fp) || !Config.attackReturnToPost() || f.post == null) {
            if (walking) pathfinding.cancel(uuid);
            return;
        }
        if (f.idleTicks < Config.attackReturnDelayTicks()) return;
        if (f.post.getWorld() != bot.getWorld()) return;
        if (pathfinding.isNavigating(uuid)) return; // already walking (to the post or for another task)
        if (bot.getLocation().distanceSquared(f.post) < POST_TOLERANCE * POST_TOLERANCE) return;

        // Someone may be standing on the post: wait a moment before trying again.
        walkTo(fp, f.post, 0.8, () -> f.idleTicks = 0);
    }
}
