"""Prepare the allowlist and exercise configuration sync through both server transports."""
import hashlib
import pathlib
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request

from smoke_selection import ROOT, PORT

PATH = "example-mod/common settings.toml"
CONTENT = b"max_enchantment_level = 12\n"
OLD = b"max_enchantment_level = 5\n"
IGNORED = "example-mod/private.toml"


def prepare():
    config = ROOT / "run/config"
    (config / PATH).parent.mkdir(parents=True, exist_ok=True)
    (config / PATH).write_bytes(CONTENT)
    (config / IGNORED).write_bytes(b"private_test_value = true\n")
    (config / "directsync-config-files.txt").write_text(f"# Shared settings\nconfig/{PATH}\n", encoding="utf-8")
    print("Prepared the config fixtures. Start runServer, then run this script again.")


def verify():
    with urllib.request.urlopen(f"http://127.0.0.1:{PORT + 1}/config-manifest", timeout=10) as response:
        assert response.read().decode().splitlines() == [
            "directsync-config/1", f"{PATH}\t{len(CONTENT)}\t{hashlib.sha256(CONTENT).hexdigest()}"
        ]
    for private in (IGNORED, "directsync.properties", "directsync-config-files.txt"):
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{PORT + 1}/config/{private}", timeout=10)
            raise AssertionError(f"Server shared unlisted config: {private}")
        except urllib.error.HTTPError as exc:
            assert exc.code == 404

    shared = ROOT / "run/config" / PATH
    try:
        shared.write_bytes(b"changed after server startup")
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{PORT + 1}/config/{PATH.replace(' ', '%20')}", timeout=10)
            raise AssertionError("Server shared a changed configuration")
        except urllib.error.HTTPError as exc:
            assert exc.code == 409
    finally:
        shared.write_bytes(CONTENT)

    version = next(line.split("=", 1)[1] for line in (ROOT / "gradle.properties").read_text().splitlines()
                   if line.startswith("mod_version="))
    java = shutil.which("java")
    jar = ROOT / f"build/libs/direct-sync-{version}.jar"
    assert java and jar.is_file()
    for command, port in (("sync-minecraft", PORT), ("sync", PORT + 1)):
        for rejection in ("accept", "before-sync", "after-sync", "tampered-stage"):
            with tempfile.TemporaryDirectory(prefix="directsync-config-") as temporary:
                game = pathlib.Path(temporary)
                config = game / "config"
                target = config / PATH
                target.parent.mkdir(parents=True)
                target.write_bytes(OLD)
                (config / IGNORED).write_bytes(b"client-only value")
                settings = config / "directsync-client.properties"
                pending = game / "mods/.directsync-staging/configs/pending.txt"
                if rejection == "before-sync":
                    settings.write_text("reject-server-configs=true\n")
                arguments = [java, "-jar", str(jar)]
                subprocess.run(arguments + [command, "--server", "127.0.0.1", "--port", str(port),
                                            "--game-dir", str(game)], check=True, capture_output=True)
                assert target.read_bytes() == OLD
                assert pending.exists() == (rejection != "before-sync")
                if rejection == "after-sync":
                    settings.write_text("reject-server-configs=true\n")
                if rejection == "tampered-stage":
                    (pending.parent / "files" / PATH).write_bytes(b"invalid configuration")
                    result = subprocess.run(arguments + ["apply", "--game-dir", str(game)], capture_output=True)
                    assert result.returncode != 0 and target.read_bytes() == OLD and pending.exists()
                    continue
                if rejection == "accept":  # An accepted config-only update can apply on its own.
                    (game / "mods/.directsync-staging/manifest.txt").unlink()
                subprocess.run(arguments + ["apply", "--game-dir", str(game)], check=True, capture_output=True)
                assert target.read_bytes() == (CONTENT if rejection == "accept" else OLD)
                assert (config / IGNORED).read_bytes() == b"client-only value"
                assert not pending.exists()
                backups = list((game / "mods/.directsync-backups").glob(f"config-*/config/{PATH}"))
                assert [backup.read_bytes() for backup in backups] == ([OLD] if rejection == "accept" else [])
    print("PASS: config allowlist, both transports, config-only apply, backups, rejection before and after staging, changes and tampering rejected, unlisted files preserved")


if __name__ == "__main__":
    if "--prepare" in sys.argv:
        prepare()
    else:
        verify()
