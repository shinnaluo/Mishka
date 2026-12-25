<div align="center">

# Mishka

**基于 [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) 和 [mihomo](https://github.com/MetaCubeX/mihomo) 的 Android VPN 客户端**（个人自用分支）

[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![minSdk](https://img.shields.io/badge/minSdk-31-3DDC84?logo=android&logoColor=white)](#)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue)](LICENSE)

</div>

---

## 简介

上游为 [YuKongA/Mishka](https://github.com/YuKongA/Mishka)。本仓库保持原有架构（Compose + miuix 界面、Room/Ktor/Koin 数据层、内置 mihomo 内核），在此之上加了「按应用自动连接」、测速增强与通知信息补充，并把包体裁到约 37 MB（仅 `arm64-v8a`）。上游的托管 Tailscale 会话与 AppFunctions 已在本分支合并保留（2026-12-25 同步 `89e5884`）。

## 相对上游的改动

**按应用自动连接（需 root）**

- 名单里的应用切到前台自动连上，离开前台 N 秒后自动断开（默认 30 秒，可在设置里调）；再次回到前台会重新连上。
- 名单应用与「受代理应用」分开配置，互不影响。
- 走 root 通道读进程事件，不启用无障碍服务；没有 root 时也可退回无障碍方案。
- 「手动断开」只在名单应用真正重新进入前台时才解除，后台进程重启不会把它偷偷拉起。
- 熄屏分级待机：锁屏即停掉最贵的 logcat 事件流，心跳降到 15 秒继续推动关闭倒计时；代理关掉且名单无活进程后连心跳也停，只留亮屏广播唤醒。亮屏恢复满速并立即补扫一拍。
- 设置页可复制 / 分享诊断流水，便于排查误触发与启动耗时。

**测速**

- 测速地址与超时时间可配，统一延迟（`unifiedDelay`）默认开启。
- HTTP 延迟之外支持 TCP 延迟（组头按钮测整组、长按单个节点测该节点），失败区分超时 / 拒绝 / 不支持。
- 代理页「更多」里的「测速并选最优」一键切到当前最快节点。
- 「测丢包并选最优」按丢包率挑节点：每个节点连打 6 次探测统计失败比例，在丢包最低的那一档里取延迟最低的；节点卡片上显示丢包百分比（0 绿、<8% 黄、≥8% 红）。烂线路上「近但丢包」的节点会被跳过。
- 并发建连（`tcp-concurrent`）默认开启：同一域名多 IP 时并发拨号，避开只坏个别 IP 的线路。
- 测速结果本地缓存，换网络自动失效。

**通知**

- 动态通知的速率行末尾带上触发应用名，例如 `1.7 KB/s↑ 14.1 KB/s↓ · Nagram X`。
- 仍由系统模板原生渲染，应用图标、长按通知后的「最优节点 / 换订阅」动作，以及与其他通知一致的高度都不受影响。
- 「按应用自动连接」常驻通知只显示状态，不再附带上次启动耗时。

**体积与构建**

- 默认只预置 `geoip.metadb` 与 `geosite.dat`，`ASN.mmdb`、`BundleMRS.7z` 不进包；需要上游完整数据集时传 `-Pmishka.fullGeo=true`。
- 语言只保留 `en` / `zh-rCN` / `zh-rTW`。
- 只构建 `arm64-v8a`（`-Pmishka.abis=arm64-v8a`），APK 约 37 MB；GitHub Actions 里 `Build` 校验编译、`Release` 推 tag 出正式签名包。

## 上游原有特性（摘要）

- **代理** —— 内置 mihomo，IPv4/IPv6、系统 HTTP 代理、按包名匹配规则、分应用代理、系统 DNS 同步。
- **订阅** —— 链接 / 本地文件 / 扫码导入（可取消、失败保留原订阅）、age 加密订阅、自定义 User-Agent、经代理下载、定时与批量更新。
- **界面与其他** —— 玻璃效果、Monet 取色、YAML 编辑器 [scripta](https://github.com/YuKongA/scripta)、实时流量与连接、磁贴与动态通知、Wi-Fi 自动切换、开机自启、隐藏最近任务卡片。

## 自动化

### 启停代理（外部控制开关）

外部工具（Tasker、快捷方式、adb）可经 intent 启停代理。默认关闭，需在 设置 → 自动化 打开「允许外部应用控制」，否则一律静默返回 `RESULT_CANCELED`；开关只作用于下面四个导出 action，磁贴、通知等界面入口不受影响。

- `top.yukonga.mishka.action.START_PROXY`
- `top.yukonga.mishka.action.STOP_PROXY`
- `top.yukonga.mishka.action.TOGGLE_PROXY`
- `top.yukonga.mishka.action.RESTART_PROXY`（仅运行中生效）

```bash
adb shell am start -a top.yukonga.mishka.action.TOGGLE_PROXY \
    -n top.yukonga.mishka/.ExternalControlActivity
```

跳板不显示界面，也不会把 Mishka 带到前台；是否已在运行、订阅是否可用等判定与界面按钮一致。成功/已在运行/本就停止返回 `RESULT_OK`，过渡忙、无订阅或缺 VPN 授权返回 `RESULT_CANCELED`。

### 深链导入订阅

浏览器或其他应用用 `clash://` / `clashmeta://` 打开，预填添加订阅表单，用户确认保存后才真正导入：

```
clash://install-config?url=<http(s) 订阅链接>&name=<可选名称>&update-interval=<可选更新间隔>
```

### 更新指定订阅

广播触发单个订阅更新（按订阅 UUID 定位），不受上面的外部控制开关约束：

```bash
adb shell am broadcast -a top.yukonga.mishka.action.PROFILE_REQUEST_UPDATE \
    -d uuid://<订阅 UUID>
```

## 构建

**环境要求**：JDK 21、Android SDK + NDK（版本见 `build-logic/src/main/kotlin/ProjectConfig.kt`）、Go（见 `app/src/main/native/mishka_core/go.mod`）、Python 3、Git、`patch`。

```bash
# 1. 克隆并初始化内核与编辑器子模块
git clone https://github.com/shinnaluo/Mishka.git
cd Mishka
git submodule update --init --recursive

# 2. 首次构建前预置 GeoIP 数据（默认只下 geoip.metadb + geosite.dat）
./gradlew :app:downloadGeoFiles

# 3. 出包（assemble 自动触发 mihomo cgo 交叉编译 + CMake）
./gradlew :app:assembleRelease -Pmishka.abis=arm64-v8a

# 4. 只改 Kotlin 时可跳过 Go 构建
./gradlew :app:compileDebugKotlin -x buildMihomo
```

> `mihomo` 以 git submodule 固定到 [MetaCubeX/mihomo](https://github.com/MetaCubeX/mihomo) 的提交；需要上游完整地理数据时加 `-Pmishka.fullGeo=true`。

## 致谢

- [mihomo](https://github.com/MetaCubeX/mihomo) —— 代理核心
- [miuix](https://github.com/miuix-kotlin-multiplatform/miuix) —— UI 组件库
- [ClashMetaForAndroid](https://github.com/MetaCubeX/ClashMetaForAndroid) —— VPN 实现参考
- [scripta](https://github.com/YuKongA/scripta) —— 代码编辑器

## 许可证

本项目以 [GPL-3.0](LICENSE) 许可证开源；与内核 [mihomo](https://github.com/MetaCubeX/mihomo) 一致。