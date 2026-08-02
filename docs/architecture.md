# 系统架构

## 总体思路

Acknowledge 是一个本地优先工具，不依赖数据库。它把“链接”变成“结构化 Markdown 笔记”，核心流程是：抓取内容、AI 分析、写入本地知识库、维护关联关系。

```text
Web UI / Bookmarklet / Clipboard
        |
        v
CollectorWebController
        |
        v
ArticleService
  ├─ GithubParser
  ├─ BilibiliParser
  ├─ ArticleParser
  ├─ DeepSeekClient
  ├─ MarkdownWriter
  └─ ProcessedUrlTracker
        |
        v
Local Markdown Vault
```

## 入口层

- `CollectorWebController`：本地 Web UI 的主要入口，提供链接导入、书签导入、管理中心、重处理、删除、修复双链、扫描恢复等端点。
- `ClipboardMonitor`：定时检查剪贴板，发现微信公众号链接时自动导入。
- `TrayApp`：Windows 托盘入口，方便打开管理页或退出程序。

## 内容解析层

- `GithubParser`：处理 GitHub 仓库、Gist、Issue、Pull Request，读取 README、stars、语言和描述等信息。
- `BilibiliParser`：处理 Bilibili 视频标题、作者、简介和字幕。
- `ArticleParser`：处理微信公众号、豆瓣书签导入、通用 HTML 正文提取和图片处理。
- `RssReader`：通过 RSSHub 拉取指定公众号或源的更新。

## AI 分析层

`DeepSeekClient` 负责把正文转换成结构化信息：

- 核心结论
- 摘要
- 标签
- 关键词
- 分类
- 质量分
- 可选图片描述

公开版通过环境变量配置 API 地址、模型和 Key。没有 Key 时可以启用 `AI_OFFLINE=true`，使用规则兜底，避免导入流程中断。

## 写入与维护层

`MarkdownWriter` 是项目中最核心的落盘模块，负责：

- 按分类写入 Markdown 文件。
- 保留首次导入日期。
- 同 URL 重导入时覆盖旧文件。
- 写入 YAML 属性，包括来源、分类、标签、质量分等。
- 更新分类 `_地图.md`。
- 更新 `_导入记录.md`。
- 根据标签维护双向链接。
- 提供重复文件清理和旧记录恢复能力。

## 状态记录

`ProcessedUrlTracker` 使用本地文本文件记录 URL 与笔记路径，避免重复导入。公开版默认路径在 `./data/processed_urls.txt` 和 `./data/pending_urls.txt`，这些运行时文件被 `.gitignore` 忽略。