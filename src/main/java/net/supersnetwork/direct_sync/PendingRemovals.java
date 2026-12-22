package net.supersnetwork.direct_sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Moves explicitly selected mod files to a backup only after Minecraft has exited. */
final class PendingRemovals {
    private static final String HEADER = "directsync-removals/1";

    private PendingRemovals() {}

    static Path marker(Path gameDir) { return gameDir.resolve("mods/.directsync-staging/removals.txt"); }
    static boolean pending(Path gameDir) { return Files.isRegularFile(marker(gameDir)); }

    static boolean isModFile(String filename) {
        String lower = filename.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".jar") || lower.endsWith(".jar.disabled");
    }

    private static Path target(Path gameDir, String name) throws IOException {
        if (!isModFile(name) || name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(":")) {
            throw new IOException("Invalid mod removal filename");
        }
        Path mods = gameDir.resolve("mods").toAbsolutePath().normalize();
        Path target = mods.resolve(name).normalize();
        if (!mods.equals(target.getParent())) throw new IOException("Invalid mod removal path");
        return target;
    }

    static Map<String, String> read(Path gameDir) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        if (!pending(gameDir)) return result;
        var lines = Files.readAllLines(marker(gameDir), StandardCharsets.UTF_8);
        if (lines.isEmpty() || !HEADER.equals(lines.get(0))) throw new IOException("Invalid pending mod removals");
        for (int i = 1; i < lines.size(); i++) {
            String[] fields = lines.get(i).split("\\t", -1);
            if (fields.length != 2 || !fields[1].matches("[0-9a-f]{64}")) throw new IOException("Invalid pending mod removal");
            try {
                String filename = new String(Base64.getUrlDecoder().decode(fields[0]), StandardCharsets.UTF_8);
                target(gameDir, filename);
                result.put(filename, fields[1]);
            } catch (IllegalArgumentException e) { throw new IOException("Invalid pending removal filename", e); }
        }
        return result;
    }

    static void schedule(Path gameDir, String filename, String hash) throws IOException {
        Path path = target(gameDir, filename);
        if (!Files.isRegularFile(path) || !SyncProtocol.sha256(path).equals(hash)) throw new IOException("Mod file changed; refresh the list");
        Map<String, String> entries = read(gameDir);
        entries.put(filename, hash);
        save(gameDir, entries);
    }

    static void cancel(Path gameDir, String filename) throws IOException {
        Map<String, String> entries = read(gameDir);
        entries.remove(filename);
        save(gameDir, entries);
    }

    private static void save(Path gameDir, Map<String, String> entries) throws IOException {
        Path marker = marker(gameDir);
        Files.createDirectories(marker.getParent());
        StringBuilder content = new StringBuilder(HEADER).append('\n');
        entries.forEach((name, hash) -> content.append(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(name.getBytes(StandardCharsets.UTF_8))).append('\t').append(hash).append('\n'));
        Path temp = marker.resolveSibling("removals.tmp");
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        try { Files.move(temp, marker, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(temp, marker, StandardCopyOption.REPLACE_EXISTING); }
    }

    static void apply(Path gameDir) throws IOException {
        Map<String, String> entries = read(gameDir);
        Path backup = gameDir.resolve("mods/.directsync-backups").resolve("removed-" + UUID.randomUUID()).resolve("root");
        for (var entry : entries.entrySet()) {
            Path path = target(gameDir, entry.getKey());
            if (!Files.exists(path)) continue;
            if (!Files.isRegularFile(path) || !SyncProtocol.sha256(path).equals(entry.getValue())) {
                System.out.println("Skipped removal because the mod changed: " + entry.getKey());
                continue;
            }
            Files.createDirectories(backup);
            Files.move(path, backup.resolve(path.getFileName()));
            System.out.println("Removed mod to backup: " + entry.getKey());
        }
        Files.deleteIfExists(marker(gameDir));
    }
}
