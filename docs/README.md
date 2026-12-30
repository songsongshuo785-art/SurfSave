# SurfSave 开发文档

[English](../README.md) · [简体中文](README_ZH.md) · [贡献指南](../.github/CONTRIBUTING.md) · [安全说明](../.github/SECURITY.md) · [隐私说明](PRIVACY.md) · [第三方声明](THIRD_PARTY_NOTICES.md)

## 常用入口

| 要做的事 | 从哪里开始 |
|---|---|
| 找到业务代码、测试、构建输出和本机归档 | [目录与制品管理](project-guidelines/directory-structure.md) |
| 编译应用、核对预编译库、使用离线原生制品 | [原生构建](native-build.md) |
| 修改网页检测、播放、下载或数据迁移 | [开发指南](project-guidelines/index.md) |
| 查找页面、播放、下载、设置和迁移的代码入口 | [功能入口](project-guidelines/directory-structure.md#功能入口) · [界面回归](project-guidelines/quality-guidelines.md#界面回归) |
| 准备和验收发布版本 | [签名与候选晋级](../SIGNING.md) · [更新记录](../CHANGELOG.md) |

## 提交前检查

在 Git 工作树根目录执行。脚本只读，不会暂存、还原或清除文件。

```powershell
python -B -X utf8 scripts/check_repository.py
python -B -X utf8 scripts/check_architecture.py
python -B -X utf8 -m unittest discover -s scripts/tests
python -B -X utf8 -m unittest discover -s .github/scripts -p 'test_release_*.py'
git diff --cached --check
```

仓库检查会查看暂存区和未被忽略的新文件，核对暂存的四个 Go 库与同次提交中的 `repository` 摘要。它还会检查磁盘上的 `app/app/`。遇到异常时先核对路径和文件来源。需要验证工作目录里的预编译库时，运行 [Gradle 校验任务](native-build.md#仅跳过-go)。构建、单测、lint 和正式验收的执行范围见[质量指南](project-guidelines/quality-guidelines.md)。

## 历史记录

| 记录 | 阅读提示 |
|---|---|
| [R0 重构基线](refactoring-r0-baseline.md) | 保存当时的构建、性能、Room 和发布情况，含真机采集方法。当前构建方式见上方指南 |
| [R6 模块实验](refactoring-r6-modules.md) | 记录拆分成本与重复测量，当前保留单一应用模块 |
| [R7 包体与兼容性](refactoring-r7-size.md) | 记录隔离的 R8 和资源裁剪实验，正式配置未采用实验设置 |
