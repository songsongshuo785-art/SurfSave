# 原生构建和依赖方向的变更约束

本规范适用于 R1a、R1b、R1.5，重构前状态见 [R0 基线](../refactoring-r0-baseline.md)。

## R1a 的验收边界

- 正常构建从源码编译，所有可变 Go 模块、vendor、原生库及规则输出仅写入当前模块 buildDirectory。支持 SURFSAVE_APP_BUILD_DIR。构建成功、失败、跳过及导出后均不得恢复、暂存或覆盖用户的源码和原生库。
- 解析一次 Go 可执行文件。显式配置不可用时报告错误，未指定时按 PATH 查找。禁止隐式切换工具链。正式候选使用与 CI 一致的精确 Go 版本，开发编译记录实际版本。离线源构建复用跟踪的 vendor，核实 AndroidLibXrayLite 锁定输入。
- 每个 ABI 只接入一份 Go 库。快速构建验证四 ABI 的完整来源组与 ELF 架构。开发机旧库只允许在已核验的整组哈希下用于本地诊断。正式候选必须从源码构建。
- 保留 [签名流程](../../SIGNING.md)、候选和晋级脚本、历史版本解析、五包文件名、版本码偏移、签名身份和单次构建。以脚本合约测试、隔离构建和失败用例验证，不发布新版本。

## R1b 的验收边界

- 离线制品包含四 ABI 的 Go 和 Rust 库、双引擎快照及快照清单。另有独立的制品清单，记录来源提交、原生源码与工具链、逐文件大小与 SHA-256。通过制品外的可信 SHA-256 固定整包。
- 显式选择制品后，Android 编译、单测、lint 与打包不可要求 Go、Cargo、Rust 或 NDK 编译器。离线模式仍需 Android SDK、JDK 与预热的 Gradle 依赖。
- 缺件、多件、混合 ABI、错误 ELF、来源不符、路径越界、快照版本或摘要错误均停止构建。不得自动下载、重新编译、混用旧输出或向正式候选注入离线库。切换模式不需要 clean。
- 生成的离线包不修改正式 Release manifest 或发布资产。验收比较同一来源的库和规则字节，不比较带时间戳的 APK 整体哈希。

## R1.5 的验收边界

- 移除 R0 清单中九个文件对 UI 的反向引用。保留现有装配入口，不通过类名字符串或新的转发层绕开依赖检查。
- 保留会话与迁移 JSON、旧偏好键和枚举值、格式身份、代理配置、页面分类、广告降级、通知 Intent 语义及异步缩略图所有权。
- 禁止改动选择与下载策略、Room 版本或用户可见行为。验证正反例、全量测试和构建后检查受保护路径。每阶段独立提交，按提交逆序回退，原生库归档独立保存。

## R1.5 实施后的包边界

| 入口 | 数据或依赖方向 | 需要保护的契约 |
|---|---|---|
| PlaybackPositionStore | `data/local/model/SavedPlaybackPosition` | 毫秒值、恢复策略及原有存储键 |
| ProxyService | `util/network/SecureDnsProvider` 及 DnsStampHelper | 四个枚举名与 URL、DNS Stamp 解码 |
| FormatIdentity | `util/media/MediaUrlIdentity` | 只按原策略规范 URL，保留路径及查询值的大小写 |
| TelegramPostResolver | 与浏览器共用 `util/network/BrowserUserAgent` | 保留移动端和桌面端 UA |
| SurfSaveRuleEngine | `contentblock` 内的规则提供者与降级过滤器 | 保留旧规则资源、用户规则和 ServiceWorker 差异 |
| VideoUtils | 与拦截器共用 `util/media` 的分类器、响应头文件名解析、内容类型及请求来源 | 保持媒体、图片和清单判定顺序 |
| BrowserThumbnailPersistence | UI 判断标签所有权，存储层通过 suspend 保存并回收文件 | 仅当前标签、URL 和位图一致时接收，拒收及取消须清理孤儿文件 |
| SharedPrefHelper | `data/local/model/BrowserSessionTab` 供存储与迁移共用，BrowserSessionMapper 处理 UI 转换 | 保留旧键和字段，首页参与索引但不写入标签列表 |
| NotificationsHelper | `NotificationIntentFactory` 的实现由 UtilModule 提供 | 每次生成新 Intent，保留目标 Activity、请求码、任务 ID、文件名、按钮动作和 flags |

### 新增代码规范

- 新拆出的领域模型、Coordinator、Controller 和 Repository 使用不可变状态。用 `val`、只读集合或快照，禁止把内部可变集合或可变状态容器交给外部写入。状态变化交由单一所有者发布。
- 单次异步操作使用 `suspend`，连续数据使用 `Flow`，可观察页面状态对外只暴露 `StateFlow`。由调用方或已有生命周期所有者管理协程，取消要向上传递。纯同步规则不需要增加协程。
- 禁止新增 RxJava、`ObservableField` 和 XML DataBinding 表达式。既有 DAO、Retrofit、Worker 和旧视图在原有边界兼容。新 Controller 不持有 Fragment、ViewBinding 或 Activity。改用 ViewBinding 或已有 UI 渲染入口更新视图。
- 生产代码只有 UI、自有 DI 装配入口和既有 `util/fragment/FragmentFactory.kt` 可引用 UI。不得把业务逻辑移到 DI 来规避检查，禁止用反射、字符串类名或 UI 类型别名转发依赖。
- 保留 RxJava、kapt、已存在的 DataBinding 表达式和历史目录。后续清退按调用清单独立确认。

### 合并前检查

在仓库根目录执行。下面的基线提交为 R1.5 的父提交。后续变更检查改用对应变更的起点。源码归档没有 Git 时，可去掉 `--base` 单独检查依赖方向。

```powershell
python -B -X utf8 scripts/check_architecture.py --base 16f2f29
python -B -X utf8 -m unittest discover -s scripts/tests -v
```

迁移带注入注解的类型时，分别在旧输出目录增量编译和空目录编译。使用 `--diagnostic-apk` 检查生成包中的旧 JVM 类型以及 Dagger 工厂。切换自定义输出目录时要成对指定独立的 `--project-cache-dir`，避免不同目录共用任务历史。

全量扫描 Kotlin 和 Java 生产源码中的 UI 导入及全限定引用，包含注释和字符串。增量检查扫描新增的 Kotlin、Java 及布局 XML 行，含已暂存、未暂存和未跟踪文件。此检查基于文本，评审时仍要检查可变集合泄漏、生命周期、取消语义与类型别名。按[构建指南](../native-build.md)使用同一个原生模式跑全量单测、Diagnostic 打包和 lint。

## R6 模块实验的验收边界

- 只在项目 `tmp/` 的新目录生成副本。仅复制已跟踪的编译输入、资源、测试、历史 schema 和原生指纹所需的 Go、Rust、规则源码。排除原生预构建目录、签名材料、开发机配置、已有构建输出、Git 元数据和归档。使用系统 Android SDK 和已核验的 R1b 离线包。
- 以同一父版本为基线。对比原有 `:app` 和增加 `:core:model`、`:core:storage`、`:feature:contentblock`、`:feature:downloader` 的候选。分组必须实际编译原有实现，不能用空模块代替。保留包名、可见性和 JNI 名。暂时留在应用的装配、生命周期、共享状态和反向依赖如实登记。
- 分开记录首次编译、预热后的配置、无变更、主应用实现变更、下层实现变更。交替运行，固定 JDK、Gradle、离线输入、版本码和并发数，禁用构建缓存，核对任务执行情况和输出。比较多次测量中位数，不能只选最快一次或把首次下载时间当增量收益。
- 只有业务行为、持久化、ABI 和回归均满足要求且常见编辑有稳定收益时才考虑把候选推广到主工程。收益局限于少数文件或需要扩大可见性时保留原有构建结构。删除旧目录、依赖、类或更改发布流单独列项确认。

[实验数据、复验步骤和待确认清单](../refactoring-r6-modules.md) 记录了本轮保留单模块的依据。

## R7 包体与压缩实验的验收边界

- 使用 [R6 实验工具](../refactoring-r6-modules.md) 生成隔离副本。相同父版本、编译输入、JDK、原生包、ABI、工程版本和构建参数。只在副本的 Diagnostic 变体启用 R8 和实验规则。基线、原规则、补充规则、资源缩减四组分别测量，失败按真实阶段记录。生产签名、Release、APK 命名、正式规则、依赖和发布脚本保持不变。
- 以 APK 压缩后的条目字节和容器开销对账。两套 FFmpeg、共享 C++、其他原生库、DEX、资产和资源分别计量。核实 AAR 成分、ABI 和运行时需要的库名，不把整个依赖体积视为可直接删除的收益。
- 对照同 ABI 工程包，确认原生库与资产内容未变。静态检查 DEX 定义、原生入口及回调、WebView 桥注解、Worker 和 Room 构造器、Gson 字段与泛型、枚举与生成序列化器。实验规则仅针对有证据的运行时契约，不允许全局忽略缺类。静态核验不能替代真机行为验收。
- 真机升级、旧任务恢复、浏览器与原生回调、拦截规则、设置与迁移、播放、下载、合并及存储验证通过且获得授权后，才可考虑更改发布配置。只保留正式签名流程产生的候选用于正式验收。实验中的压缩包均不分发，不用于安装测试。
- 最终内部工程包单独从当前源码编译 Go 与 Rust，使用原有 `exportDiagnosticApks` 导出，核对包名、版本、ABI、证书、既有发布制品和历史原生库。报告中记录实验边界、复跑与回退方式。

### R7 调试标记的对照

构建器明确提示可调试的 Diagnostic 会禁用代码优化和混淆。保留原始调试对照，另在无签名资料的实验副本内为 Diagnostic 设置 isDebuggable=false，分别运行未压缩基线、原规则、补充规则及资源缩减。每项与调试标记相同的基线比较。构建任务限于 assembleDiagnostic。即使关闭调试，实验仍不等同于正式候选。实验 APK 不导出、不安装、不发布。真实工程的调试开关与导出行为不动。

### 随 DEX 生成的 ART 性能配置

只有构建器生成的 assets/dexopt/baseline.prof 和 baseline.profm 随 DEX 变化。按同组一致存在、成对、格式版本、长度、DEX 名称、ZIP 校验值和方法或类型表规模分别核验，记录两者摘要并单列表内字节。其它资产及原生库继续逐文件对照 SHA-256，不能通过排除整个目录放宽校验。

[包体比较、压缩规则与旧数据验证](../refactoring-r7-size.md) 覆盖 6 组隔离构建、每组 5 个 APK 和现有 Room 表结构回归。
