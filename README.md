# DySearchClean

面向抖音 `41.5.0` 的 Android LSPosed / Xposed 模块，聚焦搜索中间页净化、评论区媒体保存与长时使用内存/预载治理。

| 项目 | 说明 |
| :--- | :--- |
| 目标宿主 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 当前版本 | `v3.7.1`（`versionCode = 23`） |
| 运行框架 | LSPosed / Xposed |
| 原生架构 | `arm64-v8a`（含纯 C 冷页回收库 `libdymemtrim.so`） |
| 作用边界 | 仅限应用用户态进程；不改系统分区、不写内核参数、不触碰 `libmetasec_ml.so` |

## 系统架构与内存回收链路

```mermaid
flowchart LR
    H["抖音 41.5.0 进程"] --> SG_F
    H --> SG_M

    subgraph SG_F["功能与预载收敛"]
        F1["SearchMidHookEngine (搜索中间页净化)"]
        F2["com.douplus.lite (评论区无水印与实况保存)"]
        F3["PerfTurboEngine (禁用 GPU 锐化 / BMF / 静默预载)"]
        F4["AiKillerEngine (隐藏 AI 入口与多余遥测)"]
    end

    subgraph SG_M["双层内存治理"]
        M1["MemoryGuardEngine (拆树断链 / 缓存池清理 / 40s 前台假退后台)"]
        M2["ExtremeMemSlimmer + libdymemtrim.so (mincore -> pread/memcmp -> posix_fadvise)"]
    end

    M1 -->|"app.onTrimMemory(UI_HIDDEN) + 无 System.gc()"| R["不伪造 onStop / 不碰窗口显存"]
    M2 -->|"避让脏页 / 零磁盘写入"| C["回收未修改的只读冷代码页"]
```

## 核心模块

| 模块 | 主要文件 | 作用与边界 |
| :--- | :--- | :--- |
| 搜索净化 | `SearchMidHookEngine.kt` | 过滤搜索中间页推荐流仅保留搜索历史；保留搜索图文全屏浏览。 |
| 评论区保存 | `com.douplus.lite/*` | 支持评论区原图、视频及实况照片（Motion Photo）合成保存。 |
| 内存护卫 | `MemoryGuardEngine.kt` | 二级详情/搜索页销毁时拆树断链；冷启约 `28s` 首轮、后续按 `40s` 冷却在后台线程异步触发冷页回收，仅向业务层派发 `onTrimMemory(UI_HIDDEN)`；清理 Fresco、Lighten、Emoji、Nita、Lynx、Keva 与退后台 `LifeServiceIm` 实例。 |
| 冷页回收 | `ExtremeMemSlimmer.kt` / `native/dymemtrim.c` | 在内核禁用 `MADV_COLD`/`MADV_PAGEOUT` 或 SELinux 限制 `pagemap` 时，以 `mincore + pread/memcmp + posix_fadvise(POSIX_FADV_DONTNEED)` 仅丢弃与磁盘文件一致的只读冷页，避让真脏页，零磁盘写入。 |
| 预载与遥测收敛 | `PerfTurboEngine.kt` / `AiKillerEngine.kt` | 关闭视频 GPU 锐化与 `bmf_hydra_lite` 超分预载（安全降级）；限制非拍摄期 NLE 特效库预载；拦截财经端智能 JS 引擎（Pitaya）与生活服务 IM 静默预载（保留主动支付、拍摄与商家客服）；隐藏部分评论/搜索 AI 入口。 |
| 设置与诊断 | `ui/*` / `hostui/*` | Jetpack Compose 独立配置端与宿主内嵌设置页，提供开关与本地诊断日志。 |

## 真机实测数据

测试环境：Android 14（Linux `4.19.191+`，`arm64-v8a`），抖音 `41.5.0 (410501)`，ART `speed-profile`。

### 主页连刷 30 条 + 退桌面 5 秒（`v3.7.1`）

```mermaid
xychart-beta
    title "v3.7.1 主页连刷 30 条与退桌面 5 秒 TOTAL PSS (MB)"
    x-axis ["S0", "S5", "S10", "S15", "S20", "S25", "S30", "BG5s"]
    y-axis "PSS (MB)" 800 --> 1600
    line [1171, 1225, 1254, 1361, 1152, 1246, 1249, 1049]
```

*(注：该次采样时测试机同时启用了其他第三方 Xposed 模块。`S20` 节点前触发前台冷页回收，`TOTAL PSS` 由 `1,355.4 MB` 降至 `1,151.5 MB`。)*

| 节点 | `TOTAL PSS` | `base.vdex` | `Views` | 备注 |
| :--- | ---: | ---: | ---: | :--- |
| `S0`（冷启 `35s`） | `1,171.1 MB` | `248.5 MB` | `1,732` | 首轮前台回收后 |
| `S5` | `1,225.2 MB` | `286.7 MB` | `2,572` | 推荐流连刷 |
| `S10` | `1,254.1 MB` | `316.7 MB` | `4,330` | 推荐流连刷 |
| `S15` | `1,361.3 MB` | `323.7 MB` | `4,353` | 静置前高点 |
| `S20` | `1,151.5 MB` | `166.3 MB` | `4,052` | 前台冷页回收后（较 `S15` 静置态 `-203.9 MB`） |
| `S25` | `1,245.6 MB` | `218.0 MB` | `4,036` | 平稳运行 |
| `S30` | `1,248.7 MB` | `220.2 MB` | `4,044` | `Activities = 1` |
| `BG5s`（退桌面 `5s`） | `1,049.2 MB` | `114.9 MB` | `4,044` | `v3.7.0` 退桌面 `5s` 采样为 `1,012.8 MB`（`base.vdex = 77.6 MB`） |

### 近期版本对照

| 版本（`versionCode`） | 冷启 PSS / Native | 多轮测试 PSS / Views | 退后台 `5s` PSS / `base.vdex` | 关键变化 |
| :--- | :--- | :--- | :--- | :--- |
| `v3.5.1`（`20`） | `1,188.0 / 162.7 MB` | 8 轮详情：`1,374.7 MB / 4,922` | `970.6 MB / 172.9 -> 114.7 MB` | `bmf_hydra=0.0`、`life_im=0.0`、`quickjs` 稳态 `3.4 MB` |
| `v3.6.0`（`21`） | `1,233.6 / 198.7 MB` | 8 轮详情：`1,610.4 MB / 7,156` | `1,008.5 MB / 164.5 -> 28.6 MB` | 放宽前台 `NitaCacheClear` 路径 |
| `v3.7.0`（`22`） | `S0`: `1,413.3 / 301.8 MB` | 30 滑峰值：`1,514.3 MB` | `1,012.8 MB / 77.6 MB` | 新增前台假退后台瘦身（`90s` 冷却），移除自动 `System.gc()` |
| `v3.7.1`（`23`） | `S0`: `1,171.1 / 173.4 MB` | 30 滑范围：`1,151.5 ~ 1,361.3 MB` | `1,049.2 MB / 114.9 MB` | `28s` 首轮 + `40s` 冷却 + 后台线程直发绕过 `IdleHandler` 饥饿 |

### 说明与局限

- 实际占用受设备物理内存、系统版本、浏览内容（图文/直播/商城）及是否叠加其他 Xposed 模块影响。
- 若同时加载存在静态强引用泄漏的第三方模块，离屏 View 与总占用会显著升高。
- 仅在抖音 `41.5.0 (410501)` 上完成真机验证，不保证兼容其他版本；上述测试均未出现 `SIGSEGV`、`ANR` 或 `FATAL EXCEPTION`。

## 目录结构

```text
.
├── app/
│   └── src/main/
│       ├── java/com/dyclean/searchmid/   # 核心 Hook、内存护卫、UI 与跨进程桥接
│       ├── java/com/douplus/lite/        # 评论区媒体与实况保存
│       ├── jniLibs/arm64-v8a/            # 预编译 libdymemtrim.so
│       └── res/
├── native/
│   └── dymemtrim.c                       # ARM64 纯净冷页回收库源码
├── build.gradle.kts
└── settings.gradle.kts
```

## 构建方式

配置好 Android SDK 与本地签名文件后执行：

```bash
gradle :app:assembleFastRelease --console=plain
```

如需重新编译 `libdymemtrim.so`，可使用 Android NDK 面向 `arm64-v8a`（`-march=armv8.1-a`）编译 `native/dymemtrim.c` 为共享库并放置于 `app/src/main/jniLibs/arm64-v8a/libdymemtrim.so`。

## 免责声明

本项目仅供学习交流与个人设备调试使用，不包含任何目标应用安装包或签名密钥。使用前请自行评估风险并遵守相关法律法规与平台服务协议。
