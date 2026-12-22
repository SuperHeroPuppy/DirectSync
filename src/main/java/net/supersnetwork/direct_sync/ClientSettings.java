package net.supersnetwork.direct_sync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/** Per-instance preferences, including approvals bound to the exact unofficial JAR hash. */
record ClientSettings(boolean autoUnofficial, boolean rejectServerConfigs, Set<String> blockedIds,
                      Set<String> approvedUnofficial, String httpPort) {
    ClientSettings {
        blockedIds = Set.copyOf(blockedIds);
        approvedUnofficial = Set.copyOf(approvedUnofficial);
    }

    static ClientSettings load(Path configDir) throws IOException {
        Properties properties = read(configDir);
        Set<String> blocked = new HashSet<>();
        for (String id : properties.getProperty("update-blacklist", "").split("[,\\s]+")) {
            if (SyncProtocol.validModId(id)) blocked.add(id);
        }
        Set<String> approved = new HashSet<>();
        for (String hash : properties.getProperty("approved-unofficial-files", "").split("[,\\s]+")) {
            if (hash.matches("[0-9a-f]{64}")) approved.add(hash);
        }
        return new ClientSettings(Boolean.parseBoolean(properties.getProperty("auto-unofficial", "false")),
                Boolean.parseBoolean(properties.getProperty("reject-server-configs", "false")),
                blocked, approved, properties.getProperty("port", "auto"));
    }

    void save(Path configDir) throws IOException {
        Properties properties = read(configDir);
        properties.setProperty("auto-unofficial", Boolean.toString(autoUnofficial));
        properties.setProperty("reject-server-configs", Boolean.toString(rejectServerConfigs));
        properties.remove("allow-curseforge");
        properties.setProperty("update-blacklist", String.join(",", new TreeSet<>(blockedIds)));
        properties.setProperty("approved-unofficial-files", String.join(",", new TreeSet<>(approvedUnofficial)));
        properties.setProperty("port", httpPort);
        Files.createDirectories(configDir);
        Path path = configDir.resolve("directsync-client.properties");
        Path temp = path.resolveSibling("directsync-client.properties.tmp");
        try (var out = Files.newOutputStream(temp)) {
            properties.store(out, "Direct Sync client settings");
        }
        try {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Properties read(Path configDir) throws IOException {
        Properties properties = new Properties();
        Path path = configDir.resolve("directsync-client.properties");
        if (Files.isRegularFile(path)) {
            try (var in = Files.newInputStream(path)) { properties.load(in); }
        }
        return properties;
    }

    boolean blocked(String id) { return blockedIds.contains(id); }
    boolean allowsUnofficial(String sha256) { return autoUnofficial || approvedUnofficial.contains(sha256); }

    ClientSettings approve(String sha256) {
        Set<String> approved = new HashSet<>(approvedUnofficial);
        approved.add(sha256);
        return new ClientSettings(autoUnofficial, rejectServerConfigs, blockedIds, approved, httpPort);
    }

    int[] httpPorts(int minecraftPort) throws IOException {
        int automatic = minecraftPort + 1;
        if ("auto".equalsIgnoreCase(httpPort)) return automatic <= 65535 ? new int[]{automatic} : new int[0];
        try {
            int configured = Integer.parseInt(httpPort);
            if (configured < 1 || configured > 65535) throw new NumberFormatException();
            return new int[]{configured};
        } catch (NumberFormatException e) {
            throw new IOException("Invalid port in Direct Sync client settings", e);
        }
    }
}
