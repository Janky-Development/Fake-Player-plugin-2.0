package me.bill.fakePlayerPlugin.util;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import me.bill.fakePlayerPlugin.FakePlayerPlugin;
import me.bill.fakePlayerPlugin.config.Config;
import me.bill.fakePlayerPlugin.lang.Lang;
import me.bill.fakePlayerPlugin.permission.Perm;

import net.kyori.adventure.text.Component;

/**
 * Looks for new releases on Modrinth, at startup and every {@code update-checker.check-interval-hours},
 * and stages the newest one that supports this server for the next restart.
 */
public final class UpdateChecker {

    private static final String SLUG = "fake-player-plugin-fpp";
    private static final String PAGE = "https://modrinth.com/plugin/" + SLUG;
    private static final String API =
            "https://api.modrinth.com/v2/project/" + SLUG + "/version?include_changelog=false";

    private static final long TICKS_PER_MINUTE = 20L * 60L;
    private static final long RETRY_MS = 15L * 60L * 1000L;
    private static final Pattern LEADING_NUMBER = Pattern.compile("^\\d{1,9}");

    /** One check at a time, so two of them never write the same download. */
    private static final AtomicBoolean running = new AtomicBoolean();

    private static volatile long lastCheck;
    private static volatile boolean lastFailed;
    /** Last result told to console and admins, so periodic checks do not repeat themselves. */
    private static volatile String announced;

    private UpdateChecker() {}

    /** A Modrinth release with its main jar; the file fields are null when it has none. */
    record Release(
            String version, Set<String> gameVersions, Set<String> loaders, String fileName, String url, String sha512) {

        boolean supports(String minecraft, boolean folia) {
            if (!gameVersions.contains(minecraft)) return false;
            return folia
                    ? loaders.contains("folia")
                    : loaders.contains("paper") || loaders.contains("purpur") || loaders.contains("spigot");
        }
    }

    public static void start(FakePlayerPlugin plugin) {
        if (Config.updateCheckerEnabled()) check(plugin, null, false);
        FppScheduler.runSyncRepeating(
                plugin,
                () -> {
                    if (Config.updateCheckerEnabled() && isDue()) check(plugin, null, false);
                },
                TICKS_PER_MINUTE,
                TICKS_PER_MINUTE);
    }

    private static boolean isDue() {
        long age = System.currentTimeMillis() - lastCheck;
        if (lastCheck == 0L) return true;
        if (lastFailed) return age >= RETRY_MS;
        int hours = Config.updateCheckerIntervalHours();
        return hours > 0 && age >= hours * 3_600_000L;
    }

    /**
     * Checks Modrinth in the background.
     *
     * @param requester gets the result as a message; null for automatic checks
     * @param install download the update even if {@code auto-update} is off
     */
    public static void check(FakePlayerPlugin plugin, CommandSender requester, boolean install) {
        if (!running.compareAndSet(false, true)) {
            if (requester != null) requester.sendMessage(Lang.get("update-busy"));
            return;
        }
        try {
            FppScheduler.runAsync(plugin, () -> {
                try {
                    run(plugin, requester, install);
                } finally {
                    running.set(false);
                }
            });
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    private static void run(FakePlayerPlugin plugin, CommandSender requester, boolean install) {
        String current = stripV(plugin.getPluginMeta().getVersion());
        String userAgent = "FakePlayerPlugin/" + current + " (" + PAGE + ")";

        List<Release> releases;
        try {
            releases = parse(fetch(userAgent));
            if (releases.isEmpty()) throw new IOException("Modrinth returned no releases");
        } catch (IOException | RuntimeException e) {
            if (!lastFailed) FppLogger.warn("Could not check Modrinth for updates: " + describe(e));
            lastFailed = true;
            lastCheck = System.currentTimeMillis();
            tell(plugin, requester, Lang.get("update-failed"));
            return;
        }
        lastFailed = false;
        lastCheck = System.currentTimeMillis();

        String minecraft = Bukkit.getMinecraftVersion();
        Release newest = newest(releases);
        Release usable = newest(
                releases.stream().filter(r -> r.supports(minecraft, isFolia())).toList());
        plugin.setLatestKnownVersion(newest.version());
        plugin.setRunningBeta(false);

        if (usable != null && compareVersions(current, usable.version()) < 0) {
            offer(plugin, requester, install, current, usable, userAgent);
            return;
        }

        int cmp = compareVersions(current, newest.version());
        if (cmp < 0) {
            plugin.setUpdateNotification(null);
            Component msg = Lang.get("update-unsupported", "latest", newest.version(), "mc", minecraft);
            if (announce("unsupported " + newest.version())) {
                FppLogger.info("FPP v" + newest.version() + " is out, but it is not marked for Minecraft " + minecraft
                        + ". Staying on v" + current + ".");
            }
            tell(plugin, requester, msg);
        } else if (cmp > 0) {
            Component msg = Lang.get("update-beta", "current", current, "latest", newest.version());
            plugin.setRunningBeta(true);
            plugin.setUpdateNotification(msg);
            if (announce("beta " + newest.version())) {
                FppLogger.warn("Running BETA v" + current + " (latest stable: v" + newest.version()
                        + "). Download stable: " + PAGE);
                tellAdmins(plugin, requester, msg);
            }
            tell(plugin, requester, msg);
        } else {
            plugin.setUpdateNotification(null);
            if (announce("current")) FppLogger.success("FPP is up to date (v" + current + ").");
            tell(plugin, requester, Lang.get("update-up-to-date", "current", current));
        }
    }

    private static void offer(
            FakePlayerPlugin plugin,
            CommandSender requester,
            boolean install,
            String current,
            Release release,
            String userAgent) {
        String latest = release.version();
        plugin.setLatestKnownVersion(latest);

        String staged = UpdateInstaller.stagedVersion(plugin);
        boolean ready = staged != null && compareVersions(staged, latest) >= 0;
        if (ready) latest = stripV(staged);

        if (!ready && (install || Config.updateCheckerAutoUpdate())) {
            try {
                UpdateInstaller.stage(plugin, release, userAgent);
                ready = true;
            } catch (IOException | RuntimeException e) {
                lastFailed = true; // try again soon instead of after the full interval
                if (announce("failed " + latest)) {
                    FppLogger.warn("Could not download FPP v" + latest + ": " + describe(e)
                            + ". Trying again later; manual download: " + PAGE);
                }
                plugin.setUpdateNotification(available(current, latest));
                tell(plugin, requester, Lang.get("update-download-failed", "latest", latest));
                return;
            }
        }

        Component msg =
                ready ? Lang.get("update-staged", "current", current, "latest", latest) : available(current, latest);
        plugin.setUpdateNotification(msg);
        if (announce((ready ? "staged " : "available ") + latest)) {
            if (ready) {
                FppLogger.success("FPP v" + latest + " is downloaded and will be installed on the next restart"
                        + " (running v" + current + ").");
            } else {
                FppLogger.warn("Update available! v" + current + " → v" + latest
                        + " | Run /fpp update install, or download: " + PAGE);
            }
            tellAdmins(plugin, requester, msg);
        }
        tell(plugin, requester, msg);
    }

    private static Component available(String current, String latest) {
        return Lang.get("update-available", "current", current, "latest", latest)
                .append(Component.newline())
                .append(Lang.get("update-install-hint", "latest", latest));
    }

    private static boolean announce(String result) {
        if (result.equals(announced)) return false;
        announced = result;
        return true;
    }

    private static void tell(FakePlayerPlugin plugin, CommandSender requester, Component msg) {
        if (requester != null) FppScheduler.runSync(plugin, () -> requester.sendMessage(msg));
    }

    private static void tellAdmins(FakePlayerPlugin plugin, CommandSender except, Component msg) {
        FppScheduler.runSync(plugin, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!p.equals(except) && (Perm.has(p, Perm.OP) || Perm.has(p, Perm.NOTIFY))) p.sendMessage(msg);
            }
        });
    }

    // ── Modrinth ─────────────────────────────────────────────────────────────────────────────

    private static String fetch(String userAgent) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(API).toURL().openConnection();
        try {
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", userAgent);
            int code = conn.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (Reader in = new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8)) {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[8192];
                int n;
                while ((n = in.read(buf)) != -1) sb.append(buf, 0, n);
                return sb.toString();
            }
        } finally {
            conn.disconnect();
        }
    }

    /** All versions published as "release"; betas and alphas are left out. */
    static List<Release> parse(String json) {
        List<Release> releases = new ArrayList<>();
        for (JsonElement el : JsonParser.parseString(json).getAsJsonArray()) {
            JsonObject version = el.getAsJsonObject();
            if (!"release".equals(string(version, "version_type"))) continue;
            String number = string(version, "version_number");
            if (number == null) continue;

            JsonObject jar = mainJar(version);
            JsonObject hashes = jar != null && jar.has("hashes") ? jar.getAsJsonObject("hashes") : null;
            releases.add(new Release(
                    stripV(number),
                    strings(version, "game_versions"),
                    strings(version, "loaders"),
                    jar == null ? null : string(jar, "filename"),
                    jar == null ? null : string(jar, "url"),
                    hashes == null ? null : string(hashes, "sha512")));
        }
        return releases;
    }

    /** The highest version number, which is not always the last one published. Null for an empty list. */
    static Release newest(List<Release> releases) {
        Release best = null;
        for (Release r : releases) {
            if (best == null || compareVersions(r.version(), best.version()) > 0) best = r;
        }
        return best;
    }

    private static JsonObject mainJar(JsonObject version) {
        JsonObject first = null;
        if (!version.has("files")) return null;
        for (JsonElement el : version.getAsJsonArray("files")) {
            JsonObject file = el.getAsJsonObject();
            String name = string(file, "filename");
            if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
            if (file.has("primary") && file.get("primary").getAsBoolean()) return file;
            if (first == null) first = file;
        }
        return first;
    }

    private static String string(JsonObject object, String key) {
        JsonElement el = object.get(key);
        return el == null || el.isJsonNull() ? null : el.getAsString();
    }

    private static Set<String> strings(JsonObject object, String key) {
        Set<String> out = new HashSet<>();
        JsonArray array = object.has(key) ? object.getAsJsonArray(key) : new JsonArray();
        for (JsonElement el : array) out.add(el.getAsString());
        return out;
    }

    // ── versions ─────────────────────────────────────────────────────────────────────────────

    /** Compares number by number; {@code 2.2.0-beta} comes before {@code 2.2.0}. */
    static int compareVersions(String a, String b) {
        String[] left = stripV(a).split("\\+", 2)[0].split("-", 2);
        String[] right = stripV(b).split("\\+", 2)[0].split("-", 2);
        String[] l = left[0].split("\\.");
        String[] r = right[0].split("\\.");
        for (int i = 0; i < Math.max(l.length, r.length); i++) {
            int cmp = Integer.compare(number(l, i), number(r, i));
            if (cmp != 0) return cmp;
        }
        return Integer.compare(right.length, left.length);
    }

    private static int number(String[] parts, int i) {
        if (i >= parts.length) return 0;
        Matcher m = LEADING_NUMBER.matcher(parts[i]);
        return m.find() ? Integer.parseInt(m.group()) : 0;
    }

    private static String stripV(String v) {
        return v.startsWith("v") ? v.substring(1) : v;
    }

    private static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static String describe(Exception e) {
        String type = e.getClass().getSimpleName();
        if (e.getMessage() == null) return type;
        return e.getClass() == IOException.class ? e.getMessage() : type + ": " + e.getMessage();
    }
}
