package com.mdt.landminebridge.service;

import arc.Core;
import arc.util.Log;
import arc.util.serialization.Json;
import com.mdt.landminebridge.config.PluginConfig;
import com.mdt.landminebridge.model.BridgeStatus;
import com.mdt.landminebridge.model.BridgeTarget;
import com.mdt.landminebridge.model.MapMineConfig;
import com.mdt.landminebridge.model.MapMineConfig.MineBinding;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.net.Host;
import mindustry.world.Tile;

public class LandmineBridgeService {
    private final Path root;
    private final Path mapsRoot;
    private final Json json = new Json();
    private final ExecutorService templateExecutor = Executors.newSingleThreadExecutor();
    private final Map<String, BridgeStatus> statuses = new ConcurrentHashMap<String, BridgeStatus>();
    private final List<MineSlot> orderedMineSlots = new ArrayList<MineSlot>();
    private final Map<String, RenderedMine> renderedByTile = new LinkedHashMap<String, RenderedMine>();
    private final List<BridgeTarget> templateEntries = new ArrayList<BridgeTarget>();

    private PluginConfig config;
    private MapMineConfig currentMapConfig;
    private Path currentMapConfigPath;
    private long lastSyncAt;
    private long lastRenderAt;
    private int syncSerial;

    public LandmineBridgeService(Path root, PluginConfig config) {
        this.root = root;
        this.mapsRoot = root.resolve("maps");
        this.config = config;
        this.json.setIgnoreUnknownFields(true);
    }

    public void shutdown() {
        templateExecutor.shutdownNow();
    }

    public void onWorldLoad() {
        scanMineSlots();
        loadOrCreateMapConfig();
        syncNow();
        renderNow();
    }

    public void onReset() {
        orderedMineSlots.clear();
        renderedByTile.clear();
    }

    public void update() {
        long now = System.currentTimeMillis();
        if (now - lastSyncAt >= config.syncIntervalSeconds * 1000L) {
            syncNow();
        }
        if (config.renderEnabled && now - lastRenderAt >= config.renderRefreshSeconds * 1000L) {
            renderNow();
        }
    }

    public void reloadConfig() {
        this.config = PluginConfig.load(root);
        scanMineSlots();
        loadOrCreateMapConfig();
        syncNow();
        renderNow();
    }

    public void rescanMap() {
        scanMineSlots();
        loadOrCreateMapConfig();
        rebuildRendered();
        renderNow();
    }

    public String summary() {
        return "mode=" + config.mode
            + " sort=" + config.sortMode
            + " mines=" + orderedMineSlots.size()
            + " rendered=" + renderedByTile.size()
            + " map=" + (currentMapConfig == null ? "none" : currentMapConfig.mapName);
    }

    public RenderedMine findRenderedMine(int x, int y) {
        return renderedByTile.get(tileKey(x, y));
    }

    public String defaultServerUriScheme() {
        return config.defaultServerUriScheme;
    }

    public void syncNow() {
        lastSyncAt = System.currentTimeMillis();
        syncSerial++;

        if (config.isTemplateMode()) {
            loadTemplateAsync(syncSerial);
        }

        refreshTargetStatuses(resolveSourceTargets(), syncSerial);
        rebuildRendered();
    }

    private void refreshTargetStatuses(List<BridgeTarget> targets, int expectedSerial) {
        for (BridgeTarget target : targets) {
            if (!target.enabled || !target.hasTarget()) continue;

            if (isServerTarget(target)) {
                final int currentSerial = expectedSerial;
                final String key = target.identityKey();
                statuses.put(key, BridgeStatus.offline(target.buildLabel, target.versionLabel));
                Vars.net.pingHost(target.host, target.port, host -> {
                    if (currentSerial != syncSerial) return;
                    statuses.put(key, fromHost(target, host));
                    rebuildRendered();
                }, error -> {
                    if (currentSerial != syncSerial) return;
                    statuses.put(key, BridgeStatus.offline(target.buildLabel, target.versionLabel));
                    rebuildRendered();
                });
            } else {
                statuses.put(target.identityKey(), BridgeStatus.staticEntry(
                    target.displayName,
                    target.description,
                    target.buildLabel,
                    target.versionLabel
                ));
            }
        }
    }

    public void renderNow() {
        lastRenderAt = System.currentTimeMillis();
        if (!config.renderEnabled || renderedByTile.isEmpty()) return;

        for (Player player : Groups.player) {
            if (player == null || player.con == null) continue;
            for (RenderedMine mine : renderedByTile.values()) {
                Call.label(player.con, mine.labelText, mine.labelId, config.labelDurationSeconds, mine.worldX, mine.worldY);
            }
        }
    }

    private void scanMineSlots() {
        orderedMineSlots.clear();

        int coreX = config.coreX >= 0 ? config.coreX : resolveDefaultCoreX();
        int coreY = config.coreY >= 0 ? config.coreY : resolveDefaultCoreY();

        for (int x = 0; x < Vars.world.width(); x++) {
            for (int y = 0; y < Vars.world.height(); y++) {
                Tile tile = Vars.world.tile(x, y);
                if (tile == null || tile.block() != Blocks.shockMine || !tile.isCenter()) continue;
                orderedMineSlots.add(new MineSlot(x, y, distanceSquared(x, y, coreX, coreY)));
            }
        }

        Collections.sort(orderedMineSlots, new Comparator<MineSlot>() {
            @Override
            public int compare(MineSlot left, MineSlot right) {
                int cmp = Float.compare(left.distance, right.distance);
                if (cmp != 0) return cmp;
                cmp = Integer.compare(left.y, right.y);
                if (cmp != 0) return cmp;
                return Integer.compare(left.x, right.x);
            }
        });
    }

    private void loadOrCreateMapConfig() {
        try {
            Files.createDirectories(mapsRoot);
            String mapName = Vars.state.map == null ? "unknown-map" : Vars.state.map.name();
            currentMapConfigPath = mapsRoot.resolve(safeFileName(mapName) + ".json");

            MapMineConfig existing = Files.exists(currentMapConfigPath)
                ? json.fromJson(MapMineConfig.class, readString(currentMapConfigPath))
                : new MapMineConfig();
            if (existing == null) existing = new MapMineConfig();

            currentMapConfig = mergeMapConfig(mapName, existing);
            Files.write(currentMapConfigPath, json.prettyPrint(currentMapConfig).getBytes(StandardCharsets.UTF_8));
        } catch (IOException exception) {
            throw new RuntimeException("Failed to load landmine map config.", exception);
        }
    }

    private MapMineConfig mergeMapConfig(String mapName, MapMineConfig existing) {
        MapMineConfig merged = new MapMineConfig();
        merged.mapName = mapName;
        merged.generatedAt = System.currentTimeMillis();

        Map<String, MineBinding> existingByKey = new LinkedHashMap<String, MineBinding>();
        if (existing != null && existing.mines != null) {
            for (MineBinding binding : existing.mines) {
                existingByKey.put(tileKey(binding.x, binding.y), binding);
            }
        }

        for (int i = 0; i < orderedMineSlots.size(); i++) {
            MineSlot slot = orderedMineSlots.get(i);
            MineBinding binding = existingByKey.get(tileKey(slot.x, slot.y));
            if (binding == null) {
                binding = new MineBinding();
                binding.x = slot.x;
                binding.y = slot.y;
                binding.enabled = true;
                binding.fixedIndex = i;
                binding.targetType = "server";
            }
            merged.mines.add(binding);
        }
        return merged;
    }

    private void rebuildRendered() {
        renderedByTile.clear();
        if (orderedMineSlots.isEmpty()) return;

        if (!config.isLatencySort() && !config.isTemplateMode()) {
            if (currentMapConfig == null || currentMapConfig.mines == null) return;
            for (MineBinding binding : currentMapConfig.mines) {
                if (binding.enabled && binding.hasTarget()) {
                    addRenderedMine(binding.x, binding.y, binding);
                }
            }
            return;
        }

        List<BridgeTarget> pool = resolveSourceTargets();
        List<BridgeTarget> filtered = new ArrayList<BridgeTarget>();
        for (BridgeTarget target : pool) {
            if (target.enabled && target.hasTarget()) filtered.add(target);
        }

        Collections.sort(filtered, buildComparator());

        for (int i = 0; i < orderedMineSlots.size() && i < filtered.size(); i++) {
            MineSlot slot = orderedMineSlots.get(i);
            addRenderedMine(slot.x, slot.y, filtered.get(i));
        }
    }

    private void addRenderedMine(int x, int y, BridgeTarget target) {
        BridgeStatus status = statuses.containsKey(target.identityKey())
            ? statuses.get(target.identityKey())
            : BridgeStatus.offline(target.buildLabel, target.versionLabel);

        RenderedMine mine = new RenderedMine();
        mine.x = x;
        mine.y = y;
        mine.target = target;
        mine.status = status;
        mine.labelId = 100000 + x * 1000 + y;
        mine.worldX = x * Vars.tilesize;
        mine.worldY = y * Vars.tilesize + Vars.tilesize * 1.35f;
        mine.labelText = buildLabel(target, status);
        renderedByTile.put(tileKey(x, y), mine);
    }

    private List<BridgeTarget> resolveSourceTargets() {
        if (config.isTemplateMode()) {
            return new ArrayList<BridgeTarget>(templateEntries);
        }

        List<BridgeTarget> targets = new ArrayList<BridgeTarget>();
        if (currentMapConfig != null && currentMapConfig.mines != null) {
            targets.addAll(currentMapConfig.mines);
        }
        return targets;
    }

    private void loadTemplateAsync(final int expectedSerial) {
        if (config.templateUrl == null || config.templateUrl.trim().isEmpty()) {
            templateEntries.clear();
            rebuildRendered();
            return;
        }

        templateExecutor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    final TemplateResponse response = fetchTemplate(config.templateUrl.trim());
                    Core.app.post(new Runnable() {
                        @Override
                        public void run() {
                            if (expectedSerial != syncSerial) return;
                            templateEntries.clear();
                            if (response != null && response.entries != null) {
                                templateEntries.addAll(response.entries);
                            }
                            refreshTargetStatuses(new ArrayList<BridgeTarget>(templateEntries), expectedSerial);
                            rebuildRendered();
                        }
                    });
                } catch (Exception exception) {
                    Log.err("Failed to load template: @", exception.getMessage());
                }
            }
        });
    }

    private TemplateResponse fetchTemplate(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection)new URL(url).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Accept", "application/json");
        connection.connect();
        try (InputStream stream = connection.getInputStream()) {
            String body = readFully(stream);
            return json.fromJson(TemplateResponse.class, body);
        } finally {
            connection.disconnect();
        }
    }

    private Comparator<BridgeTarget> buildComparator() {
        return new Comparator<BridgeTarget>() {
            @Override
            public int compare(BridgeTarget left, BridgeTarget right) {
                if (!config.isLatencySort()) {
                    int leftIndex = left.fixedIndex < 0 ? Integer.MAX_VALUE : left.fixedIndex;
                    int rightIndex = right.fixedIndex < 0 ? Integer.MAX_VALUE : right.fixedIndex;
                    int cmp = Integer.compare(leftIndex, rightIndex);
                    if (cmp != 0) return cmp;
                    return left.displayKey().compareToIgnoreCase(right.displayKey());
                }

                BridgeStatus leftStatus = statuses.get(left.identityKey());
                BridgeStatus rightStatus = statuses.get(right.identityKey());
                int leftPing = leftStatus != null && leftStatus.online && leftStatus.ping >= 0 ? leftStatus.ping : Integer.MAX_VALUE;
                int rightPing = rightStatus != null && rightStatus.online && rightStatus.ping >= 0 ? rightStatus.ping : Integer.MAX_VALUE;
                int cmp = Integer.compare(leftPing, rightPing);
                if (cmp != 0) return cmp;
                return left.displayKey().compareToIgnoreCase(right.displayKey());
            }
        };
    }

    private BridgeStatus fromHost(BridgeTarget target, Host host) {
        BridgeStatus status = new BridgeStatus();
        status.online = true;
        status.ping = host.ping;
        status.players = host.players;
        status.playerLimit = host.playerLimit;
        status.name = firstNonBlank(host.name, target.displayName);
        status.description = firstNonBlank(host.description, target.description);
        status.buildLabel = firstNonBlank(target.buildLabel, host.versionType);
        status.versionLabel = firstNonBlank(target.versionLabel, String.valueOf(host.version));
        status.updatedAt = System.currentTimeMillis();
        return status;
    }

    private boolean isServerTarget(BridgeTarget target) {
        return target != null
            && target.host != null
            && !target.host.trim().isEmpty()
            && !"web".equalsIgnoreCase(target.targetType);
    }

    private String buildLabel(BridgeTarget target, BridgeStatus status) {
        StringBuilder builder = new StringBuilder();
        builder.append("[accent]").append(trimToLength(firstNonBlank(status.name, target.displayName, target.host, target.targetUrl), 20)).append("[]");

        String desc = trimToLength(firstNonBlank(status.description, target.description, target.targetType), 22);
        if (!desc.isEmpty()) {
            builder.append("\n[lightgray]").append(desc).append("[]");
        }

        if (status.online) {
            String players = status.players >= 0 ? status.players + "/" + Math.max(status.playerLimit, 0) : "-/-";
            String ping = status.ping >= 0 ? status.ping + "ms" : "--";
            builder.append("\n[white]").append(players).append("[] [sky]").append(ping).append("[]");
        } else {
            builder.append("\n[scarlet]offline[]");
        }

        builder.append("\n[gray]")
            .append(trimToLength(firstNonBlank(status.buildLabel, target.buildLabel, "unknown"), 12))
            .append(" / ")
            .append(trimToLength(firstNonBlank(status.versionLabel, target.versionLabel, "-"), 12))
            .append("[]");
        return builder.toString();
    }

    private int resolveDefaultCoreX() {
        return Vars.state.rules.defaultTeam.cores().isEmpty()
            ? Vars.world.width() / 2
            : Vars.state.rules.defaultTeam.cores().first().tileX();
    }

    private int resolveDefaultCoreY() {
        return Vars.state.rules.defaultTeam.cores().isEmpty()
            ? Vars.world.height() / 2
            : Vars.state.rules.defaultTeam.cores().first().tileY();
    }

    private float distanceSquared(int x, int y, int coreX, int coreY) {
        int dx = x - coreX;
        int dy = y - coreY;
        return dx * dx + dy * dy;
    }

    private String tileKey(int x, int y) {
        return x + ":" + y;
    }

    private String safeFileName(String value) {
        return value.replaceAll("[^a-zA-Z0-9._-]+", "_");
    }

    private String readString(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private String readFully(InputStream stream) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[2048];
        int read;
        while ((read = stream.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) return value.trim();
        }
        return "";
    }

    private String trimToLength(String value, int max) {
        if (value == null) return "";
        String normalized = value.replace("\r", " ").replace("\n", " ").trim();
        if (normalized.length() <= max) return normalized;
        return normalized.substring(0, Math.max(0, max - 1)) + "...";
    }

    public static class RenderedMine {
        public int x;
        public int y;
        public int labelId;
        public float worldX;
        public float worldY;
        public String labelText;
        public BridgeTarget target;
        public BridgeStatus status;

        public String launchUri(String defaultScheme) {
            return target.resolveLaunchUri(defaultScheme);
        }
    }

    private static class MineSlot {
        final int x;
        final int y;
        final float distance;

        MineSlot(int x, int y, float distance) {
            this.x = x;
            this.y = y;
            this.distance = distance;
        }
    }

    private static class TemplateResponse {
        public List<BridgeTarget> entries = new ArrayList<BridgeTarget>();
    }
}
