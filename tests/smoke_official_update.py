"""Exercise official release selection and isolated self-installation without publishing a release."""
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import zipfile


ROOT = pathlib.Path(__file__).resolve().parents[1]
version = next(line.split("=", 1)[1] for line in (ROOT / "gradle.properties").read_text().splitlines()
               if line.startswith("mod_version="))
jar = ROOT / f"build/libs/direct-sync-{version}.jar"
gradle = pathlib.Path(os.environ.get("GRADLE_USER_HOME", pathlib.Path.home() / ".gradle"))
cache = gradle / "caches/modules-2/files-2.1"
gson = next(path for path in (cache / "com.google.code.gson/gson").rglob("gson-*.jar")
            if not path.name.endswith(("-sources.jar", "-javadoc.jar")))
slf4j = next(path for path in (cache / "org.slf4j/slf4j-api").rglob("slf4j-api-*.jar")
             if not path.name.endswith(("-sources.jar", "-javadoc.jar")))
java, javac = shutil.which("java"), shutil.which("javac")
assert jar.is_file() and java and javac

with tempfile.TemporaryDirectory(prefix="directsync-official-") as temporary:
    temp = pathlib.Path(temporary)
    game = temp / "Example ; Profile"
    mods = game / "mods"
    staged = mods / ".directsync-staging/official-self"
    staged.mkdir(parents=True)
    for path, release in ((mods / "direct-sync-R1.jar", "R1"), (staged / "update.jar", "R2")):
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "id": "directsync", "version": release}))
    source = temp / "OfficialSmoke.java"
    source.write_text('''
package net.supersnetwork.direct_sync;

import com.google.gson.*;
import java.nio.file.*;

public class OfficialSmoke {
    private static JsonObject release(String project, String version, String type, String status, String game, String url) {
        JsonObject result = new JsonObject();
        result.addProperty("project_id", project);
        result.addProperty("version_number", version);
        result.addProperty("version_type", type);
        result.addProperty("status", status);
        JsonArray games = new JsonArray(); games.add(game); result.add("game_versions", games);
        JsonArray loaders = new JsonArray(); loaders.add("fabric"); result.add("loaders", loaders);
        JsonObject file = new JsonObject(); file.addProperty("primary", true); file.addProperty("filename", version + ".jar");
        file.addProperty("size", 1); file.addProperty("url", url);
        JsonObject hashes = new JsonObject(); hashes.addProperty("sha512", "1".repeat(128)); file.add("hashes", hashes);
        JsonArray files = new JsonArray(); files.add(file); result.add("files", files);
        return result;
    }

    public static void main(String[] args) throws Exception {
        String project = "ABCD1234", url = "https://cdn.modrinth.com/data/ABCD1234/versions/EFGH5678/build.jar";
        JsonArray releases = new JsonArray();
        releases.add(release(project, "R2", "release", "listed", "1.20.1", url));
        releases.add(release(project, "R10", "release", "listed", "1.20.1", url));
        releases.add(release("OTHER123", "R99", "release", "listed", "1.20.1", url));
        releases.add(release(project, "R100", "beta", "listed", "1.20.1", url));
        releases.add(release(project, "R101", "release", "unlisted", "1.20.1", url));
        releases.add(release(project, "R102", "release", "listed", "1.21.1", url));
        releases.add(release(project, "R103", "release", "listed", "1.20.1", "https://cdn.modrinth.com/data/OTHER123/versions/EFGH5678/build.jar"));
        assert OfficialUpdate.selectRelease(releases, project).orElseThrow().version().equals("R10");
        assert OfficialUpdate.compare("R10", "R2") > 0;
        assert OfficialUpdate.compare("R1", "R2") < 0;
        Path game = Path.of(args[0]); Path old = game.resolve("mods/direct-sync-R1.jar");
        Path staged = OfficialSelfUpdate.jar(game);
        var newEntry = new SyncProtocol.ModFile("direct-sync-R2.jar", "directsync", Files.size(staged), SyncProtocol.sha256(staged));
        OfficialSelfUpdate.record(game, newEntry, SyncProtocol.sha256(old));
        assert OfficialSelfUpdate.pending(game);
    }
}
''', encoding="utf-8")
    classpath = os.pathsep.join(map(str, (jar, gson, slf4j, temp)))
    subprocess.run([javac, "--release", "17", "-cp", classpath, "-d", str(temp), str(source)], check=True)
    subprocess.run([java, "-ea", "-cp", classpath, "net.supersnetwork.direct_sync.OfficialSmoke", str(game)], check=True)
    subprocess.run([java, "-jar", str(jar), "apply", "--game-dir", str(game)], check=True)
    assert (mods / "direct-sync-R2.jar").is_file()
    assert not (mods / "direct-sync-R1.jar").exists()
    assert list((mods / ".directsync-backups").glob("official-*/root/direct-sync-R1.jar"))
    assert not (staged / "pending.txt").exists()
    assert not (mods / ".directsync-installed-manifest.txt").exists()
    print("PASS: official project release selection, numeric release ordering, standalone self-update, backup and separation from server packs")
