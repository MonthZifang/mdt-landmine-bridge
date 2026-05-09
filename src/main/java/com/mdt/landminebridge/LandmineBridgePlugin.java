package com.mdt.landminebridge;

import arc.Events;
import arc.util.CommandHandler;
import arc.util.Log;
import com.mdt.landminebridge.config.PluginConfig;
import com.mdt.landminebridge.service.LandmineBridgeService;
import com.mdt.landminebridge.service.LandmineBridgeService.RenderedMine;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import mindustry.game.EventType.PlayerJoin;
import mindustry.game.EventType.ResetEvent;
import mindustry.game.EventType.TapEvent;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.gen.Call;
import mindustry.gen.Player;
import mindustry.mod.Plugin;
import mindustry.ui.Menus;

public class LandmineBridgePlugin extends Plugin {
    private static final Path DATA_ROOT = Paths.get("config", "mods", "config", "mdt-landmine-bridge");

    private final Map<String, RenderedMine> menuSelections = new HashMap<String, RenderedMine>();

    private PluginConfig config;
    private LandmineBridgeService service;
    private int menuId;

    @Override
    public void init() {
        try {
            config = PluginConfig.load(DATA_ROOT);
            service = new LandmineBridgeService(DATA_ROOT, config);
            menuId = Menus.registerMenu(this::handleMenuSelection);

            Events.on(WorldLoadEvent.class, event -> service.onWorldLoad());
            Events.on(ResetEvent.class, event -> service.onReset());
            Events.on(PlayerJoin.class, event -> service.renderNow());
            Events.on(TapEvent.class, event -> {
                if (event.tile != null) {
                    handleTap(event.player, event.tile.x, event.tile.y);
                }
            });
            Events.run(mindustry.game.EventType.Trigger.update, () -> service.update());

            Log.info("MDT Landmine Bridge loaded. @", service.summary());
        } catch (Exception exception) {
            throw new RuntimeException("Failed to initialize mdt-landmine-bridge.", exception);
        }
    }

    @Override
    public void registerServerCommands(CommandHandler handler) {
        handler.register("jumpmine-status", "Show landmine bridge status.", args -> Log.info(service.summary()));
        handler.register("jumpmine-reload", "Reload config and rebuild state.", args -> {
            service.reloadConfig();
            config = PluginConfig.load(DATA_ROOT);
            Log.info("Landmine bridge reloaded. @", service.summary());
        });
        handler.register("jumpmine-rescan", "Rescan current map shock mines.", args -> {
            service.rescanMap();
            Log.info("Landmine bridge rescanned. @", service.summary());
        });
    }

    @Override
    public void registerClientCommands(CommandHandler handler) {
        handler.<Player>register("jumpmine", "Show bridge plugin status.", (args, player) ->
            player.sendMessage("[accent]Landmine Bridge[] " + service.summary())
        );
    }

    private void handleTap(Player player, int x, int y) {
        if (player == null) return;

        RenderedMine mine = service.findRenderedMine(x, y);
        if (mine == null) return;

        String uuid = resolveUuid(player);
        if (uuid == null) return;

        menuSelections.put(uuid, mine);
        String[][] options = new String[][] {
            {"打开/跳转", "复制链接"},
            {"立即刷新", "关闭"}
        };
        Call.menu(player.con, menuId, "[accent]跳板地雷[]", buildMenuMessage(mine), options);
    }

    private void handleMenuSelection(Player player, int option) {
        if (player == null) return;
        String uuid = resolveUuid(player);
        if (uuid == null) return;

        RenderedMine mine = menuSelections.get(uuid);
        if (mine == null) return;

        if (option == 0) {
            String uri = mine.launchUri(service.defaultServerUriScheme());
            if (uri.isEmpty()) {
                player.sendMessage("[scarlet]这个地雷还没有可用链接。");
                return;
            }
            Call.openURI(player.con, uri);
        } else if (option == 1) {
            String uri = mine.launchUri(service.defaultServerUriScheme());
            if (uri.isEmpty()) {
                player.sendMessage("[scarlet]这个地雷还没有可复制链接。");
                return;
            }
            Call.copyToClipboard(player.con, uri);
        } else if (option == 2) {
            service.syncNow();
            service.renderNow();
            player.sendMessage("[accent]已刷新跳板地雷状态。");
        }
    }

    private String buildMenuMessage(RenderedMine mine) {
        StringBuilder builder = new StringBuilder();
        builder.append("坐标: ").append(mine.x).append(", ").append(mine.y);
        builder.append("\n目标: ").append(mine.target.displayKey());
        builder.append("\n类型: ").append(mine.target.targetType);
        builder.append("\n链接: ").append(mine.launchUri(service.defaultServerUriScheme()));
        if (mine.status != null) {
            builder.append("\n在线: ").append(mine.status.online ? "是" : "否");
            if (mine.status.players >= 0) {
                builder.append("\n人数: ").append(mine.status.players).append("/").append(Math.max(mine.status.playerLimit, 0));
            }
            if (mine.status.ping >= 0) {
                builder.append("\n延迟: ").append(mine.status.ping).append("ms");
            }
            if (mine.status.buildLabel != null && !mine.status.buildLabel.isEmpty()) {
                builder.append("\n构建: ").append(mine.status.buildLabel);
            }
            if (mine.status.description != null && !mine.status.description.isEmpty()) {
                builder.append("\n简介: ").append(mine.status.description);
            }
        }
        return builder.toString();
    }

    private String resolveUuid(Player player) {
        try {
            Method method = player.getClass().getMethod("uuid");
            Object value = method.invoke(player);
            if (value != null) return value.toString();
        } catch (ReflectiveOperationException ignored) {
        }

        try {
            Field field = player.getClass().getField("uuid");
            Object value = field.get(player);
            if (value != null) return value.toString();
        } catch (ReflectiveOperationException ignored) {
        }

        return null;
    }
}
