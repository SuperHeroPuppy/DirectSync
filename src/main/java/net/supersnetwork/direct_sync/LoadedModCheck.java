package net.supersnetwork.direct_sync;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Checks the mod containers selected by Fabric, including IDs supplied by compatibility mods. */
final class LoadedModCheck {
    private LoadedModCheck() {}

    static Optional<String> mismatch(List<SyncProtocol.ModFile> manifest, Map<String, Path> rootMods,
                                     Function<String, Optional<ModContainer>> findMod) throws IOException {
        Map<String, SyncProtocol.ModFile> required = new HashMap<>();
        for (SyncProtocol.ModFile entry : manifest) required.put(entry.modId(), entry);

        for (SyncProtocol.ModFile entry : manifest) {
            ModContainer loaded = findMod.apply(entry.modId()).orElse(null);
            if (loaded == null) return Optional.of("Fabric did not load " + entry.modId());

            String loadedId = loaded.getMetadata().getId();
            if (!loadedId.equals(entry.modId()) && !loaded.getMetadata().getProvides().contains(entry.modId())) {
                return Optional.of("Fabric selected a mod outside the required pack for " + entry.modId());
            }

            // A provided ID or a nested mod can be selected instead of a standalone JAR.
            // Walk the actual selected containers back to their verified root JAR in the server manifest.
            ModContainer root = loaded;
            Set<String> visited = new HashSet<>();
            while (root != null && root.getOrigin().getKind() == ModOrigin.Kind.NESTED) {
                if (!visited.add(root.getMetadata().getId())) { root = null; break; }
                String parentId = root.getOrigin().getParentModId();
                root = findMod.apply(parentId).orElse(null);
            }
            if (root == null || root.getOrigin().getKind() != ModOrigin.Kind.PATH) {
                return Optional.of("Fabric selected an unverifiable origin for " + entry.modId());
            }
            String rootId = root.getMetadata().getId();
            SyncProtocol.ModFile provider = required.get(rootId);
            Path path = rootMods.get(rootId);
            boolean sameFile = false;
            if (provider != null && path != null) {
                for (Path origin : root.getOrigin().getPaths()) {
                    if (origin.toAbsolutePath().normalize().equals(path.toAbsolutePath().normalize())
                            || (Files.exists(origin) && Files.isSameFile(origin, path))) {
                        sameFile = true;
                        break;
                    }
                }
            }
            if (!sameFile || !SyncProtocol.matches(path, provider)) {
                return Optional.of("Fabric did not load a verified required JAR for " + entry.modId());
            }
        }
        return Optional.empty();
    }
}
