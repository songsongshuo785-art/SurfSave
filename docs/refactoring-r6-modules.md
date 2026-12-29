# R6 Android 模块粒度实验

## 决定

主工程继续使用 `:app`。五模块副本能缩短下层实现的编译时间，但当前可以独立编译的代码约占 2.38%，常改的应用层没有稳定收益。Windows 常驻构建还复现了库 JAR 占用问题。暂不改动 `settings.gradle.kts`、正式依赖或源集，后续可在相同脚本上重新测量。

本次核对 `5accaec069b1` 的 384 个主源码文件，共 62,190 行（包含空行与注释）。两个副本均来自 4,179 个相同的 Git 输入，按相对路径和原始字节 SHA-256 汇总为 `c3fda234ced535e3be0fc78b3dcc5a1d344fbeff304bd32b4024cbddf9b40500`。复制时已排除开发机配置、签名材料、已有构建产物和源码目录内的预构建库。五模块实验额外生成库构建脚本和最小清单。

## 实验中分开的实现

| 候选库 | 原目录文件 / 行 | 目录外项目导入数 | 候选文件 / 行 | 实际抽取和剩余依赖 |
|---|---:|---:|---:|---|
| `:core:model` | 6 / 262 | 2 | 6 / 293 | 浏览器标签、代理、播放位置等及显示名工具。依赖 Room `VideoInfo` 的模型留在应用 |
| `:core:storage` | 10 / 1,804 | 22 | 2 / 106 | 文件名清理与存储选择值。目录选择接口、`FileUtil` 结果类型、MediaStore 和注入仍由应用持有 |
| `:feature:contentblock` | 21 / 4,205 | 6 | 5 / 359 | 规则模型、引擎接口、资源分类、Rust 桥接及实现。管理器仍需偏好、日志、浏览器契约及装配 |
| `:feature:downloader` | 46 / 10,366 | 38 | 7 / 722 | 重试、编解码分类、控制标记、停止原因和三个 Java 模型。队列和 Worker 仍需 Room、通知、存储、代理及应用装配 |

完整文件清单在 [refactor_lab.py](../scripts/refactor_lab.py) 的 `MODULES`。原目录统计不包含目录外一同移入的辅助类。导入数只统计去重后的显式项目导入，不代表完整依赖图。三个源文件在声明边界拆分，保留包名和 `internal` 可见性。四个库合计 20 个文件、1,480 行。整套领域逻辑尚未迁出应用模块。

统计主源码目录截至基线的 83 次非合并提交，61 次仅涉及候选外文件，20 次同时修改两侧，2 次只涉及切割文件。逐项复核 `b6bcbb9eeb08`、`0a8494db2f18` 均改动 `FileUtil` 的发布部分，未改被抽取的 `FileNameCleaner`。按当前路径没有只修改候选部分的提交。此统计受历史移动和批量提交影响，不能直接推算 IDE 单次保存的频率。

## 编译对照

主机为 Windows，Microsoft OpenJDK 21.0.11、Gradle 8.14.3、AGP 8.13.2、Kotlin 2.2.10、两个 worker。固定工程版本码 1798550000 与已核验的 R1b 离线包，预热依赖缓存。使用 `--offline --no-build-cache --profile`，每个副本有独立项目缓存。测量目标是 `:app:compileDiagnosticKotlin`。首次为新项目目录各一次，未清除主机的依赖、操作系统或脚本缓存。

配置行取 `help` 的 Gradle Profile 中 `Configuring Projects`，其余取完整命令墙钟秒数。每个增量场景交替以单模块、五模块先运行，四轮取中位数。每次只切换一个真实方法体，逐轮核对目标编译任务和两个交替的 class 摘要。改动保持公开签名不变，API 变更、批量改动和 IDE 同步不在此样本内。

| 场景（秒） | 常驻单模块 | 常驻五模块 | 独立进程单模块 | 独立进程五模块 |
|---|---:|---:|---:|---:|
| 首次编译（单样本） | 69.854 | 69.376 | 135.282 | 146.267 |
| 项目配置 | 0.1685 | 0.273 | 3.222 | 3.571 |
| 无变更 | 8.241 | 9.061 | 17.452 | 18.894 |
| 设置 SettingsCatalog | 13.279 | 14.2635 | 103.0695 | 102.438 |
| 模型 Proxy | 17.95 | 8.6055 | 116.406 | 21.9815 |
| 存储 FileNameCleaner | 18.6125 | 9.138 | 121.473 | 21.673 |
| 拦截 BrowserResourceTypeResolver | — | — | 116.4805 | 40.523 |
| 下载 DownloadRetryPolicy | — | — | 106.277 | 22.936 |

常驻组保留 42 次完整可比记录。第二次改动拦截模块时，`:feature:contentblock:bundleLibCompileToJarDebug` 无法覆盖 `classes.jar`，间隔重试仍失败。Windows Restart Manager 显示持有者是已有的 Gradle 常驻进程。未停止共享进程。拦截场景只有第一对记录，未算中位数。下载场景未运行。前期探索中 AndroidX Core 要求本机未缓存的旧 lifecycle 版本，下载候选仅为 `@NonNull` 引用已有的 `androidx.annotation:annotation:1.9.1`（仅编译期），探索的失败和重跑均不计入对照。

独立进程组在新目录用 `--no-daemon -Pkotlin.compiler.execution.strategy=in-process` 完成 58 次测量。每次重新启动进程改变了增量编译成本，两列只在本组内比较。四个下层场景每个四轮，五模块均执行目标库编译，应用编译任务为 `UP-TO-DATE`。应用层改动要求两边都编译 `:app`。

为排除仅拆文件产生的影响，在新的单模块和五模块副本中都把 `FileNameCleaner.kt` 独立成文件，先比较源码摘要，再执行两次首次编译和四轮交替改动。独立进程下两组中位数分别为 123.7205 秒和 22.548 秒。隔离库在文件布局相同的条件下仍然有收益。

五模块副本另跑 `:app:testDiagnosticUnitTest` 和 `:app:assembleDiagnostic`。169 个测试类、952 项测试，失败、错误和跳过均为 0，输出四个单 ABI 包和一个通用包。五包的原生库和资产内容摘要与基线逐项一致。ARM64 对照核对 44 个关键类、18 个生成序列化器和 212 个持久化字段，未发现差异。与单模块相比，每个包增加 19,797 至 19,841 字节。ARM64 的 DEX 类总数从 26,128 变为 26,129，库新增四个 R 类，少了三个编译器合成类，内部 URL 扩展方法的文件类从 `ContentBlockModelsKt` 变为 `ContentBlockUrlsKt`。主源码保持原有文件类。设备端行为尚未验证。

## 可复验步骤

需 Python 3.11 或更高、JDK 21、Android SDK、本机已有的包装器和 Gradle 依赖缓存。先按[原生构建指南](native-build.md)核对离线包。脚本在仓库根目录运行，拒绝重用已有目标。R6 的提交与实验基线有相同应用输入。后续业务修改会产生不同摘要，应随报告记录。

```powershell
$bundle = (Resolve-Path -LiteralPath 'SurfSave-archives/R1b/16f2f2928785/surfsave-native-16f2f2928785.zip').Path
$hash = '898edc85db49acbf0fea3a7fb9fe0c39de592c44f95ac269dd76d5f995a5a6f2'
python -B -X utf8 scripts/refactor_lab.py --inventory
python -B -X utf8 scripts/benchmark_modules.py r6-fresh $bundle $hash --single-use
python -B -X utf8 scripts/benchmark_modules.py r6-split $bundle $hash --single-use --storage-control
python -B -X utf8 scripts/benchmark_modules.py r6-warm $bundle $hash
```

输出位于项目 `tmp/<实验名>/`，其中 `inputs.json` 固定输入，`samples.jsonl` 按执行顺序保留逐次任务、配置时间和 class 摘要，完整实验才输出 `summary.json`。失败时应保留对应日志，另起目录复验。要单独核对候选全量回归，可以从项目根目录运行下列命令。

```powershell
python -B -X utf8 scripts/refactor_lab.py r6-check --grouped
if ($LASTEXITCODE -ne 0) { throw '副本生成失败' }
Push-Location -LiteralPath 'tmp/r6-check'
try {
    & "$env:JAVA_HOME/bin/java.exe" '-Djava.awt.headless=true' -classpath gradle/wrapper/gradle-wrapper.jar `
        org.gradle.wrapper.GradleWrapperMain --offline --console=plain --no-daemon --no-build-cache `
        --max-workers=2 --project-cache-dir cache '-Pkotlin.compiler.execution.strategy=in-process' `
        '-PTEST_BUILD_CODE=1798550000' "-PNATIVE_BUNDLE=$bundle" "-PNATIVE_BUNDLE_SHA256=$hash" `
        :app:testDiagnosticUnitTest :app:assembleDiagnostic
    if ($LASTEXITCODE -ne 0) { throw '五模块回归失败' }
} finally {
    Pop-Location
}
```

## 保留清单和后续门槛

以下仅列评估项，删除前逐项确认。回退实验工具用 `git revert` 逆序回退对应提交。实验副本与真实工程隔离，核实归属后可以移除新建副本，保留报告。

| 路径或对象 | 现状与需要先验证的影响 |
|---|---|
| `app/build.gradle.kts` 与 `gradle/libs.versions.toml` 的 workMultiprocess | 没有直接调用 Remote Worker，五份合并清单仍声明未导出的 RemoteWorkManagerService，没有自定义进程。移除将改变组装清单，需对比依赖图、重启恢复和后台调度 |
| 同上，workRxjava3、legacySupportV4 | 未见直接 RxWorker 或 androidx.legacy 调用。移除可能改变传递依赖，需独立比较 release 与 diagnostic 的依赖图、清单、通知与旧系统行为 |
| RxJava、kapt、DataBinding | Room、Retrofit 和旧界面仍有直接调用，需先迁移调用方并验证注入和生成代码，保留现有键及恢复行为 |
| Java 下载模型、旧兼容入口与历史 schema | 状态编号、文件类型和旧任务依赖这些契约。清理前核对旧数据、类名、迁移和 APK 升级 |
| Go vendor、旧规则和原生预构建目录 | 继续执行 R1 的离线、来源与 Kotlin 降级约束。切换规则或构建来源需独立验证和回退 |

优先把共享日志和存储结果类型从应用装配中分离，再选择能容纳真实业务变更的连续边界。只有在常用开发环境能反复增量编译、收益覆盖常改路径、依赖没有反向流入且业务回归通过时，再讨论推广。依赖、历史目录和发布链路均保持原样。
