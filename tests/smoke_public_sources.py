"""Prepare two real public JARs, run the development server, then verify partial staging."""
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import zipfile


ROOT = pathlib.Path(__file__).resolve().parents[1]
CLIENT_MODS = ROOT / "run/mods/client"
PUBLIC = "ds-public-smoke-modmenu.jar"
MODIFIED = "ds-public-smoke-modified.jar"
PORT = 25702
USER_AGENT = {"User-Agent": "SuperHeroPuppy/DirectSync-test (https://github.com/SuperHeroPuppy/DirectSync)"}


def prepare():
    CLIENT_MODS.mkdir(parents=True, exist_ok=True)
    for project, filename, modify in (("modmenu", PUBLIC, False), ("appleskin", MODIFIED, True)):
        path = CLIENT_MODS / filename
        assert not path.exists(), f"Fixture already exists: {path}"
        query = urllib.parse.urlencode({"loaders": '["fabric"]', "game_versions": '["1.20.1"]'})
        request = urllib.request.Request(f"https://api.modrinth.com/v2/project/{project}/version?{query}",
                                         headers=USER_AGENT)
        with urllib.request.urlopen(request, timeout=15) as response:
            versions = json.load(response)
        file = next(file for file in versions[0]["files"] if file["primary"])
        with urllib.request.urlopen(urllib.request.Request(file["url"], headers=USER_AGENT), timeout=30) as response:
            data = response.read()
        assert hashlib.sha512(data).hexdigest() == file["hashes"]["sha512"]
        path.write_bytes(data)
        if modify:
            with zipfile.ZipFile(path, "a") as jar:
                jar.comment = b"Direct Sync modified-file smoke test"
    print("Prepared public and modified fixtures. Start runServer with public-downloads=true.")


def verify():
    version = next(line.split("=", 1)[1] for line in (ROOT / "gradle.properties").read_text().splitlines()
                   if line.startswith("mod_version="))
    jar = ROOT / f"build/libs/direct-sync-{version}.jar"
    assert jar.is_file(), "Build the mod first"
    java, javac = shutil.which("java"), shutil.which("javac")
    assert java and javac, "A JDK is required"
    with tempfile.TemporaryDirectory(prefix="directsync-public-") as temporary:
        temp = pathlib.Path(temporary)
        game = temp / "game"
        (game / "mods").mkdir(parents=True)
        shutil.copyfile(CLIENT_MODS / "clientfolder.jar", game / "mods/clientfolder.jar")
        source = temp / "PublicSmoke.java"
        source.write_text('''
package net.supersnetwork.direct_sync;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class PublicSmoke {
    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = Integer.parseInt(args[0]);
        Path game = Path.of(args[1]);
        var manifest = MinecraftStatusSync.fetchManifest(host, port);
        var sources = PublicSources.parse(new String(MinecraftStatusSync.fetchResource(host, port, "sources",
                PublicSources.MAX_BYTES), StandardCharsets.UTF_8), manifest);
        assert sources.equals(DirectSyncCli.fetchPublicSources(host, port + 1, manifest));
        assert sources.get("ds-public-smoke-modmenu.jar").provider() == PublicSources.Provider.MODRINTH;
        assert !sources.containsKey("ds-public-smoke-modified.jar");
        assert !sources.containsKey("clientfolder.jar");
        var staging = new DirectSyncCli.Staging(game);
        var skipped = new ArrayList<SyncProtocol.ModFile>();
        SyncProtocol.ModFile publicEntry = null;
        for (var entry : manifest) {
            if (staging.ready(entry)) continue;
            var source = sources.get(entry.name());
            if (source == null) skipped.add(entry);
            else {
                staging.downloadPublic(entry, source, null);
                if (entry.name().equals("ds-public-smoke-modmenu.jar")) publicEntry = entry;
            }
        }
        assert publicEntry != null && staging.ready(publicEntry);
        assert skipped.stream().noneMatch(entry -> entry.name().equals("clientfolder.jar"));
        var modified = skipped.stream().filter(entry -> entry.name().equals("ds-public-smoke-modified.jar")).findFirst().orElseThrow();
        Path pending = game.resolve("mods/.directsync-staging/manifest.txt");
        try { staging.finish(manifest); throw new AssertionError("Incomplete pack was accepted"); }
        catch (java.io.IOException expected) { assert !Files.exists(pending); }
        staging.downloadServer(modified, host, port, -1, true, null);
        assert staging.ready(modified) && !Files.exists(pending);
        for (var entry : skipped) if (!staging.ready(entry)) staging.downloadServer(entry, host, port, -1, true, null);
        staging.finish(manifest);
        assert Files.isRegularFile(pending);
        var wrong = new SyncProtocol.ModFile("wrong.jar", "wrongid", publicEntry.size(), "0".repeat(64));
        try { staging.downloadPublic(wrong, sources.get(publicEntry.name()), null); throw new AssertionError("Wrong hash accepted"); }
        catch (java.io.IOException expected) { assert !staging.ready(wrong); }
    }
}
''', encoding="utf-8")
        subprocess.run([javac, "--release", "17", "-cp", str(jar), "-d", str(temp), str(source)], check=True)
        subprocess.run([java, "-ea", "-cp", os.pathsep.join((str(jar), str(temp))),
                        "net.supersnetwork.direct_sync.PublicSmoke", str(PORT), str(game)], check=True)
        subprocess.run([java, "-cp", str(jar), "net.supersnetwork.direct_sync.DirectSyncCli",
                        "apply", "--game-dir", str(game)], check=True)
        for filename in (PUBLIC, MODIFIED, "clientfolder.jar"):
            assert (game / "mods" / filename).read_bytes() == (CLIENT_MODS / filename).read_bytes()
    print("PASS: public download, exact hash check, modified/private skips, existing local file, individual and remaining server downloads, complete apply")


if __name__ == "__main__":
    if "--prepare" in sys.argv:
        prepare()
    elif "--cleanup" in sys.argv:
        for name in (PUBLIC, MODIFIED):
            (CLIENT_MODS / name).unlink(missing_ok=True)
    else:
        verify()
