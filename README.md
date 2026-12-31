# 汤圆 · Tangyuan (`0.28.2`)

> **Forge 1.20.1 客户端通用数据驱动 GPU 渲染引擎**  
> **Client-side data-driven GPU rendering engine for Minecraft 1.20.1 (Forge)**

---

## TL;DR（人话版许可摘要）

- ✅ **公开整合包 / Public Modpacks**：可在 CurseForge / Modrinth 公开整合包中收录官方原版未修改 `.jar`（含平台常规创作者分成）。
- ✅ **视频与直播 / Videos & Streaming**：可使用本模组制作视频、直播并进行平台正常变现。
- ✅ **公益服 / 捐赠服 / Non-profit & Donation Servers**：可推荐或要求玩家安装官方原版客户端模组。
- ✅ **个人学习与自用修改 / Personal Study & Self-Use**：可本地编译/学习/自用修改，但核心闭源部分修改版禁止对外分发；公共 SPI `tangyuan.api.*` 独立采用 **MIT** 协议，可自由开发开源或闭源适配器。
- ❌ **绝对禁止 / Strictly Prohibited**：倒卖、收费整合包/付费客户端/付费启动器打包、未经授权转载/二次上传，以及参考或复制核心代码/算法/着色器/架构开发竞品优化或渲染模组。

---

## 简介 / Overview

**Tangyuan（汤圆）** 是一个面向 **Minecraft 1.20.1 / Forge 47.x** 的客户端 GPU 渲染引擎。它通过 OpenGL 4.3+ 常驻显存实例化与 Multi-Draw Indirect（MDI）、计算着色器 Hi-Z 遮挡剔除、硬件实例化粒子与 2D HUD 批处理，大幅降低密集实体、方块实体、掉落物、粒子与界面的 CPU 提交与绘制调用开销。

**Tangyuan** is a client-side GPU rendering engine for **Minecraft 1.20.1 / Forge 47.x**. It leverages OpenGL 4.3+ GPU-resident instancing & Multi-Draw Indirect (MDI), compute-shader Hi-Z occlusion culling, hardware-instanced billboard particles, and 2D HUD batching to drastically reduce CPU submission and draw-call overhead across dense entities, block entities, items, particles, and UI overlays.

---

## 核心特性 / Key Features

- **OpenGL 4.3+ GPU 常驻实例化 & MDI**：原生加速原版 `ModelPart`（实体与方块实体）、静态 `SimpleBakedModel`（掉落物、展示框、手持物等），内置盔甲架与旗帜快照缓存及工作线程视锥剔除。
- **GPU Hi-Z 遮挡剔除 / GPU Hi-Z Occlusion Culling**：基于当前帧深度金字塔与 GL 4.3 计算着色器剔除被遮挡实例，并支持异步批量实体/方块实体/包围盒可见性检测。
- **硬件实例化 GPU 粒子 / Hardware-Instanced GPU Particles**：每粒子仅上传 48 字节实例数据，在 GPU 端展开广告牌四边形、旋转、光照图与雾效。
- **2D HUD 批处理 / 2D HUD Batching**：在 `ForgeGui.render()` 期间合并贴图、纯色填充、渐变与延后文字刷新，严格遵循画家算法顺序。
- **Oculus / Iris 光影包深度兼容 / Shaderpack Compatibility**：支持 **Main G-Buffer** 主通道与 **Shadow Pass** 阴影通道 GPU 实例化、**ExtendedShader Fast-Bind** 常驻绑定复用、光影 GPU 粒子、光影主通道 Hi-Z 遮挡剔除以及阴影智能剔除（`ShadowCuller`）。
- **原生 Embeddium 视频设置界面 / Embeddium Video Settings GUI**：软依赖集成，提供「管线设置 / Pipeline」与「光影兼容 / Shaders」双页共 18 项实时联动设置（完整 `zh_cn` / `en_us` 本地化）。
- **独立内置内存安全阀 / Built-in Standalone Memory Safety Valves**：自动管理驻留显存与冷缓存预算，低压力保留、高压力按帧安全回收。
- **专用服务端安全 / Dedicated Server Safe**：纯客户端模组，误装至服务端时自动安静空闲，不引用任何客户端/GL/GUI 类。
- **OpenGL < 4.3 平滑原版回退 / Graceful Vanilla Fallback**：在 macOS OpenGL 4.1 或老旧核显等低于 OpenGL 4.3 的驱动上，仅输出一条友好日志与一次本地化聊天提示，所有 GPU 管线自动静默回退至原版渲染，并在 Embeddium 设置页中清晰灰显提示。

---

## 环境要求 / Requirements

| Item | Requirement |
| --- | --- |
| Minecraft | `1.20.1` |
| Mod Loader | Forge `[47,48)` (tested with `47.4.11`) |
| Side | Client-only（误装服务端自动空闲） |
| Graphics Driver | **OpenGL 4.3+**（需至少 8 个 SSBO 绑定槽；低于 4.3 自动进入原版安全回退模式） |
| Optional Soft Dependencies | Embeddium (`0.3.31+`), Oculus (`1.8.0+`) |

---

## 模组兼容性说明 / Mod Compatibility

| Status | Mod | Mod ID | Notes / 说明 |
| --- | --- | --- | --- |
| ❌ | **Accelerated Rendering** | `acceleratedrendering` | 互斥：与汤圆的实体/物品渲染管线直接冲突。使用汤圆时请移除 Accelerated Rendering（启动时日志会输出明确警告）。 / Mutually exclusive; remove when using Tangyuan (a warning is logged at startup). |
| ⚠️ | **AsyncParticles** | `asyncparticles` | 自动礼让共存：检测到安装 AsyncParticles 后，汤圆自动让出粒子 GPU 管线并跳过 `ParticleEngineMixin` / `ParticleLightCacheMixin`，其余管线照常运行。 / Auto-yields Tangyuan's particle GPU pipeline for safe coexistence; all other pipelines remain active. |
| ⚠️ | **Flerovium** | `flerovium` | 部分功能重叠：若出现物品渲染或剔除异常，请关闭 Flerovium 中重叠的物品/剔除优化选项。 / Overlapping item/culling optimizations; disable overlapping Flerovium options if conflicts occur. |
| ✅ | **Embeddium** | `embeddium` | 已验证兼容，并原生集成双页视频设置界面。 / Verified compatible, with native 2-page Video Settings integration. |
| ✅ | **Oculus** | `oculus` | 已验证兼容（含 Main G-Buffer、Shadow Pass、Fast-Bind 与光影粒子/Hi-Z）。 / Verified compatible (Main G-Buffer, Shadow Pass, Fast-Bind, shader particles & Hi-Z). |
| ✅ | **Distant Horizons** | `distanthorizons` | 已验证兼容。 / Verified compatible. |

---

## 生态组件 / Wave-1 Ecosystem

- **[`tangyuan-api`](https://github.com/wenhaokevin39-dot/tangyuan-api)** (**MIT**) — 独立公共渲染 SPI（`tangyuan.api.*`，`API_VERSION = "1.3"`），供外部适配器作为 `compileOnly` 依赖编译。
- **[`shanhaiscroll`](https://github.com/wenhaokevin39-dot/shanhaiscroll)** (**LGPL-3.0-only**) — 官方外部模组适配器层（MTS、TACZ、GeckoLib、SuperbWarfare / SimpleBedrockModel v2、TouhouLittleMaid、OpenYSM）。
- **[`mooncake`](https://github.com/wenhaokevin39-dot/mooncake)** (**All Rights Reserved + Custom Exceptions**) — 基准测试、遥测与 `/mooncake diag` 诊断报告工具。

---

## 客户端命令 / Client Commands

- `/tangyuan status` — 查看当前版本、`gl43` 能力状态、后端、光影状态、各子管线计数与熔断状态。
- `/tangyuan diag` — 预约下一帧详细诊断抓取（输出至 `latest.log`）。
- `/tangyuan entity off | pilot | vanilla | all | reset` — 切换或重置原版 `ModelPart` GPU 管线（`cache on|off`、`bannercache on|off`）。
- `/tangyuan item on | off | reset` — 切换或重置静态 `BakedModel` / 物品管线。
- `/tangyuan hud on | off | reset` — 切换或重置 2D HUD 批处理管线。
- `/tangyuan particle on | off | reset` — 切换或重置 GPU 粒子管线。
- `/tangyuan hiz status | on | off | reset | async on|off | shader on|off` — 管理 Hi-Z 遮挡剔除。
- `/tangyuan shader status | on | off | reset | shadow on|off | fastbind on|off | hiz on|off | particle on|off | shadowcull on|off | shadowdist <16..256>` — 管理 Oculus/Iris 光影兼容选项。
- `/tangyuan adapter list | <id> on|off|reset` — 查看或控制已注册的外部适配器。

---

## 问题反馈 / Bug Reports

请提交 Issue 至：<https://github.com/wenhaokevin39-dot/tangyuan/issues>

提交 Bug 报告时，强烈建议附上以下信息：
1. Minecraft / Forge / Tangyuan / Embeddium / Oculus 版本与显卡驱动信息（可从 `/tangyuan status` 获取）；
2. 若安装了 **Mooncake**，请运行 **`/mooncake diag`**（或短采样 `/mooncake start`）并附上生成的诊断摘要；
3. `logs/latest.log` 相关片段与复现步骤/截图（开光影与关光影现象对比）。

---

## 本地构建 / Building from Source (JDK 17)

`build.ps1` 不再包含任何本机私有路径。请创建已被 `.gitignore` 忽略的 `local.paths.ps1`（或传入 `-Game` / `-VersionDir` 或设置环境变量 `MC_GAME_DIR` / `MC_VERSION_DIR`）：

```powershell
$env:PATH = "C:\Program Files\Java\jdk-17\bin;$env:PATH"
powershell -ExecutionPolicy Bypass -File .\build.ps1 -Game "<path-to-.minecraft>" -VersionDir "<path-to-version-dir>"
```

---

## 授权协议 / License

- **核心引擎本体（除 `src/tangyuan/api/` 外）**：**All Rights Reserved + Custom Exceptions** — 完整条款见 [`LICENSE`](./LICENSE)（随 jar 打包为 `META-INF/LICENSE`）。
- **公共 SPI（`src/tangyuan/api/`，`tangyuan.api.*`）**：**MIT License** — 完整条款见 [`LICENSE-API-MIT`](./LICENSE-API-MIT)（随 jar 打包为 `META-INF/LICENSE-API-MIT`）。

Copyright (c) 2026 `Wenhao_Kevin39`.
