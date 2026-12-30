# 仓库目录与制品管理

根项目只包含 `:app`。查看业务代码从 `app/src/main/` 进入，运行测试从相应的源集进入。构建生成的目录可能再次出现相同的包名和架构名。

## 目录归属

| 路径 | 归属与约束 |
|---|---|
| `app/src/main/java/com/myAllVideoBrowser/` | Kotlin 与 Java 生产代码。界面在 `ui/`，数据层在 `data/`，注入在 `di/`，迁移、内容拦截和代理分别在 `migration/`、`contentblock/` 和 `v2ray/` |
| `app/src/main/res/` 与 `app/src/main/assets/` | Android 资源和随包数据。夜间、平板、密度等限定目录有独立的匹配规则。规则文本与清单需一起验证 |
| `app/src/debug/`、`app/src/test/`、`app/src/androidTest/` | 调试实现、本机测试、设备测试。允许和主源集镜像包名 |
| `app/schemas/` | 按历史数据库类全名和版本导出的 Room 结构。保留各代记录，迁移遵循[数据约定](data-migration.md) |
| `app/src/main/go/builder/` | Go 入口、依赖锁定文件和可离线编译的 `vendor/`。完整源码构建在隔离副本准备依赖 |
| `app/src/main/rust/contentblock/` | Rust 源码及 Cargo 清单。使用 Gradle 任务构建。直接运行 Cargo 时把 `--target-dir` 指向项目 `build/` 的专属子目录 |
| `app/src/main/jniLibs/<abi>/libgojni.so` | Git 管理的四架构快速构建输入。开发构建按 `gradle/go-prebuilt.sha256` 核验整组，正式候选从源码编译 |
| `gradle/`、根目录及 `app/` 的 Gradle 文件 | Wrapper、依赖版本与构建脚本。保留发布脚本读取的版本常量及其行格式 |
| `scripts/`、`.github/scripts/`、`.github/workflows/` | 本地工具及其测试、候选校验、CI 和签名发布流程。正式发布见 [SIGNING.md](../../SIGNING.md) |
| `images/`、`screenshots/`、`fastlane/metadata/android/` | README 图片、应用截图与商店元数据。用途不同，调整路径需检查所有引用 |
| [docs/](../README.md) | 中文首页、隐私说明、第三方声明、[开发指南](index.md)与历史报告。贡献指南和安全说明放在 [GitHub 项目目录](../../.github/) |

## 功能入口

下表的类名从 [应用源码](../../app/src/main/java/com/myAllVideoBrowser/) 查找。底层依赖方向和界面控制器的边界见[分层约定](native-build-and-boundaries.md)。

| 功能 | 从哪里开始查 |
|---|---|
| 浏览器和检测 | [WebTabFragment](../../app/src/main/java/com/myAllVideoBrowser/ui/main/home/browser/webTab/WebTabFragment.kt) 接入 WebView，脚本消息遵循 `BrowserBridgeContract`。`DetectionPageSession` 隔离页面，`DetectionVerificationScheduler` 调度验证，`DetectionCandidateMerger` 合并候选。站点适配在 `util/media/adapters/` |
| 播放与下载 | [MediaSelection](../../app/src/main/java/com/myAllVideoBrowser/util/media/MediaSelection.kt) 以选中格式决定请求。入队时保存单格式快照，Worker 从 Room 恢复。见[选中格式与恢复](media-selection.md) |
| 下载调度 | [DownloadQueueManager](../../app/src/main/java/com/myAllVideoBrowser/util/downloaders/DownloadQueueManager.kt) 调度任务，`DownloadExecutionWriter` 按执行令牌写入进度和终态。见[下载队列](download-queue.md) |
| 播放器 | [PlayerMediaSession](../../app/src/main/java/com/myAllVideoBrowser/ui/main/player/PlayerMediaSession.kt) 管理播放会话。地址刷新、进度和显示状态分别由 `PlayerUrlRefresh`、`PlaybackPositionSession`、`PlayerPresentation` 处理 |
| 设置 | [SettingsCatalog](../../app/src/main/java/com/myAllVideoBrowser/ui/main/settings/SettingsCatalog.kt) 管理分组、搜索与可见性。偏好读写位于 `util/preferences/` |
| 迁移 | [MigrationManager](../../app/src/main/java/com/myAllVideoBrowser/migration/MigrationManager.kt) 处理迁移流程。Room 旧库的 v4 冲突及缺少 v6、v7、v12 原始快照的限制见[迁移指南](data-migration.md) |

## 本地构建与回收

- 默认模块输出位于 `app/build/`，相对项目根目录解析的隔离构建参数使用 `-PSURFSAVE_APP_BUILD_DIR=build/<本次名称>`。每套输出搭配单独的 `--project-cache-dir`。避免在模块目录下再拼接 `app/`。新建验证副本放到 `tmp/<本次名称>/`。操作示例见[原生构建](../native-build.md)。
- 本机归档只放在根目录的 `SurfSave-archives/`，由仓库忽略规则保护。保留可用的离线原生包、最新实测内部包和精简的验收记录。内部 APK 的摘要单独记录。正式版可按发布标签和公开摘要重新下载。
- 归档和已签名候选不能作为常规清理目标。清除某个旧版本前先核实授权、实际路径、版本、校验值和保留项。只处理清单中的文件，遇到未知文件、链接或内容变化就停下核对。不要对项目根目录使用递归通配清理。不得在归档内构建。
- 回收本次产生的可再生文件前，先核验交付物和报告。保留用户文件、本地配置、共享工具缓存和独立 Git 检出目录。已签名包只从校验过的候选或公开发布页取回。未提交的二进制和旧诊断包删除后无法保证按原字节恢复。

## 版本准备

1. 对照上次正式版和已发出的内部包选择递增的版本码。基数须高于这些版本码及候选源码提交的时间戳，最大 ABI 偏移为 4。检查常量、两份 README、更新日志、项目说明和 Fastlane 英文更新记录一致。
2. 核验源码树、四份预构建库、原生源码构建、本机单测、lint、五个架构输出和发布工具测试。保留签名身份、APK 名称、数据库版本和发布工作流。清理提交与版本提交分开，以便倒序回退。
3. 本地准备不触发推送、打标签或发布。只有获准合入并同步 `main` 后才能创建正式候选。验收通过后晋级同一批字节，内部诊断包不能用于晋级。
