# MDT Landmine Bridge

`mdt-landmine-bridge` 会扫描当前地图上的 `shockMine` 地雷，并把它们生成为可编辑的跳板点。

插件提供两种工作模式：

- `manual`
  为当前地图生成一个带全部地雷坐标的配置文件，手动填写每个地雷绑定的服务器或网页。
- `template`
  从远程模板 URL 拉取服务器列表，再按固定顺序或延迟顺序分配到地雷。

主要能力：

- 启动或换图后自动扫描地图地雷
- 自动生成每张地图的配置文件，包含全部地雷 `x/y`
- 每 60 秒同步一次远程服务器状态
- 在地雷上层渲染名称、简介、延迟、人数、构建类型等信息
- 玩家点击地雷后弹出菜单，可打开链接、复制链接、手动刷新
- 支持固定排序与按延迟从核心向外自动排序

## 配置目录

首次启动后会创建：

```text
config/mods/config/mdt-landmine-bridge/plugin-config.json
config/mods/config/mdt-landmine-bridge/maps/<map>.json
```

## `plugin-config.json`

```json
{
  "mode": "manual",
  "sortMode": "fixed",
  "templateUrl": "",
  "syncIntervalSeconds": 60,
  "renderRefreshSeconds": 5,
  "labelDurationSeconds": 6.0,
  "renderEnabled": true,
  "defaultServerUriScheme": "mindustry://",
  "coreX": -1,
  "coreY": -1
}
```

## 地图配置

每张地图都会生成一个 JSON，例如：

```json
{
  "mapName": "my-map",
  "mines": [
    {
      "x": 40,
      "y": 32,
      "enabled": true,
      "fixedIndex": 0,
      "displayName": "一区",
      "description": "生存大厅",
      "targetType": "server",
      "targetUrl": "",
      "host": "127.0.0.1",
      "port": 6567,
      "buildLabel": "custom",
      "versionLabel": "157.4"
    }
  ]
}
```

如果是网页，直接填 `targetUrl` 为 `http://` 或 `https://`。

如果是服务器，可以直接填 `targetUrl`，也可以只填 `host` 与 `port`，插件会按 `defaultServerUriScheme` 自动组装 URI。

## 模板接口格式

`templateUrl` 需要返回：

```json
{
  "entries": [
    {
      "enabled": true,
      "fixedIndex": 0,
      "displayName": "一区",
      "description": "生存大厅",
      "targetType": "server",
      "targetUrl": "",
      "host": "127.0.0.1",
      "port": 6567,
      "buildLabel": "custom",
      "versionLabel": "157.4"
    }
  ]
}
```

## 命令

- `jumpmine-status`
- `jumpmine-reload`
- `jumpmine-rescan`
- `/jumpmine`

## 构建

```powershell
.\gradlew.bat jar
```

输出：

```text
build/libs/mdt-landmine-bridge.jar
dist/mdt-landmine-bridge.jar
```
