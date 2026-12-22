package net.supersnetwork.direct_sync;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientLoginNetworking;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.supersnetwork.direct_sync.mixin.client.ClientHandshakeAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Properties;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.Collections;
import java.util.WeakHashMap;
import java.util.ArrayList;
import java.util.stream.Stream;

public final class DirectSyncClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Direct Sync");
    private record LoginUpdate(InetSocketAddress endpoint, int httpPort, List<SyncProtocol.ModFile> manifest,
                               Map<String, PublicSources.Source> sources, Map<String, ModMetadata.Info> metadata,
                               List<ConfigSync.Entry> configs) {}

    private static final Map<ClientHandshakePacketListenerImpl, LoginUpdate> LOGIN_UPDATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static Process helperProcess;
    private static String helperCommand;

    @Override
    public void onInitializeClient() {
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            Path pending = FabricLoader.getInstance().getGameDir().resolve("mods")
                    .resolve(".directsync-staging").resolve("manifest.txt");
            Path gameDir = FabricLoader.getInstance().getGameDir();
            if (Files.isRegularFile(pending) || OfficialSelfUpdate.pending(gameDir)
                    || ConfigSync.pending(gameDir) || PendingRemovals.pending(gameDir)) {
                toast(client, "Update pending. Close Minecraft and run the apply command.");
            }
        });
        ClientLoginNetworking.registerGlobalReceiver(DirectSyncMod.LOGIN_CHANNEL,
                (client, handler, buf, listenerAdder) -> {
                    try {
                        String manifestText = buf.readUtf(SyncProtocol.MAX_MANIFEST_BYTES);
                        int port = buf.readVarInt();
                        if (port < 1 || port > 65535) throw new IOException("Invalid sync port");
                        int blacklistCount = buf.readVarInt();
                        if (blacklistCount < 0 || blacklistCount > SyncProtocol.MAX_MODS) {
                            throw new IOException("Invalid blacklist size");
                        }
                        Set<String> blacklist = new HashSet<>();
                        for (int i = 0; i < blacklistCount; i++) blacklist.add(buf.readUtf(128));
                        List<SyncProtocol.ModFile> manifest = SyncProtocol.parseServerManifest(manifestText);
                        Map<String, PublicSources.Source> sources = buf.isReadable()
                                ? PublicSources.parse(buf.readUtf(PublicSources.MAX_BYTES), manifest) : Map.of();
                        Map<String, ModMetadata.Info> metadata = buf.isReadable()
                                ? ModMetadata.parse(buf.readUtf(ModMetadata.MAX_METADATA_BYTES)) : Map.of();
                        List<ConfigSync.Entry> configs = buf.isReadable()
                                ? ConfigSync.parse(buf.readUtf(ConfigSync.MAX_MANIFEST)) : List.of();
                        SocketAddress remote = ((ClientHandshakeAccessor) handler).directsync$getConnection().getRemoteAddress();
                        return CompletableFuture.supplyAsync(() -> {
                            try {
                                List<String> loadedIds = FabricLoader.getInstance().getAllMods().stream()
                                        .flatMap(mod -> Stream.concat(Stream.of(mod.getMetadata().getId()),
                                                mod.getMetadata().getProvides().stream())).distinct().sorted().toList();
                                if (loadedIds.size() > 4096) throw new IOException("Too many loaded mods");
                                PackCheck check = checkPack(manifest);
                                ClientSettings settings = ClientSettings.load(FabricLoader.getInstance().getConfigDir());
                                boolean configsMatch = settings.rejectServerConfigs() || ConfigSync.matchesAll(
                                        FabricLoader.getInstance().getConfigDir(), configs);
                                boolean filesMatch = check.filesMatch() && configsMatch;
                                boolean matches = check.loadedMatch() && configsMatch;
                                if (!matches && loadedIds.stream().noneMatch(blacklist::contains)) {
                                    if (filesMatch) {
                                        toast(client, "Required JARs are present. Restart Minecraft to load them.");
                                    } else if (remote instanceof InetSocketAddress endpoint) {
                                        LOGIN_UPDATES.put(handler, new LoginUpdate(endpoint, port, manifest, sources, metadata, configs));
                                    } else {
                                        toast(client, "Update required. Could not determine the server address.");
                                    }
                                }
                                var response = PacketByteBufs.create();
                                response.writeBoolean(matches);
                                response.writeVarInt(loadedIds.size());
                                for (String id : loadedIds) response.writeUtf(id, 128);
                                return response;
                            } catch (Exception e) {
                                LOGGER.error("Could not check the server modpack", e);
                                toast(client, "Could not check modpack; see the game log.");
                                return null;
                            }
                        });
                    } catch (Exception e) {
                        LOGGER.error("Invalid Direct Sync login query", e);
                        toast(client, "Invalid server modpack query; see the game log.");
                        return CompletableFuture.completedFuture(null);
                    }
                });
    }

    public static void onLoginDisconnect(ClientHandshakePacketListenerImpl handler, Minecraft client,
                                         Screen parent, ServerData serverData, Component reason) {
        LoginUpdate update = LOGIN_UPDATES.remove(handler);
        if (update != null && reason.getString().startsWith("Server modpack mismatch.")) {
            DirectSyncPreflight.afterLogin(client, parent, serverData, update.endpoint(), update.httpPort(),
                    update.manifest(), update.sources(), update.metadata(), update.configs());
        }
    }

    record PackCheck(boolean filesMatch, boolean loadedMatch) {}

    static PackCheck checkPack(List<SyncProtocol.ModFile> manifest) throws IOException {
        FabricLoader loader = FabricLoader.getInstance();
        Path modsDir = loader.getGameDir().resolve("mods");
        ClientSettings settings = ClientSettings.load(loader.getConfigDir());
        boolean filesMatch = SyncProtocol.installedMatches(modsDir, manifest, settings.blockedIds());
        if (!filesMatch) return new PackCheck(false, false);
        var mismatch = LoadedModCheck.mismatch(manifest, SyncProtocol.rootMods(modsDir), loader::getModContainer);
        mismatch.ifPresent(reason -> LOGGER.info("Required files match, but {}", reason));
        return new PackCheck(true, mismatch.isEmpty());
    }

    static void launchApplyHelper(Path gameDir) throws Exception {
        Files.deleteIfExists(DirectSyncCli.relaunchRequest(gameDir));
        launchHelper(gameDir, "apply-after-exit");
    }

    static void launchRelaunchHelper(Path gameDir) throws Exception {
        launchHelper(gameDir, "relaunch-after-exit");
    }

    static void requestRelaunch(Path gameDir, ModrinthRelaunch.Plan plan) throws IOException {
        Path request = DirectSyncCli.relaunchRequest(gameDir);
        Files.createDirectories(request.getParent());
        Properties properties = new Properties();
        properties.setProperty("url", plan.url());
        if (plan.executable() != null) properties.setProperty("executable", plan.executable().toString());
        Path temp = request.resolveSibling("relaunch.properties.tmp");
        try (var out = Files.newOutputStream(temp)) {
            properties.store(out, "Direct Sync relaunch request");
        }
        try {
            Files.move(temp, request, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, request, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static synchronized void launchHelper(Path gameDir, String command) throws Exception {
        if (helperProcess != null && helperProcess.isAlive()) {
            if (command.equals(helperCommand) || "apply-after-exit".equals(helperCommand)) return;
            // A relaunch-only helper has not started its work while the game is still running.
            helperProcess.destroy();
        }
        Path code = Path.of(DirectSyncCli.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        gameDir = gameDir.toAbsolutePath().normalize();
        Path staging = gameDir.resolve("mods").resolve(".directsync-staging");
        Files.createDirectories(staging);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "javaw.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        if (!Files.isRegularFile(java)) java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> arguments = new ArrayList<>();
        arguments.add(java.toString());
        Path workingDirectory = code;
        if (Files.isRegularFile(code)) {
            Path helper = staging.resolve("helper.jar");
            Files.copy(code, helper, StandardCopyOption.REPLACE_EXISTING);
            // The Java launcher also puts a -jar path on its classpath, so use a relative name.
            arguments.addAll(List.of("-jar", helper.getFileName().toString()));
            workingDirectory = staging;
        } else {
            arguments.addAll(List.of("-cp", ".", DirectSyncCli.class.getName()));
        }
        arguments.addAll(List.of(command, "--pid", Long.toString(ProcessHandle.current().pid()),
                "--game-dir", gameDir.toString()));
        helperProcess = new ProcessBuilder(arguments)
                .directory(workingDirectory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(staging.resolve("apply.log").toFile()))
                .start();
        helperCommand = command;
    }

    private static void toast(net.minecraft.client.Minecraft client, String message) {
        client.execute(() -> SystemToast.add(client.getToasts(), SystemToast.SystemToastIds.PERIODIC_NOTIFICATION,
                Component.literal("Direct Sync"), Component.literal(message)));
    }
}
