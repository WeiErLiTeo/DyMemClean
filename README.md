# DySearchClean

面向抖音 `41.5.0`（`versionCode = 410501`）的 Android LSPosed / Xposed 模块（当前版本 `v3.7.1`，`versionCode = 23`），主要覆盖搜索中间页净化、评论区媒体保存以及长时使用中的内存与后台预载治理。

## 主要功能

1. **搜索净化与图文体验保持**（`SearchMidHookEngine`）
   - 过滤搜索中间页推荐流，仅保留搜索历史；
   - 保持搜索图文正常全屏浏览。

2. **评论区媒体保存**（`com.douplus.lite`）
   - 支持评论区原图、视频及实况照片（Motion Photo）合成保存。

3. **内存与后台预载治理**
   - **原生 ARM64 冷页回收库**（`native/dymemtrim.c` -> `libdymemtrim.so`）：在设备内核禁用 `MADV_COLD`/`MADV_PAGEOUT` 或 SELinux 限制读取 `/proc/self/pagemap` 时，采用 `mincore` + 分块 `pread`/`memcmp` + `posix_fadvise(POSIX_FADV_DONTNEED)` 仅回收与磁盘文件一致的未修改只读文件冷页（避让脏页，零磁盘写入）；
   - **内存护卫引擎**（`MemoryGuardEngine`）：在 `UltraDetailActivity`、`DetailActivity`、`SearchResultActivity` 等二级页面销毁时清理离屏视图树与残留引用；冷启约 28 秒后执行首轮前台冷页回收，后续按约 40 秒冷却与水位在后台线程异步执行，并仅向业务层派发 `Application.onTrimMemory(TRIM_MEMORY_UI_HIDDEN)`（不伪造 `Activity.onStop()`，不触碰窗口渲染表面，自动路径不调用 `System.gc()`）；同步清理 Fresco、Lighten、Emoji、Nita、Lynx、Keva 等缓存池与退后台后的 `LifeServiceIm` 实例；
   - **预载与遥测收敛**（`PerfTurboEngine` / `AiKillerEngine`）：关闭视频 GPU 锐化与 `bmf_hydra_lite` 超分预载（安全降级）、限制非拍摄期 NLE 特效库预载、拦截财经端智能 JS 引擎（Pitaya）与生活服务 IM 静默预载（保留主动支付、拍摄与商家客服流程）、隐藏部分评论/搜索 AI 入口与多余遥测任务。

4. **配置端与宿主内嵌设置**
   - 提供 Jetpack Compose 独立配置界面与宿主内嵌设置入口，支持开关控制、状态查看与本地诊断日志。

## 真机参考数据

测试环境：Android 14（Linux `4.19.191+`，ARM64），抖音 `41.5.0 (410501)`，ART `speed-profile`。

### 4 阶段常规回归（`v3.5.1` ~ `v3.6.0`）
- 冷启 30s：`TOTAL PSS` 约 `1,188 ~ 1,234 MB`（`Native Heap` 约 `163 ~ 199 MB`）；
- 8 轮 `UltraDetailActivity` 循环后退后台 5s：`TOTAL PSS` 约 `971 ~ 1,009 MB`（`base.vdex` 由 `~350+ MB` 降至 `~78 ~ 165 MB`），`bmf_hydra` 与 `life_im` 在冷启稳态及回归中保持低位或为 `0.0 MB`；
- 全程无 `SIGSEGV` / `ANR` / `FATAL EXCEPTION`。

### 主页连刷 30 条 + 退桌面 5 秒（`v3.7.1`）
*(注：该次采样时测试机内同时启用了其他第三方 Xposed 模块。)*

| 节点 | `TOTAL PSS` | `base.vdex` | `Views` |
|---|---:|---:|---:|
| 冷启 35s（`SWIPE_0`） | `1,171.1 MB` | `248.5 MB` | `1,732` |
| 连刷第 15 条 | `1,361.3 MB` | `323.7 MB` | `4,353` |
| 连刷第 20 条（自动冷页回收后） | `1,151.5 MB` | `166.3 MB` | `4,052` |
| 连刷第 30 条 | `1,248.7 MB` | `220.2 MB` | `4,044` |
| 退到桌面 5 秒 | `1,049.2 MB`（`v3.7.0` 采样为 `1,012.8 MB`） | `114.9 MB`（`77.6 MB`） | `4,044` |

### 说明与局限
- 实际内存占用受设备物理内存、系统版本、是否叠加其他 Xposed 模块以及浏览内容（图文、直播、商城等）影响；若叠加存在静态强引用泄漏的第三方模块，总占用会明显升高。
- 模块仅在抖音应用用户态进程内运行，不修改系统分区、不调整全局内核参数、不触碰原包签名与风控组件（如 `libmetasec_ml.so`）。
- 仅在抖音 `41.5.0 (410501)` 上完成真机验证，不保证兼容其他版本。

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
│   └── dymemtrim.c                       # 原生 ARM64 纯净冷页回收库源码
├── build.gradle.kts
└── settings.gradle.kts
```

## 构建方式

配置好 Android SDK 与本地签名文件后执行：

```bash
gradle :app:assembleFastRelease --console=plain
```

如需重新编译 `libdymemtrim.so`，可使用 Android NDK 面向 `arm64-v8a`（`-march=armv8.1-a`）编译 `native/dymemtrim.c` 为共享库并放至 `app/src/main/jniLibs/arm64-v8a/libdymemtrim.so`。

## 免责声明

本项目仅供学习交流与个人设备调试使用，不包含任何目标应用安装包或签名密钥。使用前请自行评估风险并遵守相关法律法规与平台服务协议。
