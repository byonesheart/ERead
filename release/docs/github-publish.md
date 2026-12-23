# GitHub 源码与版本发布

仓库：https://github.com/byonesheart/ERead

除脚本执行时注明的工作目录外，下文项目文件路径均相对仓库根目录。

## 上传源码

项目使用仓库中已有的 GPL v3 许可证。Android 工程位于 `app/`，Windows 开发目录为 `windows/`，安装包与共用说明位于 `release/`。源码、测试、构建脚本、说明、作者头像及作者提供的赞赏码可一起提交；`app/.tools/`、构建目录、安装包、个人书籍、密钥和本机路径配置由根目录 `.gitignore` 排除。Windows 开发交接文档 `release/docs/windows-handoff*.md` 仅保留本地，不再跟踪，也不放入发布源码包；此次不改写过去的提交历史。

在项目根目录打开 PowerShell：

```powershell
git status
git push -u origin main
```

首次推送若没有 GitHub 登录记录，Git Credential Manager 会打开浏览器。需要你本人登录 **byonesheart** 并完成 GitHub 授权或双重验证；不要把密码、验证码或访问令牌粘贴到聊天、源码或远程地址中。之后可复用系统凭据管理器中的登录记录。

后续修改的正常提交方式：

```powershell
git add -- AGENTS.md README.md .gitignore app release
git commit -m "Describe the change"
git push
```

推送前检查 `git status` 和暂存差异，确认未包含自己的文件及凭据。安装包使用 Releases 发布，无需提交到 Git 历史。

## 发布可检查的 Android 新版本

### 默认先发布测试版

后续每次 Android 更新都先发布 GitHub 测试版。普通的“发布／上传更新”按测试版处理；只有明确要求发布正式版，才更新正式渠道与网盘。测试版使用带 `beta` 的版本名，`versionCode` 全局递增；GitHub Release 必须设置 `prerelease: true`、`make_latest: "false"`，APK 与源码附件核验完成后再公开。

测试版**不上传百度、夸克或其他网盘**，不改 README 的正式下载链接、不改 `update.json` 与 `release/update.json`。测试渠道独立使用根目录 `update-preview.json`，沿用正式清单的版本号、版本名、下载地址、Release 地址及更新说明字段，并设置 `prerelease: true`、`mirrors: []`。它只在相应 GitHub 测试版和安装包已公开、摘要和大小验证通过后更新；未发布前不要生成宣告新版本的清单。测试 APK 同样使用原签名、不可调试的 Release 构建。

正式版发布前确认对应更新已经发布过测试版。正式包必须再增加 `versionCode`，使已安装测试版的设备也能升级；保留已有测试标签及附件。下文的网站与网盘步骤仅适用于正式版。

### 正式版更新与发布

从 1.11.22 起，Android 软件优先从作者网站检查版本；网络、HTTP 或清单校验失败时才回退到 GitHub：

https://byonesheart.beer/api/update/eyue

网站接口读取本仓库 `release/update.json`，节点缓存最长约十分钟。发布时仍须同步两个仓库清单；旧版客户端继续访问以下兼容入口，不可移除：

https://raw.githubusercontent.com/byonesheart/ERead/main/update.json

版本依据 Android 的 `versionCode` 比较，不自动下载或安装。先准备并测试对应安装包，再发布更新信息：

1. 在仓库根目录下的 `app/app/build.gradle.kts` 增加 `versionCode`，设置 `versionName`。
2. 从 `app/` 工程目录执行 `scripts/build.ps1 -Tasks @('assembleRelease','lintRelease')`（仓库根路径为 `app/scripts/build.ps1`），使用原签名密钥为 `app/build/outputs/apk/release/app-release-unsigned.apk` 签名，汇总为仓库 `release/android/ERead-版本-release.apk` 并核验不可调试属性及签名；发布源码包也存放于 `release/android/`，设备测试包保留在 Android 模块的构建目录。
3. 明确要求发布正式版后，打开 [创建 Release](https://github.com/byonesheart/ERead/releases/new)，填写正式标签、名称及核心更新日志，上传对应 APK 后发布，同时更新网盘内的安装包。
4. 更新共用目录中的 `release/update.json`，同步根目录 `update.json` 兼容副本和 `release/docs/releases/update-版本.json` 版本记录；同时更新 `release/README.md`、`release/CHANGELOG.md` 及 Release 说明，再提交并推送。清单中的版本、Release 页面、APK 下载链接和 `mirrors` 网盘链接及提取码必须与实际发布内容一致。

当前 `1.12.1` 正式版使用 versionCode **134**，对应标签为 `v1.12.1`，附件名为 `ERead-1.12.1-release.apk`；源码附件为 `ERead-1.12.1-release-source.zip`。上一版 `1.12.0` 正式版使用 versionCode **130**。此前的正式版和测试构建保留，不改写旧标签或附件。

本版清单见 [update-1.12.1.json](releases/update-1.12.1.json)，[共用更新清单](../update.json) 与 [根目录兼容清单](../../update.json) 在安装包公开后同步。发布时先上传安装包、源码包并发布 Release，确认附件完整后，再推送主分支的新清单，避免提前宣告尚未发布的安装包。GitHub 登录授权有效时，可自动完成这套流程。网盘使用已授权的上传分享工具，将 APK 存入百度和夸克的 `/项目/E阅`，百度提取码为 `READ`，校验实际分享结果后同步根目录 `README.md` 的下载表、Release 和更新清单。

文档与许可证副本位于 `release/docs/`，共用图片位于 `release/assets/`，宣传原始素材位于 `release/marketing/`。Windows 安装包使用 `release/windows/`，并需另行设计平台与架构明确的更新清单；不要将 Android 清单中的 APK 链接替换为 Windows 产物。

`changelog` 只写核心功能变化，并以“更多功能请自行体验。”结尾；软件内通过「更新日志」按钮进入本次更新页。检查更新接受本仓库的 HTTPS Release 页面和 APK 链接，以及百度网盘、夸克网盘的 HTTPS 分享链接，不自动下载或安装。

## 安装签名

正式下载使用不可调试的 **Release 构建**。为保持覆盖升级兼容，签名证书仍沿用最初的 Android Debug 证书；Release 构建不等于更换证书。Gradle 生成的 Release APK 默认未签名，公开前须用原密钥签名并验证。现有设备覆盖安装需要使用相同签名；换电脑或使用 CI 新生成的调试密钥，可能无法覆盖以前安装的版本。请私下保留原签名密钥；任何签名私钥、密码或凭据都不要上传至公开仓库。未来改用发布签名时，需另行安排安装迁移。
