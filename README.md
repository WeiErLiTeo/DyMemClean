# DyMemClean

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Target](https://img.shields.io/badge/Douyin-41.5.0%20(410501)-111111?style=flat-square&logo=tiktok&logoColor=white)](#测试环境与采样说明)
[![Framework](https://img.shields.io/badge/Hook-LSPosed%20%2F%20Xposed-5C6BC0?style=flat-square)](#结构概览)
[![Native](https://img.shields.io/badge/Native-ARM64%20C-00599C?style=flat-square&logo=c&logoColor=white)](native/dymemtrim.c)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](#目录结构)
[![R8](https://img.shields.io/badge/R8%20APK-~2.0%20MB-2E7D32?style=flat-square)](#构建与-ci)
[![CI](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml/badge.svg)](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml)

面向抖音 `41.5.0` 的 Android LSPosed / Xposed 模块（原项目名 `DySearchClean`，包名 `com.dyclean.searchmid`），提供搜索中间页精简、评论区媒体保存以及应用层内存与预加载控制。

| 项目 | 说明 |
| :--- | :--- |
| 当前版本 | `v6.2.0`（`versionCode = 33`，开启 R8 后安装包约 `2.0 MB`） |
| 适配目标 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 原生组件 | `arm64-v8a`（`libdymemtrim.so`，约 `21 KB`，仅依赖 `libc.so` / `libdl.so`） |
| 作用边界 | 仅作用于目标应用用户态进程；不修改系统分区或内核参数，不触碰安全校验库（`libmetasec_ml.so` / `libbdbadger.so`），保留后台音频播放服务（`DBgPlayService`） |

---

## 结构概览

```mermaid
flowchart LR
    H["抖音 41.5.0 进程 (arm64-v8a)"] --> SG_C
    H --> SG_J
    H --> SG_F

    subgraph SG_C["原生内存回收库 (libdymemtrim.so)"]
        C1["系统调用限制 (ByteHook)\nmallopt / madvise(WILLNEED) / mlock / posix_fadvise(WILLNEED)"]
        C2["匿名只读 DEX 文件映射\n去重写入 code_cache 后以 MAP_FIXED 替换"]
        C3["分档纯净页回收\n前台定时零脏页回收 / 退后台整段零脏页回收"]
        C4["分配器参数调整\nM_DECAY_TIME=0 与 M_PURGE_ALL(-104)"]
    end

    subgraph SG_J["Java / ART 内存管理"]
        J1["页面销毁与返回主页清理\nFragment 视图释放与视频预载取消"]
        J2["静态缓存清理\n扫描已加载类并移除已销毁页面引用"]
        J3["配额与定时调度\n低内存标识、前台冷却阈值与退后台延迟回收"]
    end

    subgraph SG_F["界面精简与辅助功能"]
        F1["SearchMidHookEngine (搜索中间页精简，保留图文全屏)"]
        F2["PerfTurboEngine (限制部分遥测、预载及 APSService 绑定)"]
        F3["AiKillerEngine (隐藏部分 AI 入口)"]
        F4["com.douplus.lite (评论区图片、视频与实况保存)"]
    end

    C1 --> R1["减少非必要的预读与页锁定"]
    C2 --> R2["降低匿名只读 DEX 私有脏页"]
    C3 --> R3["按需释放未修改的只读代码页"]
```

---

## 模块说明

| 模块 | 主要文件 | 功能与限制 |
| :--- | :--- | :--- |
| **原生内存回收库** | `native/dymemtrim.c` | ① 通过 `dl_iterate_phdr` 定位宿主已加载的 `libbytehook.so`，对宿主 `.so`（如 `libjato.so`、`libsysoptimizer.so`、`libkeva.so`、`libeffect.so`）拦截 `mallopt(M_DECAY_TIME > 0)`、`madvise(MADV_WILLNEED)`、`mlock`/`mlock2` 及 `posix_fadvise(POSIX_FADV_WILLNEED)`；<br>② 尝试拦截少量非核心 `.so` 的延迟 `dlopen`；<br>③ 校验 `r--p` 匿名 DEX 后写入 `code_cache/dyclean_dexback/` 并以 `MAP_PRIVATE \| MAP_FIXED` 转为可回收的文件映射；<br>④ 仅针对 `Private_Dirty == 0` 的代码/资源页或经 `pagemap` / `mincore + pread/memcmp` 校验一致的页面执行 `MADV_DONTNEED`，跳过已修改脏页。 |
| **内存调度与配额** | `ExtremeMemSlimmer.kt` | 统一调用 `libdymemtrim.so`、`VMRuntime.setTargetHeapUtilization(0.85f)` / `trimHeap()`；向宿主返回较低的内存配额提示（`128 MB` / `3 GB` / `isLowRamDevice = true`）；前台每 `10s` 执行一次轻量零脏页回收，退后台收缩后 `+1.8s` 补充一次分配器归还。 |
| **页面生命周期清理** | `MemoryGuardEngine.kt` | 在搜索、详情、图文、个人页等二级页面销毁及返回主页时清理视图与缓存池；在 `Fragment.onDestroyView` 释放离屏视图引用；通过 `findLoadedClass` 仅扫描已加载的静态缓存类并移除已销毁的 `Activity` / 离屏 `View` 引用；前台按 `980 MB / 18s` 冷却异步执行轻度收缩，不主动调用 `System.gc()`。 |
| **预加载与服务控制** | `PerfTurboEngine.kt` | 跳过部分广告预载、Pitaya、GPU 超分/锐化及日志遥测任务；在 `ContextImpl.bindService*` 过滤 `APSService` 绑定；保留拍摄、支付、客服与 `DBgPlayService`（退后台继续播放音频）。 |
| **界面精简** | `SearchMidHookEngine.kt`<br>`AiKillerEngine.kt` | 过滤搜索中间页「猜你想搜」与底部推荐信息流，保留搜索历史与图文全屏浏览；隐藏部分评论区与搜索页 AI 入口。 |
| **评论区媒体保存** | `com.douplus.lite/*` | 支持保存评论区图片、视频及实况照片（Motion Photo）。 |
| **配置界面** | `ui/*` / `hostui/*` | Jetpack Compose 独立配置页与宿主内嵌设置入口，默认关闭详细日志（`verboseLogEnabled = false`）。 |

---

## 测试环境与采样说明

以下数据均在同一台测试设备与同一套自动化脚本下采集。测试期间同时开启了两款第三方抖音模块，因此绝对数值高于纯净环境，仅作版本间横向参考。

| 环境项 | 配置 |
| :--- | :--- |
| 测试设备 | OPPO `PGBM10`（`aarch64` / ARMv8.1-A） |
| 物理内存 | `11.2 GB` RAM（系统默认 `zram0` 与 NANDSwap，未调整系统或内核参数） |
| 系统与内核 | Android 14（API 34），Linux Kernel `4.19.191+` |
| 目标版本 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 测试流程 | 冷启 `35s` → 连续 6 轮不同关键词页面跳转（搜索 → 详情 → 返回主页）→ 主页连续滑动 15 条视频 → 退桌面静置 `5s`，通过 `dumpsys meminfo` 与 `/proc/<pid>/smaps` 记录 |

### 版本横向采样参考（`v3.7.1` – `v6.2.0`）

```mermaid
xychart-beta
    title "各版本采样 TOTAL PSS 参考对比 (MB)"
    x-axis ["v3.7.1", "v4.2.0", "v5.1.0", "v5.2.0", "v6.0.1", "v6.2.0"]
    y-axis "TOTAL PSS (MB)" 700 --> 1600
    line "连续滑动后" [1361, 1328, 1496, 1412, 1163, 1215]
    line "退桌面5s" [1049, 1003, 965, 943, 897, 971]
```

*(注：`v3.7.1` 与 `v4.2.0` 使用早期 30 滑或 3 轮搜索脚本；`v5.1.0` 起统一改为 6 轮多页跳转 + 15 滑 + 退桌面 `5s` 脚本。由于每次推荐流加载的内容、图文与页面数量存在随机波动，单次采样存在一定浮动。)*

| 版本（`versionCode`） | 安装包体积 | 多轮跳转回主页 (`R1~R6`) | 连续滑动后 (`TOTAL PSS`) | 退桌面 `5s` (`TOTAL PSS`) | 主要改动 |
| :--- | :---: | :--- | ---: | ---: | :--- |
| `v3.7.1`（`23`） | `14 MB` | —（30 滑 `1,152~1,361 MB`） | `1,361.3 MB` | `1,049.2 MB` | 引入前台异步冷页回收，移除自动 `System.gc()` |
| `v4.2.0`（`27`） | `14 MB` | 3 轮搜回主页 `1,145.5 MB` | `1,328.1 MB` | `1,002.8 MB` | 加入 ByteHook `mallopt` 限制与返回主页清理 |
| `v5.0.0`（`28`） | `2.0 MB` | 2 轮搜回主页 `914.1~920.6 MB` | `1,227.5 MB` | `873.7 MB` | 切换 R8 打包减少模块自身 DEX 占用；加入匿名 DEX 文件映射与 `APSService` 过滤 |
| `v5.1.0`（`29`） | `2.0 MB` | `879.3 ~ 1,219.4 MB` | `1,496.0 MB` | `964.8 MB` | 扩展静态缓存清理名单与通用 `Fragment.onDestroyView` 释放 |
| `v5.2.0`（`30`） | `2.0 MB` | `809.4 ~ 1,193.3 MB` | `1,411.7 MB` | `942.7 MB` | 增加单例实例 1 层死引用清理与退后台 `+1.8s` 延迟归还 |
| `v6.0.1`（`32`） | `2.0 MB` | `946.3 ~ 1,004.5 MB` | `1,162.6 MB` | `897.2 MB` | 加入前台 `10s` 零脏页轻量回收、跨包零脏页及只读字体回收 |
| `v6.2.0`（`33`） | `2.0 MB` | `R5 1,007.8 MB`（`vdex 46.1`） | `1,186.3 MB` | `971.1 MB` | 补充 `madvise(WILLNEED)`、`mlock` 与 `posix_fadvise(WILLNEED)` 的 C 层拦截（该次测试随机叠入 27 个 Activity） |

### 已知局限与说明

- **结果受环境影响较大**：实际内存表现取决于机型 RAM、系统回收策略、抖音服务端下发实验、浏览内容类型（如直播/商城/图文）以及是否同时启用其他 Xposed 模块。
- **用户态优化上限**：在同时启用多款插件且保持主进程后台音频播放的情况下，退桌面后剩余的 `~900–1,000 MB` 主要由活跃 `Native Heap`、`Dalvik Heap`、热代码、ART 元数据与图形缓冲构成，难以仅靠用户态 Hook 继续大幅压低。
- **兼容性边界**：仅在抖音 `41.5.0 (410501)` 上完成测试，其他版本可能因混淆类名变化而部分失效；上述测试过程未观测到 `SIGSEGV`、`ANR` 或进程崩溃。

---

## 目录结构

```text
.
├── .github/
│   └── workflows/
│       └── build-release.yml             # GitHub Actions CI（NDK 编译 + R8 打包 + 缓存）
├── app/
│   ├── build.gradle.kts                  # AGP / Kotlin / Compose / R8 构建配置
│   ├── proguard-rules.pro                # Xposed / JNI / Hook 保留规则
│   └── src/main/
│       ├── java/com/dyclean/searchmid/   # Hook、内存管理、UI 与配置桥接
│       ├── java/com/douplus/lite/        # 评论区媒体保存
│       ├── jniLibs/arm64-v8a/            # 预编译 libdymemtrim.so
│       └── res/
├── native/
│   └── dymemtrim.c                       # ARM64 原生内存回收库源码
├── build.gradle.kts
├── gradle.properties
└── settings.gradle.kts
```

---

## 构建与 CI

### GitHub Actions

仓库包含 [.github/workflows/build-release.yml](.github/workflows/build-release.yml)，在推送 `main`、提交 PR、手动触发或推送 `v*` Tag 时运行：

- **构建缓存**：通过 `gradle/actions/setup-gradle@v4` 与 `actions/cache@v4` 缓存 Gradle 依赖、Android 构建缓存、Kotlin 增量缓存及按 `native/dymemtrim.c` 哈希索引的 `libdymemtrim.so`，降低重复构建耗时。
- **编译与打包**：自动使用 Android NDK 编译 `arm64-v8a` 版 `libdymemtrim.so`，随后使用 Gradle `9.9.3` 与 JDK 21 执行 `:app:assembleRelease`（开启 R8 混淆与资源裁剪），输出 APK 与 `.sha256` 文件；推送 `v*` Tag 时自动创建 Release。
- **签名配置**：在仓库 Secrets 中配置 `KEYSTORE_BASE64` 可启用自定义签名；未配置时自动生成临时测试签名。

### 本地构建

建议使用 `assembleRelease`（开启 R8，体积约 `2.0 MB`），避免使用未裁剪的 `fastRelease`（会将较多未使用的界面资源与 DEX 映射进宿主内存）：

```bash
# 可选：使用 NDK / clang 编译原生库
clang -shared -fPIC -O3 -Wall -Wextra -Werror -march=armv8.1-a \
  -fvisibility=hidden -Wl,-s \
  -o app/src/main/jniLibs/arm64-v8a/libdymemtrim.so \
  native/dymemtrim.c -ldl

# 构建 R8 Release 安装包
gradle :app:assembleRelease --build-cache --parallel --console=plain
```

构建产物位于 `app/build/outputs/apk/release/app-release.apk`。

---

## 免责声明

本项目仅供学习交流与个人设备调试使用，不包含目标应用安装包或商业签名密钥。使用前请自行评估风险，并遵守相关法律法规及平台服务协议。

---

## 许可证

本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE) 协议发布。
