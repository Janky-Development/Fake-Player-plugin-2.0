package me.bill.fakePlayerPlugin.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;

import me.bill.fakePlayerPlugin.FakePlayerPlugin;

/**
 * Puts a verified release jar into the server's update folder. The server swaps it in on its next
 * start, so nothing is replaced while the plugin is running.
 */
final class UpdateInstaller {

    /** Only ever downloaded from Modrinth's own CDN, over https. */
    private static final String CDN_HOST = "cdn.modrinth.com";

    private static final long MAX_JAR_BYTES = 64L * 1024 * 1024;
    private static final Pattern SAFE_JAR_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*\\.jar");

    private UpdateInstaller() {}

    private record StagedJar(File file, String version) {}

    /** Highest version of this plugin waiting in the update folder, or null when there is none. */
    static String stagedVersion(FakePlayerPlugin plugin) {
        String best = null;
        for (StagedJar jar : stagedJars(plugin)) {
            if (best == null || UpdateChecker.compareVersions(jar.version(), best) > 0) best = jar.version();
        }
        return best;
    }

    /**
     * Downloads {@code release} and stages it. The file must come from Modrinth's CDN, match the
     * published SHA-512, and be this plugin in the announced version. Blocking: call off-thread.
     */
    static void stage(FakePlayerPlugin plugin, UpdateChecker.Release release, String userAgent) throws IOException {
        if (release.url() == null || release.sha512() == null) {
            throw new IOException("Modrinth lists no jar with a checksum for this version");
        }
        URI uri;
        try {
            uri = URI.create(release.url());
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid download address");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !CDN_HOST.equalsIgnoreCase(uri.getHost())) {
            throw new IOException("download host '" + uri.getHost() + "' is not " + CDN_HOST);
        }

        File folder = Bukkit.getUpdateFolderFile();
        if (Bukkit.getUpdateFolder().isBlank()) {
            throw new IOException("the update folder is turned off (settings.update-folder in bukkit.yml)");
        }
        Files.createDirectories(folder.toPath());

        Path target = folder.toPath().resolve(targetName(plugin, release));
        Path part = folder.toPath().resolve(target.getFileName() + ".part");
        try {
            download(uri, part, release.sha512(), userAgent);
            StagedJar jar = read(plugin, part.toFile());
            if (jar == null || UpdateChecker.compareVersions(jar.version(), release.version()) != 0) {
                throw new IOException("the downloaded jar is not " + plugin.getName() + " v" + release.version());
            }
            List<StagedJar> older = stagedJars(plugin);
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            // The server takes any jar of this plugin it finds there, so leave only the new one.
            for (StagedJar old : older) {
                if (!old.file().toPath().equals(target))
                    Files.deleteIfExists(old.file().toPath());
            }
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Keeps a custom jar name such as {@code fpp.jar}; a name with the version in it moves on with the version. */
    private static String targetName(FakePlayerPlugin plugin, UpdateChecker.Release release) {
        String running = plugin.getPluginJar().getName();
        boolean versioned = running.contains(plugin.getPluginMeta().getVersion());
        String published = release.fileName();
        return versioned
                        && published != null
                        && SAFE_JAR_NAME.matcher(published).matches()
                ? published
                : running;
    }

    private static void download(URI uri, Path to, String sha512, String userAgent) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", userAgent);
            if (conn.getResponseCode() != 200) throw new IOException("HTTP " + conn.getResponseCode());

            long total = 0;
            try (InputStream in = conn.getInputStream();
                    OutputStream out = Files.newOutputStream(to)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_JAR_BYTES) throw new IOException("the file is unexpectedly large");
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
        } finally {
            conn.disconnect();
        }
        if (!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(sha512)) {
            throw new IOException("the SHA-512 of the download does not match Modrinth's");
        }
    }

    private static List<StagedJar> stagedJars(FakePlayerPlugin plugin) {
        List<StagedJar> found = new ArrayList<>();
        if (Bukkit.getUpdateFolder().isBlank()) return found;
        File[] files = Bukkit.getUpdateFolderFile().listFiles((dir, name) -> name.endsWith(".jar"));
        if (files == null) return found;
        for (File file : files) {
            StagedJar jar = read(plugin, file);
            if (jar != null) found.add(jar);
        }
        return found;
    }

    /** The jar's version if it is a build of this plugin, otherwise null. */
    private static StagedJar read(FakePlayerPlugin plugin, File file) {
        try (JarFile jar = new JarFile(file)) {
            ZipEntry entry = jar.getEntry("plugin.yml");
            if (entry == null) return null;
            try (InputStreamReader in = new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8)) {
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(in);
                String version = yml.getString("version");
                if (version == null || !plugin.getName().equals(yml.getString("name"))) return null;
                return new StagedJar(file, version);
            }
        } catch (IOException e) {
            return null;
        }
    }
}
