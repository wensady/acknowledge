package com.knowledge.collector.service;

import com.knowledge.collector.model.AiResult;
import com.knowledge.collector.model.ArticleContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class MarkdownWriter {

    /** write() 返回值：文件路径 + 首次导入日期 + 显示分类（用于日志保留原始日期，实现导入追溯）*/
    public record WriteResult(Path path, String importedDate, String displayCategory) {}

    private static final Logger log = LoggerFactory.getLogger(MarkdownWriter.class);

    @Value("${obsidian.vault.path}")
    private String vaultPath;

    private final ArticleParser articleParser;
    private final ProcessedUrlTracker urlTracker;

    public MarkdownWriter(ArticleParser articleParser, ProcessedUrlTracker urlTracker) {
        this.articleParser = articleParser;
        this.urlTracker = urlTracker;
    }

    private Path getPlatformPath(String platform, String author) {
        if (platform == null || platform.isBlank()) {
            platform = "其他";
        }
        List<String> parts = new ArrayList<>();
        if (platform.contains("微信")) {
            parts.add("微信");
            parts.add("微信公众号");
        } else if (platform.contains("豆瓣")) {
            parts.add("豆瓣");
        } else if (platform.contains("B站") || platform.equalsIgnoreCase("bilibili")) {
            parts.add("B站");
        } else if (platform.contains("知乎")) {
            parts.add("知乎");
        } else if (platform.contains("小红书")) {
            parts.add("小红书");
        } else {
            parts.add(sanitize(platform));
        }

        Path dir = Paths.get(vaultPath);
        for (String part : parts) {
            dir = dir.resolve(part);
        }
        if (!parts.contains("豆瓣")) {
            String authorFolder = (author == null || author.isBlank()) ? "未知作者" : sanitize(author);
            dir = dir.resolve(authorFolder);
        }
        return dir;
    }

    private String getDisplayName(Path dir) {
        Path relative = Paths.get(vaultPath).relativize(dir);
        String relStr = relative.toString().replace("\\", " - ").replace("/", " - ");
        return relStr.isBlank() ? "根目录" : relStr;
    }

    public WriteResult write(ArticleContent article, AiResult ai) throws IOException {
        Path dir = getPlatformPath(article.getPlatform(), article.getAuthor());
        Files.createDirectories(dir);

        // 查找 vault 中是否已有同 URL 的笔记（重导入场景）
        Optional<Path> existingNotePath = findExistingNoteByUrl(article.getSourceUrl());

        // 确定首次导入日期：重导入时从旧文件读回，保留追溯时间轴
        String importedDate;
        if (existingNotePath.isPresent()) {
            importedDate = readImportedDate(existingNotePath.get())
                .orElseGet(() -> extractDateFromFilename(existingNotePath.get()));
        } else {
            importedDate = LocalDate.now().toString();
        }

        // 文件名用 imported 日期（yyyyMMdd），重导入时文件名与原始一致，不产生副本
        String datePart = importedDate.replace("-", "");
        String filename = datePart + "_" + sanitize(article.getTitle()) + ".md";
        Path filePath = dir.resolve(filename);

        Map<String, Path> relatedMap = findRelatedNotes(ai.getTags(), filePath);
        List<String> related = new ArrayList<>(relatedMap.keySet());

        Files.writeString(filePath, buildMarkdown(article, ai, related, importedDate), StandardCharsets.UTF_8);
        log.info("Written: {} | related: {}", filePath, related.size());

        // 若旧文件在不同路径（分类被 AI 改变了），删除旧文件，避免一篇文章两个位置
        if (existingNotePath.isPresent() && !existingNotePath.get().equals(filePath)) {
            try {
                Files.deleteIfExists(existingNotePath.get());
                log.info("Deleted old note (path changed): {}", existingNotePath.get());
            } catch (IOException e) {
                log.warn("Cannot delete old note {}: {}", existingNotePath.get(), e.getMessage());
            }
        }

        String newFileStem = filename.replace(".md", "");
        for (Map.Entry<String, Path> entry : relatedMap.entrySet()) {
            updateBacklinks(entry.getValue(), newFileStem);
        }

        String displayName = getDisplayName(dir);
        updateCategoryMoc(dir, displayName);

        return new WriteResult(filePath, importedDate, displayName);
    }

    /** 扫描 vault，返回第一个 url: 字段与给定 url 匹配的笔记路径。*/
    private Optional<Path> findExistingNoteByUrl(String url) {
        if (url == null || url.isBlank()) return Optional.empty();
        String needle = "url: \"" + url + "\"";
        try (var stream = Files.walk(Paths.get(vaultPath))) {
            return stream
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.getFileName().toString().startsWith("_"))
                .filter(p -> {
                    try {
                        return Files.readString(p, StandardCharsets.UTF_8).contains(needle);
                    } catch (IOException e) { return false; }
                })
                .findFirst();
        } catch (IOException e) {
            log.warn("Vault scan for URL failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 从文件名前缀 yyyyMMdd_ 提取日期字符串 yyyy-MM-dd。*/
    private String extractDateFromFilename(Path filePath) {
        String stem = filePath.getFileName().toString().replaceAll("\\.md$", "");
        if (stem.matches("^\\d{8}_.*")) {
            String d = stem.substring(0, 8);
            return d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8);
        }
        return LocalDate.now().toString();
    }

    /** 从已有笔记 YAML 中读取 imported: 字段。用于重导入时保留原始首次导入日期。*/
    private Optional<String> readImportedDate(Path filePath) {
        try {
            boolean inYaml = false;
            for (String line : Files.readAllLines(filePath, StandardCharsets.UTF_8)) {
                if ("---".equals(line.trim())) {
                    if (!inYaml) { inYaml = true; continue; }
                    else break; // YAML 区块结束，停止扫描
                }
                if (inYaml && line.startsWith("imported:")) {
                    String val = line.replace("imported:", "").trim();
                    if (!val.isBlank()) return Optional.of(val);
                }
            }
        } catch (IOException ignored) {}
        return Optional.empty();
    }

    private String buildMarkdown(ArticleContent article, AiResult ai, List<String> related, String importedDate) {
        String today = LocalDate.now().toString();
        String tagsYaml = ai.getTags().stream()
            .map(t -> "  - " + t.replaceAll("[#\\s]", ""))
            .collect(Collectors.joining("\n"));
        String keywordsInline = String.join(" · ", ai.getKeywords());
        String pub = article.getPublishTime().isBlank() ? today : article.getPublishTime();

        boolean isVideo = "B站".equals(article.getPlatform());
        String contentSection = isVideo ? buildVideoSection(article) : buildArticleSection(article);
        String relatedSection = buildRelatedSection(related);

        // ── 平台来源标记 ─────────────────────────────────────────────────────
        String platformIcon = switch (article.getPlatform()) {
            case "微信公众号" -> "微信";
            case "豆瓣"      -> "豆瓣";
            case "B站"       -> "B站";
            case "知乎"      -> "知乎";
            case "小红书"    -> "小红书";
            default          -> article.getPlatform();
        };
        // 估算阅读时间（中文约 400 字/分钟）
        int charCount = article.getContent() != null ? article.getContent().length() : 0;
        String readingTime = charCount > 400
            ? "约 " + Math.max(1, Math.round(charCount / 400.0)) + " 分钟"
            : "< 1 分钟";

        // ── 反思质量标注（仅当 score=2 低质量时显示警告；score>=3 不打扰阅读）──
        String qualityWarning = "";
        int score = ai.getReflectionScore();
        if (score == 2) {
            String issueText = ai.getReflectionIssue().isBlank()
                ? "AI 评估内容质量偏低，建议人工确认是否值得保留"
                : ai.getReflectionIssue();
            qualityWarning = "\n> [!warning] 内容质量提示（AI自评 " + score + "/5）\n> " + issueText + "\n";
        }

        // quality 写入 YAML，让 Obsidian 属性面板和 Dataview 都能看到
        String qualityYaml = score > 0 ? "\nquality: " + score : "";

        return """
---
title: "%s"
tags:
%s
source: %s
author: %s
category: %s
type: %s
date: %s
published: "%s"
url: "%s"
imported: %s%s
---
%s
`%s` · %s · 阅读 %s

> [!abstract] 核心结论
> %s

> [!note] 内容摘要
> %s

> [!tip] 关键词
> %s

---

%s%s
""".formatted(
            article.getTitle(), tagsYaml,
            article.getPlatform(), article.getAuthor(),
            ai.getCategory(), isVideo ? "视频" : "文章",
            today, pub, article.getSourceUrl(),
            importedDate,         // 首次导入日期（不可变，重导入时从原文件读回）
            qualityYaml,          // YAML 最后一行
            qualityWarning,       // 正文第一块（若有警告）
            platformIcon,         // 来源平台
            article.getAuthor().isBlank() ? ai.getCategory() : article.getAuthor(),
            readingTime,          // 估算阅读时间
            ai.getKeyInsight(),
            ai.getSummary(),
            keywordsInline,
            contentSection,
            relatedSection
        );
    }

    // ─── 双链：扫描 vault 中已有笔记，按标签匹配 ───────────────────────

    /**
     * 扫描 vault 内所有带 YAML frontmatter 的 .md 文件，
     * 找出与当前笔记至少共享 1 个标签的笔记，返回标题→路径映射（最多4条）。
     * 结果写入笔记底部的"相关笔记"区块，形成 Obsidian 双链；
     * 同时用路径反向更新已有笔记，解决时间差问题。
     */
    private Map<String, Path> findRelatedNotes(List<String> myTags, Path currentFile) {
        Map<String, Path> related = new HashMap<>();
        if (myTags == null || myTags.isEmpty()) return related;

        Set<String> myTagSet = new HashSet<>(myTags);

        try {
            Files.walk(Paths.get(vaultPath))
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.equals(currentFile))          // 排除自身
                .filter(p -> !p.getFileName().toString().startsWith("_")) // 排除索引文件
                .forEach(p -> {
                    if (related.size() >= 4) return;          // 最多4条
                    try {
                        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                        if (lines.isEmpty() || !"---".equals(lines.get(0))) return;

                        String noteTitle = null;
                        List<String> noteTags = new ArrayList<>();
                        boolean inYaml = false, inTagsBlock = false;

                        for (String line : lines) {
                            if ("---".equals(line.trim())) {
                                if (!inYaml) { inYaml = true; continue; }
                                else break; // YAML 结束
                            }
                            if (!inYaml) continue;
                            if (line.startsWith("title:")) {
                                noteTitle = line.replace("title:", "").trim().replace("\"", "");
                            }
                            if (line.startsWith("tags:")) { inTagsBlock = true; continue; }
                            if (inTagsBlock) {
                                if (line.startsWith("  - ")) {
                                    noteTags.add(line.replace("  - ", "").trim());
                                } else if (!line.startsWith(" ")) {
                                    inTagsBlock = false;
                                }
                            }
                        }

                        if (noteTitle != null && !noteTitle.isBlank()) {
                            long shared = noteTags.stream().filter(myTagSet::contains).count();
                            if (shared >= 1) {
                                // key 用文件名 stem，保证 Obsidian wikilink 能正确解析
                                String stem = p.getFileName().toString().replaceAll("\\.md$", "");
                                related.put(stem, p);
                            }
                        }
                    } catch (IOException ignored) {}
                });
        } catch (IOException e) {
            log.warn("Cannot scan vault for related notes: {}", e.getMessage());
        }

        return related;
    }

    /**
     * 反向更新旧笔记：在其"相关笔记"区块中追加 [[newTitle]]。
     * - 若已有该区块且尚未包含此链接，则追加一行；
     * - 若无该区块，则在文件末尾创建区块；
     * - 重复链接检测防止多次运行导致重复写入。
     */
    private void updateBacklinks(Path existingFile, String newTitle) {
        try {
            String content = Files.readString(existingFile, StandardCharsets.UTF_8);
            String link = "- " + wikilink(newTitle);

            // 防重复：只要文件内已有指向同一 stem 的任意格式链接就跳过
            if (content.contains("[[" + newTitle)) return;

            String sectionHeader = "## 相关笔记";
            if (content.contains(sectionHeader)) {
                // 区块已存在：在最后一条 "- [[" 行后插入，或直接追加到区块末尾
                int headerIdx = content.lastIndexOf(sectionHeader);
                // 找到区块结尾（下一个 ## 或文件末）
                int nextSection = content.indexOf("\n## ", headerIdx + 1);
                String before = nextSection == -1 ? content : content.substring(0, nextSection);
                String after  = nextSection == -1 ? "" : content.substring(nextSection);
                // 在 before 末尾追加链接行
                String updated = before.stripTrailing() + "\n" + link + "\n" + after;
                Files.writeString(existingFile, updated, StandardCharsets.UTF_8);
            } else {
                // 区块不存在：在文件末追加
                String appended = content.stripTrailing()
                    + "\n\n---\n\n" + sectionHeader + "\n\n" + link + "\n";
                Files.writeString(existingFile, appended, StandardCharsets.UTF_8);
            }
            log.info("Backlink added → [{}]: {}", existingFile.getFileName(), newTitle);
        } catch (IOException e) {
            log.warn("Cannot update backlink in {}: {}", existingFile.getFileName(), e.getMessage());
        }
    }

    /**
     * 一次性修复：扫描 vault 内所有已有笔记，把所有共享标签的笔记对互相补写双链。
     * 可重复调用，防重复逻辑在 updateBacklinks() 中已处理。
     * 返回结果摘要字符串。
     */
    public String repairAllBacklinks() {
        record NoteInfo(String title, Path path, Set<String> tags, String stem) {}
        List<NoteInfo> notes = new ArrayList<>();

        try {
            Files.walk(Paths.get(vaultPath))
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.getFileName().toString().startsWith("_"))
                .forEach(p -> {
                    try {
                        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                        if (lines.isEmpty() || !"---".equals(lines.get(0))) return;

                        String noteTitle = null;
                        Set<String> noteTags = new HashSet<>();
                        boolean inYaml = false, inTagsBlock = false;

                        for (String line : lines) {
                            if ("---".equals(line.trim())) {
                                if (!inYaml) { inYaml = true; continue; }
                                else break;
                            }
                            if (!inYaml) continue;
                            if (line.startsWith("title:")) {
                                noteTitle = line.replace("title:", "").trim().replace("\"", "");
                            }
                            if (line.startsWith("tags:")) { inTagsBlock = true; continue; }
                            if (inTagsBlock) {
                                if (line.startsWith("  - ")) {
                                    noteTags.add(line.replace("  - ", "").trim());
                                } else if (!line.startsWith(" ")) {
                                    inTagsBlock = false;
                                }
                            }
                        }
                        if (noteTitle != null && !noteTitle.isBlank()) {
                            String stem = p.getFileName().toString().replaceAll("\\.md$", "");
                            notes.add(new NoteInfo(noteTitle, p, noteTags, stem));
                        }
                    } catch (IOException ignored) {}
                });
        } catch (IOException e) {
            log.warn("Repair scan failed: {}", e.getMessage());
            return "扫描失败：" + e.getMessage();
        }

        // ── 第一步：清空所有笔记中已有的"相关笔记"区块，避免旧格式断链残留
        for (NoteInfo note : notes) {
            try {
                String content = Files.readString(note.path(), StandardCharsets.UTF_8);
                int sectionIdx = content.indexOf("\n---\n\n## 相关笔记");
                if (sectionIdx != -1) {
                    Files.writeString(note.path(),
                        content.substring(0, sectionIdx) + "\n", StandardCharsets.UTF_8);
                }
            } catch (IOException ignored) {}
        }

        // ── 第二步：按标签匹配重新建立双向链接
        int pairs = 0;
        for (int i = 0; i < notes.size(); i++) {
            for (int j = i + 1; j < notes.size(); j++) {
                NoteInfo a = notes.get(i);
                NoteInfo b = notes.get(j);
                boolean shared = a.tags().stream().anyMatch(b.tags()::contains);
                if (shared) {
                    updateBacklinks(a.path(), b.stem());
                    updateBacklinks(b.path(), a.stem());
                    pairs++;
                }
            }
        }

        // ── 清理空白幽灵文件（用户点击悬空链接时 Obsidian 自动在根目录创建的空文件）
        int ghostsDeleted = 0;
        try (var rootStream = Files.list(Paths.get(vaultPath))) {
            List<Path> rootMdFiles = rootStream
                .filter(p -> p.toString().endsWith(".md"))
                .collect(Collectors.toList());
            for (Path ghost : rootMdFiles) {
                if (Files.readString(ghost, StandardCharsets.UTF_8).strip().isEmpty()) {
                    Files.delete(ghost);
                    log.info("Deleted empty ghost file: {}", ghost.getFileName());
                    ghostsDeleted++;
                }
            }
        } catch (IOException e) {
            log.warn("Ghost cleanup failed: {}", e.getMessage());
        }

        log.info("Backlink repair done: {} notes, {} pairs linked, {} ghosts deleted",
            notes.size(), pairs, ghostsDeleted);
        return "扫描 " + notes.size() + " 篇笔记，补写 " + pairs
            + " 对关联，清理 " + ghostsDeleted + " 个空白幽灵文件";
    }

    // ─── 旧格式笔记迁移 ──────────────────────────────────────────────────

    /**
     * 扫描 vault 根目录，找出无 YAML frontmatter 的旧格式 .md 文件，
     * 解析旧格式（## 基本信息 / ## 核心结论 / ## 内容摘要 / ## 原文内容），
     * 转换为新格式后写入对应分类子目录，原文件移至 _旧版归档/ 。
     *
     * @return 迁移摘要文字，供前端显示
     */
    public String migrateOldNotes() {
        Path root     = Paths.get(vaultPath);
        Path archive  = root.resolve("_旧版归档");
        int ok = 0, skipped = 0, failed = 0;
        StringBuilder detail = new StringBuilder();

        try {
            // 只扫描根目录（不递归），跳过 _开头的系统文件
            List<Path> candidates;
            try (var stream = Files.list(root)) {
                candidates = stream
                    .filter(p -> p.toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().startsWith("_"))
                    .collect(Collectors.toList());
            }

            for (Path p : candidates) {
                String content = Files.readString(p, StandardCharsets.UTF_8);
                // 跳过已有 YAML frontmatter 的新格式文件
                if (content.startsWith("---")) { skipped++; continue; }

                try {
                    OldNote note = parseOldFormat(content);
                    if (note == null) { skipped++; continue; }

                    // 确定分类
                    String category = guessCategoryFromTags(note.tags);

                    // 构建新格式
                    String newContent = buildMigratedMarkdown(note, category);

                    // 写入分类子目录
                    Path dir = root.resolve(category);
                    Files.createDirectories(dir);
                    String newFilename = p.getFileName().toString(); // 保留原文件名
                    Path dest = dir.resolve(newFilename);
                    if (Files.exists(dest)) {
                        // 目标已存在：加 _migrated 后缀避免覆盖
                        newFilename = newFilename.replace(".md", "_migrated.md");
                        dest = dir.resolve(newFilename);
                    }
                    Files.writeString(dest, newContent, StandardCharsets.UTF_8);

                    // 归档原文件
                    Files.createDirectories(archive);
                    Files.move(p, archive.resolve(p.getFileName()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                    log.info("Migrated: {} → {}/{}", p.getFileName(), category, newFilename);
                    detail.append("✅ ").append(note.title)
                          .append(" → ").append(category).append("\n");
                    ok++;

                } catch (Exception e) {
                    log.warn("Migration failed for {}: {}", p.getFileName(), e.getMessage());
                    detail.append("❌ ").append(p.getFileName()).append(": ").append(e.getMessage()).append("\n");
                    failed++;
                }
            }
        } catch (IOException e) {
            return "扫描失败：" + e.getMessage();
        }

        return String.format("迁移完成：成功 %d 篇，跳过 %d 篇（已是新格式），失败 %d 篇\n\n%s",
            ok, skipped, failed, detail);
    }

    /** 解析旧格式 Markdown，提取各字段。无法识别格式时返回 null。 */
    private record OldNote(String title, String source, String author, String url,
                           String date, String pubTime, List<String> tags,
                           String keyInsight, String summary, List<String> keywords,
                           String content) {}

    private OldNote parseOldFormat(String raw) {
        String[] lines = raw.split("\n");
        String title = "", source = "", author = "", url = "", date = "", pubTime = "";
        List<String> tags = new ArrayList<>(), keywords = new ArrayList<>();
        String keyInsight = "", summary = "", content = "";

        String section = "";
        StringBuilder buf = new StringBuilder();

        for (String line : lines) {
            if (line.startsWith("# ") && title.isEmpty()) {
                title = line.substring(2).trim();
            } else if (line.startsWith("## ")) {
                // 处理上一个区块
                String sec = section;
                String text = buf.toString().trim();
                if (!sec.isEmpty() && !text.isEmpty()) {
                    switch (sec) {
                        case "核心结论" -> keyInsight = text;
                        case "内容摘要" -> summary = text;
                        case "关键词"   -> keywords = java.util.Arrays.stream(text.split("[、,，]"))
                                .map(String::trim).filter(k -> !k.isEmpty())
                                .collect(Collectors.toList());
                        case "原文内容", "原文" -> content = text;
                        case "基本信息" -> {
                            for (String infoLine : text.split("\n")) {
                                infoLine = infoLine.trim();
                                if (infoLine.startsWith("- 来源：")) {
                                    String raw2 = infoLine.substring("- 来源：".length()).trim();
                                    if (raw2.contains(" · ")) {
                                        String[] p = raw2.split(" · ", 2);
                                        source = p[0].trim(); author = p[1].trim();
                                    } else { source = raw2; }
                                } else if (infoLine.startsWith("- 原始链接：")) {
                                    url = infoLine.substring("- 原始链接：".length()).trim();
                                } else if (infoLine.startsWith("- 收录时间：")) {
                                    date = infoLine.substring("- 收录时间：".length()).trim();
                                } else if (infoLine.startsWith("- 发布时间：")) {
                                    pubTime = infoLine.substring("- 发布时间：".length()).trim();
                                } else if (infoLine.startsWith("- 标签：")) {
                                    String tagStr = infoLine.substring("- 标签：".length()).trim();
                                    tags = java.util.Arrays.stream(tagStr.split("#"))
                                        .map(String::trim).filter(t -> !t.isEmpty())
                                        .collect(Collectors.toList());
                                }
                            }
                        }
                    }
                }
                section = line.substring(3).trim();
                buf = new StringBuilder();
            } else if (!section.isEmpty()) {
                buf.append(line).append("\n");
            }
        }
        // 最后一个区块
        if (!section.isEmpty() && !buf.toString().isBlank()) {
            String text = buf.toString().trim();
            switch (section) {
                case "核心结论"         -> keyInsight = text;
                case "内容摘要"         -> summary    = text;
                case "原文内容", "原文" -> content    = text;
            }
        }

        if (title.isBlank() && url.isBlank()) return null; // 无法识别
        return new OldNote(title, source, author, url, date, pubTime,
                           tags, keyInsight, summary, keywords, content);
    }

    /** 根据标签猜测分类（简单关键词匹配，宁可默认资讯速递也不乱猜）*/
    private String guessCategoryFromTags(List<String> tags) {
        String joined = String.join(" ", tags).toLowerCase();
        if (joined.matches(".*\\b(ai|模型|工具|技术|代码|claude|gpt|llm|算法|开发).*"))
            return "AI与技术";
        if (joined.matches(".*(电商|亚马逊|amazon|商业|产品|营销|运营|变现|创业).*"))
            return "产品与商业";
        if (joined.matches(".*(认知|思维|成长|学习|方法论|心理|哲学).*"))
            return "认知与思维";
        if (joined.matches(".*(设计|创意|美学|艺术|ui|ux|排版).*"))
            return "设计与创意";
        if (joined.matches(".*(生活|健康|社会|情感|旅行|美食).*"))
            return "生活与社会";
        return "资讯速递";
    }

    /** 将解析出的旧笔记数据组装成新格式 Markdown */
    private String buildMigratedMarkdown(OldNote n, String category) {
        String tagsYaml = n.tags().stream()
            .map(t -> "  - " + t.replaceAll("[#\\s]", ""))
            .collect(Collectors.joining("\n"));
        String kwInline = n.keywords().isEmpty()
            ? "（无）"
            : String.join(" · ", n.keywords());
        String today   = java.time.LocalDate.now().toString();
        String pub     = n.pubTime().isBlank() ? n.date() : n.pubTime();
        String srcDate = n.date().isBlank() ? today : n.date();

        return """
---
title: "%s"
tags:
%s
source: %s
author: %s
category: %s
type: 文章
date: %s
published: "%s"
url: "%s"
migrated: true
---

> [!abstract] 核心结论
> %s

> [!note] 内容摘要
> %s

> [!tip] 关键词
> %s

---

%s
""".formatted(
            n.title(), tagsYaml.isBlank() ? "  - 未分类" : tagsYaml,
            n.source().isBlank() ? "未知来源" : n.source(),
            n.author().isBlank() ? "" : n.author(),
            category, srcDate, pub,
            n.url().isBlank() ? "" : n.url(),
            n.keyInsight().isBlank() ? "（迁移时无核心结论）" : n.keyInsight(),
            n.summary().isBlank()    ? "（迁移时无摘要）"    : n.summary(),
            kwInline,
            n.content().isBlank() ? "（迁移时无原文）" : n.content()
        );
    }

    // ─── 导入记录日志 ────────────────────────────────────────────────────

    /**
     * 导入记录条目。quality：0=未评估，1-5=AI质量分。
     * quality 不写入 Obsidian 笔记 YAML，只存在这里供管理页面展示。
     */
    public record LogEntry(String time, String title, String category,
                           String filename, String sourceUrl, int quality) {}

    /**
     * 解析 _导入记录.md，返回所有条目（最新在前）。
     * 支持旧格式（5列，无quality）和新格式（6列，有quality），向下兼容。
     *
     * 旧格式：| 时间 | 标题 | 分类 | [[文件名]] | 来源 |
     * 新格式：| 时间 | 标题 | 分类 | 质量 | [[文件名]] | 来源 |
     */
    public List<LogEntry> parseImportLog() {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");
        if (!Files.exists(logFile)) return new ArrayList<>();
        try {
            List<LogEntry> result = new ArrayList<>();
            for (String line : Files.readAllLines(logFile, StandardCharsets.UTF_8)) {
                if (!line.startsWith("|")) continue;
                String[] raw = line.split("\\|", -1);
                // 去掉 split 产生的首尾空段，trim 每个单元格
                List<String> cells = new ArrayList<>();
                for (int i = 1; i < raw.length - 1; i++) cells.add(raw[i].trim());
                if (cells.isEmpty()) continue;

                // 跳过分隔行（|---|---|）与表头
                if (cells.get(0).matches("-+")) continue;
                if (cells.get(0).equals("时间")
                    || (cells.size() > 1 && cells.get(1).equals("标题"))) continue;

                // ── 结构化定位（不再按列数猜格式，兼容历史含 | 的坏行）──────────────
                //   wikilink = 形如 [[...]] 的单元格；来源 = 含 :// 的单元格（取最后一个）
                int wikiIdx = -1, urlIdx = -1;
                for (int i = 0; i < cells.size(); i++) {
                    String c = cells.get(i);
                    if (wikiIdx < 0 && c.matches("\\[\\[.+]]")) wikiIdx = i;
                    if (c.contains("://")) urlIdx = i;
                }
                // 定位不到笔记链接的行视为损坏/无效，跳过（避免把错误数据塞给管理页）
                if (wikiIdx < 0) continue;

                String time      = cells.get(0);
                String title     = cells.size() > 1 ? cells.get(1) : "";
                String category  = cells.size() > 2 ? cells.get(2) : "";
                String wikilink  = cells.get(wikiIdx);
                String sourceUrl = urlIdx >= 0 ? cells.get(urlIdx) : "";

                // 质量列 = wikilink 前一格且为纯数字（旧 5 列格式无此列 → 0）
                int quality = 0;
                if (wikiIdx > 0 && cells.get(wikiIdx - 1).matches("\\d+")) {
                    try { quality = Integer.parseInt(cells.get(wikiIdx - 1)); }
                    catch (NumberFormatException ignored) {}
                }

                String stem     = wikilink.replaceAll("^\\[\\[(.+)]]$", "$1");
                String filename = stem.endsWith(".md") ? stem : stem + ".md";
                result.add(new LogEntry(time, title, category, filename, sourceUrl, quality));
            }
            return result;
        } catch (IOException e) {
            log.warn("Cannot parse import log: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 扫描 vault 内所有 .md 笔记文件（排除 _ 开头的索引文件），
     * 从 YAML frontmatter 读取 url / title / category / date 字段，
     * 把不在现有日志里的条目重新写回 _导入记录.md。
     *
     * 用于：记录文件被误删或清空后，从磁盘实际文件恢复导入记录。
     * 返回结果摘要字符串。
     */
    public String rebuildLogFromVault() {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");

        Set<String> existingUrls = new HashSet<>();
        for (LogEntry e : parseImportLog()) existingUrls.add(e.sourceUrl());

        record ScannedEntry(String date, String title, String category,
                            String filename, String url) {}
        List<ScannedEntry> found = new ArrayList<>();

        try {
            Files.walk(Paths.get(vaultPath))
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.getFileName().toString().startsWith("_"))
                .forEach(p -> {
                    try {
                        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                        if (lines.isEmpty() || !"---".equals(lines.get(0))) return;

                        String title = null, date = null, url = null;
                        boolean inYaml = false;

                        for (String line : lines) {
                            if ("---".equals(line.trim())) {
                                if (!inYaml) { inYaml = true; continue; } else break;
                            }
                            if (!inYaml) continue;
                            if (line.startsWith("title:"))
                                title = line.replace("title:", "").trim().replace("\"", "");
                            if (line.startsWith("date:"))
                                date = line.replace("date:", "").trim();
                            if (line.startsWith("url:"))
                                url = line.replace("url:", "").trim().replace("\"", "");
                        }

                        if (url != null && !url.isBlank() && !existingUrls.contains(url)) {
                            String filename = p.getFileName().toString();
                            Path parentDir = p.getParent();
                            Path relativeDir = Paths.get(vaultPath).relativize(parentDir);
                            String category = relativeDir.toString()
                                .replace("\\", " - ").replace("/", " - ");
                            found.add(new ScannedEntry(
                                date != null ? date : "未知日期",
                                title != null ? title : filename,
                                category.isBlank() ? "根目录" : category,
                                filename, url));
                            existingUrls.add(url);
                        }
                    } catch (IOException ignored) {}
                });
        } catch (IOException e) {
            log.warn("Vault scan failed: {}", e.getMessage());
            return "扫描失败：" + e.getMessage();
        }

        if (found.isEmpty()) {
            return "未发现新的可恢复记录（所有文件已在日志中，或 URL 字段缺失）";
        }

        found.sort((a, b) -> b.date().compareTo(a.date()));
        int count = 0;
        for (ScannedEntry e : found) {
            appendToImportLog(e.title(), e.category(), e.filename(), e.url(), 0);
            count++;
        }

        log.info("Vault scan recovered {} entries", count);
        return "扫描 vault 完成，恢复了 " + count + " 条导入记录";
    }

    /**
     * 彻底清空 _导入记录.md（保留空表头）。
     * 仅供「危险操作：清除全部历史」使用，不可恢复。
     */

    /**
     * 扫描 vault，找到同一 URL 对应多个笔记文件的情况（重导入副本），
     * 保留文件名日期最早的版本（原始版），删除其余副本。
     * 返回操作摘要。
     */
    public String cleanDuplicateNotes() {
        Map<String, List<Path>> urlToFiles = new java.util.LinkedHashMap<>();
        try (var stream = Files.walk(Paths.get(vaultPath))) {
            stream.filter(p -> p.toString().endsWith(".md"))
                  .filter(p -> !p.getFileName().toString().startsWith("_"))
                  .forEach(p -> {
                      try {
                          String content = Files.readString(p, StandardCharsets.UTF_8);
                          if (!content.startsWith("---")) return;
                          for (String line : content.split("\n")) {
                              if (line.startsWith("url:")) {
                                  String noteUrl = line.replace("url:", "").trim().replace("\"", "");
                                  if (!noteUrl.isBlank())
                                      urlToFiles.computeIfAbsent(noteUrl, k -> new ArrayList<>()).add(p);
                                  break;
                              }
                          }
                      } catch (IOException ignored) {}
                  });
        } catch (IOException e) {
            return "扫描失败：" + e.getMessage();
        }

        int deleted = 0;
        for (List<Path> files : urlToFiles.values()) {
            if (files.size() <= 1) continue;
            // 按文件名前缀日期排序，保留最早（原始），删除后来的副本
            files.sort((a, b) -> extractDateFromFilename(a).compareTo(extractDateFromFilename(b)));
            for (int i = 1; i < files.size(); i++) {
                try {
                    Files.deleteIfExists(files.get(i));
                    log.info("Deleted duplicate note: {}", files.get(i));
                    deleted++;
                } catch (IOException e) {
                    log.warn("Cannot delete duplicate {}: {}", files.get(i), e.getMessage());
                }
            }
        }
        return deleted == 0
            ? "没有发现重复文件，vault 已经干净"
            : "已删除 " + deleted + " 个重复副本，每篇文章保留了最早的原始版本";
    }

    public void clearImportLog() {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");
        String emptyHeader = "# 导入记录\n\n"
            + "| 时间 | 标题 | 分类 | 质量 | 笔记 | 来源 |\n"
            + "|---|---|---|---|---|---|\n";
        try {
            Files.writeString(logFile, emptyHeader, StandardCharsets.UTF_8);
            log.info("Import log cleared (purge-history).");
        } catch (IOException e) {
            log.warn("Cannot clear import log: {}", e.getMessage());
        }
    }

    /**
     * 从 _导入记录.md 中删除与指定 URL 匹配的行。
     * 在"完全删除"操作时调用，保持日志与磁盘文件同步。
     */
    public synchronized void removeFromImportLog(String sourceUrl) {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");
        if (!Files.exists(logFile)) return;
        try {
            String content = Files.readString(logFile, StandardCharsets.UTF_8);
            // 删除包含该 URL 的整行（日志行格式固定，URL 在最后一列）
            String escaped  = java.util.regex.Pattern.quote(sourceUrl);
            String cleaned  = content.replaceAll("(?m)^\\|[^\\n]*" + escaped + "[^\\n]*\\n?", "");
            Files.writeString(logFile, cleaned, StandardCharsets.UTF_8);
            log.info("Removed from import log: {}", sourceUrl);
        } catch (IOException e) {
            log.warn("Cannot remove from import log: {}", e.getMessage());
        }
    }

    public synchronized void updateImportLogCategory(String sourceUrl, String newCategory) {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");
        if (!Files.exists(logFile)) return;
        try {
            String content = Files.readString(logFile, StandardCharsets.UTF_8);
            String escaped = java.util.regex.Pattern.quote(sourceUrl);
            java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
                "(?m)^(\\|[^|]+\\|[^|]+\\|)[^|]+(\\|[^|]+\\|[^|]+\\|" + escaped + "[^|]*\\|)$");
            java.util.regex.Matcher matcher = pattern.matcher(content);
            if (matcher.find()) {
                String replacement = matcher.group(1) + newCategory + matcher.group(2);
                content = matcher.replaceAll(replacement);
                Files.writeString(logFile, content, StandardCharsets.UTF_8);
                log.info("Updated import log category for {}: {}", sourceUrl, newCategory);
            }
        } catch (IOException e) {
            log.warn("Cannot update import log category: {}", e.getMessage());
        }
    }

    /**
     * 在 vault 根目录维护 _导入记录.md（兼容旧调用，日期使用今天）。
     * quality 字段只记录在这里，不写入 Obsidian 笔记 YAML，避免干扰笔记阅读。
     */
    public void appendToImportLog(String title, String category, String filename,
                                   String sourceUrl, int quality) {
        appendToImportLog(title, category, filename, sourceUrl, quality, null);
    }

    /**
     * 清洗表格单元格文本：把会撑破 Markdown 表格的字符替换掉。
     * | → 全角 ｜（保留可读性，不改变列结构）；换行/回车 → 空格。
     */
    private static String cleanCell(String s) {
        if (s == null) return "";
        return s.replace("|", "｜").replace("\r", " ").replace("\n", " ").trim();
    }

    /**
     * 在 vault 根目录维护 _导入记录.md。
     * 每次成功导入后追加一行（最新在最前），包含 AI 质量分。
     *
     * @param quality      AI 质量评分（0=未评估，1-5=实际评分）
     * @param importedDate 首次导入日期（yyyy-MM-dd）。传 null 时使用今天。
     *                     重导入时传笔记的 imported: 字段值，保留原始追溯日期。
     */
    public synchronized void appendToImportLog(String title, String category, String filename,
                                   String sourceUrl, int quality, String importedDate) {
        Path logFile = Paths.get(vaultPath, "_导入记录.md");
        // 优先使用传入的首次导入日期；若为空则用今天（首次导入场景）
        String time = (importedDate != null && !importedDate.isBlank())
            ? importedDate
            : LocalDate.now().toString();
        String stem = filename.replace(".md", "");
        String qualityStr = quality > 0 ? String.valueOf(quality) : "-";
        // 转义单元格里的 | 和换行，避免撑破表格列（微信标题常含 |，如「…010 | 第三回… | 文字稿」）。
        // | → 全角 ｜（保留可读性），换行 → 空格，保证每行恒为 6 列。
        String safeTitle    = cleanCell(title);
        String safeCategory = cleanCell(category);
        // 新格式：6列（多了质量列）
        String newRow = "| " + time + " | " + safeTitle + " | " + safeCategory
            + " | " + qualityStr + " | [[" + stem + "]] | " + sourceUrl + " |\n";

        // 重导入去重：若 URL 已有记录，先删除旧行再写新行，避免同一篇文章出现多条
        removeFromImportLog(sourceUrl);

        try {
            if (!Files.exists(logFile)) {
                // 新建文件时用新格式表头
                String header = "# 导入记录\n\n"
                    + "| 时间 | 标题 | 分类 | 质量 | 笔记 | 来源 |\n"
                    + "|---|---|---|---|---|---|\n";
                Files.writeString(logFile, header + newRow, StandardCharsets.UTF_8);
            } else {
                String content = Files.readString(logFile, StandardCharsets.UTF_8);
                // 兼容旧格式（5列）和新格式（6列）的分隔行
                // 升级旧格式表头（5列 → 6列），兼容 Obsidian 格式化后的表头变体
                if (content.contains("| 时间 | 标题 | 分类 | 笔记 | 来源 |")) {
                    content = content.replace(
                        "| 时间 | 标题 | 分类 | 笔记 | 来源 |",
                        "| 时间 | 标题 | 分类 | 质量 | 笔记 | 来源 |");
                }

                // 找分隔行位置：兼容 |---|---| 和 Obsidian 格式化后的 | ---- | ---- |
                int insertAt = -1;
                int lineStart = 0;
                for (int ci = 0; ci <= content.length(); ci++) {
                    if (ci == content.length() || content.charAt(ci) == '\n') {
                        String fl = content.substring(lineStart, ci).trim();
                        // 分隔行：以 | 开头、以 | 结尾，去除 | - 空格后为空
                        if (fl.startsWith("|") && fl.endsWith("|") && fl.length() > 2
                                && fl.replace("|", "").replace("-", "").replace(" ", "").isEmpty()) {
                            insertAt = ci + 1; // 分隔行 \n 之后 = 第一条数据行起始处
                            break;
                        }
                        lineStart = ci + 1;
                    }
                }

                if (insertAt > 0 && insertAt <= content.length()) {
                    String updated = content.substring(0, insertAt) + newRow + content.substring(insertAt);
                    Files.writeString(logFile, updated, StandardCharsets.UTF_8);
                } else {
                    Files.writeString(logFile, content + newRow, StandardCharsets.UTF_8);
                }
            }
            log.debug("Import log updated: {} → {}/{} quality={}", title, category, filename, qualityStr);
        } catch (IOException e) {
            log.warn("Cannot update import log: {}", e.getMessage());
        }
    }

    private String buildRelatedSection(List<String> related) {
        if (related.isEmpty()) return "";
        String links = related.stream()
            .map(stem -> "- " + wikilink(stem))
            .collect(Collectors.joining("\n"));
        return "\n---\n\n## 相关笔记\n\n" + links + "\n";
    }

    /**
     * 生成带显示名称的 wikilink：[[文件名stem|去日期前缀的可读标题]]
     * stem 作为跳转目标（Obsidian 按文件名解析），display 作为展示文字。
     */
    private String wikilink(String stem) {
        String display = stem.replaceFirst("^\\d{8}_", "").replace("_", " ");
        return "[[" + stem + "|" + display + "]]";
    }

    // ─── 内容区块构建 ────────────────────────────────────────────────────

    /**
     * 视频内容区块：字幕/简介直接展开，不用折叠框，原因同 buildArticleSection()。
     * 视频简介通常有段落结构，直接展示便于阅读。
     * 无字幕时保留 [!warning] callout，因为那是信息提示，不是内容容器。
     */
    private String buildVideoSection(ArticleContent article) {
        String content = formatContent(article.getContent());
        boolean isAsr = content.contains("【字幕内容（AI语音转写）】");
        boolean hasSubtitle = content.contains("【字幕内容】");
        if (isAsr) {
            // AI语音转写：诚实标注来源，提醒可能有误差，与官方字幕区分开
            return "> [!info] 该视频无内嵌可提取字幕，以下内容由 AI 语音识别自动生成，"
                + "人名/专业术语可能存在少量误差，仅供参考\n\n"
                + "## 字幕内容（AI 转写）\n\n" + content + "\n";
        } else if (hasSubtitle) {
            return "## 字幕内容\n\n" + content + "\n";
        } else {
            return "> [!warning] 该视频无字幕，以下仅基于标题和简介分析，结果仅供参考\n\n"
                + "## 视频简介\n\n" + content + "\n";
        }
    }

    /**
     * 文章内容区块：原文直接展开，不用折叠框。
     * 理由：折叠框（callout）会把原文的 H1/H2 标题隐藏在里面，
     * Obsidian 的大纲面板和目录看不到这些标题，破坏文档结构。
     * 决策：保持原文的标题层级完整可见，代价是页面稍长。
     */
    private String buildArticleSection(ArticleContent article) {
        String content = article.getContent();
        if (content == null || content.isBlank()) return "## 正文\n\n_（无文字内容）_\n";
        String formatted = formatContent(content);
        // 若原文已有 H2/H3 标题，直接用；否则加一个 ## 正文 分隔
        boolean hasHeadings = formatted.contains("\n## ") || formatted.startsWith("## ");
        return hasHeadings ? formatted + "\n" : "## 正文\n\n" + formatted + "\n";
    }

    /** 把多行文本每行加 "> " 前缀，使其成为 callout 块内容 */
    private String prependQuote(String text) {
        return java.util.Arrays.stream(text.split("\n"))
            .map(line -> "> " + line)
            .collect(Collectors.joining("\n")) + "\n";
    }

    private String formatContent(String raw) {
        if (raw == null || raw.isBlank()) return "_（无文字内容）_";
        String[] paragraphs = raw.split("\n\n+");
        return java.util.Arrays.stream(paragraphs)
            .map(String::trim)
            .filter(p -> !p.isBlank())
            .collect(Collectors.joining("\n\n"));
    }

    // ─── 分类内容地图（MOC） ────────────────────────────────────────────────

    /**
     * 扫描指定分类文件夹下所有笔记的 YAML frontmatter，
     * 生成或覆盖 _地图.md 索引文件（以 _ 开头，不参与双链扫描）。
     *
     * 按时间倒序列出笔记，并将共享标签的笔记聚合成标签分组。
     * 每次写入新笔记后自动调用，保持地图实时更新。
     *
     * synchronized 防止同分类多篇文章并发导入时重复写入同一文件。
     */
    public synchronized void updateCategoryMoc(Path categoryDir, String categoryName) {
        if (!Files.isDirectory(categoryDir)) return;
        Path mocFile = categoryDir.resolve("_地图.md");

        record Entry(String date, String stem, String title, List<String> tags) {}
        List<Entry> entries = new ArrayList<>();

        try (var dirStream = Files.list(categoryDir)) {
            dirStream
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.getFileName().toString().startsWith("_")) // 跳过地图文件本身及其他索引
                .sorted()
                .forEach(p -> {
                    try {
                        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                        if (lines.isEmpty() || !"---".equals(lines.get(0))) return;

                        String noteTitle = null, date = null;
                        List<String> tags = new ArrayList<>();
                        boolean inYaml = false, inTags = false;

                        for (String line : lines) {
                            if ("---".equals(line.trim())) {
                                if (!inYaml) { inYaml = true; continue; } else break;
                            }
                            if (!inYaml) continue;
                            if (line.startsWith("title:"))
                                noteTitle = line.replace("title:", "").trim().replace("\"", "");
                            if (line.startsWith("date:"))
                                date = line.replace("date:", "").trim();
                            if (line.startsWith("tags:")) { inTags = true; continue; }
                            if (inTags) {
                                if (line.startsWith("  - "))
                                    tags.add(line.replace("  - ", "").trim());
                                else if (!line.startsWith(" "))
                                    inTags = false;
                            }
                        }

                        if (noteTitle != null && date != null) {
                            String stem = p.getFileName().toString().replaceAll("\\.md$", "");
                            entries.add(new Entry(date, stem, noteTitle, tags));
                        }
                    } catch (IOException ignored) {}
                });
        } catch (IOException e) {
            log.warn("MOC scan failed for [{}]: {}", categoryName, e.getMessage());
            return;
        }

        if (entries.isEmpty()) return;

        // 按日期倒序
        entries.sort(java.util.Comparator.comparing(Entry::date).reversed());

        // 收集标签 → 笔记映射（按出现次数倒序，仅展示 ≥2 篇的标签）
        Map<String, List<String>> tagToStems = new java.util.LinkedHashMap<>();
        for (Entry e : entries) {
            for (String tag : e.tags()) {
                tagToStems.computeIfAbsent(tag, k -> new ArrayList<>()).add(e.stem());
            }
        }
        List<Map.Entry<String, List<String>>> commonTags = tagToStems.entrySet().stream()
            .filter(kv -> kv.getValue().size() >= 2)
            .sorted(java.util.Comparator
                .comparingInt((Map.Entry<String, List<String>> kv) -> kv.getValue().size())
                .reversed())
            .collect(Collectors.toList());

        // ── 构建 Markdown ──────────────────────────────────────────────────
        StringBuilder sb = new StringBuilder();
        sb.append("---\ntitle: \"").append(categoryName).append(" · 内容地图\"\n---\n\n");
        sb.append("# ").append(categoryName).append(" · 内容地图\n\n");
        sb.append("> 共 **").append(entries.size()).append("** 篇")
          .append(" · 最近更新：").append(LocalDate.now()).append("\n\n");

        // 按时间排列
        sb.append("## 按时间\n\n");
        sb.append("| 日期 | 笔记 | 标签 |\n|------|------|------|\n");
        for (Entry e : entries) {
            String display = e.stem().replaceFirst("^\\d{8}_", "").replace("_", " ");
            String tagsStr = String.join("、", e.tags());
            sb.append("| ").append(e.date())
              .append(" | [[").append(e.stem()).append("|").append(display).append("]]")
              .append(" | ").append(tagsStr).append(" |\n");
        }

        // 按标签聚合（有共同标签时才显示）
        if (!commonTags.isEmpty()) {
            sb.append("\n## 按标签\n\n");
            for (var kv : commonTags) {
                String links = kv.getValue().stream()
                    .map(s -> "[[" + s + "]]")
                    .collect(Collectors.joining("、"));
                sb.append("**").append(kv.getKey()).append("**（")
                  .append(kv.getValue().size()).append(" 篇）→ ")
                  .append(links).append("\n\n");
            }
        }

        try {
            Files.writeString(mocFile, sb.toString(), StandardCharsets.UTF_8);
            log.info("MOC updated: {}/{}", categoryName, "_地图.md");
        } catch (IOException e) {
            log.warn("MOC write failed [{}]: {}", categoryName, e.getMessage());
        }
    }

    private String sanitize(String title) {
        if (title == null || title.isBlank()) return "untitled";
        String clean = title.replaceAll("[\\\\/:*?\"<>|]", "").replaceAll("\\s+", "_");
        return clean.substring(0, Math.min(clean.length(), 50));
    }

    public String reorganizeVault() {
        Path root = Paths.get(vaultPath);
        if (!Files.isDirectory(root)) {
            return "目录不存在：" + vaultPath;
        }

        int movedCount = 0;
        int failedCount = 0;
        int authorFixed = 0;
        int authorInferred = 0;
        int cleanedTracker = 0;
        StringBuilder detail = new StringBuilder();
        Set<Path> affectedDirs = new HashSet<>();

        try {
            List<Path> allMdFiles;
            try (var stream = Files.walk(root)) {
                allMdFiles = stream
                    .filter(p -> p.toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().startsWith("_"))
                    .collect(Collectors.toList());
            }

            // ── 第一遍：建立 __biz -> author 映射（同公众号的文章共享作者） ──
            Map<String, String> bizToAuthor = new HashMap<>();
            for (Path file : allMdFiles) {
                try {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    if (lines.isEmpty() || !"---".equals(lines.get(0))) continue;
                    String fileAuthor = null, fileUrl = null;
                    boolean inYaml = false;
                    for (String line : lines) {
                        if ("---".equals(line.trim())) {
                            if (!inYaml) { inYaml = true; continue; } else break;
                        }
                        if (!inYaml) continue;
                        if (line.startsWith("author:")) {
                            fileAuthor = line.replace("author:", "").trim().replace("\"", "");
                        }
                        if (line.startsWith("url:")) {
                            fileUrl = line.replace("url:", "").trim().replace("\"", "");
                        }
                    }
                    if (fileAuthor != null && !fileAuthor.isBlank() && fileUrl != null) {
                        String biz = extractBizParam(fileUrl);
                        if (biz != null) {
                            bizToAuthor.putIfAbsent(biz, fileAuthor);
                        }
                    }
                } catch (Exception ignored) {}
            }
            log.info("Built __biz -> author mapping with {} entries", bizToAuthor.size());

            for (Path file : allMdFiles) {
                try {
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    if (lines.isEmpty() || !"---".equals(lines.get(0))) continue;

                    String title = null, source = null, author = null, url = null;
                    boolean inYaml = false;
                    int authorLineIdx = -1;

                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        if ("---".equals(line.trim())) {
                            if (!inYaml) { inYaml = true; continue; } else break;
                        }
                        if (!inYaml) continue;
                        if (line.startsWith("title:")) {
                            title = line.replace("title:", "").trim().replace("\"", "");
                        }
                        if (line.startsWith("source:")) {
                            source = line.replace("source:", "").trim().replace("\"", "");
                        }
                        if (line.startsWith("author:")) {
                            author = line.replace("author:", "").trim().replace("\"", "");
                            authorLineIdx = i;
                        }
                        if (line.startsWith("url:")) {
                            url = line.replace("url:", "").trim().replace("\"", "");
                        }
                    }

                    // ── 作者补全：当 author 为空时，依次尝试 __biz 映射和 URL 重新抓取 ──
                    if (author == null || author.isBlank()) {
                        // 1. 先从 __biz -> author 映射中查找（同公众号共享作者）
                        if (url != null && !url.isBlank()) {
                            String biz = extractBizParam(url);
                            if (biz != null && bizToAuthor.containsKey(biz)) {
                                author = bizToAuthor.get(biz);
                                authorInferred++;
                                detail.append("🔗 推断作者: ").append(file.getFileName())
                                      .append(" -> ").append(author).append(" (同公众号)\n");
                                if (authorLineIdx >= 0) {
                                    lines.set(authorLineIdx, "author: \"" + author + "\"");
                                    Files.write(file, lines, StandardCharsets.UTF_8);
                                }
                            }
                        }
                        // 2. 映射中没有，尝试从 URL 重新抓取
                        if ((author == null || author.isBlank()) && url != null && !url.isBlank()) {
                            log.info("Attempting to fetch author for: {}", file.getFileName());
                            String fetchedAuthor = articleParser.fetchAuthorFromUrl(url);
                            if (!fetchedAuthor.isBlank()) {
                                author = fetchedAuthor;
                                authorFixed++;
                                detail.append("🔧 补全作者: ").append(file.getFileName())
                                      .append(" -> ").append(author).append("\n");
                                if (authorLineIdx >= 0) {
                                    lines.set(authorLineIdx, "author: \"" + author + "\"");
                                    Files.write(file, lines, StandardCharsets.UTF_8);
                                }
                                // 将新获取的作者加入映射，供后续文章使用
                                String biz = extractBizParam(url);
                                if (biz != null) {
                                    bizToAuthor.putIfAbsent(biz, author);
                                }
                            }
                        }
                    }

                    // 没有 url 和 source 的文件（如个人档案）跳过迁移
                    if ((url == null || url.isBlank()) && (source == null || source.isBlank())) {
                        log.info("Skipping (no url/source): {}", file.getFileName());
                        continue;
                    }

                    String platform = source;
                    if (platform == null || platform.isBlank() || platform.contains("://")) {
                        String detectUrl = (url != null && !url.isBlank()) ? url : platform;
                        platform = ArticleParser.detectPlatform(detectUrl);
                    }

                    Path targetDir = getPlatformPath(platform, author);
                    Path targetFile = targetDir.resolve(file.getFileName());

                    if (!file.getParent().equals(targetDir)) {
                        Files.createDirectories(targetDir);
                        Files.move(file, targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        log.info("Moved: {} -> {}", file, targetFile);
                        detail.append("✅ 移动: ").append(file.getFileName()).append(" -> ").append(getDisplayName(targetDir)).append("\n");
                        movedCount++;
                        affectedDirs.add(targetDir);
                        affectedDirs.add(file.getParent());
                        file = targetFile;
                    } else {
                        affectedDirs.add(file.getParent());
                    }
                    // 无论是否移动，都检查并更新 tracker 和日志中的路径
                    if (url != null && !url.isBlank()) {
                        Path trackedPath = urlTracker.getFilePath(url);
                        if (trackedPath == null || !trackedPath.equals(file)) {
                            urlTracker.updateFilePath(url, file);
                            updateImportLogCategory(url, getDisplayName(file.getParent()));
                            detail.append("📝 更新记录: ").append(file.getFileName()).append("\n");
                        }
                    }

                } catch (Exception e) {
                    log.warn("Failed to process migration for {}: {}", file.getFileName(), e.getMessage());
                    detail.append("❌ 失败: ").append(file.getFileName()).append(": ").append(e.getMessage()).append("\n");
                    failedCount++;
                }
            }

            // 清理空子目录
            cleanEmptyDirectories(root);

            // 更新地图
            for (Path dir : affectedDirs) {
                if (Files.isDirectory(dir)) {
                    updateCategoryMoc(dir, getDisplayName(dir));
                }
            }

            // 清理 tracker 中指向不存在文件的记录：搜索文件系统找到新位置
            try (var stream = Files.walk(root)) {
                Map<String, Path> filenameToPath = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().startsWith("_"))
                    .collect(Collectors.toMap(
                        p -> p.getFileName().toString(),
                        p -> p,
                        (p1, p2) -> p1
                    ));
                for (Map.Entry<String, Path> entry : new HashMap<>(urlTracker.getUrlToFileMap()).entrySet()) {
                    Path trackedPath = entry.getValue();
                    if (trackedPath == null || !Files.exists(trackedPath)) {
                        String filename = trackedPath != null ? trackedPath.getFileName().toString() : "";
                        if (!filename.isBlank() && filenameToPath.containsKey(filename)) {
                            Path newPath = filenameToPath.get(filename);
                            urlTracker.updateFilePath(entry.getKey(), newPath);
                            updateImportLogCategory(entry.getKey(), getDisplayName(newPath.getParent()));
                            cleanedTracker++;
                            detail.append("🔧 修复丢失记录: ").append(filename).append("\n");
                        }
                    }
                }
            }

        } catch (IOException e) {
            return "遍历文件失败: " + e.getMessage();
        }

        return String.format("自动归档完成：成功移动 %d 篇笔记，失败 %d 篇，补全作者 %d 篇，推断作者 %d 篇，修复记录 %d 条\n\n%s",
            movedCount, failedCount, authorFixed, authorInferred, cleanedTracker, detail);
    }

    /**
     * 同步所有 tracker 记录与实际文件位置。
     * 当用户在 Obsidian 中手动移动/重命名文件时，调用此方法更新数据库记录。
     * 由 FileWatcherService 自动触发，或用户手动点击「同步」按钮触发。
     * 同时更新导入记录中的分类列，确保显示的是真实目录路径而非旧的 AI 分类。
     */
    public String syncAllTrackers() {
        Path root = Paths.get(vaultPath);
        if (!Files.isDirectory(root)) {
            return "目录不存在：" + vaultPath;
        }

        int pathFixed = 0;
        int categoryFixed = 0;
        StringBuilder detail = new StringBuilder();

        try {
            Map<String, Path> filenameToPath = new HashMap<>();
            Map<String, Path> urlToPath = new HashMap<>();

            try (var stream = Files.walk(root)) {
                stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().startsWith("_"))
                    .forEach(p -> {
                        filenameToPath.put(p.getFileName().toString(), p);
                        try {
                            boolean inYaml = false;
                            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                                if (line.trim().equals("---")) {
                                    if (!inYaml) { inYaml = true; continue; }
                                    else break;
                                }
                                if (!inYaml) continue;
                                if (line.startsWith("url:")) {
                                    String noteUrl = line.substring("url:".length()).trim().replace("\"", "");
                                    if (!noteUrl.isBlank()) {
                                        urlToPath.put(noteUrl, p);
                                    }
                                    break;
                                }
                            }
                        } catch (IOException ignored) {}
                    });
            }

            Map<String, String> urlToLogCategory = new HashMap<>();
            for (LogEntry e : parseImportLog()) {
                urlToLogCategory.put(e.sourceUrl(), e.category());
            }

            for (Map.Entry<String, Path> entry : new HashMap<>(urlTracker.getUrlToFileMap()).entrySet()) {
                String url = entry.getKey();
                Path trackedPath = entry.getValue();
                Path actualPath = null;

                if (trackedPath != null && Files.exists(trackedPath)) {
                    actualPath = trackedPath;
                } else if (urlToPath.containsKey(url)) {
                    actualPath = urlToPath.get(url);
                } else if (trackedPath != null) {
                    String filename = trackedPath.getFileName().toString();
                    if (filenameToPath.containsKey(filename)) {
                        actualPath = filenameToPath.get(filename);
                    }
                }

                if (actualPath != null) {
                    String newCategory = getDisplayName(actualPath.getParent());
                    boolean pathChanged = (trackedPath == null || !trackedPath.equals(actualPath));
                    String currentCat = urlToLogCategory.get(url);
                    boolean categoryChanged = (currentCat == null || !currentCat.equals(newCategory));

                    if (pathChanged) {
                        urlTracker.updateFilePath(url, actualPath);
                        pathFixed++;
                    }

                    if (categoryChanged) {
                        updateImportLogCategory(url, newCategory);
                        categoryFixed++;
                    }

                    if (pathChanged || categoryChanged) {
                        detail.append("🔧 ").append(actualPath.getFileName())
                              .append(" → ").append(newCategory);
                        if (pathChanged) detail.append(" [路径修复]");
                        if (categoryChanged) detail.append(" [分类更新]");
                        detail.append("\n");
                    }
                }
            }

        } catch (IOException e) {
            return "同步失败: " + e.getMessage();
        }

        String summary = String.format("同步完成：修复路径 %d 条，更新分类 %d 条", pathFixed, categoryFixed);
        if (pathFixed + categoryFixed > 0) {
            log.info("Tracker sync completed: {} path fixes, {} category fixes", pathFixed, categoryFixed);
            return summary + "\n\n" + detail;
        }
        return summary + "，无需修改";
    }

    /**
     * 从笔记 YAML 中读取质量评分。
     * @param notePath 笔记文件路径
     * @return 质量评分（0=未评估，1-5=实际评分）
     */
    public int getQualityFromNote(Path notePath) {
        if (!Files.exists(notePath)) return 0;
        try {
            boolean inYaml = false;
            for (String line : Files.readAllLines(notePath, StandardCharsets.UTF_8)) {
                if (line.trim().equals("---")) {
                    if (!inYaml) { inYaml = true; continue; }
                    else break;
                }
                if (!inYaml) continue;
                if (line.startsWith("quality:")) {
                    String value = line.substring("quality:".length()).trim();
                    try { return Integer.parseInt(value); }
                    catch (NumberFormatException e) { return 0; }
                }
            }
        } catch (IOException e) {
            log.warn("Failed to read quality from note: {}", notePath);
        }
        return 0;
    }

    /**
     * 更新笔记 YAML 中的质量评分字段。
     * 如果字段不存在则添加，如果已存在则更新。
     * @param notePath 笔记文件路径
     * @param quality 新的质量评分（0-5）
     * @return 是否更新成功
     */
    public boolean updateQualityInNote(Path notePath, int quality) {
        if (!Files.exists(notePath)) return false;
        try {
            List<String> lines = Files.readAllLines(notePath, StandardCharsets.UTF_8);
            boolean inYaml = false;
            int qualityLine = -1;
            int endYaml = -1;

            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.trim().equals("---")) {
                    if (!inYaml) {
                        inYaml = true;
                    } else {
                        endYaml = i;
                        break;
                    }
                }
                if (inYaml && endYaml < 0 && line.startsWith("quality:")) {
                    qualityLine = i;
                }
            }

            if (qualityLine >= 0) {
                lines.set(qualityLine, "quality: " + quality);
            } else if (endYaml > 0) {
                lines.add(endYaml, "quality: " + quality);
            } else {
                log.warn("Cannot find YAML section in note: {}", notePath);
                return false;
            }

            Files.write(notePath, lines, StandardCharsets.UTF_8);
            log.info("Updated quality in note: {} → {}", notePath, quality);
            return true;
        } catch (IOException e) {
            log.error("Failed to update quality in note: {}", e.getMessage());
            return false;
        }
    }

    /** 从微信公众号 URL 中提取 __biz 参数（公众号唯一标识）。
     * 短链接格式（/s/xxx）会抓取页面从 JS 代码中提取 biz。 */
    private String extractBizParam(String url) {
        if (url == null) return null;
        // 长链接直接提取
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("__biz=([^&#\\s]+)").matcher(url);
        if (m.find()) return m.group(1);
        // 短链接：抓取页面从 script 中提取 window.biz
        if (url.contains("mp.weixin.qq.com/s/") && !url.contains("__biz=")) {
            try {
                org.jsoup.nodes.Document doc = org.jsoup.Jsoup.connect(url)
                    .userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .header("Referer", "https://mp.weixin.qq.com/")
                    .timeout(5_000).get();
                String html = doc.html();
                // 尝试多种可能的 biz 赋值格式
                m = java.util.regex.Pattern.compile("var\\s+biz\\s*=\\s*['\"]([^'\"]+)['\"]")
                    .matcher(html);
                if (m.find()) return m.group(1);
                m = java.util.regex.Pattern.compile("window\\.__biz\\s*=\\s*['\"]([^'\"]+)['\"]")
                    .matcher(html);
                if (m.find()) return m.group(1);
                m = java.util.regex.Pattern.compile("window\\.biz\\s*=\\s*['\"]([^'\"]+)['\"]")
                    .matcher(html);
                if (m.find()) return m.group(1);
                m = java.util.regex.Pattern.compile("__biz=([^&#\\s\"']+)")
                    .matcher(html);
                if (m.find()) return m.group(1);
            } catch (Exception e) {
                log.warn("Failed to resolve short WeChat URL {}: {}", url, e.getMessage());
            }
        }
        return null;
    }

    private void cleanEmptyDirectories(Path path) {
        if (!Files.isDirectory(path)) return;
        try (var stream = Files.list(path)) {
            List<Path> children = stream.collect(Collectors.toList());
            for (Path child : children) {
                if (Files.isDirectory(child)) {
                    cleanEmptyDirectories(child);
                }
            }
        } catch (IOException ignored) {}

        try {
            boolean isEmpty = true;
            Path moc = path.resolve("_地图.md");
            try (var stream = Files.list(path)) {
                List<Path> files = stream.collect(Collectors.toList());
                for (Path f : files) {
                    if (!f.equals(moc) && !f.getFileName().toString().startsWith(".")) {
                        isEmpty = false;
                        break;
                    }
                }
            }
            if (isEmpty && !path.equals(Paths.get(vaultPath))) {
                if (Files.exists(moc)) {
                    Files.delete(moc);
                }
                Files.delete(path);
                log.info("Deleted empty directory: {}", path);
            }
        } catch (IOException ignored) {}
    }
}
