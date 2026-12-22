package net.supersnetwork.direct_sync;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ResolvedServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.multiplayer.resolver.ServerNameResolver;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.net.InetSocketAddress;
import java.util.Optional;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Checks the modpack before the vanilla login and registry sync sequence begins. */
public final class DirectSyncPreflight {
    private static final Logger LOGGER = LoggerFactory.getLogger("Direct Sync");
    private static final ExecutorService CHECKS = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "directsync-preflight");
        thread.setDaemon(true);
        return thread;
    });
    private static final ThreadLocal<Boolean> BYPASS_ONCE = ThreadLocal.withInitial(() -> false);

    private DirectSyncPreflight() {}

    public static boolean intercept(Screen parent, Minecraft client, ServerAddress address,
                                    ServerData serverData, boolean quickPlay) {
        if (BYPASS_ONCE.get()) {
            BYPASS_ONCE.remove();
            return false;
        }
        CheckScreen screen = new CheckScreen(parent);
        screen.setConnection(address, serverData, quickPlay);
        client.setScreen(screen);
        CHECKS.submit(() -> check(client, screen, parent, address, serverData, quickPlay));
        return true;
    }

    private static void check(Minecraft client, CheckScreen screen, Screen parent,
                              ServerAddress address, ServerData serverData, boolean quickPlay) {
        boolean reachedSyncService = false;
        try {
            ClientSettings settings = ClientSettings.load(FabricLoader.getInstance().getConfigDir());
            ResolvedServerAddress resolved = ServerNameResolver.DEFAULT.resolveAddress(address)
                    .orElseThrow(() -> new IOException("Could not resolve Minecraft server " + address));
            String host = resolved.getHostIp();
            int minecraftPort = resolved.getPort();
            List<SyncProtocol.ModFile> manifest = null;
            int port = -1;
            Exception last = null;
            boolean minecraftTransport = false;
            try {
                manifest = MinecraftStatusSync.fetchManifest(host, minecraftPort);
                minecraftTransport = true;
            } catch (Exception e) {
                LOGGER.warn("Minecraft-port Direct Sync at {} failed: {}", resolved.asInetSocketAddress(), e.toString());
                last = e;
            }
            if (manifest == null) for (int candidate : settings.httpPorts(minecraftPort)) {
                try {
                    manifest = DirectSyncCli.fetchManifest(host, candidate, minecraftPort);
                    port = candidate;
                    break;
                } catch (Exception e) {
                    if (last != null) e.addSuppressed(last);
                    last = e;
                }
            }
            if (manifest == null) throw last == null ? new IOException("No sync service found") : last;
            reachedSyncService = true;
            Map<String, ModMetadata.Info> metadata = Map.of();
            if (minecraftTransport) {
                try {
                    byte[] raw = MinecraftStatusSync.fetchResource(host, minecraftPort,
                            "metadata", ModMetadata.MAX_METADATA_BYTES);
                    metadata = ModMetadata.parse(new String(raw, StandardCharsets.UTF_8));
                } catch (IOException e) {
                    LOGGER.debug("This server has no Direct Sync display metadata: {}", e.toString());
                }
            }
            if (screen.cancelled) return;
            DirectSyncClient.PackCheck status = DirectSyncClient.checkPack(manifest);
            if (screen.cancelled) return;
            Path gameDir = FabricLoader.getInstance().getGameDir();
            boolean configUpdate = false;
            List<ConfigSync.Entry> configs = List.of();
            ConfigSync.discard(gameDir);
            if (!settings.rejectServerConfigs()) {
                try {
                    configs = minecraftTransport
                            ? ConfigSync.parse(new String(MinecraftStatusSync.fetchResource(host, minecraftPort, "config-manifest", ConfigSync.MAX_MANIFEST), StandardCharsets.UTF_8))
                            : DirectSyncCli.fetchConfigManifest(host, port);
                } catch (Exception e) {
                    LOGGER.debug("Server configuration manifest unavailable: {}", e.toString());
                }
                if (status.filesMatch()) {
                    configUpdate = stageConfigs(gameDir, settings, host, minecraftPort, port, minecraftTransport, configs);
                }
            }
            boolean officialUpdate = checkOfficialUpdate(gameDir, settings);
            if (screen.cancelled) return;
            if (status.loadedMatch() && !officialUpdate && !configUpdate) {
                client.execute(() -> {
                    if (client.screen == screen) resume(parent, client, address, serverData, quickPlay);
                });
            } else if (status.filesMatch()) {
                Optional<ModrinthRelaunch.Plan> plan = ModrinthRelaunch.find(gameDir,
                        serverData == null ? null : serverData.ip);
                if (officialUpdate || configUpdate) {
                    DirectSyncClient.launchApplyHelper(gameDir);
                    client.execute(() -> screen.showRestart(client, plan.orElse(null)));
                } else client.execute(() -> screen.showSetup(client, plan.orElse(null)));
            } else {
                Map<String, PublicSources.Source> sources = Map.of();
                try {
                    if (minecraftTransport) {
                        byte[] raw = MinecraftStatusSync.fetchResource(host, minecraftPort, "sources", PublicSources.MAX_BYTES);
                        sources = PublicSources.parse(new String(raw, StandardCharsets.UTF_8), manifest);
                    } else {
                        sources = DirectSyncCli.fetchPublicSources(host, port, manifest);
                    }
                } catch (Exception e) {
                    LOGGER.warn("Public download sources unavailable: {}", e.toString());
                }
                int httpPort = minecraftTransport ? -1 : port;
                new UpdateSession(client, screen, gameDir, serverData == null ? null : serverData.ip,
                        host, minecraftPort, httpPort, minecraftTransport, manifest, metadata, configs, settings).downloadPublic(sources);
            }
        } catch (Exception e) {
            LOGGER.warn("Pre-connection modpack check failed for " + address, e);
            boolean serviceReached = reachedSyncService;
            client.execute(() -> screen.showUnavailable(client, serviceReached));
        }
    }

    static void afterLogin(Minecraft client, Screen parent, ServerData serverData, InetSocketAddress endpoint,
                           int httpPort, List<SyncProtocol.ModFile> manifest, Map<String, PublicSources.Source> sources,
                           Map<String, ModMetadata.Info> metadata, List<ConfigSync.Entry> configs) {
        String host = endpoint.getAddress().getHostAddress();
        ServerAddress address = serverData == null ? new ServerAddress(host, endpoint.getPort()) : ServerAddress.parseString(serverData.ip);
        CheckScreen screen = new CheckScreen(parent == null ? client.screen : parent);
        screen.setConnection(address, serverData, false);
        client.setScreen(screen);
        CHECKS.submit(() -> {
            try {
                Path gameDir = FabricLoader.getInstance().getGameDir();
                ClientSettings settings = ClientSettings.load(FabricLoader.getInstance().getConfigDir());
                ConfigSync.discard(gameDir);
                checkOfficialUpdate(gameDir, settings);
                new UpdateSession(client, screen, gameDir, serverData == null ? address.toString() : serverData.ip,
                        host, endpoint.getPort(), httpPort, true, manifest, metadata, configs, settings).downloadPublic(sources);
            } catch (Exception e) {
                LOGGER.warn("Login modpack update failed", e);
                client.execute(() -> screen.showUnavailable(client, true));
            }
        });
    }

    private static boolean checkOfficialUpdate(Path gameDir, ClientSettings settings) {
        String version = FabricLoader.getInstance().getModContainer(SyncProtocol.SELF_MOD_ID).orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        return OfficialUpdate.stage(gameDir, version, settings);
    }

    private static boolean stageConfigs(Path gameDir, ClientSettings settings, String host, int minecraftPort,
                                        int httpPort, boolean minecraftTransport, List<ConfigSync.Entry> configs) throws Exception {
        if (settings.rejectServerConfigs()) { ConfigSync.discard(gameDir); return false; }
        return ConfigSync.stage(gameDir, FabricLoader.getInstance().getConfigDir(), configs, entry -> {
            if (minecraftTransport) {
                try { return MinecraftStatusSync.fetchResource(host, minecraftPort, "config:" + entry.path(), entry.size()); }
                catch (IOException e) { if (httpPort < 1) throw e; }
            }
            return DirectSyncCli.fetchConfig(host, httpPort, entry);
        });
    }

    private record SkippedMod(SyncProtocol.ModFile entry, String reason, boolean blocked) {}

    private static final class UpdateSession {
        private final Minecraft client;
        private final CheckScreen screen;
        private final Path gameDir;
        private final String reconnectAddress;
        private final String host;
        private final int minecraftPort;
        private final int httpPort;
        private final boolean minecraftTransport;
        private final List<SyncProtocol.ModFile> manifest;
        private final Map<String, ModMetadata.Info> metadata;
        private final List<ConfigSync.Entry> configs;
        private final ClientSettings settings;
        private final DirectSyncCli.Staging staging;
        private final Map<String, Integer> positions = new HashMap<>();
        private final Map<String, SkippedMod> skipped = new LinkedHashMap<>();

        UpdateSession(Minecraft client, CheckScreen screen, Path gameDir, String reconnectAddress,
                      String host, int minecraftPort, int httpPort, boolean minecraftTransport,
                      List<SyncProtocol.ModFile> manifest, Map<String, ModMetadata.Info> metadata,
                      List<ConfigSync.Entry> configs, ClientSettings settings) throws IOException {
            this.client = client;
            this.screen = screen;
            this.gameDir = gameDir;
            this.reconnectAddress = reconnectAddress;
            this.host = host;
            this.minecraftPort = minecraftPort;
            this.httpPort = httpPort;
            this.minecraftTransport = minecraftTransport;
            this.manifest = manifest;
            this.metadata = metadata;
            this.configs = configs;
            this.settings = settings;
            this.staging = new DirectSyncCli.Staging(gameDir);
            for (int i = 0; i < manifest.size(); i++) positions.put(manifest.get(i).name(), i + 1);
        }

        private void progress(SyncProtocol.ModFile entry, long received, String phase) {
            ModMetadata.Info info = metadata.get(entry.name());
            screen.setProgress(entry, info, positions.get(entry.name()), manifest.size(), received, phase);
            if ("Checking".equals(phase) && minecraftTransport && httpPort == -1
                    && info != null && !info.iconPath().isEmpty()) {
                try {
                    byte[] icon = MinecraftStatusSync.fetchResource(host, minecraftPort, "icon:" + entry.name(), ModMetadata.MAX_ICON_BYTES);
                    client.execute(() -> screen.setIcon(client, entry.name(), icon));
                } catch (IOException e) {
                    LOGGER.debug("Could not get mod icon for {}: {}", entry.name(), e.toString());
                }
            }
        }

        void downloadPublic(Map<String, PublicSources.Source> serverSources) throws Exception {
            client.execute(() -> screen.showDownloading(client));
            for (SyncProtocol.ModFile entry : manifest) {
                if (screen.cancelled) return;
                if (staging.installed(entry)) continue;
                if (settings.blocked(entry.modId())) {
                    skipped.put(entry.name(), new SkippedMod(entry, "Blocked in Direct Sync settings", true));
                    continue;
                }
                if (staging.ready(entry)) continue;
                PublicSources.Source source = serverSources.get(entry.name());
                String reason = "Unofficial file";
                if (source != null) {
                    try {
                        staging.downloadPublic(entry, source, this::progress);
                        continue;
                    } catch (Exception e) {
                        LOGGER.warn("{} download failed for {}: {}", source.provider().displayName, entry.name(), e.toString());
                        reason = source.provider().displayName + " download failed";
                    }
                }
                if (settings.allowsUnofficial(entry.sha256())) {
                    try {
                        staging.downloadServer(entry, host, minecraftPort, httpPort, minecraftTransport, this::progress);
                        continue;
                    } catch (Exception e) {
                        LOGGER.warn("Automatic server download failed for " + entry.name(), e);
                        reason = "Server download failed - retry";
                    }
                }
                skipped.put(entry.name(), new SkippedMod(entry, reason, false));
            }
            showNext();
        }

        void downloadSelected(List<SkippedMod> selected) {
            try {
                for (SkippedMod item : selected) {
                    if (screen.cancelled) return;
                    if (item.blocked()) continue;
                    SyncProtocol.ModFile entry = item.entry();
                    try {
                        staging.downloadServer(entry, host, minecraftPort, httpPort, minecraftTransport, this::progress);
                        skipped.remove(entry.name());
                    } catch (Exception e) {
                        LOGGER.warn("Manual server download failed for " + entry.name(), e);
                        skipped.put(entry.name(), new SkippedMod(entry, "Server download failed - retry", false));
                    }
                }
                showNext();
            } catch (Exception e) {
                LOGGER.warn("Could not finish the Direct Sync update", e);
                client.execute(() -> screen.showUnavailable(client, true));
            }
        }

        private void showNext() throws Exception {
            if (screen.cancelled) return;
            if (!skipped.isEmpty()) {
                List<SkippedMod> remaining = List.copyOf(skipped.values());
                client.execute(() -> screen.showSkipped(client, this, remaining));
                return;
            }
            stageConfigs(gameDir, settings, host, minecraftPort, httpPort, minecraftTransport, configs);
            try { staging.finish(manifest); }
            catch (IOException e) { ConfigSync.discard(gameDir); throw e; }
            DirectSyncClient.launchApplyHelper(gameDir);
            Optional<ModrinthRelaunch.Plan> plan = ModrinthRelaunch.find(gameDir, reconnectAddress);
            client.execute(() -> screen.showRestart(client, plan.orElse(null)));
        }
    }

    private static void resume(Screen parent, Minecraft client, ServerAddress address,
                               ServerData serverData, boolean quickPlay) {
        BYPASS_ONCE.set(true);
        try {
            ConnectScreen.startConnecting(parent, client, address, serverData, quickPlay);
        } finally {
            BYPASS_ONCE.remove();
        }
    }

    private static final class CheckScreen extends Screen {
        private final Screen parent;
        private State state = State.CHECKING;
        private volatile boolean cancelled;
        private ModrinthRelaunch.Plan relaunchPlan;
        private boolean relaunchError;
        private boolean serviceReached;
        private boolean restarting;
        private UpdateSession updateSession;
        private List<SkippedMod> skippedMods = List.of();
        private int firstVisible;
        private volatile ProgressSnapshot progress;
        private ResourceLocation iconTexture;
        private int iconWidth;
        private int iconHeight;
        private String iconFile;

        private record ProgressSnapshot(SyncProtocol.ModFile entry, ModMetadata.Info info, int index,
                                        int total, long received, String phase) {}

        private CheckScreen(Screen parent) {
            super(Component.literal("Direct Sync"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            clearWidgets();
            if (state == State.SKIPPED) {
                initSkipped();
                return;
            }
            int x = width / 2 - 100;
            int y = height / 2 + (state == State.DOWNLOADING ? 76 : 32);
            if (state == State.RESTART || state == State.SETUP) {
                if (relaunchPlan != null) {
                    addRenderableWidget(Button.builder(Component.literal("Restart and reconnect"), button -> restartAndReconnect())
                            .bounds(x, y, 200, 20).build());
                    y += 24;
                }
                addRenderableWidget(Button.builder(Component.literal("Quit Minecraft"), button -> minecraft.stop())
                        .bounds(x, y, 200, 20).build());
                if (state == State.SETUP) {
                    y += 24;
                    addRenderableWidget(Button.builder(Component.literal("Back"), button -> onClose())
                            .bounds(x, y, 200, 20).build());
                }
            } else if (state == State.UNAVAILABLE) {
                addRenderableWidget(Button.builder(Component.literal("Continue to server login"), button -> {
                    ServerAddress address = pendingAddress;
                    if (address != null) resume(parent, minecraft, address, pendingServerData, pendingQuickPlay);
                }).bounds(x, y, 200, 20).build());
                y += 24;
                addRenderableWidget(Button.builder(Component.literal("Back"), button -> onClose())
                        .bounds(x, y, 200, 20).build());
            } else {
                addRenderableWidget(Button.builder(Component.literal("Back"), button -> onClose())
                        .bounds(x, y, 200, 20).build());
            }
        }

        private int visibleRows() { return Math.max(1, (height - 92) / 32); }

        private int listWidth() { return Math.min(640, width - 24); }

        private void initSkipped() {
            int rows = visibleRows();
            firstVisible = Math.max(0, Math.min(firstVisible, skippedMods.size() - rows));
            int left = (width - listWidth()) / 2;
            int right = left + listWidth();
            for (int row = 0; row < rows && firstVisible + row < skippedMods.size(); row++) {
                SkippedMod item = skippedMods.get(firstVisible + row);
                Button download = addRenderableWidget(Button.builder(Component.literal(item.blocked() ? "Blocked" : "Download"), button -> downloadSelected(List.of(item)))
                        .bounds(right - 84, 45 + row * 32 + 5, 76, 20)
                        .tooltip(Tooltip.create(Component.literal(item.entry().name() + " - " + item.reason())))
                        .build());
                download.active = !item.blocked();
                Button allow = addRenderableWidget(Button.builder(Component.literal("Allow file"), button -> approveAndDownload(item))
                        .bounds(right - 166, 45 + row * 32 + 5, 78, 20)
                        .tooltip(Tooltip.create(Component.literal("Always allow this exact file and download it now."))).build());
                allow.active = !item.blocked();
            }
            int buttonWidth = Math.min(100, (width - 32) / 4);
            int bottomX = (width - (buttonWidth * 4 + 12)) / 2;
            int bottomY = height - 27;
            Button previous = addRenderableWidget(Button.builder(Component.literal("Previous"), button -> scrollSkipped(-rows))
                    .bounds(bottomX, bottomY, buttonWidth, 20).build());
            previous.active = firstVisible > 0;
            Button next = addRenderableWidget(Button.builder(Component.literal("Next"), button -> scrollSkipped(rows))
                    .bounds(bottomX + buttonWidth + 4, bottomY, buttonWidth, 20).build());
            next.active = firstVisible + rows < skippedMods.size();
            Button all = addRenderableWidget(Button.builder(Component.literal("Download all"), button -> downloadSelected(skippedMods.stream().filter(item -> !item.blocked()).toList()))
                    .bounds(bottomX + (buttonWidth + 4) * 2, bottomY, buttonWidth, 20).build());
            all.active = skippedMods.stream().anyMatch(item -> !item.blocked());
            addRenderableWidget(Button.builder(Component.literal("Back"), button -> onClose())
                    .bounds(bottomX + (buttonWidth + 4) * 3, bottomY, buttonWidth, 20).build());
        }

        private void scrollSkipped(int amount) {
            firstVisible = Math.max(0, Math.min(firstVisible + amount, skippedMods.size() - visibleRows()));
            rebuildWidgets();
        }

        @Override
        public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
            if (state == State.SKIPPED && amount != 0) {
                scrollSkipped(amount > 0 ? -1 : 1);
                return true;
            }
            return super.mouseScrolled(mouseX, mouseY, amount);
        }

        private void downloadSelected(List<SkippedMod> selected) {
            if (state != State.SKIPPED || selected.isEmpty()) return;
            progress = null;
            showDownloading(minecraft);
            UpdateSession session = updateSession;
            CHECKS.submit(() -> session.downloadSelected(selected));
        }

        private void approveAndDownload(SkippedMod item) {
            if (item.blocked()) return;
            try {
                Path configDir = FabricLoader.getInstance().getConfigDir();
                ClientSettings.load(configDir).approve(item.entry().sha256()).save(configDir);
                downloadSelected(List.of(item));
            } catch (IOException e) {
                LOGGER.warn("Could not save unofficial file approval", e);
                skippedMods = skippedMods.stream().map(mod -> mod == item
                        ? new SkippedMod(item.entry(), "Could not save approval - retry", false) : mod).toList();
                rebuildWidgets();
            }
        }

        private ServerAddress pendingAddress;
        private ServerData pendingServerData;
        private boolean pendingQuickPlay;

        private void setConnection(ServerAddress address, ServerData data, boolean quickPlay) {
            pendingAddress = address;
            pendingServerData = data;
            pendingQuickPlay = quickPlay;
        }

        private void update(Minecraft client, State next) {
            if (client.screen != this) return;
            state = next;
            rebuildWidgets();
        }

        void showDownloading(Minecraft client) { update(client, State.DOWNLOADING); }
        void showSkipped(Minecraft client, UpdateSession session, List<SkippedMod> remaining) {
            updateSession = session;
            skippedMods = remaining;
            update(client, State.SKIPPED);
        }
        void setProgress(SyncProtocol.ModFile entry, ModMetadata.Info info, int index, int total,
                         long received, String phase) {
            progress = new ProgressSnapshot(entry, info, index, total, received, phase);
        }

        void setIcon(Minecraft client, String filename, byte[] bytes) {
            ProgressSnapshot current = progress;
            if (client.screen != this || current == null || !filename.equals(current.entry().name())
                    || bytes.length < 24 || bytes.length > ModMetadata.MAX_ICON_BYTES) return;
            int width = ((bytes[16] & 255) << 24) | ((bytes[17] & 255) << 16)
                    | ((bytes[18] & 255) << 8) | (bytes[19] & 255);
            int height = ((bytes[20] & 255) << 24) | ((bytes[21] & 255) << 16)
                    | ((bytes[22] & 255) << 8) | (bytes[23] & 255);
            if (width < 1 || height < 1 || width > 512 || height > 512) return;
            try {
                NativeImage image = NativeImage.read(new ByteArrayInputStream(bytes));
                if (iconTexture != null) client.getTextureManager().release(iconTexture);
                iconTexture = client.getTextureManager().register("directsync_icon", new DynamicTexture(image));
                iconWidth = image.getWidth();
                iconHeight = image.getHeight();
                iconFile = filename;
            } catch (IOException e) {
                LOGGER.debug("Invalid mod icon for {}: {}", filename, e.toString());
            }
        }
        void showRestart(Minecraft client, ModrinthRelaunch.Plan plan) {
            relaunchPlan = plan;
            update(client, State.RESTART);
        }
        void showUnavailable(Minecraft client, boolean serviceReached) {
            this.serviceReached = serviceReached;
            update(client, State.UNAVAILABLE);
        }
        void showSetup(Minecraft client, ModrinthRelaunch.Plan plan) {
            relaunchPlan = plan;
            update(client, State.SETUP);
        }

        private void restartAndReconnect() {
            if (restarting || relaunchPlan == null) return;
            Path gameDir = FabricLoader.getInstance().getGameDir();
            try {
                DirectSyncClient.requestRelaunch(gameDir, relaunchPlan);
                if (state == State.SETUP) DirectSyncClient.launchRelaunchHelper(gameDir);
                restarting = true;
                minecraft.stop();
            } catch (Exception e) {
                LOGGER.error("Could not schedule automatic Modrinth relaunch", e);
                try { Files.deleteIfExists(DirectSyncCli.relaunchRequest(gameDir)); }
                catch (IOException ignored) {}
                relaunchError = true;
            }
        }

        @Override
        public void onClose() {
            cancelled = true;
            minecraft.setScreen(parent);
        }

        @Override
        public void removed() {
            if (iconTexture != null) minecraft.getTextureManager().release(iconTexture);
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            renderBackground(graphics);
            if (state == State.SKIPPED) {
                renderSkipped(graphics);
                super.render(graphics, mouseX, mouseY, partialTick);
                return;
            }
            if (state == State.DOWNLOADING && progress != null) {
                ProgressSnapshot item = progress;
                ModMetadata.Info info = item.info();
                String name = info == null || info.name().isEmpty() ? item.entry().modId() : info.name();
                String developer = info == null ? "Unknown developer" : info.developer();
                String version = info == null ? "Version unknown" : "Version " + info.version();
                if (name.length() > 42) name = name.substring(0, 39) + "...";
                graphics.drawCenteredString(font, title, width / 2, height / 2 - 78, 0xFFFFFF);
                int iconX = width / 2 - 112;
                int iconY = height / 2 - 49;
                if (iconTexture != null && item.entry().name().equals(iconFile)) {
                    graphics.blit(iconTexture, iconX, iconY, 32, 32, 0, 0,
                            iconWidth, iconHeight, iconWidth, iconHeight);
                } else DirectSyncSettingsScreen.drawFallbackIcon(graphics, iconX, iconY, 32);
                graphics.drawString(font, name, width / 2 - 70, height / 2 - 45, 0xFFFFFF);
                if (developer.length() > 38) developer = developer.substring(0, 35) + "...";
                graphics.drawString(font, developer, width / 2 - 70, height / 2 - 29, 0xAAAAAA);
                graphics.drawString(font, version, width / 2 - 70, height / 2 - 16, 0xAAAAAA);
                graphics.drawCenteredString(font, item.phase() + " | " + item.index() + "/" + item.total(),
                        width / 2, height / 2 + 5, 0xDDDDDD);
                int barX = width / 2 - 110;
                int barY = height / 2 + 25;
                int filled = item.entry().size() == 0 ? 220
                        : (int) Math.min(220, Math.max(0, item.received() * 220 / item.entry().size()));
                graphics.fill(barX, barY, barX + 220, barY + 12, 0xFF444444);
                graphics.fill(barX + 1, barY + 1, barX + Math.max(1, filled - 1), barY + 11, 0xFF59C974);
                super.render(graphics, mouseX, mouseY, partialTick);
                return;
            }
            graphics.drawCenteredString(font, title, width / 2, height / 2 - 42, 0xFFFFFF);
            Component first = switch (state) {
                case CHECKING -> Component.literal("Checking the server modpack before connecting...");
                case DOWNLOADING -> Component.literal("Downloading and verifying required mods...");
                case RESTART -> Component.literal("Update ready. Restart Minecraft to apply it.");
                case UNAVAILABLE -> Component.literal(serviceReached
                        ? "Could not complete the server modpack update."
                        : "Could not reach the server's Direct Sync service.");
                case SETUP -> Component.literal("Required mods are present but Minecraft has not loaded them yet.");
                case SKIPPED -> Component.literal("Skipped mods");
            };
            Component second = switch (state) {
                case CHECKING, DOWNLOADING -> Component.literal("Keep Minecraft open until this check finishes.");
                case RESTART -> Component.literal(relaunchError
                        ? "Automatic restart failed. Quit and relaunch from Modrinth."
                        : relaunchPlan == null ? "Quit Minecraft, then relaunch this pack from its launcher."
                        : "The update applies after Minecraft closes; Modrinth will rejoin.");
                case UNAVAILABLE -> Component.literal("See the game log for details, or continue to server login.");
                case SETUP -> Component.literal(relaunchError
                        ? "Automatic restart failed. Quit and relaunch from Modrinth."
                        : relaunchPlan == null ? "Quit Minecraft, then relaunch this pack from its launcher."
                        : "Modrinth will relaunch this pack and rejoin the server.");
                case SKIPPED -> Component.empty();
            };
            graphics.drawCenteredString(font, first, width / 2, height / 2 - 8, 0xFFFFFF);
            graphics.drawCenteredString(font, second, width / 2, height / 2 + 8, 0xAAAAAA);
            super.render(graphics, mouseX, mouseY, partialTick);
        }

        private void renderSkipped(GuiGraphics graphics) {
            graphics.drawCenteredString(font, "Direct Sync - remaining mods", width / 2, 10, 0xFFFFFF);
            graphics.drawCenteredString(font, skippedMods.size() + " required mods need a server download", width / 2, 24, 0xFFCC66);
            int left = (width - listWidth()) / 2;
            int right = left + listWidth();
            int textWidth = listWidth() - 206;
            int rows = visibleRows();
            for (int row = 0; row < rows && firstVisible + row < skippedMods.size(); row++) {
                SkippedMod item = skippedMods.get(firstVisible + row);
                ModMetadata.Info info = updateSession.metadata.get(item.entry().name());
                int y = 45 + row * 32;
                graphics.fill(left, y, right, y + 30, row % 2 == 0 ? 0xB0252525 : 0xB0353535);
                DirectSyncSettingsScreen.drawFallbackIcon(graphics, left + 3, y + 3, 24);
                String name = info == null || info.name().isEmpty() ? item.entry().name() : info.name() + " " + info.version();
                graphics.drawString(font, font.plainSubstrByWidth(name, Math.max(1, textWidth)), left + 32, y + 3, 0xFFFFFF);
                String detail = item.entry().name() + " | " + item.reason();
                graphics.drawString(font, font.plainSubstrByWidth(detail, Math.max(1, textWidth)), left + 32, y + 16, 0xAAAAAA);
            }
            int end = Math.min(skippedMods.size(), firstVisible + rows);
            graphics.drawCenteredString(font, (firstVisible + 1) + "-" + end + " of " + skippedMods.size(),
                    width / 2, height - 39, 0xAAAAAA);
        }

        private enum State { CHECKING, DOWNLOADING, RESTART, UNAVAILABLE, SETUP, SKIPPED }
    }
}
