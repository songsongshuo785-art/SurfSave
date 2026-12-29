# 原生构建与本地验证

以下命令在仓库根目录使用 PowerShell 执行。Android 端需要 JDK 21、Android SDK 与项目 Gradle Wrapper。联网准备好依赖后，可按模式选择原生库来源。默认输出在 `app/build/`。需要保留现有 APK 时，向每次调用传入同一个 `-PSURFSAVE_APP_BUILD_DIR=build/local-check`。

| 构建方式 | Go 与 Rust 来源 | 用途 |
|---|---|---|
| 默认 | Go 源码和 Rust 源码，联网准备锁定的 Xray 依赖 | Diagnostic 和正式候选 |
| `--offline` | 仓库的 Go vendor，Rust 依赖取本机 Cargo 缓存 | 本地源码验证 |
| `-PSKIP_GO_BUILD=true` | 校验仓库中的四份 Go 库，仍从源码构建 Rust | 日常开发和单测 |

## 源码构建

使用 NDK `27.3.13750724` 和 [固定的 Rust 工具链](../rust-toolchain.toml)，包括该文件中的四个 Android target。NDK 从 `ANDROID_NDK_HOME`、`ANDROID_NDK_ROOT` 或 `local.properties` 解析。按 Gradle 参数 `-PGO_EXECUTABLE=绝对路径`、同名环境变量、PATH 的顺序选择 Go。显式指定的路径无效时会失败。默认开发最低版本为 Go 1.25.7，正式候选精确要求 1.25.7。构建中固定 `GOTOOLCHAIN=local`，同一个可执行文件用于版本检查、准备依赖、编译和读取 ELF 的 Go 版本。

```powershell
$env:ANDROID_NDK_HOME = Join-Path $env:ANDROID_HOME 'ndk\27.3.13750724'
.\gradlew.bat --console=plain :app:verifyGoToolchain :app:buildAllGoLibraries :app:assembleDiagnostic

# 离线源码构建还需要已缓存的 Gradle、Cargo 和 Rust 依赖
$env:CARGO_NET_OFFLINE = 'true'
.\gradlew.bat --console=plain --offline :app:assembleDiagnostic
```

[Go 构建脚本](../gradle/go-native.gradle.kts) 把检出目录、模块副本、vendor 及四个 ABI 的对象写入 `generated/go/`。源码模式只接入 `generated/go/jniLibs/` 和 Rust 输出。上游 AndroidLibXrayLite 固定到 `d783dc8ea75afa0ff8fc9dcd51a426a9a67f6a70`。联网模式在隔离副本准备模块，离线源码模式复用现有 vendor。两者对同一个上游入口源码做 SHA-256 校验。仓库中的 go.mod、go.sum、vendor 和 JNI 库不会被覆盖或自动还原。

## 仅跳过 Go

新检出的仓库包含四个 ABI 的预构建 Go 库，不需要另行下载。该模式要求每个文件都是目标 ABI 的 ELF 共享库，整组 SHA-256 必须同时匹配 [白名单](../gradle/go-prebuilt.sha256) 的一个来源。开发机 R0 库与 Git 库分组管理。不得拼接不同组，也不要为绕开错误而补填未知哈希。遇到差异时先保全并核对来源，或使用源码模式。更新预构建组需独立审查来源和四个哈希。

```powershell
.\gradlew.bat --console=plain -PSKIP_GO_BUILD=true :app:verifyPrebuiltGoLibraries :app:testDiagnosticUnitTest :app:assembleDiagnostic
python -B -X utf8 -m unittest discover -s scripts/tests -v
python -B -X utf8 -m unittest discover -s .github/scripts -p 'test_release_*.py' -v
```

## 发布与回退

`exportDiagnosticApks` 要求从源码构建，仅生成内部工程包。正式发布遵循 [SIGNING.md](../SIGNING.md)。保留候选脚本解析的版本常量、四个 ABI 与通用包的文件名和版本偏移。禁止在完成验收后重新打包或签名。跳过 Go 的 Release 会直接失败。

源码和预构建模式切换时，移除或加上相应参数即可。排查旧输出可使用新的隔离目录，无需还原工作区原生库。回退重构时按逆序为每阶段追加反向提交。退回旧版构建脚本后，旧导出任务会改写受跟踪库，请先查阅 [R0 保全说明](refactoring-r0-baseline.md)。
