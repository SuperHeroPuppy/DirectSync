package net.supersnetwork.direct_sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The server explicitly selects configuration files; clients stage exact copies for the next launch. */
final class ConfigSync {
    static final int MAX_MANIFEST = 64 * 1024;
    static final int MAX_FILE = 4 * 1024 * 1024;
    private static final int MAX_FILES = 128;
    private static final long MAX_TOTAL = 32L * 1024 * 1024;
    private static final String HEADER = "directsync-config/1";
    private static final Set<String> INTERNAL = Set.of("directsync.properties", "directsync-client.properties",
            "directsync-server-mods.txt", "directsync-excluded-mods.txt", "directsync-config-files.txt");

    record Entry(String path, long size, String sha256) {
        Entry {
            if (!validPath(path) || size < 0 || size > MAX_FILE || !sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid configuration manifest entry");
            }
        }
        String line() { return path + "\t" + size + "\t" + sha256; }
    }

    record Catalog(List<Entry> entries, Map<String, Path> paths) {
        static Catalog empty() { return new Catalog(List.of(), Map.of()); }
    }

    @FunctionalInterface
    interface Download { byte[] fetch(Entry entry) throws Exception; }

    private ConfigSync() {}

    private static boolean validPath(String path) {
        if (path == null || path.isBlank() || path.length() > 180 || path.startsWith("/")
                || INTERNAL.contains(path.toLowerCase(Locale.ROOT))) return false;
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || !part.matches("[A-Za-z0-9 ._+()\\[\\]-]+")
                    || part.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?")) return false;
        }
        return true;
    }

    private static Path safePath(Path root, String relative) throws IOException {
        if (!validPath(relative)) throw new IOException("Invalid config path: " + relative);
        Path base = root.toAbsolutePath().normalize();
        Path real = Files.exists(base) ? base.toRealPath() : base;
        Path current = base;
        for (String part : relative.split("/")) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current) || (Files.exists(current) && !current.toRealPath().startsWith(real))) {
                throw new IOException("Config path leaves its directory: " + relative);
            }
        }
        return current;
    }

    static Catalog scan(Path configDir) throws IOException {
        Path list = configDir.resolve("directsync-config-files.txt");
        if (Files.notExists(list)) {
            Files.writeString(list, "# Optional config files shared with clients, one path relative to config/ per line.\n"
                    + "# Example: example-mod/common.toml\n", StandardCharsets.UTF_8);
        }
        Map<String, Path> paths = new LinkedHashMap<>();
        List<Entry> entries = new ArrayList<>();
        for (String raw : Files.readAllLines(list, StandardCharsets.UTF_8)) {
            String name = raw.trim().replace('\\', '/');
            if (name.isEmpty() || name.startsWith("#")) continue;
            if (name.startsWith("config/")) name = name.substring("config/".length());
            Path path = safePath(configDir, name);
            if (paths.containsKey(name)) continue;
            if (!Files.isRegularFile(path)) throw new IOException("Allowlisted config is missing: " + name);
            long size = Files.size(path);
            if (size > MAX_FILE) throw new IOException("Allowlisted config is too large: " + name);
            entries.add(new Entry(name, size, SyncProtocol.sha256(path)));
            paths.put(name, path);
        }
        parse(manifest(entries)); // Apply the same manifest limits on both sides.
        return new Catalog(List.copyOf(entries), Map.copyOf(paths));
    }

    static String manifest(List<Entry> entries) {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        for (Entry entry : entries) out.append(entry.line()).append('\n');
        return out.toString();
    }

    static List<Entry> parse(String text) throws IOException {
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_MANIFEST) throw new IOException("Config manifest too large");
        String[] lines = text.split("\\r?\\n");
        if (lines.length == 0 || !HEADER.equals(lines[0])) throw new IOException("Unsupported config manifest");
        List<Entry> result = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        long total = 0;
        for (int i = 1; i < lines.length; i++) {
            String[] fields = lines[i].split("\\t", -1);
            try {
                if (fields.length != 3) throw new IllegalArgumentException();
                Entry entry = new Entry(fields[0], Long.parseLong(fields[1]), fields[2]);
                if (!paths.add(entry.path().toLowerCase(Locale.ROOT))) throw new IllegalArgumentException();
                total += entry.size();
                result.add(entry);
                if (result.size() > MAX_FILES || total > MAX_TOTAL) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) { throw new IOException("Invalid configuration manifest line " + (i + 1), e); }
        }
        return List.copyOf(result);
    }

    static boolean matches(Path file, Entry entry) throws IOException {
        return Files.isRegularFile(file) && Files.size(file) == entry.size() && SyncProtocol.sha256(file).equals(entry.sha256());
    }

    static byte[] readSharedFile(Path file, Entry entry) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file)) throw new IOException("Config is no longer available");
        byte[] bytes;
        try (var in = Files.newInputStream(file)) {
            bytes = in.readNBytes((int) entry.size() + 1);
        }
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (bytes.length != entry.size() || !hash.equals(entry.sha256())) {
                throw new IOException("Shared configuration changed; restart the server");
            }
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        return bytes;
    }

    static boolean matchesAll(Path configDir, List<Entry> entries) throws IOException {
        for (Entry entry : entries) if (!matches(safePath(configDir, entry.path()), entry)) return false;
        return true;
    }

    private static Path staging(Path gameDir) { return gameDir.resolve("mods/.directsync-staging/configs"); }
    private static Path marker(Path gameDir) { return staging(gameDir).resolve("pending.txt"); }
    static boolean pending(Path gameDir) { return Files.isRegularFile(marker(gameDir)); }
    static void discard(Path gameDir) throws IOException { Files.deleteIfExists(marker(gameDir)); }

    static boolean stage(Path gameDir, Path configDir, List<Entry> entries, Download download) throws Exception {
        discard(gameDir);
        List<Entry> changed = new ArrayList<>();
        for (Entry entry : entries) {
            if (matches(safePath(configDir, entry.path()), entry)) continue;
            Path staged = safePath(staging(gameDir).resolve("files"), entry.path());
            if (!matches(staged, entry)) {
                byte[] bytes = download.fetch(entry);
                if (bytes.length != entry.size()) throw new IOException("Config download size mismatch: " + entry.path());
                Files.createDirectories(staged.getParent());
                Files.write(staged, bytes);
                if (!matches(staged, entry)) {
                    Files.deleteIfExists(staged);
                    throw new IOException("Config download hash mismatch: " + entry.path());
                }
            }
            changed.add(entry);
        }
        if (changed.isEmpty()) return false;
        Files.createDirectories(staging(gameDir));
        Path temp = marker(gameDir).resolveSibling("pending.tmp");
        Files.writeString(temp, manifest(changed), StandardCharsets.UTF_8);
        Files.move(temp, marker(gameDir), StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    static void apply(Path gameDir, ClientSettings settings) throws IOException {
        if (!pending(gameDir)) return;
        if (settings.rejectServerConfigs()) { discard(gameDir); return; }
        Path config = gameDir.resolve("config");
        List<Entry> entries = parse(Files.readString(marker(gameDir), StandardCharsets.UTF_8));
        Map<Path, Path> replacements = new LinkedHashMap<>();
        for (Entry entry : entries) {
            Path target = safePath(config, entry.path());
            if (matches(target, entry)) continue;
            Path staged = safePath(staging(gameDir).resolve("files"), entry.path());
            if (!matches(staged, entry)) throw new IOException("Staged config failed verification: " + entry.path());
            if (Files.exists(target) && !Files.isRegularFile(target)) throw new IOException("Config target is not a file: " + entry.path());
            replacements.put(target, staged);
        }
        Path backup = gameDir.resolve("mods/.directsync-backups").resolve("config-" + UUID.randomUUID()).resolve("config");
        Map<Path, Path> old = new HashMap<>();
        Map<Path, Path> installed = new LinkedHashMap<>();
        try {
            for (Map.Entry<Path, Path> replacement : replacements.entrySet()) {
                Path target = replacement.getKey();
                Path staged = replacement.getValue();
                Files.createDirectories(target.getParent());
                if (Files.exists(target)) {
                    Path saved = backup.resolve(config.toAbsolutePath().normalize().relativize(target));
                    Files.createDirectories(saved.getParent());
                    Files.move(target, saved);
                    old.put(target, saved);
                }
                Files.move(staged, target);
                installed.put(target, staged);
            }
        } catch (IOException e) {
            for (var entry : installed.entrySet()) {
                try { Files.move(entry.getKey(), entry.getValue()); } catch (IOException rollback) { e.addSuppressed(rollback); }
            }
            for (var entry : old.entrySet()) {
                try { Files.move(entry.getValue(), entry.getKey()); } catch (IOException rollback) { e.addSuppressed(rollback); }
            }
            throw e;
        }
        discard(gameDir);
        System.out.println("Applied " + replacements.size() + " server configuration file(s).");
    }
}
