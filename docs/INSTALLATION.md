# Installing Direct Sync

Direct Sync helps players keep their Minecraft mods in sync with a server. Once it is installed on the server and in each player's Fabric instance, players can receive updates when they join.

If you're joining someone else's server, follow the [player instructions](#for-players). If you're hosting a server, follow the [server instructions](#for-server-owners).

## Choose the right version

| Minecraft Java Edition | Direct Sync version | Status | Java required |
| --- | --- | --- | --- |
| 1.20.1 | R1 | Official release | 17 or newer |
| 1.21.1 | 1.0.0 | Experimental | 21 or newer |
| 26.3 | 1.0.0 | Experimental | 25 or newer |

Download the Direct Sync JAR for your exact Minecraft version from the [official Modrinth project](https://modrinth.com/project/direct-sync) or [GitHub Releases](https://github.com/SuperHeroPuppy/DirectSync/releases) when available. Your server owner may also provide a matching file. You will need [Fabric Loader](https://fabricmc.net/use/) and [Fabric API](https://modrinth.com/mod/fabric-api) for the same Minecraft version.

## For players

1. Close Minecraft if it is running.
2. Open your Minecraft instance in your launcher. If you use Modrinth App, select the modpack or instance you want to use and open its folder.
3. Open the `mods` folder inside that instance. Create it if needed.
4. Place the Direct Sync and Fabric API JARs in `mods`. If you are updating Direct Sync, replace the previous Direct Sync JAR.
5. Launch your Fabric instance, open **Multiplayer**, and connect to the server normally.

Your `mods` folder should contain the Direct Sync JAR, Fabric API, and any other mods you already use.

> In R1, the chain button in the upper-right corner of the multiplayer menu opens Direct Sync settings. You can review installed mods, manage download approvals, and reject server configuration updates there.

## For server owners

1. Stop your Minecraft server.
2. Make sure it runs Fabric for the Minecraft version you selected.
3. Put the matching Direct Sync and Fabric API JARs in the server's `mods` folder. Replace any previous Direct Sync JAR when updating.
4. Put mods that both the server and players need directly in `mods`. Create `mods/client` and place any client-only mods you want players to receive there.
5. Start the server once to generate Direct Sync's settings. If you have server-only mods in `mods`, stop the server and list their exact JAR filenames in `config/directsync-excluded-mods.txt` before players connect.
6. Start the server again. Ask every player to install the matching Direct Sync and Fabric API JARs.

With the usual setup, Direct Sync uses your existing Minecraft TCP port. A server already reachable by players can use that same port for synchronization. See the [networking reference](README.md#networking) for custom ports, hosting settings, and the optional HTTP service.

For more control over which files players receive, see [server mod selection](README.md#server-mod-selection).

## Your first connection

When Direct Sync finds missing or updated mods, it will prepare them for your instance.

- **R1** downloads exact public Modrinth matches automatically. It asks you to approve files that need to come directly from the server, unless you have enabled automatic unofficial downloads. Only approve files from a server you trust.
- **Experimental versions** download required updates directly from the server. They may also ask the server owner to review a newer mod from your instance.

After the update is ready, choose **Restart and reconnect** if it is available. Direct Sync will close Minecraft, apply the files, reopen your Modrinth App instance, and attempt to join the server again.

If you see **Quit Minecraft**, close the game, allow the update to finish, and reopen the same Minecraft instance in your launcher. Join the server again.

## Optional server configuration files in R1

Server owners can synchronize selected config files, such as enchantment settings, with players.

1. After running the server with R1, open `config/directsync-config-files.txt`.
2. Add the names of the config files you want to share, one per line. For example, enter `enchantments-common.toml` if that is the actual filename used by your mod.
3. Save the file and restart the server.

Players accept these updates by default. To opt out, open multiplayer, select the Direct Sync chain button, and switch **Server configs** to **Reject**. See the [configuration sync reference](README.md#server-configuration-sync) for nested paths, backups, and limits.

## Need help?

- If an update is required, complete the update and restart Minecraft before trying to join again.
- If Direct Sync cannot reach the server, check that the client and server have matching Minecraft and Direct Sync versions and that you are using the correct server address and port.
- If an update remains pending after restarting, check `mods/.directsync-staging/apply.log` in your Minecraft instance.

See the [full troubleshooting guide](README.md#troubleshooting) or return to the [project overview](../README.md).
