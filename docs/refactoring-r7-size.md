# R7 包体与兼容性验证

**结论**　保留两套 FFmpeg，正式工程继续关闭 R8 和资源裁剪。后续若批准压缩验证，建议只试用[补充规则](../scripts/r8/diagnostic-compatibility.pro)，单独衡量资源裁剪的收益和风险。正式试装仍需按 [SIGNING.md](../SIGNING.md) 生成独立的不可变候选。ARM64 在关闭调试的同组基线上只压缩代码节省 7,172,413 字节（6.84 MiB），再裁剪资源额外节省 304,634 字节（0.29 MiB）。两项合计 7.13 MiB，约占该基线 6.53%。这些实验包没有分发。

## 1. 受控比较

- 应用输入来自 `afdacc253167420266c37d5714d89af8986f47c5`，4,193 个文件，摘要 `9fcda37d23be0999dfccacf1873b2e0176c65e9d1e77fe8e04745df33c1a1590`。各实验使用同一份 R1b 原生制品和相同工程版本。实验后增加的历史库测试只参与单测。复核时请以实际实验的 experiment.json 为准。
- Windows、JDK 21.0.11、Gradle 8.14.3、Kotlin 2.2.10、Android SDK 36、NDK 27.3.13750724。离线新副本、无 Gradle 构建缓存、单次进程、两名 Gradle worker。时间是一次完整构建的墙钟秒数，包括可能并发的核查开销，不据此推断持续集成耗时或启动速度。
- 仅修改副本中继承 Debug 的 Diagnostic 变体。AGP 明确提示调试标记会禁用代码优化和混淆，所以另设关闭调试的四组对照。沿用 `proguard-android.txt` 和原项目规则，合并配置中存在 `-dontoptimize`。本次验证了可达性裁剪、重命名及资源裁剪，未测试激进优化。关闭调试的副本也保留工程签名配置与版本号，和正式候选有差异。
- 每组都组装四个单架构和一个通用 APK，核对元数据、版本、调试标志、原生架构、V2 签名和公开证书指纹。每组的五份 DEX 内容完全一致。跨组对照按同一 ABI 进行。
- 下列大小均为字节，DEX、资源、ART 按 ZIP 条目压缩后求和。APK 总量还包括库、静态资产、其他条目、签名和容器开销。两列差异分别对照同组基线与既有正式包，可能指向同一字段，不能累加为独立故障数。

| ARM64 构建 | 秒 | APK | DEX | 资源 | ART | 严格差异 | 旧包持久化差异 |
|---|---:|---:|---:|---:|---:|---:|---:|
| 可调试基线 | 201.24 | 122,279,483 | 16,112,787 | 5,818,410 | 0 | 0 | 0 |
| 可调试，原规则 | 238.35 | 113,277,428 | 7,113,813 | 5,818,410 | 0 | 37 | 22 |
| 关闭调试的基线 | 301.36 | 114,465,804 | 11,599,822 | 5,781,310 | 8,609 | 0 | 0 |
| 关闭调试，原规则 | 288.64 | 107,281,088 | 4,417,624 | 5,781,310 | 6,946 | 50 | 32 |
| 关闭调试，补充规则 | 295.75 | 107,293,391 | 4,429,891 | 5,781,310 | 6,978 | 0 | 0 |
| 补充规则并裁剪资源 | 306.67 | 106,988,757 | 4,429,891 | 5,508,156 | 6,978 | 0 | 0 |

仅切换调试标记就让未压缩 ARM64 相差 7,813,679 字节。两个未压缩组在 DEX 布局、ZIP 压缩和 ART 文件上都不同。下面按关闭调试的基线单独核算。

| 架构 | 基线 | 原规则 | 补充规则 | 再裁剪资源 | 补充规则节省 | 资源裁剪净节省 |
|---|---:|---:|---:|---:|---:|---:|
| arm64-v8a | 114,465,804 | 107,281,088 | 107,293,391 | 106,988,757 | 7,172,413 | 304,634 |
| armeabi-v7a | 127,057,684 | 119,872,954 | 119,885,256 | 119,580,607 | 7,172,428 | 304,649 |
| x86 | 116,420,438 | 109,235,706 | 109,248,024 | 108,943,392 | 7,172,414 | 304,632 |
| x86_64 | 119,799,586 | 112,614,875 | 112,627,171 | 112,322,534 | 7,172,415 | 304,637 |
| 通用包 | 406,503,139 | 399,318,394 | 399,330,698 | 399,025,919 | 7,172,441 | 304,779 |

ARM64 补充规则组再裁剪资源后，aapt2 解析的资源条目从 7,660 降至 6,605，APK 内 `res/` 文件从 1,292 个降至 1,139 个。两组 DEX 内容相同。资源本身节省 273,154 字节，签名元数据少 12,337 字节，容器开销少 19,143 字节。后两项一并计入 APK 净节省。仅靠文件名和清单核对不能验证动态资源引用，额外 0.29 MiB 的收益较小，建议先单独验证代码裁剪。

## 2. 原规则的具体风险

1. 可调试组的原规则产生 37 处严格差异。包括两个应用原生方法、FFmpegKit 的四个回调和九个原生方法、21 个字段的泛型信息以及一组 TypeToken 对照差异。迁移模板的泛型变化与内联到真实调用的具体类型要分开看。
2. 关闭调试后的原规则有 50 处严格差异。映射表显示，44 个检查类型中有 34 个改名。三个 JS 桥接类型改名后，受检公开方法、签名和运行时注解仍在。28 个持久化类型的 212 个字段全部改名，48 个字段保留显式序列化名，164 个默认 JSON 键发生变化。旧数据中原有的任务 ID、会话、断点和迁移记录可能因此读错。单纯的改名数量不能推导出实际崩溃次数。
3. 补充规则只增加有明确入口的保留范围。ARM64 比原规则大 12,303 字节。两组使用补充规则的包均通过原名和签名核对，包括 JNI 分派、FFmpegKit 回调、WebView 方法和注解、四个 Worker、Room 实现及构造器、三个枚举、212 个字段、26 个字段泛型、48 个 SerializedName 及其别名、14 个 TypeToken。18 个 Kotlin 生成序列化器允许按映射定位。保留原名是本次严格检查的一项保守要求。
4. 与旧包 `06a3c81990954c94265c879dba517b542a07cc2b` 对照时，仅对 R1.5 已明确迁出的 `SharedPrefHelper$BrowserSessionTab` 归一 JVM 类型描述符，字段和 JSON 键仍逐一检查。存储兼容对照不要求旧浏览器桥使用新类名。
5. 同组应用清单按资源名归一 ID 后一致。核对了 11 个关键布局和 3 个 XML 文件，包含启动、浏览器、设置、迁移、播放、进度、文件共享和备份策略。资产与库按未压缩 SHA-256 逐项核对。只将构建时生成的 `assets/dexopt/baseline.prof` 与 `baseline.profm` 单独计量。它们按实际 APK 对照配对关系、版本、长度、DEX 名、ZIP CRC、类型与方法数。代码裁剪会改变 DEX 及对应配置。
6. 检查覆盖指定的声明、元数据和打包条目。仍需在设备上验证类加载、反射、后台任务重新调度、浏览器事件、原生回调与运行期资源访问。

## 3. 两套 FFmpeg

可调试基线的 FFmpeg 占比不含单列的 `libc++_shared.so`。四个 ABI 的 APK 内容已按原始字节与本地 AAR 对照。NDK `llvm-readelf -d` 读取各入口的动态依赖名，并核对实际提供库。

| 架构 | APK | yt-dlp FFmpeg | FFmpegKit | 共享 C++ | 两组占比 |
|---|---:|---:|---:|---:|---:|
| arm64-v8a | 122,279,483 | 35,682,863 | 21,950,366 | 464,965 | 47.13% |
| armeabi-v7a | 136,144,590 | 30,544,618 | 43,346,884 | 395,943 | 54.27% |
| x86 | 125,273,917 | 34,588,908 | 24,008,475 | 471,215 | 46.78% |
| x86_64 | 128,543,821 | 38,652,415 | 23,517,632 | 475,524 | 48.36% |
| 通用包 | 425,567,878 | 139,468,804 | 112,823,357 | 1,807,647 | 59.28% |

- `ffmpeg-0.18.1.aar` 提供命令行 FFmpeg、FFprobe 及内部库压缩包。两种命令需要的 `libavcodec.so.61`、`libavformat.so.61` 等带版本名库来自 `libffmpeg.zip.so`。应用在 DLApplication 初始化相关环境，yt-dlp 依赖命令行工作流。
- `ffmpeg-kit-full-gpl-2.1.0.aar` 提供另一套原生方法和依赖。其入口需要 `libavcodec.so` 等无版本号的库。ARMv7 还带独立 NEON 入口和七个 NEON 依赖。FfmpegProcessor、DownloaderUtils、MpdDownloader、MpdLiveDownloader 等经 Kit 运行合并和处理。
- 直接移除任一组会留下调用方或未满足的动态依赖。若单独立项，可先用相同的本地样本验证单一后端能否完成分轨合并、转封装、直播停止保存、取消、进度回报和不同存储目标，复核许可证与四架构兼容，再测真实净收益。删除库或替换执行后端必须先确认。


## 4. 旧数据和验收边界

[历史下载升级测试](../app/src/test/java/com/myAllVideoBrowser/data/local/room/StoredDownloadUpgradeTest.kt) 在隔离目录按当前包名的导出 schema 建表，插入带历史字段别名的任务和文件下载记录。v5、v8、v9、v10、v11、v13 由现有 Room 迁移升到 v14，v14 直接打开。验证实际 DAO 读写、字段回填与保留、进度及文件绑定。样本中省略的格式行 ID 在反序列化时会各自生成 UUID。检查两个 ID 都非空，并核对其余字段和下载指纹一致。重新领取并关库重开后，旧令牌与错误引擎不可恢复，正确令牌和引擎可恢复原直链。

- 测试经过 v6、v7、v12 的迁移，仍缺这些版本的原始 schema。v4 的 order 列冲突保留 [R0 记录](refactoring-r0-baseline.md)。没有改变数据库版本、最低支持范围或迁移代码。
- 这一组是正常构建下的 Room 和任务恢复测试。它与压缩 APK 的静态核验共同提供证据。压缩后真机加载和系统升级仍须独立验证。
- 真机清单按已批准的测试设备执行。先留存可回退的数据副本和版本、ABI、签名记录。在旧版本建立带清晰度选择、待下载和暂停的任务、浏览器会话、文件及设置。通过同签名候选验证升级后重开、断网和进程重启恢复，确认旧任务不会串用凭据或发布两次。验证启动、网页和规则初始化、站点检测、内置播放、联网与本地媒体、跳转及头部隔离、合并、暂停和取消、导入导出、SAF、MediaStore、通知跳转和后台限制。记录首帧、耗时、内存和错误类型。采集方式沿用 R0 的 ADB 章节。
- R7 未安装 APK、访问实际站点或发布版本。发给正式测试人员的包必须来自独立获批的不可变候选。主工程导出的 INTERNAL-DIAGNOSTIC 包仅用于内部验证，版本码高于旧正式包，安装后可能无法直接覆盖回旧版本。

## 5. 复跑

在仓库根目录用 PowerShell 运行。要求 Python 3.11 或以上、已配置的 JDK/SDK、Gradle 缓存和已核验的 [R1b 离线制品](native-build.md)。新副本只复制 Git 管理的应用构建输入，拒绝覆盖已有目录或读取未提交的应用改动。以下名称每次复跑要换为未使用的目录名。脚本及额外测试来自 R7 提交，重跑时新测试文件也会计入输入摘要。

```powershell
$bundle = (Resolve-Path -LiteralPath 'SurfSave-archives/R1b/16f2f2928785/surfsave-native-16f2f2928785.zip').Path
$hash = '898edc85db49acbf0fea3a7fb9fe0c39de592c44f95ac269dd76d5f995a5a6f2'
$cases = [ordered]@{
    'r7-debug-control' = @('--baseline')
    'r7-debug-original' = @()
    'r7-control' = @('--non-debuggable','--baseline')
    'r7-original' = @('--non-debuggable')
    'r7-keep' = @('--non-debuggable','--rules')
    'r7-resources' = @('--non-debuggable','--rules','--resources')
}
foreach ($name in $cases.Keys) {
    $options = $cases[$name]
    python -B -X utf8 scripts/prepare_r8_lab.py $name @options
    if ($LASTEXITCODE -ne 0) { throw "创建副本失败 $name" }
    Push-Location -LiteralPath "tmp/$name"
    try {
        & "$env:JAVA_HOME/bin/java.exe" '-Djava.awt.headless=true' -classpath gradle/wrapper/gradle-wrapper.jar `
            org.gradle.wrapper.GradleWrapperMain --console=plain --offline --no-daemon --no-build-cache `
            --max-workers=2 --project-cache-dir cache --profile '-Pkotlin.compiler.execution.strategy=in-process' `
            '-PTEST_BUILD_CODE=1798550000' "-PNATIVE_BUNDLE=$bundle" "-PNATIVE_BUNDLE_SHA256=$hash" :app:assembleDiagnostic
        if ($LASTEXITCODE -ne 0) { throw "实验构建失败 $name" }
    } finally {
        Pop-Location
    }
}
```

下面对照 ARM64。将 `r7-keep` 改成 `r7-resources` 可复核资源裁剪组。使用原规则组时，契约检查应返回非零并输出差异。检查可调试组时使用相应的 `r7-debug-control` 基线。只核对 R8 影响时，省略 `--previous $old` 即可。

若要同时核对旧版，请从 [v0.8.35 发布页](https://github.com/songsongshuo785-art/SurfSave/releases/tag/v0.8.35) 取得 ARM64 包，单独放到下方 `$old` 指向的位置。按 [SIGNING.md](../SIGNING.md) 验证签名，并核对 SHA-256 为 `339c7ecd80415d338e2e772dbac5a838f1fa43f09fdfcc92ec38f2cc33a59f68`。不要把旧包放入正式候选目录。

```powershell
$base = 'tmp/r7-control/app/build/outputs/apk/diagnostic/app-arm64-v8a-diagnostic.apk'
$out = 'tmp/r7-keep/app/build/outputs'
$apk = "$out/apk/diagnostic/app-arm64-v8a-diagnostic.apk"
$old = 'tmp/r7-reference/v0.8.35/app-arm64-v8a-release.apk'
$aapt2 = "$env:ANDROID_HOME/build-tools/36.0.0/aapt2.exe"
$readelf = "$env:ANDROID_HOME/ndk/27.3.13750724/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-readelf.exe"
python -B -X utf8 scripts/report_apk_size.py $apk --reference $base --aapt2 $aapt2 --readelf $readelf
if ($LASTEXITCODE -ne 0) { throw '包体或资源对照未通过' }
python -B -X utf8 scripts/check_apk_contracts.py $apk --reference $base `
    --mapping "$out/mapping/diagnostic/mapping.txt" --previous $old
if ($LASTEXITCODE -ne 0) { throw 'DEX 兼容性对照未通过' }
```

使用 `report_apk_size.py --cli-aar` 和 `--kit-aar` 分别传入本机已解析的两个 AAR 可以复核库归属。脚本测试使用 `python -B -X utf8 -m unittest discover -s scripts/tests`。历史数据测试随 `:app:testDiagnosticUnitTest` 运行。

## 6. 处置与回退

本阶段只增加开发验收脚本、实验规则、测试和文档。正式工程没有引用实验规则。回退时对 R7 提交执行 `git revert` 即可，不动现有数据库和用户文件。若后续计划启用 R8、改资源裁剪、删除库或历史目录、改变旧库支持范围、调整签名或对外发布，请先分别列出范围和回退方案确认。正式验收前保留 [R6 的依赖评估](refactoring-r6-modules.md) 和 R0 中的历史材料。
