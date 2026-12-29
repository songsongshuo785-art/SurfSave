# 原生构建与本地验证

以下命令在仓库根目录使用 PowerShell 执行。Android 端需要 JDK 21、Android SDK 与项目 Gradle Wrapper。联网准备好依赖后，可按模式选择原生库来源。默认输出在 `app/build/`。若需隔离一次构建，请同时指定 `-PSURFSAVE_APP_BUILD_DIR=build/local-check` 和 `--project-cache-dir .gradle/local-check`，后续对该目录的调用沿用这两个参数。不同输出目录使用不同项目缓存。共用项目缓存切换输出目录时，Gradle 可能清理上次输出或者在切回旧目录后保留过期的编译文件。需长期保留的开发包请复制到 Gradle 管理范围外并核对 SHA-256。正式候选始终遵循原发布脚本。

| 构建方式 | Go 与 Rust 来源 | 用途 |
|---|---|---|
| 默认 | Go 源码和 Rust 源码，联网准备锁定的 Xray 依赖 | Diagnostic 和正式候选 |
| `--offline` | 仓库的 Go vendor，Rust 依赖取本机 Cargo 缓存 | 本地源码验证 |
| `-PSKIP_GO_BUILD=true` | 校验仓库中的四份 Go 库，仍从源码构建 Rust | 日常开发和单测 |
| `-PNATIVE_BUNDLE` 和独立的 SHA-256 | 已核验的完整四 ABI 原生库与规则引擎 | 无 Go/Rust 环境开发 |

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

## 不安装 Go 和 Rust 的离线开发

离线包只供开发与 Diagnostic 验证。准备 JDK 21、Android SDK、Gradle Wrapper 及可离线使用的依赖缓存。无需安装 Go、Rust、Cargo 或自行调用 NDK 编译器。源码目录仍用于核对原生输入。制品从可信维护者的独立归档取得，仓库内不提交 ZIP。应通过已核实的其他渠道确认 SHA-256，同目录的校验文件只方便传递，不能保证来源可信。

```powershell
$bundle = (Resolve-Path '.\surfsave-native-<来源提交前12位>.zip').Path
$sha = '<从可信记录独立取得的64位SHA-256>'
$native = @(
    "-PNATIVE_BUNDLE=$bundle", "-PNATIVE_BUNDLE_SHA256=$sha",
    "-PSURFSAVE_APP_BUILD_DIR=build/local-offline", "--project-cache-dir", ".gradle/local-offline"
)
.\gradlew.bat --console=plain --offline @native :app:verifyNativeBundle
.\gradlew.bat --console=plain --offline @native :app:testDiagnosticUnitTest :app:assembleDiagnostic :app:lintDiagnostic
```

路径可以是绝对路径或相对仓库根目录的路径。不要叠加 `SKIP_GO_BUILD`。切换到源码模式时同时去掉这两个参数。解包到当前模块 `buildDirectory/generated/native-bundle`。只接入已验证库与规则快照，保留普通资源目录。未使用的源码构建输出不会混入。校验失败不会使用上次结果或自动下载。Release、`exportDiagnosticApks` 与再次导出原生包均拒绝该模式。

### 维护者制作

先提交原生输入及脚本。用 CI 同版本 Go、Rust 与 NDK 并准备好全部依赖。在仓库根目录执行以下命令，默认输出在 `app/build/outputs/native-bundle/`。保留 ZIP 和独立的摘要记录，复制到仓库以外的版本归档。正常构建或 `clean` 不应影响原件。

```powershell
.\gradlew.bat --console=plain :app:exportNativeBundle
# 使用上文已核实的 $bundle 和 $sha，运行真实 Gradle 正反例
python -B -X utf8 scripts/verify_native_bundle.py $bundle $sha
```

[导出与校验脚本](../gradle/native-bundle.gradle.kts) 依赖源码编译、Rust 测试与规则基准。ZIP 恰有以下 12 项。

- `manifest.json` 记录清单版本、完整来源提交、原生输入摘要、工具链、11 个负载文件的长度与 SHA-256。
- `jniLibs/<abi>/` 提供四架构的 `libgojni.so` 与 `libsurfsave_content_block.so`。Rust 库按 APK 的处理方式预先剥离符号。使用时检查 ELF 的类、端序、共享库类型和机器码。
- `assets/contentblock/` 提供 `engine-full.dat`、`engine-context-free.dat` 与 `engine-manifest.json`。校验规则原文、清单摘要、引擎版本、缓存键和双快照长度及摘要。

外部 SHA-256 绑定整包与来源提交。兼容性校验按 Go 模块和 vendor、Rust 源码与锁、原生构建脚本、规则及工具版本计算，文本 CRLF 规范到 LF。仅 UI 改动可以继续使用同一份包。更改原生输入后应重新导出并单独核实新哈希。规则清单与实际原文摘要必须逐字节一致。此流程独立于正式候选发布清单。

## 增量编译验收

迁移带 `@Inject` 的类型后，KSP 会变更生成工厂的包路径。Java 编译任务跟踪这份生成源码路径清单，并在当前 javac 输出内核对已不存在生成源的 Dagger 类。升级前已打出的包需要重新构建。对最终 Diagnostic APK 执行依赖与旧类型检查，避免只检查源码漏掉字节码残留。

```powershell
$apks = Get-ChildItem -LiteralPath 'build/local-offline/outputs/apk/diagnostic' -Filter '*.apk'
if (-not $apks) { throw '找不到 Diagnostic APK' }
foreach ($apk in $apks) {
    python -B -X utf8 scripts/check_architecture.py --diagnostic-apk $apk.FullName
    if ($LASTEXITCODE -ne 0) { throw "检查失败 $($apk.Name)" }
}
```

## 发布与回退

`exportDiagnosticApks` 要求从源码构建，仅生成内部工程包。正式发布遵循 [SIGNING.md](../SIGNING.md)。保留候选脚本解析的版本常量、四个 ABI 与通用包的文件名和版本偏移。禁止在完成验收后重新打包或签名。跳过 Go 的 Release 会直接失败。

源码和预构建模式切换时，移除或加上相应参数即可。排查旧输出可使用新的隔离目录，无需还原工作区原生库。回退重构时按逆序为每阶段追加反向提交。退回旧版构建脚本后，旧导出任务会改写受跟踪库，请先查阅 [R0 保全说明](refactoring-r0-baseline.md)。
