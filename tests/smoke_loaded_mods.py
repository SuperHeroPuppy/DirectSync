"""Verify Fabric-provided IDs without accepting unverified replacement JARs."""
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import zipfile


ROOT = pathlib.Path(__file__).resolve().parents[1]
properties = dict(line.split("=", 1) for line in (ROOT / "gradle.properties").read_text().splitlines() if "=" in line)
jar = ROOT / f"build/libs/direct-sync-{properties['mod_version']}.jar"
loader_version = properties["loader_version"]
gradle = pathlib.Path(os.environ.get("GRADLE_USER_HOME", pathlib.Path.home() / ".gradle"))
loader = next((gradle / "caches/modules-2/files-2.1/net.fabricmc/fabric-loader" / loader_version)
              .rglob(f"fabric-loader-{loader_version}.jar"))
java, javac = shutil.which("java"), shutil.which("javac")
assert jar.is_file() and java and javac, "Build the mod with a JDK first"

with tempfile.TemporaryDirectory(prefix="directsync-loaded-") as temporary:
    temp = pathlib.Path(temporary)
    mods = temp / "mods"
    mods.mkdir()
    for mod_id, provides in (("originalmod", []), ("compatmod", ["originalmod"])):
        with zipfile.ZipFile(mods / f"{mod_id}.jar", "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "id": mod_id,
                             "version": "1.0.0", "provides": provides}))
    source = temp / "LoadedSmoke.java"
    source.write_text('''
package net.supersnetwork.direct_sync;

import java.nio.file.*;
import java.lang.reflect.Proxy;
import java.util.*;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;

public class LoadedSmoke {
    private static ModContainer container(String id, List<String> provides, Path jar) {
        return container(id, provides, jar, null);
    }

    private static ModContainer container(String id, List<String> provides, Path jar, String parentId) {
        ModMetadata metadata = (ModMetadata) Proxy.newProxyInstance(ModMetadata.class.getClassLoader(),
                new Class[]{ModMetadata.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "getProvides" -> provides;
                    default -> throw new AssertionError(method.getName());
                });
        ModOrigin origin = (ModOrigin) Proxy.newProxyInstance(ModOrigin.class.getClassLoader(),
                new Class[]{ModOrigin.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getKind" -> parentId == null ? ModOrigin.Kind.PATH : ModOrigin.Kind.NESTED;
                    case "getPaths" -> List.of(jar);
                    case "getParentModId" -> parentId;
                    default -> throw new AssertionError(method.getName());
                });
        return (ModContainer) Proxy.newProxyInstance(ModContainer.class.getClassLoader(),
                new Class[]{ModContainer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMetadata" -> metadata;
                    case "getOrigin" -> origin;
                    default -> throw new AssertionError(method.getName());
                });
    }

    public static void main(String[] args) throws Exception {
        Path mods = Path.of(args[0]);
        Path original = mods.resolve("originalmod.jar");
        Path compatibility = mods.resolve("compatmod.jar");
        var first = new SyncProtocol.ModFile("originalmod.jar", "originalmod", Files.size(original), SyncProtocol.sha256(original));
        var second = new SyncProtocol.ModFile("compatmod.jar", "compatmod", Files.size(compatibility), SyncProtocol.sha256(compatibility));
        var manifest = List.of(first, second);
        assert SyncProtocol.installedMatches(mods, manifest);
        var roots = SyncProtocol.rootMods(mods);
        var alias = container("compatmod", List.of("originalmod"), compatibility);
        var loaded = Map.of("originalmod", alias, "compatmod", alias);
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.ofNullable(loaded.get(id))).isEmpty();
        var normal = Map.of("originalmod", container("originalmod", List.of(), original), "compatmod", alias);
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.ofNullable(normal.get(id))).isEmpty();
        var nested = Map.of("originalmod", container("originalmod", List.of(), original, "compatmod"), "compatmod", alias);
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.ofNullable(nested.get(id))).isEmpty();
        assert LoadedModCheck.mismatch(List.of(first), roots, id -> Optional.ofNullable(nested.get(id))).isPresent();
        assert LoadedModCheck.mismatch(List.of(first), roots, id -> Optional.ofNullable(loaded.get(id))).isPresent();
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.empty()).isPresent();
        var wrongOrigin = container("compatmod", List.of("originalmod"), mods.resolve("different.jar"));
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.of(wrongOrigin)).isPresent();
        Files.writeString(compatibility, "modified");
        assert LoadedModCheck.mismatch(manifest, roots, id -> Optional.ofNullable(loaded.get(id))).isPresent();
        Files.delete(original);
        assert !SyncProtocol.installedMatches(mods, manifest);
        System.out.println("PASS: declared Fabric alias, normal loading, required provider, origin and hash checks, missing file rejection");
    }
}
''', encoding="utf-8")
    classpath = os.pathsep.join(map(str, (jar, loader, temp)))
    subprocess.run([javac, "--release", "17", "-cp", classpath, "-d", str(temp), str(source)], check=True)
    subprocess.run([java, "-ea", "-cp", classpath, "net.supersnetwork.direct_sync.LoadedSmoke", str(mods)], check=True)
