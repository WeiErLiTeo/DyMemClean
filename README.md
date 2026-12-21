# DyMemClean

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Target](https://img.shields.io/badge/Douyin-41.5.0%20(410501)-111111?style=flat-square&logo=tiktok&logoColor=white)](#测试环境与验证基准)
[![Framework](https://img.shields.io/badge/Hook-LSPosed%20%2F%20Xposed-5C6BC0?style=flat-square)](#核心架构与模块)
[![Native](https://img.shields.io/badge/Native-ARM64%20Pure%20C%20(LSE)-00599C?style=flat-square&logo=c&logoColor=white)](native/dymemtrim.c)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](#目录结构)
[![R8](https://img.shields.io/badge/R8%20APK-~2.0%20MB-2E7D32?style=flat-square)](#构建与-ci-工作流)
[![CI](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml/badge.svg)](https://github.com/WeiErLiTeo/DyMemClean/actions/workflows/build-release.yml)

面向抖音 `41.5.0` 的 Android LSPosed / Xposed 模块（原名 `DySearchClean`，包名 `com.dyclean.searchmid`），集 **ARM64 纯 C 底层内存治理**、**搜索中间页净化**、**预载与遥测收敛** 与 **评论区无水印/实况媒体保存** 于一体。

| 属性 | 说明 |
| :--- | :--- |
| 当前版本 | `v6.2.0`（`versionCode = 33`，R8 裁剪安装包 `~2.0 MB`） |
| 目标宿主 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 原生内核 | `arm64-v8a`（`libdymemtrim.so` `21 KB`，`-O3 -march=armv8.1-a`，仅依赖 `libc.so` / `libdl.so`） |
| 安全边界 | 仅作用于目标应用用户态进程；不改系统分区、不写内核参数、不触碰风控库（`libmetasec_ml.so` / `libbdbadger.so`），保留后台听音服务（`DBgPlayService`） |

---

## 核心架构与回收链路

```mermaid
flowchart LR
    H["抖音 41.5.0 进程 (arm64-v8a)"] --> SG_C
    H --> SG_J
    H --> SG_F

    subgraph SG_C["ARM64 纯 C 底层引擎 (libdymemtrim.so v6.2)"]
        C1["4 项 Syscall ByteHook 守卫\nmallopt / madvise(WILLNEED) / mlock / posix_fadvise(WILLNEED)"]
        C2["匿名 DEX 磁盘替身\nAdler32+SHA1 去重 + MAP_FIXED 转文件映射"]
        C3["4 档纯净冷页回收\nmode=3 前台 10s 零 IO 微收割 / mode=2 退后台全包零脏页"]
        C4["Scudo 分配器调优\nM_DECAY_TIME=0 + M_PURGE_ALL(-104)"]
    end

    subgraph SG_J["Java / ART 内存护卫 (MemoryGuard + ExtremeMemSlimmer)"]
        J1["页面销毁碎树 + 返回主页专项清场\n通用 Fragment.onDestroyView / 取消视频预载"]
        J2["第三方静态缓存止血\n188 类 + 单例 1 层穿透清理死 Activity/View"]
        J3["配额与尾波归还\n3GB/128MB 低内存档 + 退后台 +1.8s 延迟尾波 Purge"]
    end

    subgraph SG_F["业务净化与工具"]
        F1["SearchMidHookEngine (搜索中间页净化 / 保留图文全屏)"]
        F2["PerfTurboEngine (禁遥测 / 禁 GPU 锐化 / 拒绑 APSService / 保后台听音)"]
        F3["AiKillerEngine (隐藏多余 AI 入口)"]
        F4["com.douplus.lite (评论区无水印与实况照片保存)"]
    end

    C1 --> OUT["阻断 libjato / libsysoptimizer 预读与锁页"]
    C2 --> OUT2["匿名 DEX 脏页 118.5 MB -> ~4-6 MB"]
    C3 --> OUT3["单次纯净冷页回收最高 709 MB (零脏页避让)"]
```

---

## 核心模块清单

| 模块 | 关键文件 | 核心能力与边界 |
| :--- | :--- | :--- |
| **ARM64 原生 C 引擎** | `native/dymemtrim.c` | ① 通过 `dl_iterate_phdr` 突破 Android Linker Namespace 复用 `libbytehook.so`，对宿主 `.so`（实锤 `libjato.so`、`libsysoptimizer.so`、`libkeva.so`、`libeffect.so`）安装 `mallopt(M_DECAY_TIME>0 -> 0)`、`madvise(MADV_WILLNEED -> 0)`、`mlock`/`mlock2` 与 `posix_fadvise(POSIX_FADV_WILLNEED -> 0)` 四大守卫；<br>② C 层 `dlopen`/`android_dlopen_ext` 拦截非核心重库；<br>③ 5 重校验将 `r--p` 匿名 DEX 脏页物理去重落盘至 `code_cache/dyclean_dexback/` 并以 `MAP_PRIVATE \| MAP_FIXED` 原子替换；<br>④ 4 档零脏页冷页回收（`mode=3` 前台 10s 极速零 IO 微收割耗时 `< 2 ms`；`mode=1/2` 支持 `pagemap` 与 `mincore + pread/memcmp` 兜底，含跨包 WebView/插件零脏页段与系统只读字体）。 |
| **极限内存收敛** | `ExtremeMemSlimmer.kt` | 统一调度 `libdymemtrim.so`、`VMRuntime.setTargetHeapUtilization(0.85f)` / `trimHeap()`、低内存配额（`128 MB` / `3 GB` / `isLowRamDevice=true`）、前台 10s 零 IO 微收割与退后台 `+1.8s` 延迟尾波归还。 |
| **内存护卫与止血** | `MemoryGuardEngine.kt` | 二级页（搜索/详情/图文/个人页）销毁与返回主页专项清场；通用 `Fragment.onDestroyView` 碎树；扫描并清理 188 个第三方静态容器类及单例内部 1 层死 `Activity/View/Map/Collection`；前台 `980 MB / 18s` 冷却异步触发轻度收缩（不伪造 `onStop`，不触发自动 `System.gc()`）。 |
| **预载与服务治理** | `PerfTurboEngine.kt` | 阻断开屏/信息流广告预载、Pitaya 端智能、GPU 超分/锐化与多余遥测任务；在 `ContextImpl.bindService*` 源头拒绑 `APSService`（0 残留）；保留用户主动拍摄、支付、客服及 `DBgPlayService`（退后台继续听声音）。 |
| **搜索净化与 AI 隐藏** | `SearchMidHookEngine.kt`<br>`AiKillerEngine.kt` | 清理搜索中间页「猜你想搜」与底部推荐瀑布流，保留搜索历史与搜索图文全屏浏览；隐藏评论区及搜索页冗余 AI 入口。 |
| **评论区媒体保存** | `com.douplus.lite/*` | 支持评论区无水印原图、视频及实况照片（Motion Photo）合成保存。 |
| **配置端与诊断** | `ui/*` / `hostui/*` | Jetpack Compose 独立配置端与宿主内嵌设置页，支持分项开关与本地日志；默认关闭详细日志（`verboseLogEnabled = false`）。 |

---

## 测试环境与验证基准

以下所有实测数据均在同一台真机与同一套自动化脚本下采样，**测试期间同时保持两款第三方抖音插件开启**（高负载真实工况）：

| 测试环境项 | 实测配置 |
| :--- | :--- |
| 设备型号 | OPPO `PGBM10`（`aarch64` / ARMv8.1-A+ LSE） |
| 物理内存 | `11.2 GB` RAM（系统自带 `zram0` + NANDSwap，模块未修改任何系统分区或内核参数） |
| 系统与内核 | Android 14（API 34），Linux Kernel `4.19.191+` |
| 宿主版本 | 抖音 `41.5.0`（`versionCode = 410501`，ART `speed-profile`） |
| 压测工况 | 冷启 `35s` → 连续 **6 轮不同关键词多页连跳**（搜索 → 详情 → 返回主页）→ 主页连刷 **15 条视频** → 退桌面静置 **5 秒**（`dumpsys meminfo` + `/proc/<pid>/smaps` 双采样） |

### 多版本实测演进（`v3.5.1` → `v6.2.0`）

```mermaid
xychart-beta
    title "多轮重度压测后退桌面 5s 与热刷阶段 TOTAL PSS 演进 (MB)"
    x-axis ["v3.7.1", "v4.2.0", "v5.1.0", "v5.2.0", "v6.0.1", "v6.2.0"]
    y-axis "TOTAL PSS (MB)" 700 --> 1600
    line "热刷后" [1361, 1328, 1496, 1412, 1163, 1215]
    line "退桌面5s" [1049, 1003, 965, 943, 897, 971]
```

*(注：`v3.7.1` / `v4.2.0` 为 30 滑或 3 轮搜压测；`v5.1.0` 起升级为更苛刻的「6 轮多页连跳 + 15 滑 + 退桌面 5s」同口径脚本；`v6.2.0` 该次采样中推荐流叠入 27 个 Activity 仍于 15 滑后收口至 `1,186 MB`、`BG5s` `971 MB`。)*

| 版本（`versionCode`） | 构建体积 | 6 轮重度连跳回主页 (`R1~R6`) | 15 滑热刷后 (`TOTAL PSS`) | 退桌面 `5s` (`TOTAL PSS`) | 关键里程碑与实测指标 |
| :--- | :---: | :--- | ---: | ---: | :--- |
| `v3.7.1`（`23`） | `14 MB` | —（30 滑 `1,152~1,361 MB`） | `1,361.3 MB` | `1,049.2 MB` | 首版前台假退后台 + 后台线程直发 |
| `v4.2.0`（`27`） | `14 MB` | 3 轮搜返回 `1,145.5 MB` | `1,328.1 MB` | `1,002.8 MB` | `libdymemtrim v4.2` + ByteHook `mallopt` + 返回主页专项清场 |
| `v5.0.0`（`28`） | **`2.0 MB`** | 2 轮搜返回 `914.1~920.6 MB` | `1,227.5 MB` | **`873.7 MB`** | R8 裁剪消除 `46.4 MB` 脏页 + `MAP_FIXED` 匿名 DEX 去重（`-108.2 MB`）+ 源头拒绑 `APSService` |
| `v5.1.0`（`29`） | `2.0 MB` | `879.3 ~ 1,219.4 MB` | `1,496.0 MB` | `964.8 MB` | 144 类止血 + 通用 `Fragment.onDestroyView` 碎树；冷启首破 `800 MB`（`793.9 MB`） |
| `v5.2.0`（`30`） | `2.0 MB` | `809.4 ~ 1,193.3 MB` | `1,411.7 MB` | `942.7 MB` | 188 类 + 单例 1 层穿透 + 退后台 `+1.8s` 尾波归还 |
| `v6.0.1`（`32`） | `2.0 MB` | **`946.3 ~ 1,004.5 MB`** | **`1,162.6 MB`** | **`897.2 MB`** | `mode=3` 前台 10s 零 IO 微收割 + 跨包零脏页 `r-xp` + 只读字体；**重度 6 轮压测退桌面首破 `900 MB`**，单次回收 **`709 MB`** |
| **`v6.2.0`（`33`）** | **`2.0 MB`** | `R5 1,007.8 MB`（`vdex 46.1`） | **`1,186.3 MB`** | **`971.1 MB`** | 补齐 4 项 POSIX 内存系统调用 C 层 ByteHook 守卫（`madvise(WILLNEED)`/`mlock`/`posix_fadvise(WILLNEED)`/`mallopt`），单次回收 **`703 MB`**，`ZERO_CRASH` |

### 实测稳定性与客观边界

- **稳定性**：`v5.0.0` ~ `v6.2.0` 全版本压测均达成 `ZERO_CRASH`（无 `SIGSEGV` / `ANR` / `FATAL EXCEPTION`），第三方插件零致命报错，无 `.hprof` 残留。
- **物理边界说明**：在同时开启两款第三方插件且不改内核的前提下，退后台后剩余 `~897–971 MB` 主要由活跃 `Native Heap`（`~253–300 MB`）、`Dalvik Heap`（`~207–214 MB`）、热代码/WebView（`~172 MB`）、ART 元数据（`LinearAlloc` + `base.art` + 栈 `~130 MB`）与 `Graphics`（`~57–80 MB`）构成，属用户态合理物理底盘。
- **版本适配**：当前仅在抖音 `41.5.0 (410501)` 上完成完整真机验证，跨版本不保证混淆类命中。

---

## 目录结构

```text
.
├── .github/
│   └── workflows/
│       └── build-release.yml             # GitHub Actions 自动编译（NDK + R8 + 多级缓存）
├── app/
│   ├── build.gradle.kts                  # AGP / Kotlin / Compose / R8 配置
│   ├── proguard-rules.pro                # Xposed / JNI / Hook 入口 Keep 规则
│   └── src/main/
│       ├── java/com/dyclean/searchmid/   # 核心 Hook、内存护卫、UI 与跨进程桥接
│       ├── java/com/douplus/lite/        # 评论区媒体与实况照片保存
│       ├── jniLibs/arm64-v8a/            # 预编译 libdymemtrim.so (21 KB)
│       └── res/
├── native/
│   └── dymemtrim.c                       # ARM64 纯 C 内存引擎源码（v6.2）
├── build.gradle.kts
├── gradle.properties
└── settings.gradle.kts
```

---

## 构建与 CI 工作流

### GitHub Actions 自动构建

仓库已内置 [.github/workflows/build-release.yml](.github/workflows/build-release.yml)，触发条件包含 `main` 分支推送、PR、手动触发与 `v*` Tag：

- **多级缓存加速**：同时缓存 `~/.gradle/caches`、`~/.gradle/wrapper`、`~/.android/build-cache`、`.gradle`、`app/build/kotlin` 以及按 `native/dymemtrim.c` 哈希索引的 `libdymemtrim.so`，显著缩短重复编译耗时；
- **原生与 R8 全链路构建**：自动调用 Android NDK `aarch64-linux-android26-clang`（`-O3 -Wall -Wextra -Werror -march=armv8.1-a`）编译 `libdymemtrim.so`，随后执行 `gradle :app:assembleRelease` 开启 R8 混淆与资源裁剪，产出 `~2.0 MB` 安装包及 `.sha256` 校验文件；
- **自定义签名（可选）**：在仓库 Secrets 中配置 `KEYSTORE_BASE64` 即可使用自有签名密钥；未配置时自动生成兼容测试签名。

### 本地构建

务必使用 **`assembleRelease`**（开启 R8，产物约 `2.0 MB`），避免使用未裁剪的 `fastRelease`（会导致约 `46 MB` 无用 Compose 图标匿名 DEX 映射进入宿主内存）：

```bash
# 1. 可选：重新编译 ARM64 原生 C 引擎
clang -shared -fPIC -O3 -Wall -Wextra -Werror -march=armv8.1-a \
  -fvisibility=hidden -Wl,-s \
  -o app/src/main/jniLibs/arm64-v8a/libdymemtrim.so \
  native/dymemtrim.c -ldl

# 2. 构建 R8 正式包
gradle :app:assembleRelease --build-cache --parallel --console=plain
```

产物输出路径：`app/build/outputs/apk/release/app-release.apk`。

---

## 免责声明

本项目仅供技术研究、性能分析与个人设备调试使用，不包含任何目标应用安装包或商业签名密钥。请遵守相关法律法规与平台服务协议，使用风险由使用者自行承担。
