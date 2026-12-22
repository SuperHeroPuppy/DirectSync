package net.supersnetwork.direct_sync;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A per-instance pack manager backed by the actual files in the client's mods folder. */
public final class DirectSyncSettingsScreen extends Screen {
    private static final ResourceLocation CHAIN = new ResourceLocation("directsync", "textures/gui/chain.png");
    private static final ResourceLocation FALLBACK = new ResourceLocation("directsync", "icon.png");
    private static final int PANEL = 0xE0191E24;
    private static final int BORDER = 0xFF45545E;
    private static final int MUTED = 0xB5BFC8;
    private static final int GREEN = 0x5DDD97;
    private static final int AMBER = 0xFFD088;
    private static final ExecutorService SCANS = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "directsync-pack-scan"); thread.setDaemon(true); return thread;
    });
    private static final ExecutorService ICONS = Executors.newFixedThreadPool(3, task -> {
        Thread thread = new Thread(task, "directsync-pack-icon"); thread.setDaemon(true); return thread;
    });

    private enum Filter {
        ALL("All files"), PUBLIC("Modrinth"), UNOFFICIAL("Unofficial"), BLOCKED("Blocked"),
        APPROVED("Approved"), REMOVING("Pending");
        final String label;
        Filter(String label) { this.label = label; }
    }

    private record Texture(ResourceLocation location, int width, int height) {}
    private final Screen parent;
    private final Path gameDir = FabricLoader.getInstance().getGameDir();
    private final Path configDir = FabricLoader.getInstance().getConfigDir();
    private final Set<String> blocked = new TreeSet<>();
    private final Set<String> approved = new HashSet<>();
    private final List<AbstractWidget> actions = new ArrayList<>();
    private final Map<String, Texture> textures = new LinkedHashMap<>(80, 0.75f, true);
    private final Set<String> requestedIcons = new HashSet<>();
    private List<PackInventory.Entry> entries = List.of();
    private List<PackInventory.Entry> visible = List.of();
    private Map<String, PackInventory.Discovery> discovery = Map.of();
    private Map<String, String> removals = Map.of();
    private PackInventory.Entry selected;
    private boolean autoUnofficial;
    private boolean rejectServerConfigs;
    private String httpPort = "auto";
    private String searchText = "";
    private Filter filter = Filter.ALL;
    private int first;
    private int scanGeneration;
    private int iconGeneration;
    private boolean scanning;
    private boolean started;
    private boolean checkingUpdate;
    private String notice = "";
    private boolean error;

    public DirectSyncSettingsScreen(Screen parent) {
        super(Component.literal("Direct Sync"));
        this.parent = parent;
        try {
            ClientSettings settings = ClientSettings.load(configDir);
            autoUnofficial = settings.autoUnofficial();
            rejectServerConfigs = settings.rejectServerConfigs();
            blocked.addAll(settings.blockedIds());
            approved.addAll(settings.approvedUnofficial());
            httpPort = settings.httpPort();
            removals = PendingRemovals.read(gameDir);
        } catch (IOException e) { status("Could not read Direct Sync preferences.", true); }
    }

    public static Button chainButton(int x, int y, Button.OnPress onPress) { return new ChainButton(x, y, onPress); }

    private static final class ChainButton extends Button {
        ChainButton(int x, int y, OnPress onPress) {
            super(x, y, 22, 22, Component.literal("Direct Sync settings"), onPress, DEFAULT_NARRATION);
            setTooltip(Tooltip.create(Component.literal("Direct Sync pack manager")));
        }
        @Override public void renderString(GuiGraphics graphics, Font font, int color) {}
        @Override protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            super.renderWidget(graphics, mouseX, mouseY, partialTick);
            drawTexture(graphics, CHAIN, getX() + 2, getY() + 2, 18, 16, 16);
        }
    }

    public static void drawFallbackIcon(GuiGraphics graphics, int x, int y, int size) {
        drawTexture(graphics, FALLBACK, x, y, size, 128, 128);
    }

    private static void drawTexture(GuiGraphics graphics, ResourceLocation texture, int x, int y, int size,
                                    int textureWidth, int textureHeight) {
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        graphics.blit(texture, x, y, size, size, 0, 0, textureWidth, textureHeight, textureWidth, textureHeight);
        RenderSystem.disableBlend();
    }

    private boolean wide() { return width >= 520 && height >= 320; }
    private int rowHeight() { return wide() ? 44 : 40; }
    private int listLeft() { return 12; }
    private int listRight() { return wide() ? width - Math.min(220, width / 3) - 20 : width - 12; }
    private int listTop() { return 88; }
    private int listBottom() { return height - (wide() ? 39 : 66); }
    private int rows() { return Math.max(1, (listBottom() - listTop() - 4) / rowHeight()); }

    @Override protected void init() {
        actions.clear();
        int available = width - 24;
        int third = (available - 8) / 3;
        autoButton(12, third);
        addRenderableWidget(Button.builder(configLabel(), button -> {
            rejectServerConfigs = !rejectServerConfigs;
            if (!saveSettings()) rejectServerConfigs = !rejectServerConfigs;
            button.setMessage(configLabel());
        }).bounds(16 + third, 36, third, 20)
                .tooltip(Tooltip.create(Component.literal("Reject or accept files explicitly allowlisted by the server."))).build());
        Button check = addRenderableWidget(Button.builder(Component.literal("Check Direct Sync update"), this::checkUpdate)
                .bounds(20 + third * 2, 36, available - third * 2 - 8, 20).build());
        check.active = !checkingUpdate;
        int listWidth = listRight() - listLeft();
        EditBox search = new EditBox(font, listLeft(), 62, Math.max(70, listWidth - 140), 20, Component.literal("Search installed files"));
        search.setMaxLength(128);
        search.setValue(searchText);
        search.setHint(Component.literal("Search name, mod ID, filename..."));
        search.setResponder(value -> { searchText = value; first = 0; refreshVisible(); });
        addRenderableWidget(search);
        addRenderableWidget(Button.builder(Component.literal(filter.label), button -> {
            filter = Filter.values()[(filter.ordinal() + 1) % Filter.values().length];
            button.setMessage(Component.literal(filter.label));
            first = 0;
            refreshVisible();
        }).bounds(listRight() - 136, 62, 82, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Refresh"), button -> { if (!scanning) startScan(); })
                .bounds(listRight() - 50, 62, 50, 20).tooltip(Tooltip.create(Component.literal("Refresh mod files and public sources"))).build());
        addRenderableWidget(Button.builder(Component.literal("Done"), button -> onClose())
                .bounds(width - 94, height - 27, 82, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Blocked IDs"), button -> minecraft.setScreen(new BlockIdsScreen(this)))
                .bounds(width - 184, height - 27, 86, 20).tooltip(Tooltip.create(Component.literal("Manage all blocked mod IDs, including mods that are missing from the pack."))).build());
        if (!started) startScan();
        else refreshVisible();
    }

    private void autoButton(int x, int size) {
        addRenderableWidget(Button.builder(autoLabel(), button -> {
            autoUnofficial = !autoUnofficial;
            if (!saveSettings()) autoUnofficial = !autoUnofficial;
            button.setMessage(autoLabel());
        }).bounds(x, 36, size, 20).tooltip(Tooltip.create(Component.literal("Automatically download every missing unofficial file from the server. Individual file approvals also work when this is off."))).build());
    }

    private Component autoLabel() { return Component.literal("Unofficial: " + (autoUnofficial ? "Auto" : "Ask")); }
    private Component configLabel() { return Component.literal("Server configs: " + (rejectServerConfigs ? "Reject" : "Accept")); }
    private ClientSettings settings() { return new ClientSettings(autoUnofficial, rejectServerConfigs, blocked, approved, httpPort); }

    private boolean saveSettings() {
        try {
            settings().save(configDir);
            if (notice.equals("Could not save Direct Sync preferences.")) status("", false);
            return true;
        }
        catch (IOException e) { status("Could not save Direct Sync preferences.", true); return false; }
    }

    private void status(String text, boolean failure) { notice = text; error = failure; }

    private void startScan() {
        started = true;
        scanning = true;
        int generation = ++scanGeneration;
        var client = minecraft;
        entries = List.of();
        discovery = Map.of();
        selected = null;
        first = 0;
        releaseIcons();
        refreshVisible();
        SCANS.submit(() -> {
            try {
                List<PackInventory.Entry> scanned = PackInventory.scan(gameDir.resolve("mods"));
                Map<String, String> pending = PendingRemovals.read(gameDir);
                client.execute(() -> {
                    if (generation != scanGeneration) return;
                    entries = scanned;
                    removals = pending;
                    if (client.screen == this) refreshVisible();
                });
                Map<String, PackInventory.Discovery> result = PackInventory.discover(scanned);
                client.execute(() -> {
                    if (generation != scanGeneration) return;
                    discovery = result;
                    scanning = false;
                    releaseIcons();
                    if (client.screen == this) refreshVisible();
                });
            } catch (Exception e) {
                client.execute(() -> {
                    if (generation != scanGeneration) return;
                    scanning = false;
                    status("Could not read the mod pack. Refresh to retry.", true);
                    if (client.screen == this) refreshVisible();
                });
            }
        });
    }

    private PackInventory.Discovery info(PackInventory.Entry entry) {
        return discovery.getOrDefault(entry.filename(), PackInventory.Discovery.checking());
    }

    private boolean isBlocked(PackInventory.Entry entry) { return !entry.id().isBlank() && blocked.contains(entry.id()); }
    private boolean isApproved(PackInventory.Entry entry) { return approved.contains(info(entry).sha256()); }
    private boolean isRemoving(PackInventory.Entry entry) { return removals.containsKey(entry.filename()); }

    private boolean matchesFilter(PackInventory.Entry entry) {
        return switch (filter) {
            case ALL -> true;
            case PUBLIC -> info(entry).status() == PackInventory.Status.MODRINTH;
            case UNOFFICIAL -> info(entry).status() == PackInventory.Status.UNOFFICIAL;
            case BLOCKED -> isBlocked(entry);
            case APPROVED -> isApproved(entry);
            case REMOVING -> isRemoving(entry);
        };
    }

    private void refreshVisible() {
        String needle = searchText.toLowerCase(Locale.ROOT);
        visible = entries.stream().filter(entry -> matchesFilter(entry)
                && (entry.name().toLowerCase(Locale.ROOT).contains(needle)
                    || entry.filename().toLowerCase(Locale.ROOT).contains(needle)
                    || entry.id().contains(needle))).toList();
        first = Math.max(0, Math.min(first, visible.size() - rows()));
        if (selected == null || !visible.contains(selected)) selected = visible.isEmpty() ? null : visible.get(first);
        rebuildActions();
    }

    private void rebuildActions() {
        for (AbstractWidget widget : actions) removeWidget(widget);
        actions.clear();
        if (selected == null) return;
        PackInventory.Entry entry = selected;
        int x = wide() ? listRight() + 17 : 12;
        int buttonWidth = wide() ? width - x - 19 : (width - 32) / 3;
        int y = wide() ? listBottom() - 72 : height - 55;
        Button blockButton = addAction(isBlocked(entry) ? "Unblock updates" : "Block updates", x, y, buttonWidth, () -> {
            boolean wasBlocked = blocked.remove(entry.id());
            if (!wasBlocked) blocked.add(entry.id());
            if (!saveSettings()) {
                if (wasBlocked) blocked.add(entry.id());
                else blocked.remove(entry.id());
            }
            refreshVisible();
        });
        blockButton.active = !entry.id().isBlank();
        if (!wide()) { x += buttonWidth + 4; } else y += 24;
        Button allow = addAction(isApproved(entry) ? "Revoke approval" : "Allow this file", x, y, buttonWidth, () -> {
            String hash = info(entry).sha256();
            boolean wasApproved = approved.remove(hash);
            if (!wasApproved) approved.add(hash);
            if (!saveSettings()) {
                if (wasApproved) approved.add(hash);
                else approved.remove(hash);
            }
            refreshVisible();
        });
        allow.active = !info(entry).sha256().isBlank()
                && (isApproved(entry) || info(entry).status() != PackInventory.Status.MODRINTH);
        allow.setTooltip(Tooltip.create(Component.literal("Approval is saved for this exact file hash.")));
        if (!wide()) { x += buttonWidth + 4; } else y += 24;
        Button delete = addAction(isRemoving(entry) ? "Undo removal" : "Delete file...", x, y, buttonWidth,
                () -> removeFile(entry));
        delete.active = isRemoving(entry) || !info(entry).sha256().isBlank();
    }

    private Button addAction(String name, int x, int y, int width, Runnable action) {
        Button button = addRenderableWidget(Button.builder(Component.literal(name), ignored -> action.run())
                .bounds(x, y, width, 20).build());
        actions.add(button);
        return button;
    }

    private void removeFile(PackInventory.Entry entry) {
        if (isRemoving(entry)) {
            try {
                PendingRemovals.cancel(gameDir, entry.filename());
                removals = PendingRemovals.read(gameDir);
                status("Removal canceled.", false);
                refreshVisible();
            } catch (IOException e) { status("Could not cancel removal.", true); }
            return;
        }
        minecraft.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                try {
                    PendingRemovals.schedule(gameDir, entry.filename(), info(entry).sha256());
                    removals = PendingRemovals.read(gameDir);
                    DirectSyncClient.launchApplyHelper(gameDir);
                    status("File will move to a backup when Minecraft closes.", false);
                } catch (Exception e) { status("Could not schedule removal. Refresh and retry.", true); }
            }
            minecraft.setScreen(this);
        }, Component.literal("Remove " + entry.name() + "?"),
                Component.literal(entry.filename() + " will be moved out of the mods folder after Minecraft closes. A required mod may be downloaded again when you join a server."),
                Component.literal("Remove on exit"), Component.literal("Cancel")));
    }

    private void checkUpdate(Button button) {
        ClientSettings current = settings();
        if (current.blocked(SyncProtocol.SELF_MOD_ID)) { status("Direct Sync is blocked in your update blacklist.", true); return; }
        if (!saveSettings()) return;
        checkingUpdate = true;
        button.active = false;
        status("Checking the official Modrinth project...", false);
        var client = minecraft;
        String version = FabricLoader.getInstance().getModContainer(SyncProtocol.SELF_MOD_ID).orElseThrow().getMetadata().getVersion().getFriendlyString();
        CompletableFuture.supplyAsync(() -> {
            try {
                if (!OfficialUpdate.stage(gameDir, version, current)) return "No official update available.";
                DirectSyncClient.launchApplyHelper(gameDir);
                return "Official update staged. Quit Minecraft to apply.";
            } catch (Exception e) { return "Could not prepare the official update."; }
        }).thenAccept(result -> client.execute(() -> {
            checkingUpdate = false;
            status(result, result.startsWith("Could not"));
            if (client.screen == this) rebuildWidgets();
        }));
    }

    private String sourceLabel(PackInventory.Entry entry) {
        return switch (info(entry).status()) {
            case CHECKING -> "Checking";
            case MODRINTH -> "Modrinth";
            case UNOFFICIAL -> "Unofficial";
            case UNKNOWN -> "Unavailable";
        };
    }

    private int sourceColor(PackInventory.Entry entry) {
        return switch (info(entry).status()) {
            case MODRINTH -> GREEN;
            case UNOFFICIAL -> AMBER;
            default -> MUTED;
        };
    }

    private String fileStatus(PackInventory.Entry entry) {
        List<String> flags = new ArrayList<>();
        if (entry.disabled()) flags.add("Disabled");
        if (isBlocked(entry)) flags.add("Blocked");
        if (isApproved(entry)) flags.add("Approved");
        if (isRemoving(entry)) flags.add("Removing on exit");
        return String.join(" · ", flags);
    }

    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        return bytes >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
                : String.format(Locale.ROOT, "%.0f KiB", bytes / 1024.0);
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        renderBackground(graphics);
        graphics.fill(0, 0, width, height, 0x650B1016);
        drawTexture(graphics, CHAIN, 12, 9, 22, 16, 16);
        graphics.drawString(font, "Direct Sync", 40, 9, 0xFFFFFF);
        int publicCount = (int) entries.stream().filter(entry -> info(entry).status() == PackInventory.Status.MODRINTH).count();
        String summary = entries.size() + " installed files · " + publicCount + " Modrinth · " + blocked.size() + " blocked";
        graphics.drawString(font, font.plainSubstrByWidth(summary, width - 50), 40, 22, MUTED);
        drawList(graphics, mouseX, mouseY);
        if (wide()) drawDetails(graphics);
        String bottom = !notice.isBlank() ? notice : scanning ? "Checking exact public releases..." : visible.size() + " matching files";
        graphics.drawString(font, font.plainSubstrByWidth(bottom, Math.max(10, width - 200)), 12, height - 22, error ? 0xFF7777 : MUTED);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    private void drawList(GuiGraphics graphics, int mouseX, int mouseY) {
        int left = listLeft(), right = listRight(), top = listTop(), bottom = listBottom();
        graphics.fill(left, top, right, bottom, BORDER);
        graphics.fill(left + 1, top + 1, right - 1, bottom - 1, PANEL);
        for (int row = 0; row < rows() && first + row < visible.size(); row++) {
            PackInventory.Entry entry = visible.get(first + row);
            int y = top + 2 + row * rowHeight();
            int end = right - 9;
            boolean hover = mouseX >= left && mouseX < end && mouseY >= y && mouseY < y + rowHeight() - 2;
            graphics.fill(left + 2, y, end, y + rowHeight() - 2, entry == selected ? 0xFF344953 : hover ? 0xFF29343B : 0xFF202A31);
            if (entry == selected) graphics.fill(left + 2, y, left + 4, y + rowHeight() - 2, 0xFF7FAFBF);
            drawIcon(graphics, entry, left + 8, y + 5, 32);
            int textX = left + 46;
            String tag = sourceLabel(entry);
            int tagWidth = font.width(tag) + 8;
            int tagX = end - tagWidth - 5;
            graphics.fill(tagX, y + 5, end - 5, y + 17, 0xA0141C20);
            graphics.drawString(font, tag, tagX + 4, y + 7, sourceColor(entry));
            graphics.drawString(font, font.plainSubstrByWidth(entry.name(), Math.max(10, tagX - textX - 5)), textX, y + 5, 0xFFFFFF);
            graphics.drawString(font, font.plainSubstrByWidth(entry.filename(), Math.max(10, end - textX - 6)), textX, y + 18, MUTED);
            String detail = entry.id() + (entry.version().isBlank() ? "" : " · " + entry.version()) + " · " + size(entry.size());
            String flags = fileStatus(entry);
            if (!flags.isBlank()) detail = flags + " · " + detail;
            graphics.drawString(font, font.plainSubstrByWidth(detail, Math.max(10, end - textX - 6)), textX, y + 30,
                    isBlocked(entry) || isRemoving(entry) ? AMBER : 0x91A5B0);
            if (hover) setTooltipForNextRenderPass(Component.literal(entry.filename()));
        }
        if (visible.isEmpty()) {
            graphics.drawCenteredString(font, scanning ? "Reading installed mod files..." : "No matching mod files.",
                    (left + right) / 2, top + 16, MUTED);
        }
        int track = bottom - top - 4;
        if (visible.size() > rows()) {
            int thumb = Math.max(14, track * rows() / visible.size());
            int offset = (track - thumb) * first / (visible.size() - rows());
            graphics.fill(right - 7, top + 2, right - 3, bottom - 2, 0xFF11171B);
            graphics.fill(right - 7, top + 2 + offset, right - 3, top + 2 + offset + thumb, 0xFF80929C);
        }
    }

    private void drawDetails(GuiGraphics graphics) {
        int left = listRight() + 8, right = width - 12;
        graphics.fill(left, listTop(), right, listBottom(), BORDER);
        graphics.fill(left + 1, listTop() + 1, right - 1, listBottom() - 1, PANEL);
        if (selected == null) return;
        int x = left + 11, y = listTop() + 12, available = right - x - 10;
        drawIcon(graphics, selected, x, y, 42);
        int nameX = x + 50;
        graphics.drawString(font, font.plainSubstrByWidth(selected.name(), Math.max(10, right - nameX - 8)), nameX, y + 3, 0xFFFFFF);
        graphics.drawString(font, sourceLabel(selected), nameX, y + 17, sourceColor(selected));
        graphics.drawString(font, size(selected.size()), nameX, y + 30, MUTED);
        y += 51;
        graphics.drawString(font, "File name", x, y, 0xFFFFFF);
        y += 13;
        for (var line : font.split(Component.literal(selected.filename()), available)) {
            if (y + 10 > listBottom() - 77) break;
            graphics.drawString(font, line, x, y, MUTED);
            y += 11;
        }
        y += 5;
        int detailBottom = listBottom() - 77;
        List<String> detailLines = new ArrayList<>();
        if (!selected.id().isBlank()) detailLines.add("Mod ID: " + selected.id());
        if (!selected.version().isBlank()) detailLines.add("Version: " + selected.version());
        if (selected.info() != null && !selected.info().developer().isBlank()) detailLines.add("Author: " + selected.info().developer());
        if (!fileStatus(selected).isBlank()) detailLines.add(fileStatus(selected));
        for (String detail : detailLines) {
            for (var line : font.split(Component.literal(detail), available)) {
                if (y + 10 > detailBottom) return;
                graphics.drawString(font, line, x, y, MUTED);
                y += 11;
            }
            y += 3;
        }
    }

    private void drawIcon(GuiGraphics graphics, PackInventory.Entry entry, int x, int y, int size) {
        String key = entry.filename() + "\n" + info(entry).projectId();
        Texture texture = textures.get(key);
        if (texture != null) {
            drawTexture(graphics, texture.location(), x, y, size, texture.width(), texture.height());
            return;
        }
        drawFallbackIcon(graphics, x, y, size);
        if (!requestedIcons.add(key)) return;
        var snapshot = info(entry);
        var client = minecraft;
        int generation = iconGeneration;
        ICONS.submit(() -> {
            byte[] image = PackInventory.icon(entry, snapshot);
            if (image == null) return;
            client.execute(() -> {
                if (generation != iconGeneration || client.screen != this) return;
                try {
                    NativeImage nativeImage = NativeImage.read(new ByteArrayInputStream(image));
                    int w = nativeImage.getWidth(), h = nativeImage.getHeight();
                    ResourceLocation location = client.getTextureManager().register("directsync_pack_icon", new DynamicTexture(nativeImage));
                    textures.put(key, new Texture(location, w, h));
                    if (textures.size() > 80) {
                        String firstKey = textures.keySet().iterator().next();
                        client.getTextureManager().release(textures.remove(firstKey).location());
                        requestedIcons.remove(firstKey);
                    }
                } catch (IOException | RuntimeException ignored) {}
            });
        });
    }

    private void releaseIcons() {
        iconGeneration++;
        if (minecraft != null) textures.values().forEach(texture -> minecraft.getTextureManager().release(texture.location()));
        textures.clear();
        requestedIcons.clear();
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        if (button == 0 && x >= listLeft() && x < listRight() && y >= listTop() && y < listBottom()) {
            if (x >= listRight() - 8 && visible.size() > rows()) {
                first = Math.max(0, Math.min(visible.size() - rows(), (int) ((y - listTop()) / (listBottom() - listTop()) * visible.size())));
                return true;
            }
            int row = (int) (y - listTop() - 2) / rowHeight();
            if (row >= 0 && row < rows() && first + row < visible.size()) {
                selected = visible.get(first + row);
                rebuildActions();
                return true;
            }
        }
        return super.mouseClicked(x, y, button);
    }

    @Override public boolean mouseScrolled(double x, double y, double amount) {
        if (amount != 0 && x >= listLeft() && x < listRight() && y >= listTop() && y < listBottom()) {
            first = Math.max(0, Math.min(first + (amount > 0 ? -1 : 1), visible.size() - rows()));
            return true;
        }
        return super.mouseScrolled(x, y, amount);
    }

    @Override public void removed() { releaseIcons(); }

    @Override public void onClose() { minecraft.setScreen(parent); }

    /** Keeps missing blocked mods manageable without adding imaginary files to the installed inventory. */
    private static final class BlockIdsScreen extends Screen {
        private final DirectSyncSettingsScreen parent;
        private String input = "";
        private int first;
        private List<String> ids = List.of();

        BlockIdsScreen(DirectSyncSettingsScreen parent) {
            super(Component.literal("Blocked mod IDs"));
            this.parent = parent;
        }

        private int panelWidth() { return Math.min(500, width - 24); }
        private int rows() { return Math.max(1, (height - 102) / 26); }

        @Override protected void init() {
            ids = List.copyOf(parent.blocked);
            first = Math.max(0, Math.min(first, ids.size() - rows()));
            int left = (width - panelWidth()) / 2;
            EditBox field = new EditBox(font, left, 34, panelWidth() - 84, 20, Component.literal("Mod ID"));
            field.setMaxLength(64);
            field.setValue(input);
            field.setHint(Component.literal("Enter a mod ID to block"));
            addRenderableWidget(field);
            Button add = addRenderableWidget(Button.builder(Component.literal("Block ID"), button -> {
                String id = input.trim().toLowerCase(Locale.ROOT);
                if (SyncProtocol.validModId(id)) {
                    if (parent.blocked.add(id) && !parent.saveSettings()) parent.blocked.remove(id);
                    input = "";
                    rebuildWidgets();
                }
            }).bounds(left + panelWidth() - 80, 34, 80, 20).build());
            add.active = SyncProtocol.validModId(input.trim().toLowerCase(Locale.ROOT));
            field.setResponder(value -> { input = value; add.active = SyncProtocol.validModId(value.trim().toLowerCase(Locale.ROOT)); });
            for (int row = 0; row < rows() && first + row < ids.size(); row++) {
                String id = ids.get(first + row);
                addRenderableWidget(Button.builder(Component.literal("Unblock"), button -> {
                    parent.blocked.remove(id);
                    if (!parent.saveSettings()) parent.blocked.add(id);
                    rebuildWidgets();
                }).bounds(left + panelWidth() - 80, 62 + row * 26 + 2, 76, 20).build());
            }
            addRenderableWidget(Button.builder(Component.literal("Done"), button -> onClose())
                    .bounds(width / 2 - 65, height - 27, 130, 20).build());
        }

        @Override public boolean mouseScrolled(double x, double y, double amount) {
            if (amount == 0) return super.mouseScrolled(x, y, amount);
            first += amount > 0 ? -1 : 1;
            rebuildWidgets();
            return true;
        }

        @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            renderBackground(graphics);
            graphics.fill(0, 0, width, height, 0x650B1016);
            graphics.drawCenteredString(font, title, width / 2, 11, 0xFFFFFF);
            int left = (width - panelWidth()) / 2;
            for (int row = 0; row < rows() && first + row < ids.size(); row++) {
                int y = 62 + row * 26;
                graphics.fill(left, y, left + panelWidth(), y + 24, PANEL);
                graphics.drawString(font, font.plainSubstrByWidth(ids.get(first + row), panelWidth() - 94), left + 7, y + 8, AMBER);
            }
            if (ids.isEmpty()) graphics.drawCenteredString(font, "No blocked mod IDs.", width / 2, 76, MUTED);
            if (parent.error) graphics.drawCenteredString(font, parent.notice, width / 2, height - 40, 0xFF7777);
            super.render(graphics, mouseX, mouseY, partialTick);
        }

        @Override public void onClose() { minecraft.setScreen(parent); }
    }
}
