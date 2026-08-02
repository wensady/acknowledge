# Acknowledge · AI Knowledge Collector

Acknowledge 是一个本地优先的知识收集器。它运行在自己的电脑上，提供一个浏览器 Web UI：粘贴文章、视频或 GitHub 链接后，系统会抓取正文，调用 AI 生成摘要、标签、分类和质量评分，并把结果写成结构化 Markdown 笔记，保存到 Obsidian vault 或任意本地笔记目录。

这个仓库是公开作品集版本，已移除本机路径、API Key、日志、处理记录、知识库内容和模型缓存，只保留可运行源码、配置模板和整理后的设计文档。

## 核心能力

- 链接导入：支持微信公众号、Bilibili、GitHub 仓库/Gist/Issue/PR，以及通用网页解析。
- 书签导入：浏览器书签把当前页面 HTML 发送到本地服务，用于处理需要登录或反爬较强的平台。
- AI 分析：生成核心结论、摘要、标签、关键词、分类和质量评分。
- Markdown 写入：按分类写入笔记，保留首次导入日期，重复导入覆盖旧文件而不是制造副本。
- Obsidian 维护：自动更新分类地图 `_地图.md`、导入记录 `_导入记录.md`，并维护标签相关笔记之间的双向链接。
- 管理中心：提供重导入、删除、修复双链、扫描恢复、清理重复文件等本地维护操作。
- 离线模式：AI API 额度不足或无 Key 时，可切换规则兜底模式，确保正文仍能落盘。
- 可选 ASR：Bilibili 无字幕视频可接本地 ASR 流程，公开版默认关闭。

## 技术栈

- Java 17
- Spring Boot 3.5
- Spring Web
- Spring Scheduling
- JSoup
- Rome RSS
- Jackson
- Jakarta Mail / Angus Mail
- Maven Wrapper
- 本地文件系统 Markdown 存储

## 我的工作

这个项目是我为个人知识管理流程做的本地工具，并整理成公开作品集版本。

我的工作重点包括：

- 设计“链接输入 -> 内容解析 -> AI 分析 -> Markdown 落盘 -> Obsidian 维护”的完整流程。
- 实现本地 Web UI、管理中心、书签导入、剪贴板监听和 Windows 托盘入口。
- 接入微信公众号、Bilibili、GitHub 与通用网页解析，并为反爬平台保留浏览器书签导入路径。
- 设计结构化 Markdown 写入规则，包括 YAML 属性、分类地图、导入记录、双向链接和重复导入覆盖。
- 增加离线兜底模式，让没有 API Key 或额度不足时仍能验证正文抓取和落盘流程。
- 将私人路径、API Key、日志、个人知识库、模型缓存和运行记录从公开仓库中剥离。
## 项目结构

```text
acknowledge/
├─ src/main/java/com/knowledge/collector/
│  ├─ CollectorApplication.java      # Spring Boot 入口
│  ├─ CollectorWebController.java    # 本地 Web 管理界面与操作端点
│  ├─ ClipboardMonitor.java          # 剪贴板导入监听
│  ├─ TrayApp.java                   # Windows 托盘入口
│  ├─ model/                         # ArticleContent / AiResult 等模型
│  └─ service/
│     ├─ ArticleService.java         # 导入流程编排
│     ├─ ArticleParser.java          # 通用网页/微信/豆瓣等解析
│     ├─ BilibiliParser.java         # Bilibili API 与字幕解析
│     ├─ GithubParser.java           # GitHub API 解析
│     ├─ DeepSeekClient.java         # AI 摘要、分类、质量评分、图片描述
│     ├─ MarkdownWriter.java         # Markdown 写入、双链、地图、台账
│     ├─ ProcessedUrlTracker.java    # URL 去重与记录
│     ├─ RssReader.java              # RSSHub 拉取
│     └─ AsrService.java             # 可选 ASR 调用
├─ src/main/resources/static/        # 本地 Web UI 与 bookmarklet
├─ docs/                             # 公开版设计文档
├─ .env.example                      # 本地配置模板，不含真实密钥
└─ pom.xml
```

## 快速启动

### 1. 准备环境

- JDK 17 或更高版本
- 可选：Obsidian vault 目录
- 可选：DashScope/OpenAI-compatible API Key

### 2. 配置本地环境变量

```powershell
cd D:\acknowledge
copy .env.example .env
```

编辑 `.env`：

```properties
OBSIDIAN_VAULT_PATH=D:\your\obsidian\vault
AI_API_KEY=replace_with_your_api_key
AI_OFFLINE=false
```

如果暂时没有 AI Key，可以先设置：

```properties
AI_OFFLINE=true
```

### 3. 启动应用

```powershell
cd D:\acknowledge
.\mvnw.cmd spring-boot:run
```

打开：

```text
http://localhost:8080
```

### 4. 检查命令

```powershell
cd D:\acknowledge
.\mvnw.cmd -q test-compile
```

如需打包：

```powershell
.\mvnw.cmd -q -DskipTests package
```

### 5. 常用方式

- 直接在首页粘贴链接导入。
- 使用页面提供的 bookmarklet，把当前浏览器页面 HTML 发给本地服务。
- 到 `/manage` 管理已导入笔记、修复双链、清理重复项。

## 项目亮点

这个项目的重点不是单次抓取网页，而是把知识收集做成可持续维护的本地工作流：导入时写入结构化笔记，后续还能重导入、修复双链、恢复记录、清理重复项。对 GitHub、Bilibili、微信公众号和通用网页分别走不同解析路径；对豆瓣、知乎、小红书等容易受登录或反爬影响的平台，则用 bookmarklet 让浏览器把已打开页面的 HTML 交给本地服务处理。

公开版保留了可运行的工程主体和设计文档，但默认不带真实知识库、API Key、ASR 模型和运行记录。这样既能展示工程能力，也避免把私人资料和密钥放进 GitHub。
## 公开版说明

原始工作目录中包含个人知识库、ASR 模型、日志、临时脚本、PDF/epub 和私人 AI 协作档案。这些内容不适合公开，也不是运行项目所必需。公开版只保留产品源码、配置模板和设计文档。

## 设计文档

- [系统架构](docs/architecture.md)
- [功能边界与真实状态](docs/feature-audit.md)
- [安全配置](docs/security.md)
- [本地运行与排查](docs/setup-and-troubleshooting.md)