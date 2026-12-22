# Direct Sync documentation

[Project overview](../README.md) · [Installation guide](INSTALLATION.md)

This reference explains how Direct Sync works, which settings are available, and how each Minecraft version handles updates. R1 for Minecraft 1.20.1 is the official supported release. Minecraft 1.21.1 and 26.3 currently use experimental 1.0.0 builds with an earlier feature set.

## Contents

- [Version comparison](#version-comparison)
- [How synchronization works](#how-synchronization-works)
- [Server mod selection](#server-mod-selection)
- [Networking](#networking)
- [Minecraft 1.20.1 (R1)](#minecraft-1201)
- [Minecraft 1.21.1 (experimental)](#minecraft-1211)
- [Minecraft 26.3 (experimental)](#minecraft-263)
- [Testing branch behavior](#testing-branch-behavior)
- [Manual recovery](#manual-recovery)
- [Troubleshooting](#troubleshooting)

## Version comparison

| Feature | Minecraft 1.20.1 | Minecraft 1.21.1 | Minecraft 26.3 |
| --- | --- | --- | --- |
| Direct Sync version | R1 | 1.0.0 | 1.0.0 |
| Support status | **Official release** | Experimental | Experimental |
| Java | 17+ | 21+ | 25+ |
| Minimum Fabric Loader | 0.16.0 | 0.19.4 | 0.20.1 |
| Fabric API | Required | Required | Required |
| Automatic pre-login pack checks | Yes | Yes | Yes |
| Downloads through Minecraft's TCP port | Yes | Yes | Yes |
| Direct downloads from server | With approval by default | Automatic | Automatic |
| Exact downloads from Modrinth | Yes | Unavailable | Unavailable |
| In-game pack manager | Yes | Unavailable | Unavailable |
| Client update blacklist and file approvals | Yes | Unavailable | Unavailable |
| Selected server configuration sync | Yes | Unavailable | Unavailable |
| Direct Sync updates | Official Modrinth project | Server modpack | Server modpack |
| Newer client mod submissions | Disabled | Server quarantine | Server quarantine |
| Modrinth App restart and reconnect | Yes | Yes | Yes |
| Backups of replaced mods | Yes | Yes | Yes |

Each Minecraft version requires its own Direct Sync JAR and a matching Fabric API. The experimental JARs share the version number `1.0.0`, so always check the Minecraft version associated with the download.

## How synchronization works

### When a player connects

1. The server reads its mod files when it starts and creates a manifest, which is a list of required filenames, Fabric mod IDs, file sizes, and SHA-256 hashes.
2. Direct Sync checks the manifest and compares it with the client's installed mods before the normal multiplayer login and Fabric registry sync.
3. Required missing or changed JARs are downloaded and verified. R1 uses Modrinth for exact public matches and offers server downloads for the remaining files. The experimental versions download from the server.
4. Verified updates wait in a staging folder until Minecraft closes. The update helper then installs them into the instance's ordinary `mods` folder.
5. The player restarts Minecraft so Fabric can load the new files. If the instance is recognized as a Modrinth App profile, Direct Sync can request a restart and reconnection automatically.

Direct Sync discovers the active Minecraft instance from Fabric Loader. Every launcher profile has its own mods and configuration. The client needs its regular `mods` folder, with Direct Sync and Fabric API installed initially.

### Updates, staging, and backups

| Location inside the client instance | Purpose |
| --- | --- |
| `mods/` | Active installed mods. |
| `mods/.directsync-staging/` | Verified downloads waiting to be installed and update helper files. |
| `mods/.directsync-staging/apply.log` | Log of update installation or restart errors. |
| `mods/.directsync-installed-manifest.txt` | Record of mods managed by the last applied server update. |
| `mods/.directsync-backups/` | Previous versions and obsolete managed mods moved out of active `mods/`. |

Unrelated client mods are preserved. When a later server manifest no longer includes a previously managed mod, Direct Sync moves the obsolete JAR into a backup. R1 also preserves mods blocked from updates by the player.

Older installations may have a `mods/directsync` folder. Direct Sync migrates this legacy folder when the next update is applied. After migration, remove any legacy client launcher argument that explicitly adds that folder through `fabric.addMods`.

Modrinth App relaunch uses the local instance identifier and the address of the server being joined. If Direct Sync cannot identify the instance or request a relaunch, the player can choose **Quit Minecraft** and restart manually from their launcher.

### File integrity and trust

All versions enforce the following limits on the combined shared and client-only pack.

| Limit | Value |
| --- | --- |
| Required JARs | 256 |
| Single JAR size | 128 MiB |
| Combined size | 1 GiB |
| Mod manifest size | 64 KiB |
| JAR filename length | 128 characters |

The required JAR filenames and Fabric mod IDs must be unique. Direct Sync verifies downloaded bytes against the file size and SHA-256 hash in the manifest. Only synchronize with servers you trust, since Java mod JARs can execute code once Minecraft loads them. The server manifest is unauthenticated. Server blacklists rely on the loaded mod IDs reported by the client, which a modified client can misreport.

## Server mod selection

### Folder layout

Use the following directories on the server. Direct Sync creates its additional folders and configuration files on the first successful server start.

| Folder | Purpose |
| --- | --- |
| `mods/` | Standard Fabric mod directory. Contains shared mods, Fabric API, Direct Sync, and any ordinary server-only mods. Direct Sync selects eligible root JARs. |
| `mods/client/` | Client-only JARs that Direct Sync provides to players. Fabric's normal server mod scan ignores this subfolder. |
| `mods/server/` | Server-only JARs kept outside automatic client distribution. Fabric needs an additional startup argument to load them. |
| `mods/Blacklist/` | JARs used to identify Fabric mod IDs forbidden on clients. Clients reporting a loaded blacklisted mod receive a disconnect notice. |

Install Fabric API and Direct Sync in the normal root `mods/` folder on both the server and every client. Keep each shared mod in one location so the manifest contains a single entry for its mod ID.

### Server settings

The following files are generated in the server's `config` directory.

| File | Purpose |
| --- | --- |
| `directsync.properties` | General server settings, including automatic or manual selection and the optional HTTP service. |
| `directsync-server-mods.txt` | List of root JAR filenames selected when manual mode is enabled. |
| `directsync-excluded-mods.txt` | List of root JAR filenames excluded from distribution. |
| `directsync-config-files.txt` | R1 only. List of configuration files explicitly allowed for client synchronization. |

`config/directsync.properties` contains these general settings.

| Setting | Default | Meaning |
| --- | --- | --- |
| `selection` | `auto` | Automatically select eligible root JARs. Set to `manual` to use the shared-mod list. |
| `bind` | `0.0.0.0` | Network interface for the optional HTTP sync service. |
| `port` | `auto` | HTTP sync port. With `auto`, the service uses the Minecraft port plus one. |
| `public-downloads` | `true` | R1 only. Resolve exact public file matches on Modrinth. Set to `false` to offer required downloads from the server. |

### Automatic selection

Automatic mode is the default. It examines Fabric JARs directly inside the server's `mods` directory. Fabric API and mods explicitly declaring `environment: "server"` are excluded from automatic sharing.

- R1 also excludes Direct Sync itself and includes root JARs declaring `environment: "client"`.
- The experimental versions include Direct Sync in standard root selection. Their automatic root selection excludes JARs declaring `environment: "client"`, so place client-only files in `mods/client/` to distribute them.

Some server-only mods use general Fabric metadata and may be selected automatically. Add their exact filenames to `config/directsync-excluded-mods.txt` to keep them server-only.

### Manual selection

To choose the exact shared JARs, set `selection=manual` in `config/directsync.properties`. Then add one exact root JAR filename per line to `config/directsync-server-mods.txt`.

```text
# Example shared JARs. Use your actual filenames.
example-shared-mod.jar
example-dependency.jar
```

The exclusion list also applies in manual mode. `mods/client/` continues to supply client-only files in both selection modes. Keep server-only JARs and Fabric API out of the manual selection. Direct Sync R1 excludes its own mod ID in either mode and in `mods/client/`.

In the experimental versions, include the server's Direct Sync JAR in the manual list if you want clients to receive that version through server synchronization.

### Loading a dedicated server-only folder

Fabric Loader normally scans the root `mods` folder only. If you place server-only mods in `mods/server/`, add a Java startup argument using the absolute path to that server's folder.

```text
-Dfabric.addMods=/path/to/server/mods/server
```

Place the argument before `-jar` or the server's main class. Quote the entire argument if its path contains spaces. Direct Sync warns in the server log when a JAR in `mods/server/` has not been loaded. You can also keep a server-only JAR in root `mods/` and put its filename in the exclusion list, which lets Fabric load it normally.

Restart the server after changing JARs, selection settings, exclusions, or blacklists so Direct Sync can create a new manifest.

## Networking

All three versions support transfers using Minecraft's published TCP port. Direct Sync uses a special status connection to request the manifest, mod files, and other supported information before login.

For example, if players connect to Minecraft on port `25602`, Direct Sync can use that same port. In a Docker bridge deployment, publish the Minecraft TCP port used by your server. With host networking, use the actual Minecraft listening port.

The optional HTTP service uses `port=auto` by default, which would select `25603` in that example. It can be useful for manual or fallback transfers. If you choose to expose HTTP, set the server's `bind` and `port` in `config/directsync.properties` as needed. For a custom HTTP fallback port, set `port` in the client's `config/directsync-client.properties` to match it. The normal Minecraft-port transfer can continue when the HTTP socket fails to bind.

| Connection type | Port used |
| --- | --- |
| Normal Minecraft and Direct Sync status transfer | Minecraft server port |
| Optional HTTP transfer with `port=auto` | Minecraft server port + 1 |
| Custom HTTP transfer | Configured `port` |

R1 uses Minecraft's normal address resolution, including DNS SRV records, and can retry synchronization using the actual connected address during login. The experimental versions use the entered host and port for their pre-connection check. If an experimental client has trouble with a hostname that uses an SRV record, try the server's explicit Minecraft host and port.

## Minecraft 1.20.1

**Direct Sync R1 · Official supported release**

| Requirement | Version |
| --- | --- |
| Minecraft | 1.20.1 |
| Java | 17 or newer |
| Fabric Loader | 0.16.0 or newer |
| Fabric API | Matching 1.20.1 release |
| Direct Sync | `direct-sync-R1.jar` |

Source branch on [GitHub](https://github.com/SuperHeroPuppy/DirectSync/tree/1.20.1).

R1 introduces Modrinth public downloads, a full client pack manager, automatic unofficial download preferences, per-file approvals, optional server configuration syncing, and official-only Direct Sync updates. The server's transfer service is download-only.

Shared JAR filenames may contain spaces, periods, underscores, plus signs, hyphens, parentheses, and square brackets. For example, `Example Mod [1.20.1].jar` is valid. Begin each filename with a letter or number and use the `.jar` extension.

### Downloading required mods

At server startup, Direct Sync checks the exact files against Modrinth's SHA-512 file lookup. A successful public match must also match the file size. The client downloads that exact file from Modrinth and verifies its SHA-256 hash and size against the server manifest. This allows public files to use Modrinth's download infrastructure. Modrinth lookup requires no API key.

Private mods, modified JARs, and failed public downloads appear in the **remaining mods** screen when a connection requires them. Matching installed or previously verified staged files are omitted. Players have several choices.

| Button | Action |
| --- | --- |
| **Download** | Download a single file from the server for this update. |
| **Allow file** | Remember approval of that exact file hash and download it. |
| **Download all** | Download all remaining unblocked files from the server. |
| **Back** | Return without completing the update. Individually verified downloads remain staged for a later connection. |

Required mods blocked in the pack manager stay visible until unblocked. The complete required pack must be ready before Direct Sync applies the modpack update.

When Fabric loads a compatibility mod declaring a provided mod ID, R1 can accept that provider for the required ID if the provider's own JAR also matches the server manifest. This handles declared Fabric compatibility providers while retaining the file verification checks.

### Pack manager and client settings

Open Minecraft's multiplayer menu and select the chain button in the upper-right corner. The Direct Sync pack manager lists the actual installed JAR files, including disabled files. It displays their names, filenames, versions, mod IDs, and icons. Exact public matches use the Modrinth project icon when available. Other entries display a local embedded icon or the Mod ID fallback. The source tag indicates whether the file is publicly matched, unofficial, or currently unavailable for lookup.

Use the search field and filters to locate specific mods. Select an entry to view and manage it.

| Control | What it does |
| --- | --- |
| **Unofficial: Ask / Auto** | Ask for approval of unofficial downloads from the server or automatically accept all missing unofficial files. The default is Ask. |
| **Allow this file / Revoke approval** | Approve or revoke an exact unofficial JAR using its SHA-256 hash. An altered file or new version requires a new approval while Ask is enabled. |
| **Block updates / Unblock updates** | Prevent or allow updates for a specific Fabric mod ID. A blocked required mismatch must be resolved before the player can join. |
| **Blocked IDs** | Manage all blocked mod IDs, including mods absent from the local instance. |
| **Delete file / Undo removal** | Schedule removal of a selected JAR after Minecraft closes or cancel that removal. Removed files are moved to a backup. A required mod can be offered again on subsequent connections. |
| **Server configs: Accept / Reject** | Allow or decline server configuration updates. Accept is the default. |
| **Check Direct Sync update** | Look for a newer official Direct Sync release on Modrinth. |
| **Refresh** | Rescan installed files and public sources. |

These settings are stored per instance in `config/directsync-client.properties`.

| Property | Default | Meaning |
| --- | --- | --- |
| `auto-unofficial` | `false` | Whether to automatically download required unofficial files. |
| `reject-server-configs` | `false` | Whether to refuse server configuration updates. |
| `update-blacklist` | Empty | Comma-separated Fabric mod IDs blocked from updates. |
| `approved-unofficial-files` | Empty | Comma-separated SHA-256 hashes of individually approved files. |
| `port` | `auto` | Optional HTTP fallback port. |

### Server configuration sync

R1 creates `config/directsync-config-files.txt` on the server. The list is empty by default. Add one file path per line for any mod configuration that needs to match on players' clients.

```text
# Example files to share with clients.
enchantments-common.toml
example-mod/settings.json
```

The paths are relative to the server's `config/` directory. An optional `config/` prefix is accepted. Use the actual config filenames, including any subfolders. Every listed file must exist when the server starts. Direct Sync checks paths to keep transfers within the config directory and excludes its internal settings files. Restart the server after editing a listed file or changing the list.

| Configuration limit | Value |
| --- | --- |
| Listed files | 128 |
| Individual file size | 4 MiB |
| Combined file size | 32 MiB |
| Configuration manifest | 64 KiB |

Only share configurations intended for players. Keep credentials and server-only secrets outside the allowlist.

The client compares configuration file hashes and prepares exact copies of changed or missing files. They apply when Minecraft exits, alongside the completed modpack update. A config-only update also works when all required mods already match. Replaced configurations are kept in `mods/.directsync-backups/config-*/config/`. Existing unlisted files are preserved.

Players who select **Server configs: Reject**, or set `reject-server-configs=true`, keep their own configuration files. Rejection also cancels application of previously staged config updates. The player's required mods are still checked normally.

### Direct Sync updates

The server excludes Direct Sync from its distributed modpack. Direct Sync itself checks its [official Modrinth project](https://modrinth.com/project/direct-sync) for listed Fabric 1.20.1 releases in the R1, R2, and subsequent release sequence. It verifies the release's official SHA-512 hash, size, Fabric mod ID, and version, then stages the verified update separately. The existing Direct Sync JAR is backed up when the official update is installed.

## Minecraft 1.21.1

**Direct Sync 1.0.0 · Experimental/testing branch**

| Requirement | Version |
| --- | --- |
| Minecraft | 1.21.1 |
| Java | 21 or newer |
| Fabric Loader | 0.19.4 or newer |
| Fabric API | Matching 1.21.1 release |
| Direct Sync | `direct-sync-1.0.0.jar` for 1.21.1 |

Source branch on [GitHub](https://github.com/SuperHeroPuppy/DirectSync/tree/1.21.1).

This branch contains the original server-based synchronization system. It checks the modpack before login, downloads required files through the Minecraft port or optional HTTP service, and applies updates on exit with backups. It can request a restart and reconnection through Modrinth App.

Use `mods/client/` for client-only files, the common server selection and exclusion settings, and the server blacklist. The server can distribute Direct Sync itself and can receive newer client mod submissions into quarantine. Modrinth public download resolution, the R1 pack manager, individual approvals, and configuration sync remain unavailable on this branch. See [testing branch behavior](#testing-branch-behavior) for the update and quarantine workflow.

## Minecraft 26.3

**Direct Sync 1.0.0 · Experimental/testing branch**

| Requirement | Version |
| --- | --- |
| Minecraft | 26.3 |
| Java | 25 or newer |
| Fabric Loader | 0.20.1 or newer |
| Fabric API | Matching 26.3 release |
| Direct Sync | `direct-sync-1.0.0.jar` for 26.3 |

Source branch on [GitHub](https://github.com/SuperHeroPuppy/DirectSync/tree/26.3).

This testing branch targets the newer Minecraft and Fabric runtime. It retains the 1.0.0 synchronization workflow used in the 1.21.1 branch, including direct server downloads, client-only and server-only folder selection, server blacklists, quarantine review, backups, and Modrinth App reconnection. The R1 Modrinth download and pack management features remain specific to the 1.20.1 release. Follow the [testing branch behavior](#testing-branch-behavior) when using 26.3.

## Testing branch behavior

The following applies to Minecraft 1.21.1 and 26.3, both with Direct Sync 1.0.0.

### Server downloads and updates

Required mods are downloaded directly from the server and verified before they are installed after Minecraft closes. The server can include Direct Sync itself in the required pack. When switching to one of these experimental versions, use the Direct Sync and Fabric API files for that specific Minecraft version.

For shared JAR filenames, use letters, numbers, periods, underscores, plus signs, and hyphens, with a letter or number at the beginning and the `.jar` extension. For example, `example-mod-1.0.jar` is valid. Rename files containing spaces or brackets before selecting them on the experimental server.

The client's `config/directsync-client.properties` supports `port=auto` or a specific optional HTTP fallback port. These branches use the same staging and backup locations described above. The full R1 pack manager and its individual mod download controls are unavailable in these builds.

### Newer client mods and quarantine

If a client carries a higher version of an existing shared mod, Direct Sync can offer that JAR to the server through the Minecraft TCP port. The server validates the mod ID, version, file size, and SHA-256 hash before storing it in `mods/.directsync-quarantine/`.

The server asks its owner to review the file. Quarantined JARs remain outside the active modpack. The owner must manually review an offered JAR, install it after approval, and restart the server. The client keeps its newer mod while waiting for that review. Review and remove unnecessary submissions to keep the quarantine directory below its 512 MiB limit.

## Manual recovery

If an update remains pending, close Minecraft and check `mods/.directsync-staging/apply.log`. Direct Sync's downloaded JAR can also run manual recovery commands. Open a terminal in the folder containing the matching Direct Sync JAR, and use the actual folder of the Minecraft instance as the game directory. Replace `example.org`, `25602`, and the example directory below with your server address, Minecraft port, and instance directory.

To apply an already staged update, only the `apply` command is needed. If you need to fetch the complete required server pack again, run `sync-minecraft` first, then `apply`. These are explicit recovery commands for trusted servers.

### R1 recovery

```text
java -jar direct-sync-R1.jar sync-minecraft --server example.org --port 25602 --game-dir "C:\Path\To\Minecraft Instance"
java -jar direct-sync-R1.jar apply --game-dir "C:\Path\To\Minecraft Instance"
```

### Experimental 1.0.0 recovery

Use the Direct Sync JAR that matches Minecraft 1.21.1 or 26.3.

```text
java -cp direct-sync-1.0.0.jar net.supersnetwork.direct_sync.DirectSyncCli sync-minecraft --server example.org --port 25602 --game-dir "C:\Path\To\Minecraft Instance"
java -cp direct-sync-1.0.0.jar net.supersnetwork.direct_sync.DirectSyncCli apply --game-dir "C:\Path\To\Minecraft Instance"
```

The older `sync` command uses the HTTP service. Use that command with the server's HTTP port if the service is exposed. Keep Minecraft closed when applying updates. R1 respects the client configuration rejection setting during manual recovery as well.

## Troubleshooting

| Problem | What to check |
| --- | --- |
| **Could not reach the server's Direct Sync service** | Check Minecraft and Direct Sync versions, server startup logs, and the actual Minecraft TCP address and port. R1 can retry its check when continuing to login. An experimental branch may need an explicit server host and port. |
| **Server modpack mismatch** | Resolve the required update, unblock any required mods in R1, and completely restart Minecraft before reconnecting. |
| **Required mods are present but Minecraft has not loaded them yet** | Close Minecraft and reopen the same launcher instance. Fabric loads updated JARs during startup. |
| **Restart and reconnect is missing or fails** | Use **Quit Minecraft**, wait for the update helper, then manually reopen the correct launcher profile and join the server. |
| **Update pending after restarting** | Check `mods/.directsync-staging/apply.log` and follow [manual recovery](#manual-recovery) with Minecraft closed. |
| **A server-only mod does not load** | Check whether it is in `mods/server/` and has the required `fabric.addMods` startup argument. Alternatively, use root `mods/` with the exclusion list. |
| **A server config does not synchronize (R1)** | Verify that the exact file path is in `directsync-config-files.txt`, restart the server, and confirm the client has **Server configs: Accept**. The server logs how many config files it shares. |
| **Unofficial mod is blocked (R1)** | Use the chain button in multiplayer to unblock its mod ID, or approve the exact unofficial file from the remaining mods screen. |
| **A newer mod is waiting for server review (experimental)** | The server owner should inspect the quarantine submission and restart after installing an approved file. |
| **A previously synced mod was removed** | Look in `mods/.directsync-backups/` for the previous JAR. |

For connection problems, start with the client's `logs/latest.log` and the Direct Sync entries in the server log. Useful R1 messages include `Minecraft-port Direct Sync` and `Pre-connection modpack check failed`. For further help, open a [GitHub issue](https://github.com/SuperHeroPuppy/DirectSync/issues) with your Minecraft version, Direct Sync version, launcher, the relevant error message, and surrounding log lines. Remove private addresses and credentials before sharing logs.

[Return to the project overview](../README.md) · [Installation guide](INSTALLATION.md)
