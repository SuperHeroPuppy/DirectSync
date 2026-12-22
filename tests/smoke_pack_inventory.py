"""Verify local inventory, exact public matches, icons, approvals, and removal staging."""
import os
import pathlib
import shutil
import subprocess
import tempfile

from smoke_public_sources import ROOT, CLIENT_MODS, PUBLIC, MODIFIED

version = next(line.split("=", 1)[1] for line in (ROOT / "gradle.properties").read_text().splitlines()
               if line.startswith("mod_version="))
jar = ROOT / f"build/libs/direct-sync-{version}.jar"
cache = pathlib.Path(os.environ.get("GRADLE_USER_HOME", pathlib.Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
gson = next(path for path in (cache / "com.google.code.gson/gson").rglob("gson-*.jar")
            if not path.name.endswith(("-sources.jar", "-javadoc.jar")))
slf4j = next(path for path in (cache / "org.slf4j/slf4j-api").rglob("slf4j-api-*.jar")
             if not path.name.endswith(("-sources.jar", "-javadoc.jar")))
java, javac = shutil.which("java"), shutil.which("javac")
assert java and javac and jar.exists()

with tempfile.TemporaryDirectory(prefix="directsync-inventory-") as temporary:
    temp = pathlib.Path(temporary)
    game = temp / "Example ; Instance"
    mods = game / "mods"
    mods.mkdir(parents=True)
    shutil.copyfile(CLIENT_MODS / PUBLIC, mods / "Public mod [Fabric].jar")
    shutil.copyfile(CLIENT_MODS / MODIFIED, mods / "Modified mod.jar.disabled")
    (mods / "Unknown mod.jar").write_bytes(b"not a Fabric JAR")
    source = temp / "InventorySmoke.java"
    source.write_text('''
package net.supersnetwork.direct_sync;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

public class InventorySmoke {
    public static void main(String[] args) throws Exception {
        Path game = Path.of(args[0]), mods = game.resolve("mods"), config = game.resolve("config");
        var entries = PackInventory.scan(mods);
        assert entries.size() == 3;
        var publicMod = entries.stream().filter(e -> e.filename().equals("Public mod [Fabric].jar")).findFirst().orElseThrow();
        var modified = entries.stream().filter(PackInventory.Entry::disabled).findFirst().orElseThrow();
        var unknown = entries.stream().filter(e -> e.info() == null).findFirst().orElseThrow();
        assert publicMod.id().equals("modmenu");
        assert modified.filename().equals("Modified mod.jar.disabled");
        assert unknown.name().equals("Unknown mod.jar");
        var found = PackInventory.discover(entries);
        var publicInfo = found.get(publicMod.filename());
        var privateInfo = found.get(modified.filename());
        assert publicInfo.status() == PackInventory.Status.MODRINTH : publicInfo;
        assert privateInfo.status() == PackInventory.Status.UNOFFICIAL : privateInfo;
        assert !publicInfo.iconUrls().isEmpty();
        // A public entry without an embedded icon must still render the website icon.
        var noEmbeddedIcon = new PackInventory.Entry(publicMod.path(), null, publicMod.size(), false);
        var icon = PackInventory.icon(noEmbeddedIcon, publicInfo);
        assert icon != null && ImageIO.read(new ByteArrayInputStream(icon)) != null : publicInfo.iconUrls();
        assert PackInventory.icon(unknown, found.get(unknown.filename())) == null;
        ClientSettings settings = ClientSettings.load(config);
        assert !settings.allowsUnofficial(privateInfo.sha256());
        new ClientSettings(false, true, Set.of(modified.id()), Set.of(), "auto").approve(privateInfo.sha256()).save(config);
        settings = ClientSettings.load(config);
        assert settings.rejectServerConfigs() && settings.blocked(modified.id()) && settings.allowsUnofficial(privateInfo.sha256());
        assert !settings.allowsUnofficial("0".repeat(64));
        PendingRemovals.schedule(game, modified.filename(), privateInfo.sha256());
        assert Files.exists(modified.path());
        PendingRemovals.cancel(game, modified.filename());
        assert PendingRemovals.read(game).isEmpty();
        PendingRemovals.schedule(game, modified.filename(), privateInfo.sha256());
        PendingRemovals.schedule(game, unknown.filename(), found.get(unknown.filename()).sha256());
        Files.writeString(unknown.path(), "changed");
        PendingRemovals.apply(game);
        assert !Files.exists(modified.path()) && Files.exists(unknown.path());
        try (var files = Files.walk(mods.resolve(".directsync-backups"))) {
            Path saved = files.filter(p -> p.getFileName().toString().equals(modified.filename())).findFirst().orElseThrow();
            assert SyncProtocol.sha256(saved).equals(privateInfo.sha256());
        }
    }
}
''', encoding="utf-8")
    classpath = os.pathsep.join(map(str, (jar, gson, slf4j, temp)))
    subprocess.run([javac, "--release", "17", "-cp", classpath, "-d", str(temp), str(source)], check=True)
    subprocess.run([java, "-ea", "-cp", classpath, "net.supersnetwork.direct_sync.InventorySmoke", str(game)], check=True)
print("PASS: actual local filenames, disabled and unknown JARs, Modrinth status and website icon, exact approvals, blacklist, removal cancellation and backup")
