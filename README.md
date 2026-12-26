# DyMemClean

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Target](https://img.shields.io/badge/Douyin-41.5.0%20(410501)-111111?style=flat-square&logo=tiktok&logoColor=white)](#测试环境与采样说明)
[![Framework](https://img.shields.io/badge/Hook-LSPosed%20%2F%20Xposed-5C6BC0?style=flat-square)](#结构概览)
[![Native](https://img.shields.io/badge/Native-ARM64%20C%2FC%2B%2B17-00599C?style=flat-square&logo=c&logoColor=white)](native/dymemtrim.c)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](#目录结构)
[![R8](https://img.shields.io/badge/R8%20APK-~2.0%20MB-2E7D32?style=flat-square)](#构建与-ci)
[![CI](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml/badge.svg)](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml)

面向抖音 `41.5.0` 的 Android LSPosed / Xposed 模块（原项目名 `DySearchClean`，包名 `com.dyclean.searchmid`），提供搜索中间页精简、评论区媒体保存以及应用层内存与预加载控制。

| 项目 | 说明 |
| :--- | :--- |
| 当前版本 | `v7.0.2`（`versionCode = 47`，CI 开启 R8；本地开发使用无 R8 `fastRelease` 约 `13.3 MiB`） |
| 适配目标 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 原生组件 | `arm64-v8a`（C + C++17 混合编译 `libdymemtrim.so`，约 `31 KB`，仅依赖 `libc.so` / `libdl.so`，零 `libc++_shared.so`） |
| 作用边界 | 仅作用于目标应用用户态进程；不修改系统分区或内核参数，不触碰安全校验库（`libmetasec_ml.so` / `libbdbadger.so`），保留后台音频播放服务（`DBgPlayService`）及第三方模块（`com.example.dyhelper` / `com.yuexin.panel`） |

---

## 结构概览

```mermaid
flowchart LR
    H["抖音 41.5.0 进程 (arm64-v8a)"] --> SG_C
    H --> SG_J
    H --> SG_F

    subgraph SG_C["原生内存回收库 (libdymemtrim.so)"]
        C1["系统调用限制 (ByteHook)\nmallopt / madvise(WILLNEED) / mlock / posix_fadvise(WILLNEED)"]
        C2["匿名只读 DEX 文件映射\n单 fd 头校验后写入 code_cache 并以 MAP_FIXED 替换"]
        C3["分档纯净页回收与缓存归还\nWCDB/HarfBuzz/Purge + 退后台无损标冷"]
        C4["叶子库按需 dlopen 护栏\n仅拦截经 try/catch 与 DT_NEEDED 双重确认的库"]
    end

    subgraph SG_J["Java / ART 内存与进程治理"]
        J1["多进程隔离与子进程治理 (XposedEntry)\n四不原则 + 区分 Service.onCreate 与 JobService.onStartJob"]
        J2["全界面离屏与生命周期清理\n帧预算分片、淡入动画保护、评论区宿主穿透、AudioTrack/XPool 回收"]
        J3["官方 AB 与缓存池收敛\n18+ 项实证开关、AVMDL/MediaCodec/Lynx/线程池/静态泄漏岛兜底"]
    end

    subgraph SG_F["界面精简与辅助功能"]
        F1["SearchMidHookEngine (搜索中间页精简，保留图文全屏)"]
        F2["PerfTurboEngine (遥测/预载/反向扩容拦截与 APSService 过滤)"]
        F3["AiKillerEngine (隐藏部分 AI 入口)"]
        F4["com.douplus.lite (评论区图片、视频与实况保存)"]
    end

    C1 --> R1["减少非必要的预读、扩容与页锁定"]
    C2 --> R2["降低匿名只读 DEX 私有脏页"]
    C3 --> R3["按需释放未修改的只读页与分配器碎片"]
```

---

## 模块说明

| 模块 | 主要文件 | 功能与限制 |
| :--- | :--- | :--- |
| **原生内存回收库** | `native/dymemtrim.c`<br>`native/dymemtrim_cpp.cpp` | ① 通过 `dl_iterate_phdr` + ByteHook 对宿主 `.so` 拦截 `mallopt(M_DECAY_TIME)`（阻断负值与 `>1s` 拉长）、`madvise(MADV_WILLNEED)`、`mlock`/`mlock2` 及 `posix_fadvise(WILLNEED)`；<br>② 仅在 C 层拦截经 `DT_NEEDED` 与 DEX 异常表双重确认带 `catch` 的叶子库（如 `libjarvis-trace.so`、`libbytennllm-jni.so` 等）；<br>③ `nativeRemapAnonDexToFile()` 在单 `fd` 内完成 `fstat` + `pread(0x28)` 与内存头逐字节校验后再执行 `MAP_FIXED` 替换；<br>④ 启用 `WCDBCorePurgeAllDatabase()`、`SkShaper::PurgeHarfBuzzCache()` 与 Bionic `mallopt(M_PURGE_ALL)`，并带 `vdex` 轮转负缓存（`skip_only`）避免重复扫描 IO；C++17 模块零 `libc++_shared.so` 依赖。 |
| **多进程隔离入口** | `XposedEntry.kt` | 非主进程严格执行“四不原则”（不初始化 `HostRuntime`、不发 IPC、不读写 SP/缓存、不加载 `.so`）；精确区分普通 `Service`（拦截 `onCreate` 短路 `stopSelf()`，含修正包名 `AppSelfCleanService` 及 `:bm`/`:push`/`:pushservice`/`:smp` 组件）与真 `JobService`（保留 `onBind()` 握手、`onStartJob()` 直接返回 `false`）。 |
| **内存调度与配额** | `ExtremeMemSlimmer.kt` | 统一调度 `libdymemtrim.so`、`VMRuntime.setTargetHeapUtilization(0.72f)` / `trimHeap()` 与 `128 MB` / `3 GB` 低内存提示；前台回收改为 `triggerForegroundColdPageTrimAsync` 返回 `Boolean` 统一抢锁，消除并发抢占与双重 `M_PURGE_ALL`。 |
| **离屏视图与池清理** | `GenericLifecycleTeardown.kt` | 全界面帧预算分片可逆离屏清理（每片 `<=2.5ms`）；修复 `CountingMemoryCache` 中 `X.1LBg.LJ` 为单张图片最大字节上限（`2MB`/`4MB`）并锁定 `LJIJJ()` 反弹；仅在真正隐藏时允许 Fresco `onDetach()`，移除下游 `alpha <= 0.01f` 误判防止淡入动画首帧闪清。 |
| **页面生命周期与静态泄漏兜底** | `MemoryGuardEngine.kt` | 补齐 `CommentListFragment.onShow()` 对称恢复并在 `onDismiss` 安全穿透宿主 `Activity.supportFragmentManager` 中的 `comment_page` 与 `KeyboardFragment`；新增 `RipsSessionListAdapter` 多实例弱引用集合追踪与后台清理；在退后台非听声态安全释放 BDX `XPool` 与空闲 `AudioTrackPool`（听声态绝不动）；通过 `findLoadedClass` 与 `Lifecycle.currentState == DESTROYED` fail-closed 守卫兜底清理 **4.1–4.16** 静态泄漏岛（含 `MessagesFragment3.E`、`SessionListPreUI2.E`、`FollowRedPointHelper`、`ProfileChangeDialogFragment.l`、`X.1i3p.LIZLLL`、`X.1Wj7`/`X.1Wiy`、`X.0VGP`、`X.1EC9`）。 |
| **官方 AB 与预加载/线程池治理** | `PerfTurboEngine.kt` | 基于抖音 `41.5.0` 全 53 DEX 与核心 `.so` 反汇编实证，对齐单进程 `mode=0` 管理 `ab_repo_cold_boot` 实证省内存/防泄漏开关（含 `NetXCacheCleanEnableOpt=true`、`KevaDisablePreloadAB=1` + `keva_repo_preload_ab=1`、`ViewPagerSyncFrameStateLeakFix=1`、`AlienCardHunter*`、`HighThreadOptExperiment=2`、`AppLogCacheLimitOpt=64`、`ThinMemorySafeViewSkipDetach=1` 等）；封顶 `AVMDLDataLoader`（含 `setConfigureInternal` 与 `7449`/`102` 隐藏键）、`AJMediaCodec` 持久化池 `<=2`、`search_video_pre_render_pool_size <= 2`、`LynxEnv` QuickJS Context 池 `<=2`（不放大显式 `0/1`）及 `ThreadPoolHelper`/`X.1jBe.LIZ`（`tp-io <= 24`）并按需为 `X.1J8U.LIZIZ` 开启 `allowCoreThreadTimeOut(true)`；精准 Hook `DStrategyPreloadVideoHelper.onDestroy()`、`PinchVMLeakFix`、`BDXWebViewPreloadTask.run()` 与 `NitaConfigServiceImpl.LIZIZ()`（保留 `LX/1Im1.LIZ` 冷启保护）；阻断 `libsysoptimizer.so`/`libjato.so` 中反向扩容/推迟 GC 入口并保留 `DBgPlayService`。 |
| **界面精简与评论保存** | `SearchMidHookEngine.kt`<br>`AiKillerEngine.kt`<br>`com.douplus.lite/*` | 过滤搜索中间页「猜你想搜」与底部推荐信息流，保留搜索历史与图文全屏浏览；隐藏部分 AI 入口；支持保存评论区图片、视频及实况照片（Motion Photo）。 |
| **离线回归单测** | `tools/test_*.py` | 5 套离线单测覆盖预算状态机、ARM64 原生库 ELF 与实调、离屏清理边界、回收状态守卫，以及 Round 1–7 全部反汇编实证逻辑与边界行为模型。 |
| **配置界面** | `ui/*` / `hostui/*` | Jetpack Compose 独立配置页与宿主内嵌设置入口，本轮加固未做任何 UI、布局、动画或按钮变更。 |

---

## `v7.0.2` 离线逆向加固要点（2026-12-26）

基于 `craft-anything` 对抖音 `41.5.0` 本地 `base.apk`（53 个 DEX、248 个 `.so`、`AndroidManifest.xml`）完成 7 轮离线逆向审计与修复，关键闭环包括：

- **修复致命隐患**：纠正 `X.1LBg.LJ` 字节上限误当条目数的问题；修正 `AppSelfCleanService` 包名与 `JobService`/`Service` 生命周期契约；拔除会饿死全局 `tp-io` 的 `io_pool_size_repo=2`；纠正 `keva_repo_preload_ab=1` 配合 `KevaDisablePreloadAB=1`；对齐 `signal_stack_madvise_opt` 单进程 `mode=0`。
- **实证回退不安全/无效项**：回退 `LynxEnv.nativeCleanExternalCache()`（仅清配置/URL map）、`FrescoReleaseReferenceAB`（`LX/1LBX`/`LX/1LBW` 锁错对象且多开线程）、`PreloadMessageRecycleExp`（`LX/1ZNI` 跨线程 `LinkedHashMap` TOCTOU），并排除 `ProcessThreadTrimOptAB`、`MainActivityRepoPreloadOptV3`、`AlogNativeCacheOptExperiment`、`CacheRepositoryOptExp` 等反向/增负键。
- **验证状态说明**：上述 7 轮加固已完成 **5 套离线单测全部 PASS**（`test_budget.py` PASS、`test_native_so.py` 5/5、`test_process_governance.py` 18/18、`test_teardown.py` 10/10、`test_trim_guards.py` 8/8）与本地无 R8 `assembleFastRelease` 编译及内嵌 `.so` SHA-256 一致性校验；**本批次尚未在真机覆盖安装回归**，实际长驻 PSS、弱网起播与退后台听声表现待后续真机验收。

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
│   ├── dymemtrim.c                       # ARM64 原生内存回收库（C 部分）
│   └── dymemtrim_cpp.cpp                 # ARM64 原生内存回收库（C++17 零外部依赖部分）
├── tools/
│   └── test_*.py                         # 5 套离线回归单测与边界行为模型
├── changelog.txt                         # 版本变更记录
├── build.gradle.kts
├── gradle.properties
└── settings.gradle.kts
```

---

## 构建与 CI

### GitHub Actions

仓库包含 [.github/workflows/build-release.yml](.github/workflows/build-release.yml)，在推送 `main`、提交 PR、手动触发或推送 `v*` Tag 时运行：

- **构建缓存**：通过 `gradle/actions/setup-gradle@v4` 与 `actions/cache@v4` 缓存 Gradle 依赖、Android 构建缓存、Kotlin 增量缓存及按 `native/dymemtrim.c` 与 `native/dymemtrim_cpp.cpp` 哈希索引的 `libdymemtrim.so`，降低重复构建耗时。
- **编译与打包**：自动使用 Android NDK 编译 `arm64-v8a` 版 `libdymemtrim.so`（C + C++17，校验 `NEEDED` 依赖与 `Java_` 导出符号），随后使用 Gradle `9.9.3` 与 JDK 21 执行 `:app:assembleRelease`（开启 R8 混淆与资源裁剪），输出 APK 与 `.sha256` 文件；推送 `v*` Tag 时自动创建 Release。
- **签名配置**：在仓库 Secrets 中配置 `KEYSTORE_BASE64` 可启用自定义签名；未配置时自动生成临时测试签名。

### 本地构建

正式发布建议使用 CI 的 `assembleRelease`（开启 R8，体积约 `2.0 MB`）；本地调试或受限内存环境可使用跳过 R8 的 `assembleFastRelease`：

```bash
# 可选：使用 NDK / clang + clang++ 编译 C + C++17 原生库（零 libc++_shared.so 依赖）
mkdir -p build/native app/src/main/jniLibs/arm64-v8a
clang -O2 -fPIC -Wall -Wextra -Werror -march=armv8.1-a -fvisibility=hidden \
  -c native/dymemtrim.c -o build/native/dymemtrim.o
clang++ -std=c++17 -O2 -fPIC -Wall -Wextra -Werror -march=armv8.1-a \
  -fvisibility=hidden -fno-exceptions -fno-rtti -fno-threadsafe-statics \
  -c native/dymemtrim_cpp.cpp -o build/native/dymemtrim_cpp.o
clang++ -shared -Wl,--no-undefined -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-s \
  -o app/src/main/jniLibs/arm64-v8a/libdymemtrim.so \
  build/native/dymemtrim.o build/native/dymemtrim_cpp.o -ldl

# 运行 5 套离线单测
python3 tools/test_budget.py && python3 tools/test_native_so.py && \
  python3 tools/test_process_governance.py && python3 tools/test_teardown.py && \
  python3 tools/test_trim_guards.py

# 本地构建（无 R8）：
gradle :app:assembleFastRelease --no-daemon

# 正式构建（开启 R8）：
gradle :app:assembleRelease --build-cache --parallel --console=plain
```

构建产物位于 `app/build/outputs/apk/release/app-release.apk`（R8）或 `app/build/outputs/apk/fastRelease/app-fastRelease.apk`（无 R8）。

---

## 免责声明

本项目仅供学习交流与个人设备调试使用，不包含目标应用安装包或商业签名密钥。使用前请自行评估风险，并遵守相关法律法规及平台服务协议。
