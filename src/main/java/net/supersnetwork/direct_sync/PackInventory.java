package net.supersnetwork.direct_sync;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One entry per local JAR, including disabled JARs and files without readable Fabric metadata. */
final class PackInventory {
    enum Status { CHECKING, MODRINTH, UNOFFICIAL, UNKNOWN }

    record Entry(Path path, ModMetadata.Info info, long size, boolean disabled) {
        String filename() { return path.getFileName().toString(); }
        String id() { return info == null ? "" : info.modId(); }
        String name() { return info == null || info.name().isBlank() ? filename() : info.name(); }
        String version() { return info == null ? "" : info.version(); }
    }

    record Discovery(Status status, String sha256, String projectId, List<URI> iconUrls) {
        static Discovery checking() { return new Discovery(Status.CHECKING, "", "", List.of()); }
    }

    private PackInventory() {}

    static List<Entry> scan(Path mods) throws IOException {
        if (!Files.isDirectory(mods)) return List.of();
        List<Entry> entries = new ArrayList<>();
        try (var paths = Files.list(mods)) {
            for (Path path : paths.toList()) {
                if (!Files.isRegularFile(path) || !PendingRemovals.isModFile(path.getFileName().toString())) continue;
                ModMetadata.Info info = null;
                try { info = ModMetadata.readLocal(path); } catch (IOException ignored) {}
                entries.add(new Entry(path, info, Files.size(path), path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".disabled")));
            }
        }
        entries.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Entry::filename));
        return List.copyOf(entries);
    }

    static Map<String, Discovery> discover(List<Entry> entries) {
        Map<String, String> sha256 = new HashMap<>();
        Map<String, String> sha512 = new HashMap<>();
        Map<String, Long> hashes = new HashMap<>();
        for (Entry entry : entries) {
            try {
                if (Files.size(entry.path()) != entry.size()) continue;
                String hash = SyncProtocol.hash(entry.path(), "SHA-512");
                sha256.put(entry.filename(), SyncProtocol.sha256(entry.path()));
                sha512.put(entry.filename(), hash);
                hashes.put(hash, entry.size());
            } catch (IOException ignored) {}
        }
        PublicModLookup.Lookup lookup = PublicModLookup.lookup(hashes);
        Set<String> projects = new HashSet<>();
        lookup.matches().values().forEach(match -> projects.add(match.projectId()));
        Map<String, List<URI>> icons = PublicModLookup.projectIcons(projects);
        Map<String, Discovery> result = new HashMap<>();
        for (Entry entry : entries) {
            String hash = sha512.getOrDefault(entry.filename(), "");
            PublicModLookup.Match match = lookup.matches().get(hash);
            String project = match == null ? "" : match.projectId();
            Status status = match != null ? Status.MODRINTH : lookup.checked().contains(hash) ? Status.UNOFFICIAL : Status.UNKNOWN;
            result.put(entry.filename(), new Discovery(status, sha256.getOrDefault(entry.filename(), ""),
                    project, icons.getOrDefault(project, List.of())));
        }
        return Map.copyOf(result);
    }

    static byte[] icon(Entry entry, Discovery discovery) {
        for (URI uri : discovery.iconUrls()) {
            try {
                byte[] icon = normalize(PublicModLookup.downloadIcon(uri));
                if (icon != null) return icon;
            } catch (Exception ignored) {}
        }
        if (entry.info() != null && !entry.info().iconPath().isBlank()) {
            try { return normalize(ModMetadata.icon(entry.path(), entry.info())); }
            catch (IOException ignored) {}
        }
        return null;
    }

    /** Validate image dimensions before decoding, then provide the PNG format Minecraft accepts. */
    private static byte[] normalize(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > ModMetadata.MAX_ICON_BYTES) return null;
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) return null;
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 1024 || height > 1024) return null;
                var image = reader.read(0);
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(image, "png", png);
                return png.toByteArray();
            } finally { reader.dispose(); }
        }
    }
}
