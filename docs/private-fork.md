# 私有镜像的工作方式

本仓库是 [YuKongA/Mishka](https://github.com/YuKongA/Mishka) 的**私有镜像**，不是 GitHub fork。上游是公开仓库，fork 会继承父仓库可见性且不能改回私有，所以「私有」只能靠「新建私有库 + 手动/CI 同步」实现。

代价与对策：

| 能力 | 公开 fork | 本仓库 |
| --- | --- | --- |
| 可见性 | 强制公开 | 私有 |
| 同步上游 | 网页 `Sync fork` 按钮 | `.github/workflows/sync-upstream.yml` 每日自动 |
| 向上游提 PR | 直接提 | 需另建公开 fork 中转（改动 cherry-pick 过去） |
| 分发编译产物 | 无额外义务 | GPL-3.0：一旦把 APK 发给别人，须同时提供对应源码 |

## 同步上游

`sync-upstream.yml` 每天 03:30（UTC+8）跑一次，也可手动触发。判据只有「本地有没有上游没有的提交」：

- 没有 → `git merge --ff-only` 快进 `main`，直接推上去；
- 有 → 新建 `upstream-sync/<日期>` 分支合并上游并开 PR，**不自动合并**；
- 合并冲突 → 不开 PR，在 job summary 里给出本地手工合并的命令（冲突不该由 CI 猜）。

上游把内核代码以 `app/src/main/native/mishka_core/overlay/*.patch` 的形式打在 mihomo submodule 上；上游 diff 触及这些 patch 覆盖的文件时，**合并能过、编译才炸**。所以合并 PR 前看一遍 `overlay/` 下的 patch 是否仍能套用，比看 diff 统计有用。

## 发布

`release.yml`：

- 推 `v*` tag → 编译并创建 GitHub Release，APK 作为 release 资产；
- 手动触发 → 只出 artifact（默认 `arm64-v8a`），用于验收改动而不发版。

签名沿用上游 CI 的四个 secret：`SIGNING_KEY`（keystore 的 base64）、`KEY_STORE_PASSWORD`、`ALIAS`、`KEY_PASSWORD`。**没配 `SIGNING_KEY` 时自动降级为 debug 签名包**（`applicationId` 带 `.debug` 后缀，可与正式版共存），保证流水线在零配置下也能产出可侧载的包。

## 构建只出目标 ABI

`:app` 的 ABI 列表现在可由 Gradle 属性覆盖，默认值仍是四个全出：

```bash
./gradlew :app:assembleRelease -Pmishka.abis=arm64-v8a
```

4 个 ABI 的 Go+cgo 交叉编译是构建时间主体，私有库的 Actions 免费额度只有 2000 分钟/月，日常验收只编真机那一个 ABI 即可。该属性同时收窄 `splits.abi` 与 `buildMihomo_*` 任务；`:baselineprofile` 模块仍假设四个 ABI 齐全，本地跑 profile 采集时不要带这个参数。

## 本仓库相对上游的差异

只有三处，目的是让每次同步的冲突面积最小：

- `.github/workflows/sync-upstream.yml`（新增）
- `.github/workflows/release.yml`（新增）
- `app/build.gradle.kts` 的 `supportedAbis` 改为读 `mishka.abis`（默认值不变）
- 本文件

上游的 `build.yml` 保持原样（PR/push 校验 + artifact 上传），不与本仓库的发布流程争同一份产物。

## 明确不做的优化

评估过但决定不采纳，避免以后重复讨论：

- **精简打包的 geo 数据**（`geoip.metadb` / `geosite.dat` / `ASN.mmdb` / `BundleMRS.7z` 共约 30 MB）：`ASN.mmdb` 是 `RULE-SET, ..., asn` 类规则的前提，`BundleMRS.7z` 是 `.mrs` 规则集离线的来源，删掉等于让一部分规则在无网环境下静默失效。体积换功能，不做。
- **`quickie-bundled` 换成 `quickie-nobundled`**：省约 2.5 MB，但改用 Play 服务的扫码模型，无 GMS 的机器直接扫不了码。扫码是导入订阅的主路径，不做。
- **`QUERY_ALL_PACKAGES` / `ACCESS_FINE_LOCATION` 收权**：前者是分应用代理枚举应用的前提，后者是 Wi-Fi 策略读 SSID 的前提，都不是可省的。