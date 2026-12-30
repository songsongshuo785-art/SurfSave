# SurfSave 重构基线与验收约定

**R0 · 2026-12-29**　源码检查点 [`02c92f3`](https://github.com/songsongshuo785-art/SurfSave/commit/02c92f39cc4d29a5045305a175c9bda3f2c6ba5d) · 分支 `codex/hls-origin-request-context` · 公开版本 [v0.8.35](https://github.com/songsongshuo785-art/SurfSave/releases/tag/v0.8.35)

R0 记录重构前的可复现状态。源码检查点包含四轮 HLS 修复，v0.8.35 正式候选来自 `06a3c81`。本文后半部分为待实施的设计。真机指标与站点端到端结果保留为待测，不能用单测、桌面编译或 APK 结构校验代填。

> 本文记录 R0 时的状态。R1a 已隔离 Go 构建输出。准备 v0.8.36 时恢复了四份 Git 库，移除已核对的旧开发库副本，保留来源与摘要。旧开发机二进制无法从 Git 原样取回。现行流程见[原生构建指南](native-build.md)和[目录约定](project-guidelines/directory-structure.md)。

## 1. 版本边界与原生库

| 提交 | 可回溯的内容 |
|---|---|
| `06a3c81` | v0.8.35 正式候选，版本码基数 1,795,000,000 |
| `92e4ab3` | HLS 页面请求上下文 |
| `6b8d6d3` | 上下文所有权、播放刷新入口和逐请求隔离 |
| `bb71e0b` | 刷新缓存失效、页面代次及验证任务所有权 |
| `02c92f3` | 第四轮的 12 个生产文件和 5 个测试文件，涉及页面节流、缓存异常回收、锁外取消、清单头回退及日志脱敏 |

第四轮有 15 个既有 Kotlin 文件和两个新文件 `MediaProbeThrottle.kt`、`MediaProbeThrottleTest.kt`。相对上一提交共 +263/−98 行。发布工作流、签名文档、构建配置、Room 快照和 Git 中的 Go 库保持与 `06a3c81` 一致。清单解析成功只表明得到了候选，分片是否能播放或下载仍需独立验证。

### 四个 libgojni.so 的来源

归档前的开发机库与构建前哈希、`app/build/generated/go_build/<abi>/` 以及旧版各 ABI Diagnostic APK 的库逐一相同。四个文件共 127,168,804 B。下表为 SHA-256 前 12 位，完整指纹见[预构建库清单](../gradle/go-prebuilt.sha256)。当时的 `sha256.json` 和 `provenance.md` 随本机历史报告保留。本地归档和运行日志不进入 Git。

| ABI | 本地保全副本 | Git 检查点 | 本地字节数 |
|---|---|---|---:|
| arm64-v8a | `37c65929a50e` | `5ed44f115be4` | 31,968,024 |
| armeabi-v7a | `06d6c28c2adc` | `57a3c77baf92` | 30,465,248 |
| x86 | `67d196ec3273` | `7190bcf6f1bd` | 30,799,412 |
| x86_64 | `dea5dcd1baa9` | `4c4df454d519` | 33,936,120 |

保全副本的构建信息为 Go 1.25.9、`android/c-shared`、`75c7afc`、`vcs.modified=true`。这能说明构建时的基础提交，不能证明从该提交即可逐字节重建。v0.8.35 候选库记录 Go 1.26.11 和 `06a3c81`。隔离回归采用 Git 中的四个库。使用 `-PSKIP_GO_BUILD=true` 时，应先确认实际使用的库和哈希。

### 构建与发布的已知约束

- [当时的构建脚本](https://github.com/songsongshuo785-art/SurfSave/blob/02c92f39cc4d29a5045305a175c9bda3f2c6ba5d/app/build.gradle.kts) 在 Go 编译后将文件写回受跟踪的 `src/main/jniLibs`，`exportDiagnosticApks` 的收尾任务会执行 Git 恢复。导出任务还会拒绝跳过 Go。工作区含本地原生库改动时，避免使用此导出流程。
- 依赖准备也会写入 `go.mod`、重建 `go.sum` 与 `vendor/`。3,394 个已跟踪的 vendor 文件共 34,239,938 B，编译使用 `-mod=vendor`。后续先隔离生成路径，保留原始依赖和模块声明供比对。
- [Actions 候选任务 43429696223](https://github.com/songsongshuo785-art/SurfSave/actions/runs/43429696223/job/131899824886) 的步骤 9 安装 Go 1.25.7，步骤 10 记录 `Verifying Go executable: /usr/bin/go` 及 Go 1.26.11。Gradle 在 PATH 前探测固定系统路径。R1a 统一解析显式配置与 PATH，校验和构建复用同一可执行文件，并检查产物中的实际版本。
- [候选工作流](../.github/workflows/release-candidate.yml) 以 awk 解析当前 `val baseVersionName = "..."` 和 `val baseVersionCode = ...`，还会从上一标签中读取版本码。[本地入口](../scripts/Build-ReleaseCandidate.ps1) 要求受跟踪文件干净、main 与远端一致，并直接解析版本名。保留常量的位置、语法及历史标签兼容。版本码仍须高于历史上限及源码提交时间戳。
- 以 [SIGNING.md](../SIGNING.md) 及 [发布工具](../.github/scripts/) 为准。签名候选只构建一次，按同一份清单、证书、版本与原始字节晋级。标准手机验收使用该批次的 `app-arm64-v8a-release.apk`。Diagnostic 只用于内部工程验证，版本码可能高于公开版本，不假定可以直接降级覆盖。不得为测试清除用户数据。

## 2. 构建、测试与包体

### 隔离回归

从推送检查点导出全部 4,201 个受跟踪文件，逐文件核对 Git blob，差异为 0。测试发生在独立副本中。主工作区的 `app/build`、现有 APK 及原生库归档不作为清理对象。环境为 Windows、JDK 21、Gradle 8.14.3、NDK 27.3.13750724、Rust 1.98.0。跳过 Go 编译，保留 Rust 原生库与两份规则快照的构建。离线执行需要预先准备好 Gradle 和 Cargo 依赖缓存。构建与 Rust 验证结束后，4,201 个受跟踪文件与原始 Git blob 仍全部相同。

在独立、空输出的源码副本根目录执行以下命令。先确认 ANDROID_HOME 指向 SDK。此处启用全部 ABI，Cargo 使用本机缓存。若 Windows 临时目录过长，给本轮进程的 JVM 参数 jdk.net.unixdomain.tmpdir 指定一个已存在且可写的短路径。

```powershell
$env:SPLITS_INCLUDE = 'true'
$env:CARGO_NET_OFFLINE = 'true'
$env:ANDROID_NDK_HOME = Join-Path $env:ANDROID_HOME 'ndk\27.3.13750724'
python -B -X utf8 -m unittest discover -s .github/scripts -p 'test_release_*.py' -v
.\gradlew.bat --console=plain --offline --no-daemon -PSKIP_GO_BUILD=true clean testDiagnosticUnitTest assembleDiagnostic lintDiagnostic
python -B -X utf8 .github/scripts/verify_native_libs.py --apk-dir app/build/outputs/apk/diagnostic --variant diagnostic
```

| 本次检查 | 检查结果 |
|---|---|
| 隔离构建 | Gradle 用时 12 min 07 s，72 项任务中 70 项执行、2 项已是最新。空输出副本，依赖缓存已准备 |
| Android JVM 测试 | 153 个类，867 项通过，失败、错误、跳过均为 0。含 7 类共 62 项重点回归和 3 项 Room 迁移测试 |
| lintDiagnostic | 0 错误、156 警告。按严重级别、规则、文件与消息四个字段对比 2026-11-06 的旧报告，仅新增一条 [UseKtx](../app/src/main/java/com/myAllVideoBrowser/ui/main/player/VideoPlayerFragment.kt#L889)，来自 `6b8d6d3` 的 Uri.parse。另有 Gradle 弃用提示 |
| 发布工具 | 17 项 Python 合约测试通过，五个历史正式 APK 与五个新 Diagnostic APK 均通过原生库校验 |
| Rust | 单独执行 `.\gradlew.bat --console=plain --offline --no-daemon -PSKIP_GO_BUILD=true :app:verifyRustContentBlock`，50 s，8 项主机测试通过，四 ABI 原生库检查通过 |

主机规则基准使用 6,077,301 B 的完整快照，预热 1,000 次后采样 20,000 次。**单引擎反序列化 25 ms**，平均匹配 2,718 ns，P95 3,900 ns，最大值 137,200 ns。P95 低于脚本的 1,000,000 ns 限值。这组数值只用于比较主机端相同基准。Android 页面首次规则就绪还包含调度、规则装载及引擎安装。

| 隔离 Diagnostic | 版本码 | 字节数 | MiB |
|---|---:|---:|---:|
| arm64-v8a | 1798537255 | 122,208,194 | 116.547 |
| armeabi-v7a | 1798537254 | 136,067,962 | 129.765 |
| x86 | 1798537256 | 125,198,818 | 119.399 |
| x86_64 | 1798537257 | 128,469,271 | 122.518 |
| Universal | 1798537253 | 425,501,363 | 405.790 |

五包额外通过 ZIP CRC、V2 签名、对齐、版本、调试标志、Go/Rust ELF 架构、规则快照与哈希检查。相同 ABI 在分包和通用包中的原生库一致，所有 Go 库与 Git 检查点相同。ARM64 DEX 含 MediaProbeThrottle。ARM64 文件 SHA-256 为 `6d9e04db534010bd8b5c7dccfadd35facc6f0e4ee003986fa0f02338fc3a93f4`。后续重建会受时间戳版本码、工具链或签名影响，不能要求与本次哈希一致。

### 可比较的历史样本

| 样本 | 时间 | 口径 |
|---|---:|---|
| HLS 第四轮定向 | 56 s | 原工作区的 7 类、62 项 |
| HLS 第四轮全量 | 164 s | 原工作区的 153 类、867 项，失败、错误和跳过均为 0 |
| 第四轮 ARM64 Diagnostic | 49 s | 增量构建，48 项任务中执行 20 项，跳过 Go，规则快照已是最新 |
| v0.8.35 正式 CI | 13 min 44 s | 测试、lint、四 ABI Go 编译、Release 构建，117 项任务全部执行 |
| v0.8.35 正式候选工作流 | 15 min 33 s | 包含环境准备和制品处理，非单独 Gradle 时间 |

后续评估按同一变体、ABI、缓存状态、Go 模式和硬件分别比较。原工作区历史样本对应 `app/build/review-20261229-163509/` 下的 `target4.log`、`all.log`、`package.log`，这些日志不随 Git 分发。

### 正式候选和工程诊断包

v0.8.35 候选的五个文件已用仓库脚本重新核对大小、SHA-256、版本、来源提交、运行号和清单中的证书标识。另用 Android Build Tools 36.0.0 校验了五个 APK 的 V2 签名、实际证书、调试标志及对齐。保留以下命名及版本码偏移，大小按 1 MiB = 1,048,576 B 计算。

| 文件名 | 偏移 | 字节数 | MiB |
|---|---:|---:|---:|
| app-universal-release.apk | +0 | 406,679,526 | 387.840 |
| app-armeabi-v7a-release.apk | +1 | 126,941,987 | 121.061 |
| app-arm64-v8a-release.apk | +2 | 114,319,065 | 109.023 |
| app-x86-release.apk | +3 | 116,287,333 | 110.900 |
| app-x86_64-release.apk | +4 | 119,680,253 | 114.136 |

历史 ARM64 Diagnostic 使用开发机保全库，第四轮为 122,207,704 B（116.546 MiB），比上次的 122,167,066 B 增加 40,638 B。该包 SHA-256 为 `d9c93fc37c74ee91873af4324b693e564e6140a21e7fede64cc73c13e7983cd9`。与 Git 库构建的 Diagnostic、正式候选分别记录。

v0.8.35 ARM64 包内 ZIP 压缩后原生库占 79.4%，DEX 占 10.1%。按 FFmpeg、ffprobe、libav、libsw 等名称统计约 54.09 MiB。`libffmpeg.zip.so` 内的编解码库与 APK 外层对应库哈希不同。yt-dlp 的可执行工具和 FFmpegKit 的 JNI 调用分别验证，不能把重叠名称直接折算为可节省空间。

### R8 现状

[构建类型](../app/build.gradle.kts#L197) 中 Debug 关闭代码压缩与资源裁剪，Diagnostic 继承 Debug，Release 配置了规则文件，未开启应用整体压缩和资源裁剪。[自定义规则](../app/proguard-rules.pro) 包含 5 条 Immutables 警告抑制和 2 条保留规则。正式 ARM64 的六个 DEX 中，含 R8/L8 标记的 `classes3.dex` 共 162 个类，全部属于 `j$` 兼容库。该标记不能证明应用业务代码已混淆。压缩实验单列 R7。

## 3. Room 迁移与历史支持边界

数据库标识为 `com.surfsave.browser` 下的 `dl.db`，当前 [DB_VERSION](../app/src/main/java/com/myAllVideoBrowser/data/local/room/AppDatabase.kt) 为 14。[DatabaseModule](../app/src/main/java/com/myAllVideoBrowser/di/module/DatabaseModule.kt) 注册了 1→14 的全部 13 段迁移。[现有 schema 目录](../app/schemas/com.myAllVideoBrowser.data.local.room.AppDatabase/) 有 4、5、8、9、10、11、13、14 八份导出文件。

| 证据 | 结论与处置 |
|---|---|
| 公开版本 v0.8.26～v0.8.28 | v9，标签中的快照与现存 v9 相同。以 v9 为有公开发行证据的最低强制回归起点，保留更早兼容路径 |
| 公开版本 v0.8.30～v0.8.32 | v10，快照与现存 v10 相同 |
| v0.8.35 | v14，快照与当前 v14 相同 |
| 缺少 v6、v7、v12 的 JSON | 5→6 移除 AdHost，6→7 加 isLive，7→8 加 isDetectedBySuperX，11→12 加 userAgent，12→13 加 finalMediaUri。脚本已存在，历史生成快照需从可信旧构建或实际发行库补证 |
| [当前 4.json](../app/schemas/com.myAllVideoBrowser.data.local.room.AppDatabase/4.json) 与 [4→5](../app/src/main/java/com/myAllVideoBrowser/di/module/DatabaseModule.kt#L42) | v4 快照中的 PageInfo 已含 order，执行 ADD COLUMN 稳定报 `duplicate column name: order`。其他旧包名的 v4 结构不同，不得据此推断正式用户库必然失败 |
| SQLite 3.45.3 内存复核 | 用导出 createSql、索引及原迁移 DDL 回放。5→8 结构一致，5/8/9/10/11→14 及 13→14 均可执行。11→13 也可执行 |
| 默认值差异 | 迁移到新表与直接新建表的 BrowserFileDownload.userAgent 和 systemBindingTrusted 分别存在显式默认值 `''`、`1` 与未声明的差异。13→14 只涉及后者。须结合 Room 实际校验判断 |

内存检查对比列、索引和外键，不执行 9→10 的 Kotlin 指纹回填。实际 Room 回归另见 [v9 起点测试](../app/src/test/java/com/myAllVideoBrowser/data/local/room/AppDatabaseMigration9To10Test.kt) 和 [v10 起点测试](../app/src/test/java/com/myAllVideoBrowser/data/local/room/AppDatabaseMigration10To11Test.kt)。筛查更早版本需核对包名、签名、user_version、Room identityHash 和真实表结构。禁止补造 identityHash、直接跨包复制快照或借破坏性迁移绕过冲突。

## 4. 真机测量与验收

### 采集条件

仅在允许停止应用的测试设备上执行。先暂停下载，固定设备、系统与 WebView 版本、包变体、ABI、版本码、电量模式、网络、规则版本、广告拦截开关、启动页和标签页数量。下列步骤会停止并启动应用或产生 trace，均无需清除数据。命令按 Windows PowerShell 编写，同一时间只连接一台已授权设备。示例测量流程尚未在真机执行。

| 指标 | 采样口径 | R0 结果 |
|---|---|---|
| 进程冷启动 | 20 次有效 TotalTime，报告 P50、P95 和原始样本 | 待测 |
| 规则初始化 | 启动调度到第一次 Ready 的墙钟间隔，记录成功、降级或禁用 | 待测 |
| 主进程稳态内存 | 每页 3 次，按字段取中位值，单位 KiB | 待测 |
| 退出后的内存残留 | 同样操作循环 5 次，比较回到首页后的 PSS 与初始值 | 待测 |
| HLS 与常规媒体 | 使用有权测试的内容，记录检测、首帧、持续播放、下载和最终文件可读性 | 待测 |

### 设备与包身份

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$pkg = 'com.surfsave.browser'
$activity = "$pkg/com.myAllVideoBrowser.ui.main.home.MainActivity"
& $adb devices -l
& $adb shell getprop ro.product.model
& $adb shell getprop ro.build.version.sdk
& $adb shell getprop ro.product.cpu.abi
& $adb shell dumpsys webviewupdate | Select-String 'Current WebView package'
& $adb shell dumpsys package $pkg | Select-String 'versionName=|versionCode=|DEBUGGABLE'
```

### 进程冷启动

先完成首次引导。此处测量停止应用后的 Activity 显示时间，系统文件缓存仍可能命中。若结果缺失或报告热启动，脚本终止并显示原始响应。P50 为中间两项均值，P95 取排序后第 19 项。正常启动测试不打开方法跟踪。

```powershell
$times = foreach ($i in 1..20) {
    $s = (& $adb shell am start -S -W -n $activity) -join "`n"
    if ($LASTEXITCODE -ne 0 -or $s -notmatch 'Status:\s*ok' -or
        $s -match 'LaunchState:\s*(WARM|HOT)' -or
        $s -notmatch 'TotalTime:\s*(\d+)') { throw $s }
    [int]$Matches[1]
    Start-Sleep -Seconds 5
}
$t = @($times | Sort-Object)
$times
[pscustomobject]@{
    P50ms = ($t[9] + $t[10]) / 2
    P95ms = $t[18]
}
```

### 关键页内存

先运行下面的函数定义，再调用。依次进入首页、普通网页、检测结果、内置播放器、下载队列、本地媒体库、返回首页，每个页面停留至采集结束。播放器使用同一媒体与清晰度。记录主进程 App Summary 的 PSS、Java Heap、Native Heap 和 Graphics，WebView 隔离渲染进程另记。不同系统若缺字段请保留原始输出，不能按零计。

```powershell
function Measure-SurfSavePage([string]$Page) {
    Start-Sleep -Seconds 10
    foreach ($sample in 1..3) {
        "$Page #$sample"
        & $adb shell dumpsys meminfo $pkg |
            Select-String '^\s*(Java Heap:|Native Heap:|Graphics:|TOTAL PSS:|TOTAL\s+\d)'
        Start-Sleep -Seconds 3
    }
}
Measure-SurfSavePage '首页'
```

例如进入播放器后执行 `Measure-SurfSavePage '内置播放器'`。完成五次进入和退出网页、播放器的相同操作后，执行 `Measure-SurfSavePage '循环后首页'`。

### 规则初始化

[MainActivity](../app/src/main/java/com/myAllVideoBrowser/ui/main/home/MainActivity.kt#L149) 在开启广告拦截时异步调用 [ContentBlockManager](../app/src/main/java/com/myAllVideoBrowser/contentblock/ContentBlockManager.kt#L79)。仅在支持应用方法跟踪的内部可调试包上采集。每次运行创建单独的设备文件，拉取到电脑的临时目录。方法 trace 可能含运行信息，保留在本地。

```powershell
if (-not (& $adb shell dumpsys package $pkg | Select-String '\bDEBUGGABLE\b')) {
    throw '本项仅用于可调试的内部工程包'
}
$name = 'surfsave-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.trace'
$remote = "/data/local/tmp/$name"
$trace = Join-Path $env:TEMP $name
$launch = (& $adb shell am start -S -W --start-profiler $remote -n $activity) -join "`n"
if ($LASTEXITCODE -ne 0 -or $launch -notmatch 'Status:\s*ok') { throw $launch }
Start-Sleep -Seconds 5
& $adb shell am profile stop $pkg
if ($LASTEXITCODE -ne 0) { throw '无法停止采样，请检查设备的 am profile 支持' }
& $adb pull $remote $trace
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $trace)) { throw '未取得 trace' }
Get-Item -LiteralPath $trace | Select-Object FullName,Length
```

使用跨线程方法时间线，从首次有效 initializeAsync 调度到首次 publishReadyState 返回计算耗时，另外记录 initializeLocked、buildAndInstall 及 publishFallback。缺事件时标记无有效样本。后台规则更新另计。方法跟踪会产生明显扰动，本次主机单引擎的 25 ms 和设备测试的 P95 ≤ 1 ms、原生堆增量 ≤ 50 MiB 阈值均不能代替此指标。

### 业务验收

- 目标 HLS 页与至少一个常规 HLS、DASH、直链来源。覆盖相同 URL 刷新、切页后旧回调、同页多清晰度、401/403 刷新失败提示。检查候选、首帧、持续播放、分片下载、最终文件与暂停恢复，记录错误类别。
- 对照浏览器、内置播放和下载使用的选中格式，验证媒体与入口隔离。同一任务跨进程恢复后，检查选中格式、文件路径、暂停和取消状态。记录中不放完整签名地址、凭据、用户页面内容或未脱敏日志。
- 当前 v0.8.35 候选不含四轮修复。工程验证和正式验收分开记录，只有后续包含相应源码的已签名候选才能完成该版本正式验收。

## 5. 后续路线与验收条件

各阶段独立提交、复测并提供回退方法。表中内容是计划，R0 没有执行这些变更。

| 顺序 | 约束与完成条件 |
|---|---|
| R1a 构建 | 统一 Go 版本、隔离模块准备、vendor 和 JNI 输出，消除自动 Git 恢复需求。实际编译与跳过编译各验证一次，每个 ABI 只能有一套有效 Go 库。构建前后跟踪文件无变化，发布工具与命名不变 |
| R1b 独立排期 | 提供受信固定版本原生制品和离线目录。制品独立于发布清单，校验源码版本、工具链、ABI、ELF 和哈希，缺失或不匹配时明确失败。正式候选保持源码构建 |
| R1.5 依赖方向 | 解耦下表九个文件，保留 UI 组装、会话字段、通知行为和既有迁移读写。启动新增代码规范 |
| R2 媒体选择 | 先复现混合格式问题，再建立选中格式的唯一决策来源、任务恢复及逐请求隔离 |
| R3 检测 | 拆分调度、候选合并和页面会话，保留 pageGeneration、runId、同 URL 接管、旧回调隔离和 ServiceWorker 独立上下文 |
| R4 浏览器 | Controller 不持有 Fragment 或 ViewBinding。统一 JS 桥接版本、事件、原生页面校验、大小限制与代次，保留旧入口兼容。KVS、Telegram 进入 `media/adapters/` |
| R5b.1 存储接口 | 统一启动、设置、迁移恢复对 FileUtil 三个静态状态的读写，提供可替换的最小存储接口 |
| R5a 下载 | 收敛单写者、任务执行令牌、内存进度合并、终态持久化及孤立任务回收。核验三种引擎和各自取消路径 |
| R5b.2 存储 | 拆分临时文件、SAF、MediaStore、私有目录和历史迁移，保留 URI 与既有文件可读性 |
| R5c 播放器 | 分离播放会话、进度、画中画、刷新与界面，沿用 R2 选择模型 |
| R5d 设置 | 设置项、分组、搜索和显隐列表化，按领域拆分偏好存取，保留键名、默认值与外部行为 |
| R6 模块 | 先评估 `:app`、`:core:model`、`:core:storage`、`:feature:contentblock`、`:feature:downloader`，根据配置时间和增量编译收益决定粒度 |
| R7 包体 | 分别评估双 FFmpeg 和 R8，回归 JNI、JS、序列化、Worker、旧数据及升级安装。独立验证每项优化的收益和功能损失 |

### R1a 与 R1b 之间的可用性

跳过 Go 时继续使用现有 Git 预构建库，并验证 ABI 和哈希。正常源码构建将 Go 库放在 Gradle 的生成目录，显式隔离预构建源，不能靠重复打包的选择顺序消除冲突。不能同时取消快构建的原生库来源和原有复制任务。跳过 Go 不会跳过 Rust，现阶段 Rust 构建与规则编译工具链仍然必需。

无 Go/Rust 环境的 R1b 制品至少包含四 ABI 的 `libgojni.so` 与 `libsurfsave_content_block.so`、`engine-full.dat`、`engine-context-free.dat`、`engine-manifest.json` 及独立制品清单。两份快照要绑定规则来源和引擎版本。现有 `adblock_rules_v1.txt` 仍经 BrowserAdFilterRuleProvider、SurfSaveRuleEngine 进入 Kotlin 降级路径，继续保留。

### R1.5 的九个依赖入口

范围是主源码中直接导入 UI 包的非 UI 文件，排除 DI 组装和 FragmentFactory。验收同时检查全限定类型引用，保留旧接口处的兼容适配。

| 入口 | 拟迁出的职责 |
|---|---|
| PlaybackPositionStore | SavedPlaybackPosition 归入播放模型 |
| ProxyService | SecureDnsProvider 归入网络配置 |
| FormatIdentity | MediaUrlIdentity 归入媒体身份模型 |
| TelegramPostResolver | 浏览器 UA 由网络配置提供 |
| SurfSaveRuleEngine | 分类器、请求来源、类型与规则提供接口 |
| VideoUtils | 与规则引擎复用同一分类器和 ContentType |
| BrowserThumbnailPersistence | 只传缩略图存储输入，保留关闭标签及旧截图晚到保护 |
| SharedPrefHelper | 复用 BrowserSessionTab，将 WebTab 转换与首页索引决策移到 UI 边界 |
| NotificationsHelper | 通知路由接口保留 requestCode、动作和任务标识 |

新领域模型使用不可变数据。单次异步操作优先 suspend，连续数据使用 Flow，页面状态使用 StateFlow。新组件不扩散 RxJava、ObservableField 和 DataBinding 表达式。旧 DAO、Retrofit、Worker 及界面按边界过渡，清退依赖前核实全部调用和构建需求。

### R2 与 R5a 的恢复约束

1. [候选合并](../app/src/main/java/com/myAllVideoBrowser/ui/main/home/browser/detectedVideos/VideoDetectionTabViewModel.kt#L1279) 对视频级来源做 OR，[播放请求](../app/src/main/java/com/myAllVideoBrowser/ui/main/home/browser/webTab/WebTabFragment.kt#L2131) 在头组选择和刷新标志中沿用视频级值，下载侧已经按选中格式解析。先以 HLS + MP4、HLS + yt-dlp、DASH + 直链写失败用例，覆盖两种合并顺序、清晰度切换及 401/403 刷新。
2. VideoInfo 负责展示候选。选中后以不可变 MediaSelection 作为业务决策来源，入队后将单个选中格式保存为兼容快照。Worker 按任务 ID 重载，校验执行代次，重建选择并兼容旧 selectionKey 与显式策略。迁移期间核实已有 WorkManager 输入和 `custom_downloader` 存储，避免两个可变真值或凭据副本。
3. 区分页面、清单入口及媒体地址。入口和媒体请求头分组保留，每跳重定向重新按目标过滤，Cookie 与 Authorization 不跨来源。拒绝混拼凭据，禁止向外部播放器、日志或导出档案新增敏感头。
4. 下载调度使用统一的状态提交入口，数据库条件更新校验任务、令牌和允许状态。普通 HTTP 和 SuperX 目前使用[按 ID 更新的接口](../app/src/main/java/com/myAllVideoBrowser/data/local/room/dao/ProgressDao.kt#L37)。yt-dlp 已有独立令牌及 [doWork](../app/src/main/java/com/myAllVideoBrowser/util/downloaders/youtubedl_downloader/YoutubeDlDownloaderWorker.kt#L77)。改造时测试重试、取消、晚到、重复完成和重启，保留 VideoTaskState 的既有整数语义。
5. 进度在内存合并，按检查点节流写库，暂停、取消和终态强制提交。恢复前交叉核对 Room、WorkManager、执行令牌与文件。查询失败不得盲目重启。抽查的 ARM64 正式包和第四轮诊断包均未声明自定义进程，合并清单含未导出的 RemoteWorkManagerService，删除 `workMultiprocess` 仍需单独评估。

## 6. 变更控制与回退

删除疑似废弃功能、历史目录、旧接口、依赖或改变用户可见行为前，先提交清单，列明路径、现有调用、影响、替代、验证及回退方法，等待确认。当前保留原生库、Go vendor、旧规则文件、各包名 schema、历史迁移、站点兼容逻辑和正式发布命名。R8、迁移策略、用户文件及下载持久化格式单独决策。

第四轮源码可以通过 `git revert 02c92f3` 追加反向提交，保留前三轮和共享历史。文档单独提交与回退。若需要恢复开发机原生库，按仓库外清单核对原件和目标哈希，发现新改动时停止，确认后逐 ABI 复制并复核。保持已签名候选原件不变。
