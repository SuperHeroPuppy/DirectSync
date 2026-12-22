package net.supersnetwork.direct_sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;

/** Installer for the separate, locally verified official updater payload. */
final class OfficialSelfUpdate {
    private static final String HEADER = "directsync-official/1";

    private OfficialSelfUpdate() {}

    static Path directory(Path gameDir) { return gameDir.resolve("mods/.directsync-staging/official-self"); }
    static Path jar(Path gameDir) { return directory(gameDir).resolve("update.jar"); }
    private static Path marker(Path gameDir) { return directory(gameDir).resolve("pending.txt"); }
    static boolean pending(Path gameDir) { return Files.isRegularFile(marker(gameDir)); }
    static void discard(Path gameDir) throws IOException { Files.deleteIfExists(marker(gameDir)); }

    static void record(Path gameDir, SyncProtocol.ModFile entry, String previousHash) throws IOException {
        if (!SyncProtocol.SELF_MOD_ID.equals(entry.modId()) || !previousHash.matches("[0-9a-f]{64}")
                || !SyncProtocol.matches(jar(gameDir), entry)) throw new IOException("Invalid official update");
        Path temp = directory(gameDir).resolve("pending.tmp");
        Files.writeString(temp, HEADER + "\n" + previousHash + "\n" + entry.line() + "\n", StandardCharsets.UTF_8);
        Files.move(temp, marker(gameDir), StandardCopyOption.REPLACE_EXISTING);
    }

    static void apply(Path gameDir, ClientSettings settings) throws IOException {
        if (!pending(gameDir)) return;
        if (settings.blocked(SyncProtocol.SELF_MOD_ID)) {
            Files.deleteIfExists(marker(gameDir));
            return;
        }
        List<String> lines = Files.readAllLines(marker(gameDir), StandardCharsets.UTF_8);
        if (lines.size() != 3 || !HEADER.equals(lines.get(0)) || !lines.get(1).matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid official Direct Sync update record");
        }
        SyncProtocol.ModFile entry = SyncProtocol.parseManifest(SyncProtocol.HEADER + "\n" + lines.get(2)).get(0);
        if (!SyncProtocol.SELF_MOD_ID.equals(entry.modId())) throw new IOException("Invalid official update ID");
        Path mods = gameDir.resolve("mods");
        Path current = SyncProtocol.rootMods(mods).get(SyncProtocol.SELF_MOD_ID);
        if (current == null || !SyncProtocol.sha256(current).equals(lines.get(1))) {
            if (current != null && SyncProtocol.matches(current, entry)) Files.deleteIfExists(jar(gameDir));
            Files.deleteIfExists(marker(gameDir));
            System.out.println("Skipped an official update because Direct Sync has already changed");
            return;
        }
        Path staged = jar(gameDir);
        if (!SyncProtocol.matches(staged, entry) || !SyncProtocol.SELF_MOD_ID.equals(SyncProtocol.readModId(staged))) {
            throw new IOException("Official Direct Sync update failed verification");
        }
        Path target = mods.resolve(entry.name());
        if (Files.exists(target) && !Files.isSameFile(target, current)) throw new IOException("Official update filename already in use");
        Path backup = mods.resolve(".directsync-backups").resolve("official-" + UUID.randomUUID()).resolve("root");
        Files.createDirectories(backup);
        Path old = backup.resolve(current.getFileName());
        Files.move(current, old);
        try {
            Files.move(staged, target);
        } catch (IOException e) {
            try { Files.move(old, current); } catch (IOException rollback) { e.addSuppressed(rollback); }
            throw e;
        }
        Files.deleteIfExists(marker(gameDir));
        System.out.println("Installed official Direct Sync update: " + entry.name());
    }
}
