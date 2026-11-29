<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.webp" alt="JotVeil 应用图标" width="96" height="96">

# JotVeil

**换一部手机，也带走每一张图、每一个文件夹。**

一款面向 Android 的本地加密笔记应用。写下文字，插入原图，用一个有密码的 ZIP 带走整本笔记。

![Android 13 及以上](https://img.shields.io/badge/Android-13%2B-343434?style=flat-square)
![本机加密 AES-256-GCM](https://img.shields.io/badge/本机加密-AES--256--GCM-F4BE35?style=flat-square)

[下载正式版 APK](https://github.com/My1tw/JotVeil/releases/latest) · [换机指南](#换机指南) · [隐私与加密](#隐私与加密) · [反馈与建议](#反馈与建议)

</div>

## 安装

在 Android 13 或更高版本的手机上打开最新正式版页面，展开 **Assets**，下载扩展名为 `.apk` 的附件，打开后按系统提示安装。已安装官方正式版的用户可以直接覆盖更新，保留本机笔记。[前往 GitHub Releases 下载](https://github.com/My1tw/JotVeil/releases/latest)

## 为什么做 JotVeil

在一部手机上记了几年的笔记，换个品牌，迁移往往就成了难题。复制文字容易，一起带走夹在段落里的照片、整理好的文件夹和原来的编辑日期，却要费一番功夫。把笔记导成明文再传输，也会让私人内容多暴露一份。

JotVeil 把备份和保密放进同一个流程：平时在本机加密存储，换机时导出一份由自己设置密码的备份。在另一部支持的 Android 手机上安装 JotVeil，就能恢复原来的笔记，无需登录厂商账号。

## 日常使用

| 你想做的事 | 在 JotVeil 里 |
| --- | --- |
| **把现场照片放在对应段落** | 在光标处插入一张或多张原图，文字与图片一起排版。回到列表，右侧缩略图帮你快速认出那条笔记。 |
| **从一句话找回整篇笔记** | 同时搜索标题和正文，忽略大小写。结果中会标亮匹配文字，点开后直接跳到第一处匹配。 |
| **整理积累多年的记录** | 用文件夹分类，长按批量移动、置顶或删除。创建时间和修改时间分别保留，两种排序随时切换。 |
| **按自己的习惯写** | 默认点勾保存，也可开启即时保存。编辑时支持撤销和恢复，界面跟随系统深浅色，字号可选大、中、小。 |

## 换机指南

1. **旧手机导出。** 打开首页右上角的「⋮ → 备份与恢复」，选择「导出完整 ZIP」，为本次备份设置密码。
2. **传送一个文件。** 把 ZIP 原样复制到新手机。文件夹、笔记、原图、插图位置和创建／修改时间都在其中。
3. **新手机恢复。** 在 JotVeil 中选择「从 ZIP 导入」，输入导出时的密码。已有笔记会合并，相同记录会跳过，内容有冲突时保留两份。

### 首次从厂商笔记迁入

1. **在旧手机上备份笔记。** 在系统设置中搜索「备份」，如果手机提供「本地备份」或「备份到本机」，进入后选择厂商的笔记应用及其数据，完成备份。各品牌支持情况和入口不同；只有云备份选项时，可查看笔记应用自身的导出功能。
2. **把原始备份复制到电脑。** 例如，小米本地备份可能包含 `笔记(com.miui.notes).bak`。如果还有附件目录或分卷，请一起复制，保留原件。不同厂商的 `.bak` 结构可能完全不同。
3. **在电脑上转换。** 用能在本机读写文件、运行脚本的 AI 编程工具打开 JotVeil 项目，复制下方提示词，填入备份路径。笔记可能含有隐私信息；可以让工具生成本地脚本，自己运行，并在本机输入密码。
4. **导入并抽查。** 将生成的 ZIP 原样传到手机，打开「⋮ → 备份与恢复 → 从 ZIP 导入」。对照转换报告检查笔记数量，再打开几条含图或较早的笔记，核对分类、图片位置和日期。

<details>
<summary><strong>复制 AI 提示词 · 将厂商备份转为 JotVeil 加密 ZIP</strong></summary>

```text
请为我的厂商笔记备份编写并在本机运行转换脚本。
输入备份路径：〈填写 .bak 文件或完整备份目录的路径〉
输出 ZIP 路径：〈填写一个新文件路径〉

只使用指定备份作为来源。先识别文件头、容器和数据结构，统计笔记、文件夹和附件。
若源备份已加密，需要我提供密码时通过本地隐藏输入读取；若格式无法解析，请说明缺少什么。
保留原件，避免在日志或聊天中输出正文、图片、电话号码和密码。

按本项目 BackupArchive.kt 的 restore、Notes.kt 的 Note.decode 和 VaultCrypto.kt 生成 v1 ZIP：
1. 按以下顺序写条目，编号从 0 开始，无顶层目录、显式目录项或额外文件：
   jotveil-v1.salt → index → 所有 categories/i → notes/0 → 该笔记的所有 images/0/j
   → notes/1 → 该笔记的所有 images/1/j → 依此类推。
2. salt 为 16 个随机字节。让用户在本机设置新的导入密码（至少 8 个字符），
   用 PBKDF2-HMAC-SHA256、600000 次迭代派生 32 字节密钥。
   除 salt 外，每个条目独立使用 AES-256-GCM，AAD 为完整条目名的 UTF-8 字节。
   每个条目使用新的随机 12 字节 IV，写入 IV || 密文 || 16 字节认证标签。
3. 元数据为 UTF-8 JSON。index 含 categories、notes 两个整数计数。
   文件夹含 id、name、pinnedAt。笔记含 id、origin、title、body、category、
   created、updated、pinnedAt、images、imageOffsets。ID 使用规范小写 UUID；
   根据稳定的源标识生成可重复的 ID，首次迁入可令 origin 等于 id。
   category 为文件夹 UUID 或 null；时间使用 Unix 毫秒，未置顶用 0。
4. 每个 images/i/j 条目的明文是对应图片原始字节。笔记的 images 数组按正文顺序保存
   {"id":"附件 UUID","hash":"原图 SHA-256 的标准 Base64"}，每次插图使用独立附件 ID。
   imageOffsets 与 images 一一对应，按升序记录图片在纯文字 body 中的 UTF-16 码元偏移，
   同一位置可重复，不可切开代理对。无图可用 images=[]、imageOffsets=null。
5. 保留正文、空标题、换行、原图、分类及创建和修改时间。对缺失归属、缺失时间、
   无法定位的图片、超出导入上限或无法映射的内容逐项报告，涉及取舍时先询问我。
6. 输出后重新打开 ZIP，按导入器的顺序逐项解密，验证条目数、文件夹引用、图片位置、
   原图哈希和笔记时间。交付 ZIP 路径及核对报告，将已验证内容和仍有缺失的内容列清楚。
```

格式实现可对照 [ZIP 写入与恢复](app/src/main/java/com/example/jotveil/BackupArchive.kt)、[笔记字段与长度限制](app/src/main/java/com/example/jotveil/Notes.kt) 和 [AES-GCM 条目格式](app/src/main/java/com/example/jotveil/VaultCrypto.kt)。

</details>

## 隐私与加密

- **留在手机上的笔记**保存在应用私有目录。笔记内容、文件夹名称和图片使用 AES-256-GCM 加密，设备主密钥由 Android Keystore 管理。单独复制数据库文件，通常无法在另一台设备上读出正文。
- **带走的备份**使用单独的密码保护。每次导出都会生成新的随机盐，通过 PBKDF2-HMAC-SHA256 迭代 60 万次派生密钥，再加密 ZIP 中的内容。请妥善保管备份密码。

## 从源码构建

支持 **Android 13（API 33）及以上**。使用 Android Studio 打开项目，安装 Android SDK Platform 36，完成 Gradle 同步后即可运行。也可以在项目根目录构建调试版：

```sh
# macOS / Linux
sh gradlew assembleDebug

# Windows PowerShell
.\gradlew.bat assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

## 反馈与建议

遇到问题、想到新功能，或者觉得某个操作用起来不顺手，都欢迎来提 Issue。也可以先看看有没有人遇到同样的问题，在已有讨论里补充你的体验。[浏览已有 Issues](https://github.com/My1tw/JotVeil/issues) · [新建 Issue](https://github.com/My1tw/JotVeil/issues/new)

- **报告问题**：请写明手机型号、Android 和 JotVeil 版本，以及操作步骤、预期结果和实际表现。如果涉及私人笔记，用一条示例笔记复现即可。
- **提出建议**：说说你想完成什么、现在卡在哪一步。例如，换机时希望保留哪种信息，或整理笔记时哪个操作步骤太多。

GitHub Issues 公开可见。请勿上传私人备份、笔记原文或备份密码。

## 许可证

© 2026 My1tw。JotVeil 采用 [MIT 许可证](LICENSE)。
