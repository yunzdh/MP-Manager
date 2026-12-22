# <img src="./app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="48"> MP

一款免费开源的安卓双窗格文件管理器，专注 APK 处理，对标 MT 管理器。

本项目基于 [AbdurazaaqMohammed/MP-Manager](https://github.com/AbdurazaaqMohammed/MP-Manager) 的最新代码，在上游全部功能之上加入了脚本执行、个性化分身、中文内置等定制。

<p align="center">
  <img src="./images/Ss1.png" width="200" alt="MP 截图"> <img src="./images/Ss2.png" width="200" alt="MP 截图">
</p>

## ✨ 本版特色

### 🖥️ 脚本执行
- **三种执行模式**：伪终端 / 管道 / 原生 su【推荐】，在设置里切换
- **原生 su**：自带原生启动器直接 execve 目标程序，参数原样传递，不多套一层 shell 子进程
- **ROOT 执行**：勾选即以 root 运行，带醒目红色提醒；走全局挂载命名空间，脚本能读到 `/data/adb` 等文件
- **ELF 直接运行**：任意后缀的 ELF 程序（包括 `.so`）都能在原目录以 `./文件名` 运行，同目录依赖库自动找到
- **长按菜单“执行”**：`.sh`、`.so`、无后缀文件都能长按直接执行
- **启动参数**：每个文件单独保存启动参数，下次打开自动带上
- **全屏终端**：黑底全屏、ANSI 彩色输出、快捷键盘栏（Esc / Tab / Ctrl / Alt / 方向键 / 翻页）、停止 / 最小化 / 复制 / 清屏，软键盘自动避让
- **输入体验**：管道和原生 su 模式按回车整行提交；软键盘删除、拼音输入、长按连删都正常

### 🎭 个性化分身
- 一键给 MP 生成副本：自定义**包名、应用名、图标**
- 选择图标直接调用系统相册，自动居中裁剪成 512×512
- 自动重签名并安装，副本和原版可以共存
- 入口：侧边栏 → 工具 → 个性化

### 🇨🇳 中文开箱即用
- 简体中文内置在安装包里，装上就是中文，不用联网下载语言包
- 本版新增的功能全部汉化

### 📁 更整洁
- **应用数据目录统一**（MT 风格）：回收站、APK 提取、日志都放在同一个目录下的子文件夹，旧数据自动迁移
- **缓存自动清理**：在压缩包里打开过的临时文件，超过 2 天启动时自动删除
- **去掉打扰**：删除设置里的更新区块和启动自动检查更新，右侧菜单去掉多余的偏好设置入口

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
