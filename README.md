# Direct Sync

Direct Sync is a Fabric mod for Minecraft Java Edition that keeps a player's mods synchronized with a multiplayer server. When a player connects, Direct Sync checks which files the server requires, downloads available updates, and installs them when Minecraft closes. Players can then reopen the same Minecraft instance and join the server.

## Get started

- **[Installation guide](docs/INSTALLATION.md)** – set up Direct Sync as a player or a server owner.
- **[Full documentation](docs/README.md)** – learn how mod selection, downloads, settings, configuration sync, backups, and networking work in each Minecraft version.
- **[Modrinth](https://modrinth.com/project/direct-sync)** – official Direct Sync project.
- **[GitHub Releases](https://github.com/SuperHeroPuppy/DirectSync/releases)** – published release files, when available.

## Minecraft versions

| Minecraft | Direct Sync | Status | Java | Documentation | Source |
| --- | --- | --- | --- | --- | --- |
| 1.20.1 | R1 | **Official release** | 17+ | [1.20.1 guide](docs/README.md#minecraft-1201) | [1.20.1 branch](https://github.com/SuperHeroPuppy/DirectSync/tree/1.20.1) |
| 1.21.1 | 1.0.0 | Experimental | 21+ | [1.21.1 guide](docs/README.md#minecraft-1211) | [1.21.1 branch](https://github.com/SuperHeroPuppy/DirectSync/tree/1.21.1) |
| 26.3 | 1.0.0 | Experimental | 25+ | [26.3 guide](docs/README.md#minecraft-263) | [26.3 branch](https://github.com/SuperHeroPuppy/DirectSync/tree/26.3) |

R1 for Minecraft 1.20.1 is the official supported release. The 1.21.1 and 26.3 branches are available for testing and have an earlier set of Direct Sync features. Install the JAR for your exact Minecraft version on both the server and the client, together with Fabric API.

## What Direct Sync does

- Checks the required modpack before multiplayer login.
- Downloads missing or changed mods and verifies their file hashes.
- Supports client-only mods, server-only mods, and server mod blacklists.
- Installs updates after Minecraft exits and keeps backups of replaced files.
- Offers automatic restart and reconnection through Modrinth App when available.

R1 also includes exact public downloads from Modrinth, a client pack manager, individual unofficial file approvals, selected server configuration syncing, and official Direct Sync updates.

## Help and feedback

Start with the [troubleshooting guide](docs/README.md#troubleshooting). To report a problem, open an [issue on GitHub](https://github.com/SuperHeroPuppy/DirectSync/issues) and include your Minecraft and Direct Sync versions, whether the problem occurred on the server or client, and the relevant log messages. Remove private addresses, credentials, and other personal information from logs before sharing them.

Direct Sync is distributed under the [MIT License](LICENSE).
