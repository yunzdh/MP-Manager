# <img src="./app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="48"> MP

一款免费开源的安卓双窗格文件管理器，专注 APK 处理，对标 MT 管理器。

本项目基于 [AbdurazaaqMohammed/MP-Manager](https://github.com/AbdurazaaqMohammed/MP-Manager) 的最新代码，在上游全部功能之上加入了脚本执行、个性化分身、中文内置等定制。

<p align="center">
  <img src="./images/Ss1.png" width="200" alt="MP 截图"> <img src="./images/Ss2.png" width="200" alt="MP 截图">
</p>

## ✨ 本版特色

### 🖥️ 脚本执行
- 两种执行方式：伪终端 / 原生 su（推荐），全屏终端，启动失败互相回退
- ROOT 勾选状态持久化，下次打开自动恢复；走全局挂载命名空间
- `.sh` / `.bash` / `.zsh` 单击直达执行对话框；`.so` 单击弹窗可执行，长按不能执行
- 带 shell shebang 的脚本无 Root、在外部存储（noexec）也能跑，解释器直接读取执行
- ELF 在原目录直跑；非 shell 解释器缺失时明确报错，不会用 sh 误执行

### 🎭 个性化分身
- 一键给 MP 生成副本：自定义**包名、应用名、图标**
- 选择图标直接调用系统相册，自动居中裁剪成 512×512
- 自动重签名并安装，副本和原版可以共存
- 入口：侧边栏 → 工具 → 个性化

### 🇨🇳 中文开箱即用
- 简体中文内置在安装包里，装上即中文，不依赖下载语言包
- 本版新增的功能全部汉化

### 📩 微信分享识别
- 分享页按内容识别 APK，`apk.1` 也认，自动恢复原名并提供安装按钮
- Root 定位原文件，目录与完整路径都对上才高亮

### 🎨 界面与体验
- 图标样式经典 / Modern / 3D 三选，Monet 取色、单色与纯黑模式
- 斜切面包屑路径栏，长文件名截断保留扩展名
- 底部工具栏超过 5 个按钮可水平滚动 / 双行 / 缩小适配
- Root 检测结果持久化并后台复检，列目录失败自动重试

### 😋 自动清理缓存
每隔 2 天将缓存自动清理

## 📦 上游已有功能

| 方面 | 功能 |
|---|---|
| 文件管理 | 双窗格浏览、高级搜索（含压缩包内）、压缩包当文件夹浏览（ZIP、RAR、zst 等）、回收站、校验值、Root / Shizuku / Dhizuku 访问、文件整理器、文件夹快捷方式 |
| 网络 | FTP / SFTP 服务端与客户端、FTPS、WebDAV、SMB、局域网发现、加密保存的连接配置 |
| 媒体 | 音视频播放器（后台迷你播放、画中画）、图片编辑、EXIF 编辑、PDF 阅读、SVG / Lottie 预览 |
| APK 工具 | 安装与签名、反编译与回编译、隐私审计、加固检测、JADX、多 DEX 浏览、DEX / ARSC 编辑、清单快速修改、AAPT2 优化、LSPatch、IL2CPP Dumper、原生库补丁 |
| 编辑器 | 语法高亮文本编辑、AXML 解码、十六进制编辑、文本 / 压缩包 / 资源 / DEX 对比 |
| 工具 | 命令终端、AppOps 权限管理、SetEdit、SQLite 编辑、分区导出、Boot 镜像工具、ARM64 反汇编、文件加解密、网页预览、Logcat、OCR、界面分析、主题编辑、插件与工具包 |
| AI 与 MCP | 内置 MCP 服务器，让 AI 工具在严格权限下调用文件、ZIP、APK 功能 |

## ⬇️ 下载

到本仓库 [Actions](https://github.com/yunzdh/MP-Manager/actions) 打开最新一次成功的构建，在 Artifacts 里下载 `MP-Manager-APK`。最低支持 Android 6.0。

## 🙏 致谢

感谢 [AbdurazaaqMohammed](https://github.com/AbdurazaaqMohammed) 开发的 MP Manager，本项目的绝大部分功能来自上游。

## 📄 许可证

与上游相同，使用 [GNU GPL v3](LICENSE) 许可证。
