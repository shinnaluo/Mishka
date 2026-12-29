# Mishka（自用分支）

基于 [mihomo](https://github.com/MetaCubeX/mihomo) 内核与 [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) UI 的 Android 代理客户端，个人自用裁剪与增强，仅 `arm64-v8a`。

## 上游与依赖

| 角色 | 仓库 / 模块 |
|---|---|
| App 本体上游 | [YuKongA/Mishka](https://github.com/YuKongA/Mishka) |
| 本仓库（fork） | [shinnaluo/Mishka](https://github.com/shinnaluo/Mishka) |
| 代理内核 | [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo)（git submodule，Go 模块 `github.com/metacubex/mihomo`） |
| 组网 Tailscale | [metacubex/tailscale](https://github.com/metacubex/tailscale)（mihomo 生态裁剪分支，非官方主线），配套 `metacubex/tailscale-wireguard-go`；官方辅助库 `tailscale/certstore`、`go-winio`、`hujson`、`peercred` |
| UI 组件库 | [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) |
| 配置编辑器 | [YuKongA/scripta](https://github.com/YuKongA/scripta)（git submodule） |
| VPN 实现参考 | [MetaCubeX/ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) |

## 相对上游的改动

- **测速**：测速地址/超时可配；`unified-delay`、`tcp-concurrent` 默认开；除 HTTP 延迟外支持 TCP 握手延迟，失败区分超时/拒绝/不支持；支持「测速选最优」「测丢包选最优」并在卡片显示丢包率；结果本地缓存，换网失效。
- **代理页**：组内节点按名称搜索；可隐藏已测速但不可用的节点；延迟排序 HTTP 优先、TCP 补位；可选流媒体解锁探测（YouTube / Netflix / Disney+），总开关默认关闭，关闭时不发起任何探测。
- **订阅**：卡片快捷菜单可复制 / 分享链接，并可直接编辑、刷新、删除；支持从本地文件导入配置。
- **组网页**：设备列表标识当前退出节点，行内显示探测延迟；详情展示 owner、tags、最近在线时间与直连/中继路径及对端地址。
- **备份**：全量导出/导入（订阅、选中节点、可迁移偏好），WebDAV 中转；可勾选备份范围（订阅与配置、节点选择记录、应用偏好）；凭据与运行态不进快照。
- **后台**：设置页提供电池优化白名单引导入口，跳转系统后台用电设置。
- **裁剪**：默认只带 `geoip.metadb` + `geosite.dat`；语言仅 `en`/`zh-rCN`/`zh-rTW`；仅 `arm64-v8a`。

## 外部控制（自动化）

默认关闭，需在 设置 → 自动化 打开「允许外部应用控制」。可用 action：

- `top.yukonga.mishka.action.START_PROXY` / `STOP_PROXY` / `TOGGLE_PROXY` / `RESTART_PROXY`

深链 `clash://install-config?url=<链接>&name=<可选名称>` 预填订阅表单；广播 `PROFILE_REQUEST_UPDATE` 按 UUID 更新单个订阅（不受外部控制开关约束）。

## 构建

环境：JDK 21、Android SDK + NDK、Go 1.25、Python 3、Git、`patch`。

```bash
git clone https://github.com/shinnaluo/Mishka.git
cd Mishka
git submodule update --init --recursive
./gradlew :app:downloadGeoFiles
./gradlew :app:assembleRelease -Pmishka.abis=arm64-v8a
```

需要完整地理数据加 `-Pmishka.fullGeo=true`；只改 Kotlin 可 `-x buildMihomo` 跳过 Go 构建。

## 许可证

[GPL-3.0](LICENSE)，与内核 mihomo 一致。
