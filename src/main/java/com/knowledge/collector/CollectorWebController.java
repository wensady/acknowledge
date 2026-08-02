package com.knowledge.collector;

import com.knowledge.collector.service.ArticleService;
import com.knowledge.collector.service.ArticleService.ImportInfo;
import com.knowledge.collector.service.MarkdownWriter;
import com.knowledge.collector.service.ProcessedUrlTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * 本地 Web 界面：打开浏览器访问 http://localhost:8080
 * 直接粘贴链接，不需要手动编辑文件
 */
@Controller
public class CollectorWebController {

    private static final Logger log = LoggerFactory.getLogger(CollectorWebController.class);

    private final ArticleService articleService;
    private final ProcessedUrlTracker urlTracker;
    private final MarkdownWriter markdownWriter;
    private final com.knowledge.collector.service.AsrService asrService;
    private final com.knowledge.collector.service.DeepSeekClient deepSeekClient;

    @Value("${obsidian.vault.path}")
    private String vaultPath;

    @Value("${pending.urls.file}")
    private String pendingUrlsFile;

    public CollectorWebController(ArticleService articleService,
                                  ProcessedUrlTracker urlTracker,
                                  MarkdownWriter markdownWriter,
                                  com.knowledge.collector.service.AsrService asrService,
                                  com.knowledge.collector.service.DeepSeekClient deepSeekClient) {
        this.articleService = articleService;
        this.urlTracker = urlTracker;
        this.markdownWriter = markdownWriter;
        this.asrService = asrService;
        this.deepSeekClient = deepSeekClient;
    }

    /**
     * POST /process
     * 接收表单提交的 URL 列表，逐个处理，返回结果页面
     */
    @PostMapping(value = "/process", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String processUrls(@RequestParam String urls) {
        List<String> urlList = Arrays.stream(urls.split("[\\r\\n]+"))
            .map(String::trim)
            .filter(u -> u.startsWith("http"))
            .distinct()
            .toList();

        if (urlList.isEmpty()) {
            return buildResultPage("没有检测到有效链接", List.of(), List.of());
        }

        List<String> okList   = new ArrayList<>();
        List<String> failList = new ArrayList<>();

        for (String url : urlList) {
            String normUrl = ArticleService.normalizeUrl(url);
            ProcessedUrlTracker.Status status = urlTracker.check(normUrl);

            if (status == ProcessedUrlTracker.Status.DONE) {
                okList.add(buildSkipItem(url));
                continue;
            }

            // FILE_LOST：先清旧记录，避免 processed_urls.txt 写入重复行
            boolean isRefresh = (status == ProcessedUrlTracker.Status.FILE_LOST);
            if (isRefresh) {
                log.info("FILE_LOST detected in /process, clearing old record: {}", normUrl);
                urlTracker.removeUrl(normUrl);
            }

            // 提示用户：豆瓣/知乎需要用书签，服务器无法登录
            String platform = com.knowledge.collector.service.ArticleParser.detectPlatform(normUrl);
            if (platform.equals("豆瓣") || platform.equals("知乎") || platform.equals("小红书")) {
                failList.add(buildLoginRequiredItem(url, platform));
                continue;
            }

            var result = articleService.processUrl(normUrl);
            if (result.isPresent()) okList.add(buildOkItem(result.get(), url, isRefresh));
            else                    failList.add(buildFailItem(url, articleService.lastFailReason()));
        }

        return buildResultPage("处理完成", okList, failList);
    }

    /**
     * GET /import-log
     * 以网页形式展示 _导入记录.md 的内容（按行渲染成 HTML 表格）
     */
    @GetMapping(value = "/import-log", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String importLog() {
        java.nio.file.Path logFile = Paths.get(vaultPath, "_导入记录.md");
        String tableHtml;
        try {
            if (!Files.exists(logFile)) {
                tableHtml = "<p class='empty'>暂无导入记录</p>";
            } else {
                List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
                StringBuilder tb = new StringBuilder("<table><thead>");
                boolean inBody = false;
                for (String line : lines) {
                    if (!line.startsWith("|")) continue;
                    if (line.startsWith("|---|")) { tb.append("</thead><tbody>"); inBody = true; continue; }
                    String[] cols = line.split("\\|");
                    tb.append("<tr>");
                    for (int i = 1; i < cols.length; i++) {
                        tb.append(inBody ? "<td>" : "<th>")
                          .append(cols[i].trim())
                          .append(inBody ? "</td>" : "</th>");
                    }
                    tb.append("</tr>");
                }
                if (inBody) tb.append("</tbody>");
                tb.append("</table>");
                tableHtml = tb.toString();
            }
        } catch (IOException e) {
            tableHtml = "<p class='empty'>读取失败：" + e.getMessage() + "</p>";
        }

        return """
            <!DOCTYPE html>
            <html lang="zh">
            <head><meta charset="UTF-8"><title>导入记录</title>
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;
                     margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:960px;
                      margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 24px;font-size:20px;color:#1a1a1a}
                table{width:100%%;border-collapse:collapse;font-size:13.5px}
                th{background:#f8fafc;padding:10px 14px;text-align:left;
                   border-bottom:2px solid #e2e8f0;color:#475569;white-space:nowrap}
                td{padding:10px 14px;border-bottom:1px solid #f1f5f9;
                   color:#1e293b;word-break:break-all;vertical-align:top}
                tr:hover td{background:#f8fafc}
                .empty{color:#aaa;font-size:14px;padding:20px 0}
                .actions{margin-top:28px;display:flex;gap:12px}
                a.btn{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                  padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
                a.btn:hover{background:#4f46e5}
            </style>
            </head>
            <body><div class="card">
                <h2>导入记录</h2>
                %s
                <div class="actions">
                    <a class="btn" href="/">← 返回首页</a>
                </div>
            </div></body></html>
            """.formatted(tableHtml);
    }

    /**
     * GET /asr-progress
     * B站无字幕视频语音识别进度页：读取 ASR output 目录下所有 *_progress.json，
     * 渲染成进度表，页面每 3 秒自动刷新。视频转写耗时较长时可开着这个页面看进度。
     */
    @GetMapping(value = "/asr-progress", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String asrProgress() {
        StringBuilder rows = new StringBuilder();
        int count = 0;
        try {
            Path outDir = asrService.getOutputDir();
            if (Files.isDirectory(outDir)) {
                com.fasterxml.jackson.databind.ObjectMapper om =
                    new com.fasterxml.jackson.databind.ObjectMapper();
                List<Path> files;
                try (var s = Files.list(outDir)) {
                    files = s.filter(p -> p.getFileName().toString().endsWith("_progress.json"))
                             .sorted((a, b) -> Long.compare(b.toFile().lastModified(),
                                                            a.toFile().lastModified()))
                             .toList();
                }
                for (Path f : files) {
                    try {
                        var node = om.readTree(Files.readString(f, StandardCharsets.UTF_8));
                        String title = node.path("title").asText("");
                        String stem  = node.path("stem").asText("");
                        String stage = node.path("stage").asText("");
                        int percent  = node.path("percent").asInt(0);
                        int done     = node.path("done").asInt(0);
                        int total    = node.path("total").asInt(0);
                        double updated = node.path("updated").asDouble(0);

                        String name = title.isBlank() ? stem : title;
                        long agoSec = updated > 0
                            ? Math.max(0, (System.currentTimeMillis() / 1000L) - (long) updated)
                            : -1;
                        boolean finished = "完成".equals(stage);
                        // 超过5分钟没更新且未完成，视为可能已停止
                        boolean stale = !finished && agoSec > 300;

                        String barColor = finished ? "#10b981" : stale ? "#f59e0b" : "#6366f1";
                        String stageText = finished ? "✅ 完成"
                            : stale ? "⚠️ " + stage + "（可能已停止）"
                            : "⏳ " + stage;
                        String agoText = agoSec < 0 ? "—"
                            : agoSec < 60 ? agoSec + " 秒前"
                            : (agoSec / 60) + " 分钟前";

                        rows.append("<tr>")
                            .append("<td style='max-width:360px'>").append(escapeHtml(name)).append("</td>")
                            .append("<td>")
                            .append("<div style='background:#f1f5f9;border-radius:8px;height:18px;")
                            .append("width:220px;overflow:hidden'>")
                            .append("<div style='height:100%;width:").append(percent).append("%;")
                            .append("background:").append(barColor).append(";transition:width .3s'></div>")
                            .append("</div>")
                            .append("<span style='font-size:12px;color:#64748b'>")
                            .append(percent).append("% （").append(done).append("/").append(total).append(" 段）</span>")
                            .append("</td>")
                            .append("<td style='white-space:nowrap;font-size:13px'>").append(stageText).append("</td>")
                            .append("<td style='white-space:nowrap;color:#94a3b8;font-size:12px'>").append(agoText).append("</td>")
                            .append("</tr>\n");
                        count++;
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            log.warn("asr-progress read failed: {}", e.getMessage());
        }

        String body = count == 0
            ? "<p style='color:#94a3b8;font-size:14px;padding:20px 0'>"
              + "暂无语音识别任务。<br>导入一个「无字幕」的B站视频后，这里会显示转写进度。</p>"
            : "<table style='width:100%;border-collapse:collapse;font-size:14px'>"
              + "<thead><tr>"
              + "<th style='text-align:left;padding:10px;border-bottom:2px solid #e2e8f0;color:#475569'>视频</th>"
              + "<th style='text-align:left;padding:10px;border-bottom:2px solid #e2e8f0;color:#475569'>进度</th>"
              + "<th style='text-align:left;padding:10px;border-bottom:2px solid #e2e8f0;color:#475569'>状态</th>"
              + "<th style='text-align:left;padding:10px;border-bottom:2px solid #e2e8f0;color:#475569'>更新</th>"
              + "</tr></thead><tbody>" + rows + "</tbody></table>";

        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>语音识别进度</title>
            <meta http-equiv="refresh" content="3">
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:32px 36px;max-width:900px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 6px;font-size:20px;color:#1a1a1a}
                .sub{color:#94a3b8;font-size:13px;margin:0 0 22px}
                td{padding:10px;border-bottom:1px solid #f1f5f9;vertical-align:middle}
                .foot{margin-top:24px;display:flex;gap:12px}
                a.btn{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:10px 24px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>🎙️ 语音识别进度</h2>
                <p class="sub">页面每 3 秒自动刷新 · 转写在后台进行，可关闭此页不影响</p>
                %s
                <div class="foot">
                    <a class="btn" href="/">← 返回首页</a>
                    <a class="btn" href="/manage" style="background:#10b981">📋 管理中心</a>
                </div>
            </div></body></html>
            """.formatted(body);
    }

    // ── Bookmarklet endpoint ─────────────────────────────────────────────────
    /** Request body sent by the bookmarklet JavaScript running in the user's browser. */
    public record ImportPageRequest(String url, String title, String html) {}

    /** JSON response returned to the bookmarklet (shown as overlay in the browser). */
    public record ImportPageResponse(boolean ok, String title, String message, String note) {}

    /**
     * POST /import-page
     * Called by the bookmarklet when the user clicks it on any supported site.
     * Receives pre-fetched HTML (the browser is already authenticated,
     * bypassing all anti-scrape measures) plus the source URL and page title.
     */
    @PostMapping(value = "/import-page", produces = "application/json;charset=UTF-8")
    @ResponseBody
    public ImportPageResponse importPage(@RequestBody ImportPageRequest req) {
        if (req == null || req.html() == null || req.html().isBlank()) {
            return new ImportPageResponse(false, null, "内容为空", null);
        }
        if (req.url() == null || req.url().isBlank()) {
            return new ImportPageResponse(false, null, "URL 缺失", null);
        }

        log.info("Bookmarklet import: [{}] {}", req.title(), req.url());

        String normUrl = ArticleService.normalizeUrl(req.url());
        ProcessedUrlTracker.Status status = urlTracker.check(normUrl);

        if (status == ProcessedUrlTracker.Status.DONE) {
            return new ImportPageResponse(false, null, "已导入过且文件存在，跳过重复。如需强制重新生成请先在管理页面删除记录", null);
        }

        String note = null;
        if (status == ProcessedUrlTracker.Status.FILE_LOST) {
            log.info("FILE_LOST detected, clearing old record and re-importing: {}", normUrl);
            urlTracker.removeUrl(normUrl);
            note = "（原笔记文件已删除，重新生成）";
        }

        var result = articleService.processRawContent(req.html(), req.url(), req.title());
        if (result.isPresent()) {
            return new ImportPageResponse(true, result.get().title(), null, note);
        }
        return new ImportPageResponse(false, null, articleService.lastFailReason(), null);
    }

    /**
     * POST /reprocess
     * 从已处理记录中删除指定 URL，然后重新导入。
     * 用于：导入失败但 URL 被记住了 / 文件内容有问题想重新生成。
     */
    @PostMapping(value = "/reprocess", produces = "application/json;charset=UTF-8")
    @ResponseBody
    public java.util.Map<String, Object> reprocess(@RequestParam String url) {
        if (url == null || url.isBlank()) {
            return java.util.Map.of("ok", false, "message", "URL 不能为空");
        }
        String normUrl = ArticleService.normalizeUrl(url.trim());
        urlTracker.removeUrl(normUrl);   // 先从记录里删掉
        var result = articleService.processUrl(normUrl);
        if (result.isPresent()) {
            return java.util.Map.of("ok", true, "title", result.get().title());
        }
        return java.util.Map.of("ok", false, "message", "重新导入失败，请查看日志");
    }

    /**
     * POST /scan-recover
     * 扫描 vault 内所有笔记文件，从 YAML frontmatter 重建导入记录。
     * 用于：_导入记录.md 或 processed_urls.txt 丢失/被清空后的数据恢复。
     */
    @PostMapping(value = "/scan-recover", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String scanRecover() {
        String result = markdownWriter.rebuildLogFromVault();
        return """
            <!DOCTYPE html>
            <html lang="zh">
            <head><meta charset="UTF-8"><title>扫描恢复</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;
                     margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:680px;
                      margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px;color:#1a1a1a}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;
                     font-size:15px;margin-bottom:24px}
                .actions{display:flex;gap:12px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                  padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style>
            </head>
            <body><div class="card">
                <h2>🔍 扫描恢复完成</h2>
                <p class="res">%s</p>
                <div class="actions">
                    <a href="/manage">📋 查看管理中心</a>
                </div>
            </div></body></html>
            """.formatted(result);
    }

    /**
     * POST /repair-backlinks
     * 扫描已有笔记，把所有共享标签的文章对互相补写双链
     */
    @PostMapping(value = "/repair-backlinks", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String repairBacklinks() {
        String result = markdownWriter.repairAllBacklinks();
        return """
            <!DOCTYPE html>
            <html lang="zh">
            <head><meta charset="UTF-8"><title>双链修复</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;
                     margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:680px;
                      margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px;color:#1a1a1a}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;
                     font-size:15px;margin-bottom:24px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                  padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style>
            </head>
            <body><div class="card">
                <h2>✅ 双链修复完成</h2>
                <p class="res">%s</p>
                <a href="/">← 返回首页</a>
            </div></body></html>
            """.formatted(result);
    }

    /**
     * GET /manage
     * 全功能导入管理中心：从导入日志读取富信息（标题/分类/时间），
     * 交叉比对三态状态，提供 Obsidian 直接跳转和一键删除（仅记录 or 记录+文件）。
     */
    @GetMapping(value = "/manage", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String managePage() {
        try {
            return managePageInternal();
        } catch (Exception e) {
            log.error("managePage error", e);
            return "<pre style='color:red;padding:20px;font-size:13px'>"
                + "<b>管理中心加载失败，错误信息：</b>\n\n"
                + e.getClass().getName() + ": " + e.getMessage() + "\n\n"
                + java.util.Arrays.stream(e.getStackTrace())
                    .limit(15)
                    .map(StackTraceElement::toString)
                    .collect(java.util.stream.Collectors.joining("\n"))
                + "\n\n<a href='/'>← 返回首页</a></pre>";
        }
    }

    private String managePageInternal() {
        // 从 _导入记录.md 获取标题/分类/时间（富信息）
        List<MarkdownWriter.LogEntry> logEntries = markdownWriter.parseImportLog();
        // Obsidian vault 名称：路径最后一段
        String vaultName = java.nio.file.Paths.get(vaultPath).getFileName().toString();

        long total  = logEntries.size();
        long lost   = logEntries.stream()
            .filter(e -> urlTracker.check(e.sourceUrl()) == ProcessedUrlTracker.Status.FILE_LOST)
            .count();
        long done   = total - lost;

        // 统计栏
        String stats = """
            <div style='display:flex;gap:12px;margin-bottom:20px;flex-wrap:wrap'>
                <div style='background:#f0fdf4;border:1px solid #bbf7d0;border-radius:10px;
                     padding:12px 20px;font-size:13px;color:#15803d'>
                    ✅ 正常&nbsp;<b>%d</b> 篇</div>
                <div style='background:#fef2f2;border:1px solid #fecaca;border-radius:10px;
                     padding:12px 20px;font-size:13px;color:#b91c1c'>
                    ⚠️ 文件丢失&nbsp;<b>%d</b> 篇</div>
                <div style='background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;
                     padding:12px 20px;font-size:13px;color:#475569'>
                    📚 共&nbsp;<b>%d</b> 篇</div>
            </div>
            """.formatted(done, lost, total);

        // 说明区
        String guide = """
            <div style='background:#fffbeb;border:1px solid #fde68a;border-radius:10px;
                 padding:12px 18px;font-size:13px;color:#92400e;margin-bottom:20px;line-height:1.8'>
                <b>操作说明</b><br>
                📂 <b>在 Obsidian 打开</b>：直接跳转到对应笔记（需要 Obsidian 已运行）<br>
                🔗 <b>打开原链接</b>：跳到原始网页，打开后点书签重新导入<br>
                🗑️ <b>删除记录</b>：仅删除导入记录，Obsidian 文件保留<br>
                💥 <b>删除文件+记录</b>：同时删除 Obsidian 笔记和导入记录（不可恢复）
            </div>
            """;

        // 表格行
        StringBuilder rows = new StringBuilder();
        for (MarkdownWriter.LogEntry e : logEntries) {
            ProcessedUrlTracker.Status st = urlTracker.check(e.sourceUrl());
            boolean isLost = st == ProcessedUrlTracker.Status.FILE_LOST;

            java.nio.file.Path actualPath = urlTracker.getFilePath(e.sourceUrl());
            String displayCategory;
            String relPath;
            if (actualPath != null && Files.exists(actualPath)) {
                java.nio.file.Path parentDir = actualPath.getParent();
                java.nio.file.Path relativeDir = java.nio.file.Paths.get(vaultPath).relativize(parentDir);
                displayCategory = relativeDir.toString().replace("\\", " - ").replace("/", " - ");
                relPath = java.nio.file.Paths.get(vaultPath).relativize(actualPath).toString();
            } else {
                displayCategory = e.category();
                relPath = e.category() + "/" + e.filename();
            }
            String obsUri;
            try {
                obsUri = "obsidian://open?vault="
                    + java.net.URLEncoder.encode(vaultName, "UTF-8")
                    + "&file="
                    + java.net.URLEncoder.encode(relPath, "UTF-8");
            } catch (java.io.UnsupportedEncodingException ex) {
                obsUri = "obsidian://open?vault=" + vaultName + "&file=" + relPath;
            }

            String statusBadge = isLost
                ? "<span style='background:#fef2f2;color:#b91c1c;border-radius:4px;" +
                  "padding:2px 8px;font-size:11px;white-space:nowrap'>⚠️ 文件丢失</span>"
                : "<span style='background:#f0fdf4;color:#15803d;border-radius:4px;" +
                  "padding:2px 8px;font-size:11px;white-space:nowrap'>✅ 正常</span>";

            String urlEnc = e.sourceUrl().replace("&", "&amp;").replace("'", "&#39;");

            String actions = "<div style='display:flex;gap:6px;flex-wrap:wrap;align-items:center'>"
                + (isLost ? "" :
                  "<a href='" + obsUri + "' title='在 Obsidian 中打开' "
                  + "style='background:#ede9fe;color:#6d28d9;border-radius:6px;padding:4px 10px;"
                  + "font-size:12px;text-decoration:none;white-space:nowrap'>📂 Obsidian</a>")
                + "<a href='" + urlEnc + "' target='_blank' title='打开原网页（可再次用书签导入）' "
                + "style='background:#f0f9ff;color:#0369a1;border-radius:6px;padding:4px 10px;"
                + "font-size:12px;text-decoration:none;white-space:nowrap'>🔗 原链接</a>"
                + "<form method='POST' action='/delete-entry' style='margin:0;display:inline'>"
                + "<input type='hidden' name='url' value='" + urlEnc + "'>"
                + "<input type='hidden' name='deleteFile' value='false'>"
                + "<button type='submit' title='仅删除导入记录，保留 Obsidian 文件' "
                + "style='background:#fafafa;color:#555;border:1px solid #e4e4e4;border-radius:6px;"
                + "padding:4px 10px;font-size:12px;cursor:pointer;white-space:nowrap'>🗑️ 删记录</button>"
                + "</form>"
                + "<form method='POST' action='/delete-entry' style='margin:0;display:inline' "
                + "onsubmit=\"return confirm('确定要同时删除 Obsidian 文件和导入记录吗？此操作不可恢复。')\">"
                + "<input type='hidden' name='url' value='" + urlEnc + "'>"
                + "<input type='hidden' name='deleteFile' value='true'>"
                + "<button type='submit' title='同时删除 Obsidian 文件和导入记录' "
                + "style='background:#fef2f2;color:#b91c1c;border:1px solid #fecaca;border-radius:6px;"
                + "padding:4px 10px;font-size:12px;cursor:pointer;white-space:nowrap'>💥 删文件+记录</button>"
                + "</form>"
                + (!isLost ? ("<form method='POST' action='/re-score' style='margin:0;display:inline'>"
                + "<input type='hidden' name='url' value='" + urlEnc + "'>"
                + "<button type='submit' title='调用 AI 重新评估内容质量' "
                + "style='background:#fef3c7;color:#92400e;border:1px solid #fde68a;border-radius:6px;"
                + "padding:4px 10px;font-size:12px;cursor:pointer;white-space:nowrap'>🔄 重新评分</button>"
                + "</form>") : "")
                + "</div>";

            String qualityBadge;
            int q = e.quality();
            if (actualPath != null && Files.exists(actualPath)) {
                q = markdownWriter.getQualityFromNote(actualPath);
            }
            if (q <= 0) {
                qualityBadge = "<span style='color:#9ca3af;font-size:12px'>未评估</span>";
            } else {
                String qColor = q >= 4 ? "#15803d" : q == 3 ? "#6366f1" : q == 2 ? "#d97706" : "#b91c1c";
                String qBg    = q >= 4 ? "#f0fdf4" : q == 3 ? "#f5f3ff" : q == 2 ? "#fffbeb" : "#fef2f2";
                qualityBadge  = "<span style='background:" + qBg + ";color:" + qColor
                    + ";border-radius:4px;padding:2px 8px;font-size:11px;font-weight:600;cursor:help;position:relative' "
                    + "onmouseenter=\"this.setAttribute('title', '评分标准：1分=广告/无价值，2分=内容稀少，3分=普通，4分=有价值，5分=高质量深度内容')\">"
                    + q + "/5</span>";
            }

            rows.append("<tr style='")
                .append(isLost ? "background:#fff8f8" : "")
                .append("'>")
                .append("<td style='max-width:280px'>")
                .append("<div style='font-weight:500;font-size:13.5px;margin-bottom:2px;")
                .append("color:").append(isLost ? "#b91c1c" : "#1a1a1a").append("'>")
                .append(escapeHtml(e.title())).append("</div>")
                .append("</td>")
                .append("<td style='white-space:nowrap;color:#6366f1;font-size:12px'>")
                .append(escapeHtml(displayCategory)).append("</td>")
                .append("<td style='white-space:nowrap;color:#888;font-size:12px'>")
                .append(e.time()).append("</td>")
                .append("<td>").append(qualityBadge).append("</td>")
                .append("<td>").append(statusBadge).append("</td>")
                .append("<td>").append(actions).append("</td>")
                .append("</tr>\n");
        }

        String tableHtml = logEntries.isEmpty()
            ? """
              <div style='background:#fffbeb;border:1px solid #fde68a;border-radius:12px;
                   padding:20px 24px;margin-bottom:20px'>
                  <div style='font-size:15px;font-weight:600;color:#92400e;margin-bottom:8px'>
                      📭 导入记录为空
                  </div>
                  <div style='font-size:13px;color:#78350f;line-height:1.8'>
                      可能原因：记录文件被删除、首次使用、或文件路径变更。<br>
                      如果你的 Obsidian 里已有导入的笔记，点击下方按钮从现有文件恢复记录。
                  </div>
                  <form method='POST' action='/scan-recover' style='margin-top:14px'>
                      <button type='submit'
                          style='background:#f59e0b;color:white;border:none;border-radius:8px;
                                 padding:10px 20px;font-size:14px;font-weight:600;cursor:pointer'>
                          🔍 扫描 Obsidian 文件夹，恢复导入记录
                      </button>
                  </form>
              </div>"""
            : "<table><thead><tr>"
              + "<th>标题</th><th>分类</th><th>时间</th><th>AI质量</th><th>状态</th><th>操作</th>"
              + "</tr></thead><tbody>" + rows + "</tbody></table>";

        return """
            <!DOCTYPE html>
            <html lang="zh">
            <head><meta charset="UTF-8"><title>导入管理中心</title>
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC',sans-serif;
                     background:#f0f2f5;margin:0;padding:32px 16px}
                .card{background:white;border-radius:16px;padding:32px 36px;
                      max-width:1100px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 6px;font-size:20px;color:#1a1a1a}
                .sub{color:#aaa;font-size:13px;margin:0 0 20px}
                table{width:100%%;border-collapse:collapse;font-size:13px}
                th{background:#f8fafc;padding:10px 12px;text-align:left;
                   border-bottom:2px solid #e2e8f0;color:#475569;white-space:nowrap}
                td{padding:10px 12px;border-bottom:1px solid #f1f5f9;vertical-align:middle}
                tr:hover td{filter:brightness(.98)}
                .foot{margin-top:24px;display:flex;gap:12px}
                a.btn{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                      padding:10px 24px;border-radius:10px;font-size:14px;font-weight:500}
                a.btn:hover{background:#4f46e5}
            </style>
            </head>
            <body><div class="card">
                <h2>📋 导入管理中心</h2>
                <p class="sub">在这里查看所有已导入内容、直接跳转 Obsidian、或删除重导</p>
                %s
                %s
                %s
                <!-- ── 维护工具区 ── -->
                <div id="tools" style="margin-top:28px;border-top:2px solid #f0f0f0;padding-top:22px">
                    <div style="font-size:15px;font-weight:700;color:#1a1a1a;margin-bottom:16px">
                        🔧 维护工具
                    </div>
                    <div style="display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-bottom:14px">

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🔄 允许重新导入（更新格式）
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                清除「已处理」标记，让已有链接下次可重新抓取并用最新格式重写。<br>
                                ✅ 导入历史记录不会被删除
                            </div>
                            <button onclick="showReimportDialog()"
                                style="background:#6366f1;color:white;border:none;border-radius:8px;
                                       padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                选择平台重新导入
                            </button>
                        </div>

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🔗 修复所有双链
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                扫描所有笔记，按共同标签互相补写 [[链接]]。<br>
                                批量导入新内容后用一次即可。
                            </div>
                            <form method="POST" action="/repair-backlinks" style="margin:0">
                                <button type="submit"
                                    style="background:#10b981;color:white;border:none;border-radius:8px;
                                           padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                    修复双链
                                </button>
                            </form>
                        </div>

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🔍 恢复导入记录
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                导入记录文件丢失时，从现有 Obsidian 笔记扫描重建。<br>
                                只补充缺失的记录，不会删除已有记录。
                            </div>
                            <form method="POST" action="/scan-recover" style="margin:0">
                                <button type="submit"
                                    style="background:#f59e0b;color:white;border:none;border-radius:8px;
                                           padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                    扫描恢复记录
                                </button>
                            </form>
                        </div>

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🗂️ 重构目录结构
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                将所有笔记从旧分类目录迁移到「来源平台 → 创作者」的新目录结构，<br>
                                自动清理空目录并更新各目录的 _地图.md 索引。
                            </div>
                            <form method="POST" action="/reorganize-vault" style="margin:0"
                                  onsubmit="return confirm('将按来源平台和作者重新整理所有笔记目录。\\n请确保已备份 vault，继续？')">
                                <button type="submit"
                                    style="background:#8b5cf6;color:white;border:none;border-radius:8px;
                                           padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                    一键重构目录
                                </button>
                            </form>
                        </div>

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🔄 同步 Obsidian 文件
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                当你在 Obsidian 中手动移动或重命名文件后，点击此按钮同步更新管理记录。<br>
                                系统会自动检测文件位置变化并修复丢失的记录。
                            </div>
                            <form method="POST" action="/sync-trackers" style="margin:0">
                                <button type="submit"
                                    style="background:#10b981;color:white;border:none;border-radius:8px;
                                           padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                    强制同步
                                </button>
                            </form>
                        </div>

                        <div style="border:1.5px solid #e4e4e4;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px">
                                🧹 清理重复文件
                            </div>
                            <div style="font-size:12px;color:#888;line-height:1.7;margin-bottom:10px">
                                扫描 vault，找到同一篇文章的多个版本（如旧版和重导入副本），<br>
                                自动保留最早的原始版本，删除多余的副本。
                            </div>
                            <form method="POST" action="/clean-duplicates" style="margin:0"
                                  onsubmit="return confirm('将自动保留每篇文章最早的原始版本，删除重复副本。继续？')">
                                <button type="submit"
                                    style="background:#6366f1;color:white;border:none;border-radius:8px;
                                           padding:8px 18px;font-size:13px;font-weight:600;cursor:pointer">
                                    清理重复文件
                                </button>
                            </form>
                        </div>

                        <div style="border:1.5px solid #fecaca;background:#fff8f8;border-radius:12px;padding:16px 18px">
                            <div style="font-weight:600;font-size:14px;margin-bottom:5px;color:#b91c1c">
                                ⚠️ 彻底清除全部导入历史
                            </div>
                            <div style="font-size:12px;color:#999;line-height:1.7;margin-bottom:10px">
                                同时删除导入记录（_导入记录.md）和已处理标记。<br>
                                ❌ 不可恢复，慎用
                            </div>
                            <form method="POST" action="/purge-history" style="margin:0"
                                  onsubmit="return confirm('此操作将永久删除全部导入历史和已处理标记，无法恢复。\\n确定要继续吗？') && confirm('再次确认：真的要彻底清除所有历史吗？')">
                                <button type="submit"
                                    style="background:#fef2f2;color:#b91c1c;border:1.5px solid #fecaca;
                                           border-radius:8px;padding:8px 18px;font-size:13px;
                                           font-weight:600;cursor:pointer">
                                    清除全部历史
                                </button>
                            </form>
                        </div>

                    </div>
                </div>

                <div class="foot">
                    <a class="btn" href="/">← 返回首页</a>
                    <a class="btn" href="/manage" style="background:#f3f4f6;color:#555">🔄 刷新</a>
                </div>
            </div>

            <!-- ── 允许重新导入 对话框 ── -->
            <div id="reimport-overlay" style="display:none;position:fixed;inset:0;
                 background:rgba(0,0,0,.45);z-index:9999;align-items:center;justify-content:center">
                <div style="background:white;border-radius:16px;padding:28px 32px;
                            max-width:400px;width:90%%;box-shadow:0 8px 32px rgba(0,0,0,.2)">
                    <div style="font-size:17px;font-weight:700;color:#1a1a1a;margin-bottom:6px">
                        🔄 允许重新导入
                    </div>
                    <div style="font-size:12.5px;color:#888;margin-bottom:14px;line-height:1.7">
                        清除「已处理」标记，让已有链接可以重新抓取、用最新格式重写。<br>
                        <b style="color:#15803d">✅ 导入历史记录（_导入记录.md）不会被删除</b>
                    </div>
                    <div style="margin-bottom:18px">
                        <label style="font-size:13px;font-weight:600;color:#374151;
                                      display:block;margin-bottom:8px">选择平台：</label>
                        <div style="display:flex;flex-direction:column;gap:8px">
                            <label style="display:flex;align-items:center;gap:8px;font-size:13.5px;cursor:pointer">
                                <input type="radio" name="reimportPlatform" value="all" checked>
                                <span><b>全部</b> — 所有平台</span>
                            </label>
                            <label style="display:flex;align-items:center;gap:8px;font-size:13.5px;cursor:pointer">
                                <input type="radio" name="reimportPlatform" value="豆瓣">
                                <span>豆瓣</span>
                            </label>
                            <label style="display:flex;align-items:center;gap:8px;font-size:13.5px;cursor:pointer">
                                <input type="radio" name="reimportPlatform" value="微信公众号">
                                <span>微信公众号</span>
                            </label>
                            <label style="display:flex;align-items:center;gap:8px;font-size:13.5px;cursor:pointer">
                                <input type="radio" name="reimportPlatform" value="B站">
                                <span>B 站</span>
                            </label>
                        </div>
                    </div>
                    <div style="display:flex;gap:10px">
                        <button onclick="doReimport()"
                            style="flex:1;background:#6366f1;color:white;border:none;border-radius:8px;
                                   padding:10px;font-size:14px;font-weight:600;cursor:pointer">
                            确认
                        </button>
                        <button onclick="document.getElementById('reimport-overlay').style.display='none'"
                            style="flex:1;background:#f3f4f6;color:#555;border:none;border-radius:8px;
                                   padding:10px;font-size:14px;cursor:pointer">
                            取消
                        </button>
                    </div>
                </div>
            </div>

            <script>
            function showReimportDialog() {
                document.getElementById('reimport-overlay').style.display = 'flex';
            }
            function doReimport() {
                var sel = document.querySelector('input[name="reimportPlatform"]:checked');
                var platform = sel ? sel.value : 'all';
                document.getElementById('reimport-overlay').style.display = 'none';
                fetch('/reset-records?platform=' + encodeURIComponent(platform), {method: 'POST'})
                    .then(function(r) { return r.text(); })
                    .then(function(html) { document.open(); document.write(html); document.close(); })
                    .catch(function() { alert('请求失败，请确认程序正在运行'); });
            }
            </script>

            </body></html>
            """.formatted(stats, guide, tableHtml);
    }  // end managePageInternal

    /**
     * POST /delete-entry
     * 删除导入记录，可选同时删除 Obsidian 文件。
     * deleteFile=true：同时删除磁盘上的 Markdown 笔记文件
     * deleteFile=false（默认）：仅删除 tracker 记录和日志行，文件保留
     */
    @PostMapping(value = "/delete-entry", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String deleteEntry(@RequestParam String url,
                              @RequestParam(defaultValue = "false") boolean deleteFile) {
        if (url == null || url.isBlank()) return "<script>history.back()</script>";
        String normUrl = ArticleService.normalizeUrl(url.trim());

        if (deleteFile) {
            java.nio.file.Path filePath = urlTracker.getFilePath(normUrl);
            if (filePath != null) {
                try {
                    boolean deleted = java.nio.file.Files.deleteIfExists(filePath);
                    log.info("File {} deleted: {}", filePath, deleted);
                } catch (IOException e) {
                    log.warn("Cannot delete file {}: {}", filePath, e.getMessage());
                }
            }
        }

        urlTracker.removeUrl(normUrl);
        markdownWriter.removeFromImportLog(normUrl);
        log.info("Entry deleted (deleteFile={}): {}", deleteFile, normUrl);
        return "<script>location.href='/manage'</script>";
    }

    /**
     * POST /remove-url（兼容旧版，保留不删）
     * 从已处理记录中删除指定 URL（不删除 Obsidian 文件），之后可重新导入。
     */
    @PostMapping(value = "/remove-url", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String removeUrl(@RequestParam String url) {
        if (url == null || url.isBlank()) return "<script>history.back()</script>";
        String normUrl = ArticleService.normalizeUrl(url.trim());
        urlTracker.removeUrl(normUrl);
        markdownWriter.removeFromImportLog(normUrl);
        log.info("Manual remove from tracker: {}", normUrl);
        return "<script>location.href='/manage'</script>";
    }

    /** HTML 特殊字符转义，防止标题中含 < > & 等字符破坏页面结构 */
    // ══════════════════════════════════════════════════════════════════════
    // 旧格式笔记迁移
    // ══════════════════════════════════════════════════════════════════════

    /**
     * POST /reorganize-vault
     * 一键重构目录结构：将所有笔记按「来源平台 → 创作者」重新归档。
     * 扫描 vault 内所有笔记，读取 YAML frontmatter 中的 source 和 author 字段，
     * 计算目标路径并移动文件，清理空目录，最后更新所有受影响目录的 _地图.md。
     */
    @PostMapping(value = "/reorganize-vault", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String reorganizeVault() {
        String result = markdownWriter.reorganizeVault();
        String resultHtml = result.replace("\n", "<br>");
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>目录重构完成</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:760px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:14px;line-height:1.8;margin-bottom:24px}
                .actions{display:flex;gap:12px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>📦 目录重构完成</h2>
                <div class="res">%s</div>
                <div class="actions">
                    <a href="/manage">← 管理中心</a>
                    <a href="/repair-backlinks" style="background:#10b981">重建双链</a>
                </div>
            </div></body></html>
            """.formatted(resultHtml);
    }

    /**
     * POST /migrate-old-notes
     * 把 vault 根目录里的旧格式笔记（无 YAML frontmatter）迁移到新格式分类子目录。
     * 原文件移入 _旧版归档/ 子目录作为备份。
     */
    @PostMapping(value = "/migrate-old-notes", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String migrateOldNotes() {
        String result = markdownWriter.migrateOldNotes();
        String resultHtml = result.replace("\n", "<br>");
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>旧笔记迁移</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:760px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:14px;line-height:1.8;margin-bottom:24px}
                .actions{display:flex;gap:12px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>📦 旧格式笔记迁移</h2>
                <div class="res">%s</div>
                <div class="actions">
                    <a href="/manage">← 管理中心</a>
                    <a href="/repair-backlinks" style="background:#10b981">重建双链</a>
                </div>
            </div></body></html>
            """.formatted(resultHtml);
    }

    /**
     * POST /sync-trackers
     * 同步 tracker 记录与实际文件位置。
     * 当用户在 Obsidian 中手动移动/重命名文件后，点击「强制同步」按钮触发此接口。
     */
    @PostMapping(value = "/sync-trackers", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String syncTrackers() {
        String result = markdownWriter.syncAllTrackers();
        String resultHtml = result.replace("\n", "<br>");
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>同步完成</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:760px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:14px;line-height:1.8;margin-bottom:24px}
                .actions{display:flex;gap:12px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>🔄 同步完成</h2>
                <div class="res">%s</div>
                <div class="actions">
                    <a href="/manage">← 管理中心</a>
                </div>
            </div></body></html>
            """.formatted(resultHtml);
    }

    /**
     * POST /re-score
     * 对指定 URL 的笔记重新进行 AI 质量评分。
     * 流程：读取笔记内容 → 调用 AI 分析 → 更新笔记 YAML 的 quality 字段。
     */
    @PostMapping(value = "/re-score", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String reScore(@RequestParam String url) {
        if (url == null || url.isBlank()) {
            return "<script>alert('请提供有效的链接');history.back()</script>";
        }
        String normUrl = ArticleService.normalizeUrl(url.trim());
        Path notePath = urlTracker.getFilePath(normUrl);

        if (notePath == null || !Files.exists(notePath)) {
            return "<script>alert('找不到对应的笔记文件');history.back()</script>";
        }

        try {
            String content = Files.readString(notePath, StandardCharsets.UTF_8);
            String contentType = "article";
            Optional<com.knowledge.collector.model.AiResult> aiOpt = deepSeekClient.analyze(content, contentType);

            if (aiOpt.isEmpty()) {
                return """
                    <!DOCTYPE html><html lang="zh">
                    <head><meta charset="UTF-8"><title>评分失败</title>
                    <style>
                        body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                        .card{background:white;border-radius:16px;padding:36px 40px;max-width:500px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                        h2{margin:0 0 16px;font-size:20px;color:#b91c1c}
                        .msg{color:#666;font-size:14px;line-height:1.8;margin-bottom:24px}
                        a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:10px 24px;border-radius:8px;font-size:14px}
                    </style></head>
                    <body><div class="card">
                        <h2>❌ AI 评分失败</h2>
                        <div class="msg">可能原因：API Key 失效、网络超时、或 AI 返回格式异常。</div>
                        <a href="/manage">← 返回管理中心</a>
                    </div></body></html>
                    """;
            }

            int newScore = aiOpt.get().getReflectionScore();
            boolean updated = markdownWriter.updateQualityInNote(notePath, newScore);

            if (!updated) {
                return "<script>alert('更新笔记失败');history.back()</script>";
            }

            log.info("Re-scored: {} → {}分", notePath.getFileName(), newScore);
            return """
                <!DOCTYPE html><html lang="zh">
                <head><meta charset="UTF-8"><title>重新评分完成</title>
                <style>
                    body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                    .card{background:white;border-radius:16px;padding:36px 40px;max-width:500px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                    h2{margin:0 0 16px;font-size:20px}
                    .score{font-size:48px;font-weight:700;color:#6366f1;margin-bottom:8px}
                    .label{color:#666;font-size:14px;margin-bottom:24px}
                    .actions{display:flex;gap:12px}
                    a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:10px 24px;border-radius:8px;font-size:14px}
                    a.secondary{background:#f3f4f6;color:#555}
                </style></head>
                <body><div class="card">
                    <h2>✅ 重新评分完成</h2>
                    <div class="score">%d/5</div>
                    <div class="label">评分已更新至笔记 YAML 中</div>
                    <div class="actions">
                        <a href="/manage">← 返回管理中心</a>
                    </div>
                </div></body></html>
                """.formatted(newScore);

        } catch (IOException e) {
            log.error("Re-score failed: {}", e.getMessage());
            return "<script>alert('读取笔记内容失败：" + e.getMessage() + "');history.back()</script>";
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 功能说明 / About 页面
    // ══════════════════════════════════════════════════════════════════════

    /**
     * GET /about
     * 展示系统功能说明、当前版本亮点、vault 统计数据、各工具入口。
     * 让用户在浏览器里就能了解「这个系统做了什么、能做什么、怎么用」。
     */
    @GetMapping(value = "/about", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String aboutPage() {
        // ── 统计 vault 数据 ──────────────────────────────────────────────
        java.util.Map<String, Integer> catCount = new java.util.LinkedHashMap<>();
        int total = 0, withQuality = 0;
        double qualitySum = 0;
        try (var stream = Files.walk(Paths.get(vaultPath))) {
            List<Path> mdFiles = stream
                .filter(p -> p.toString().endsWith(".md"))
                .filter(p -> !p.getFileName().toString().startsWith("_"))
                .collect(java.util.stream.Collectors.toList());
            total = mdFiles.size();
            for (Path p : mdFiles) {
                try {
                    String c = Files.readString(p, StandardCharsets.UTF_8);
                    if (!c.startsWith("---")) continue;
                    // 统计分类
                    for (String line : c.split("\n")) {
                        if (line.startsWith("category:")) {
                            String cat = line.substring("category:".length()).trim();
                            catCount.merge(cat, 1, Integer::sum);
                            break;
                        }
                    }
                    // 统计 quality 字段
                    for (String line : c.split("\n")) {
                        if (line.startsWith("quality:")) {
                            try {
                                int q = Integer.parseInt(line.substring("quality:".length()).trim());
                                qualitySum += q; withQuality++;
                            } catch (NumberFormatException ignored) {}
                            break;
                        }
                    }
                } catch (IOException ignored) {}
            }
        } catch (IOException e) {
            log.warn("About page stats scan failed: {}", e.getMessage());
        }

        String avgQuality = withQuality > 0
            ? String.format("%.1f/5", qualitySum / withQuality) : "暂无";
        StringBuilder catRows = new StringBuilder();
        catCount.entrySet().stream()
            .sorted(java.util.Map.Entry.<String,Integer>comparingByValue().reversed())
            .forEach(e -> catRows.append("<tr><td>").append(escapeHtml(e.getKey()))
                .append("</td><td>").append(e.getValue()).append(" 篇</td></tr>"));

        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>知识收集器 · 功能说明</title>
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;
                     background:#f0f2f5;margin:0;padding:48px 20px}
                .page{max-width:860px;margin:0 auto;display:flex;flex-direction:column;gap:20px}
                .card{background:white;border-radius:16px;padding:32px 36px;
                      box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h1{margin:0 0 6px;font-size:24px;color:#1a1a1a}
                .sub{color:#888;font-size:14px;margin:0 0 28px}
                h2{font-size:16px;color:#374151;margin:0 0 16px;
                   padding-bottom:10px;border-bottom:1px solid #f1f5f9}
                .feature{display:flex;gap:12px;margin-bottom:14px;align-items:flex-start}
                .icon{font-size:20px;width:28px;flex-shrink:0;margin-top:2px}
                .feat-title{font-weight:600;font-size:14px;color:#1e293b;margin-bottom:3px}
                .feat-desc{font-size:13px;color:#64748b;line-height:1.6}
                .feat-new{display:inline-block;background:#ecfdf5;color:#059669;
                          font-size:11px;font-weight:600;padding:1px 7px;border-radius:20px;
                          margin-left:6px;vertical-align:middle}
                table{width:100%%;border-collapse:collapse;font-size:14px}
                td{padding:8px 14px;border-bottom:1px solid #f1f5f9;color:#374151}
                td:first-child{color:#6b7280;width:60%%}
                .stat-num{font-size:28px;font-weight:700;color:#6366f1}
                .stat-label{font-size:13px;color:#94a3b8;margin-top:2px}
                .stats-row{display:flex;gap:20px;margin-bottom:20px}
                .stat-box{flex:1;background:#f8fafc;border-radius:10px;padding:16px 20px;text-align:center}
                .tools{display:grid;grid-template-columns:1fr 1fr;gap:12px;margin-top:4px}
                .tool-btn{display:block;text-decoration:none;background:#f8fafc;
                          border:1.5px solid #e2e8f0;border-radius:10px;
                          padding:14px 18px;color:#374151;font-size:13.5px;font-weight:500;
                          transition:border-color .2s,background .2s}
                .tool-btn:hover{border-color:#6366f1;background:#f5f3ff;color:#4f46e5}
                .tool-btn .tl{font-weight:600;margin-bottom:3px}
                .tool-btn .td{font-size:12px;color:#94a3b8;font-weight:400}
                .back{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                      padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="page">

            <div class="card">
                <h1>📚 知识收集器</h1>
                <p class="sub">个人 AI 知识库自动化管道 · Java 17 + Spring Boot 3.5 + 阿里云百炼 + Obsidian</p>

                <div class="stats-row">
                    <div class="stat-box">
                        <div class="stat-num">%d</div>
                        <div class="stat-label">知识库笔记总数</div>
                    </div>
                    <div class="stat-box">
                        <div class="stat-num">%s</div>
                        <div class="stat-label">AI 自评平均质量</div>
                    </div>
                    <div class="stat-box">
                        <div class="stat-num">%d</div>
                        <div class="stat-label">已评估质量篇数</div>
                    </div>
                </div>

                <h2>分类分布</h2>
                <table>%s</table>
            </div>

            <div class="card">
                <h2>✨ 当前版本功能</h2>

                <div class="feature">
                    <div class="icon">🔗</div>
                    <div>
                        <div class="feat-title">多平台内容采集</div>
                        <div class="feat-desc">微信公众号（Jsoup 解析）、B 站视频（官方 API + 字幕提取）、
                        豆瓣书评/影评/笔记（书签脚本）、知乎、小红书等通用网页</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">🤖</div>
                    <div>
                        <div class="feat-title">AI 内容分析 <span class="feat-new">Agent</span></div>
                        <div class="feat-desc">qwen-plus 生成摘要/关键词/标签/分类，
                        随后自动进行「反思」评估分析质量（1-5分），质量=1 时跳过导入，
                        分类错误时自动修正。低质量内容（2分）在笔记顶部显示警告标注。</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">📐</div>
                    <div>
                        <div class="feat-title">豆瓣内容结构化 <span class="feat-new">新</span></div>
                        <div class="feat-desc">豆瓣书评/影评/随笔等平文本内容，
                        AI 自动识别段落主题并插入 ## 标题，使笔记在 Obsidian 中有层次结构，
                        不再是大段文字墙。</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">🖼️</div>
                    <div>
                        <div class="feat-title">图片视觉描述</div>
                        <div class="feat-desc">qwen-vl-plus 为文章图片生成 30 字描述，
                        嵌入正文流（【图：描述内容】），GIF 标注【动图】，最多处理 5 张。</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">🔄</div>
                    <div>
                        <div class="feat-title">Obsidian 双向双链</div>
                        <div class="feat-desc">写入新笔记时扫描已有笔记，
                        共享标签的笔记互相写入 [[双链]]。新旧笔记互相感知，
                        Obsidian 图谱形成真正的双向连接网络。</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">📦</div>
                    <div>
                        <div class="feat-title">旧格式笔记迁移 <span class="feat-new">新</span></div>
                        <div class="feat-desc">把早期生成的旧格式笔记（无 YAML、用 ## 基本信息 结构）
                        自动转换为带 YAML frontmatter 的新格式，写入对应分类子目录，
                        原文件归档至 _旧版归档/。</div>
                    </div>
                </div>

                <div class="feature">
                    <div class="icon">📋</div>
                    <div>
                        <div class="feat-title">剪贴板自动监听 + 系统托盘</div>
                        <div class="feat-desc">复制微信文章链接后自动触发导入，
                        托盘图标显示处理状态通知，右键菜单可手动触发或打开管理页面。</div>
                    </div>
                </div>
            </div>

            <div class="card">
                <h2>🛠 工具入口</h2>
                <div class="tools">
                    <a class="tool-btn" href="/">
                        <div class="tl">🏠 主页</div>
                        <div class="td">粘贴链接，批量导入</div>
                    </a>
                    <a class="tool-btn" href="/manage">
                        <div class="tl">📋 管理中心</div>
                        <div class="td">查看、删除、重导入笔记</div>
                    </a>
                    <a class="tool-btn" href="/import-log">
                        <div class="tl">📜 导入记录</div>
                        <div class="td">全部导入历史列表</div>
                    </a>
                    <a class="tool-btn" href="#" onclick="doPost('/migrate-old-notes')">
                        <div class="tl">📦 迁移旧笔记</div>
                        <div class="td">把旧格式笔记升级到新格式</div>
                    </a>
                    <a class="tool-btn" href="#" onclick="doPost('/repair-backlinks')">
                        <div class="tl">🔗 重建双链</div>
                        <div class="td">补全所有笔记的相互关联</div>
                    </a>
                    <a class="tool-btn" href="#" onclick="doPost('/scan-recover')">
                        <div class="tl">🔍 扫描恢复</div>
                        <div class="td">从 vault 重建导入记录</div>
                    </a>
                </div>
            </div>

            <div style="text-align:center;padding:12px 0">
                <a class="back" href="/">← 返回首页</a>
            </div>

            </div>
            <script>
            function doPost(url) {
                if (!confirm('确认执行「' + url + '」？')) return;
                fetch(url, {method:'POST'}).then(r => r.text())
                  .then(html => { document.open(); document.write(html); document.close(); });
            }
            </script>
            </body></html>
            """.formatted(total, avgQuality, withQuality, catRows.toString());
    }

    // ══════════════════════════════════════════════════════════════════════
    // 重置导入记录（让已导入的笔记可以重新导入，获得新版本的功能）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * POST /reset-records?platform=...
     *
     * 支持三种模式：
     *   platform=all   — 清空全部导入记录（最激进，任何内容均可重导）
     *   platform=豆瓣  — 只清除 source=豆瓣 的记录（默认，用于获得 H2 标题）
     *   platform=微信公众号 / B站 / 知乎 等 — 按平台清除
     *
     * 设计决策（为用户代做）：
     *   - 只清除 tracker 记录，不自动删除 Obsidian 文件
     *   - 理由：删文件是不可逆操作，宁可有重复文件也不丢数据
     *   - 代价：重新导入后 vault 里会同时存在新旧两个版本，需手动从管理页删旧的
     */
    @PostMapping(value = "/reset-records", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String resetRecords(@RequestParam(defaultValue = "all") String platform) {
        List<String> cleared = new ArrayList<>();
        boolean clearAll = "all".equalsIgnoreCase(platform);

        if (clearAll) {
            // 全部清除：直接调用 tracker.clearAll()，无需扫描 vault
            int before = urlTracker.getAllEntries().size();
            urlTracker.clearAll();
            cleared.add("（全部 " + before + " 条记录已清除）");
        } else {
            // 按平台清除：扫描 vault，找到 source= 匹配的笔记，逐条移除
            try (var stream = Files.walk(Paths.get(vaultPath))) {
                stream.filter(p -> p.toString().endsWith(".md"))
                      .filter(p -> !p.getFileName().toString().startsWith("_"))
                      .forEach(p -> {
                          try {
                              List<String> lines = Files.readAllLines(
                                  p, java.nio.charset.StandardCharsets.UTF_8);
                              if (lines.isEmpty() || !"---".equals(lines.get(0))) return;

                              String noteUrl = null, noteSource = null;
                              boolean inYaml = false;

                              for (String line : lines) {
                                  if ("---".equals(line.trim())) {
                                      if (!inYaml) { inYaml = true; continue; } else break;
                                  }
                                  if (!inYaml) continue;
                                  if (line.startsWith("source:"))
                                      noteSource = line.replace("source:", "").trim();
                                  if (line.startsWith("url:"))
                                      noteUrl = line.replace("url:", "").trim().replace("\"", "");
                              }

                              if (noteSource != null && noteSource.contains(platform)
                                      && noteUrl != null && !noteUrl.isBlank()) {
                                  String normUrl = ArticleService.normalizeUrl(noteUrl);
                                  if (urlTracker.check(normUrl) != ProcessedUrlTracker.Status.NEW) {
                                      urlTracker.removeUrl(normUrl);
                                      String title = p.getFileName().toString()
                                          .replaceAll("^\\d{8}_", "").replace(".md", "")
                                          .replace("_", " ");
                                      cleared.add(title);
                                  }
                              }
                          } catch (java.io.IOException ignored) {}
                      });
            } catch (java.io.IOException e) {
                log.warn("reset-records scan failed: {}", e.getMessage());
            }
        }

        String platformLabel = clearAll ? "全部平台" : platform;
        String clearedHtml = cleared.isEmpty()
            ? "<p style='color:#888;font-size:14px'>未找到可清除的记录（该平台尚未导入过，或已清除）</p>"
            : "<ul style='margin:0;padding:0 0 0 18px;color:#1e293b;font-size:14px;line-height:2'>"
              + cleared.stream().map(t -> "<li>" + escapeHtml(t) + "</li>")
                       .collect(java.util.stream.Collectors.joining())
              + "</ul>";

        // 根据平台给出不同的后续操作提示
        String nextStepHint = clearAll
            ? "所有平台的记录均已清除。<br>"
              + "• <b>微信/B站</b>：回首页粘贴链接重新导入<br>"
              + "• <b>豆瓣/知乎/小红书</b>：在浏览器打开对应页面，点书签重新导入"
            : platform.contains("豆瓣") || platform.contains("知乎") || platform.contains("小红书")
              ? "在浏览器打开对应 <b>" + escapeHtml(platform) + "</b> 页面（已登录状态），"
                + "点击书签「📥 导入到 Obsidian」重新导入，这次会有 <b>## 标题 + quality 评分</b>"
              : "回首页粘贴 <b>" + escapeHtml(platform) + "</b> 链接重新导入，"
                + "这次会有 <b>quality 评分 + Agent 反思</b>";

        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>重置导入记录</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:760px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 8px;font-size:20px}
                .sub{color:#888;font-size:13px;margin:0 0 20px}
                .tip{background:#fffbeb;border:1px solid #fde68a;border-radius:10px;padding:14px 18px;font-size:13px;color:#92400e;line-height:2;margin-bottom:20px}
                .warn{background:#fef2f2;border:1px solid #fecaca;border-radius:10px;padding:12px 18px;font-size:12.5px;color:#b91c1c;margin-bottom:16px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:14px;margin-bottom:20px}
                .actions{display:flex;gap:12px;flex-wrap:wrap}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 24px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>🔄 重置导入记录 · %s</h2>
                <p class="sub">已清除 <b>%d</b> 条记录 · 旧笔记文件未删除</p>
                <div class="warn">
                    ⚠️ 旧笔记文件保留在 Obsidian 中。重新导入后同一篇文章会生成新文件（新旧共存）。
                    如需清理旧版，请在「管理中心」里手动删除。
                </div>
                <div class="tip">
                    <b>接下来怎么操作：</b><br>%s
                </div>
                <div class="res"><b>已清除记录：</b><br>%s</div>
                <div class="actions">
                    <a href="/">← 返回首页</a>
                    <a href="/manage" style="background:#10b981">📋 管理中心</a>
                </div>
            </div></body></html>
            """.formatted(platformLabel, cleared.size(), nextStepHint, clearedHtml);
    }

    // ── 旧端点兼容（重定向到新端点，避免书签里残留的旧链接失效）
    @PostMapping(value = "/reset-douban-records", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String resetDoubanRecordsCompat() {
        return resetRecords("豆瓣");
    }

    // ══════════════════════════════════════════════════════════════════════
    // 笔记审计 / 批量管理（新旧格式对比，批量重导）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * GET /note-audit
     *
     * 扫描 vault 全部笔记，按格式分为三类：
     *   - latest    : 有 YAML + 导入记录里有 quality 分
     *   - standard  : 有 YAML 但导入记录里 quality=0（旧批次，功能不完整）
     *   - legacy    : 无 YAML（最老的笔记，需要迁移或重导）
     *
     * 微信/B站 的 standard 类笔记可以"批量写入 pending_urls.txt"重启后自动重导；
     * 豆瓣/知乎 只能清除 tracker，用书签手动重导。
     */
    @GetMapping(value = "/note-audit", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String noteAuditPage() {
        try {
            return noteAuditPageInternal();
        } catch (Exception e) {
            log.error("noteAuditPage error", e);
            return "<pre style='color:red;padding:20px;font-size:13px'>"
                + "<b>笔记审计加载失败：</b>\n\n"
                + e.getClass().getName() + ": " + e.getMessage() + "\n\n"
                + java.util.Arrays.stream(e.getStackTrace())
                    .limit(15)
                    .map(StackTraceElement::toString)
                    .collect(java.util.stream.Collectors.joining("\n"))
                + "\n\n<a href='/'>← 返回首页</a></pre>";
        }
    }

    private String noteAuditPageInternal() {
        // 从导入日志读取 quality 情况
        java.util.Map<String, Integer> urlToQuality = new java.util.HashMap<>();
        for (MarkdownWriter.LogEntry e : markdownWriter.parseImportLog()) {
            urlToQuality.put(e.sourceUrl(), e.quality());
        }

        // 扫描所有笔记，分类
        record NoteInfo(String stem, String title, String category, String source,
                        String url, boolean hasYaml, boolean hasMigrated) {}
        List<NoteInfo> latest    = new ArrayList<>();
        List<NoteInfo> standard  = new ArrayList<>();
        List<NoteInfo> legacy    = new ArrayList<>();

        try (var stream = Files.walk(Paths.get(vaultPath))) {
            stream.filter(p -> p.toString().endsWith(".md"))
                  .filter(p -> !p.getFileName().toString().startsWith("_"))
                  .forEach(p -> {
                      try {
                          String raw = Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
                          String stem = p.getFileName().toString().replaceAll("\\.md$", "");

                          if (!raw.startsWith("---")) {
                              legacy.add(new NoteInfo(stem, stem, "—", "—", "", false, false));
                              return;
                          }

                          String title = stem, category = "—", source = "—", url = "";
                          boolean isMigrated = false;
                          boolean inYaml = false;

                          for (String line : raw.split("\n")) {
                              if ("---".equals(line.trim())) {
                                  if (!inYaml) { inYaml = true; continue; } else break;
                              }
                              if (!inYaml) continue;
                              if (line.startsWith("title:"))
                                  title = line.replace("title:", "").trim().replace("\"", "");
                              if (line.startsWith("category:"))
                                  category = line.replace("category:", "").trim();
                              if (line.startsWith("source:"))
                                  source = line.replace("source:", "").trim();
                              if (line.startsWith("url:"))
                                  url = line.replace("url:", "").trim().replace("\"", "");
                              if (line.startsWith("migrated:"))
                                  isMigrated = line.contains("true");
                          }

                          NoteInfo info = new NoteInfo(stem, title, category, source, url, true, isMigrated);
                          String normUrl = ArticleService.normalizeUrl(url);
                          int q = urlToQuality.getOrDefault(normUrl, -1);
                          if (q > 0) latest.add(info);
                          else       standard.add(info);

                      } catch (java.io.IOException ignored) {}
                  });
        } catch (java.io.IOException e) {
            log.warn("note-audit scan failed: {}", e.getMessage());
        }

        // 统计：standard 里按平台分组（微信/B站可自动重导）
        long wechatBili = standard.stream()
            .filter(n -> n.source().contains("微信") || n.source().contains("B站"))
            .count();
        long bookmarkPlatforms = standard.size() - wechatBili;

        // 构建笔记行
        java.util.function.Function<List<NoteInfo>, String> buildRows = list -> {
            if (list.isEmpty()) return "<tr><td colspan='4' style='color:#aaa;text-align:center;padding:16px'>无</td></tr>";
            StringBuilder sb = new StringBuilder();
            for (NoteInfo n : list) {
                String displaySrc = n.source().length() > 8 ? n.source().substring(0, 8) : n.source();
                sb.append("<tr><td style='font-size:13px;max-width:280px;overflow:hidden;text-overflow:ellipsis'>")
                  .append(escapeHtml(n.title())).append("</td>")
                  .append("<td style='font-size:12px;color:#6366f1;white-space:nowrap'>")
                  .append(escapeHtml(n.category())).append("</td>")
                  .append("<td style='font-size:12px;color:#888;white-space:nowrap'>")
                  .append(escapeHtml(displaySrc)).append("</td>")
                  .append("<td style='font-size:11px;color:#aaa'>")
                  .append(n.hasMigrated() ? "🔄 迁移" : "").append("</td></tr>\n");
            }
            return sb.toString();
        };

        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>笔记审计</title>
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:32px 16px}
                .page{max-width:960px;margin:0 auto;display:flex;flex-direction:column;gap:20px}
                .card{background:white;border-radius:16px;padding:28px 32px;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h1{margin:0 0 6px;font-size:22px}
                .sub{color:#888;font-size:13px;margin:0 0 20px}
                h2{font-size:15px;color:#374151;margin:0 0 14px;padding-bottom:8px;border-bottom:1px solid #f1f5f9;display:flex;align-items:center;gap:8px}
                .badge{display:inline-block;font-size:12px;font-weight:700;padding:2px 10px;border-radius:20px}
                .b-green{background:#dcfce7;color:#15803d}
                .b-blue{background:#e0e7ff;color:#4338ca}
                .b-gray{background:#f1f5f9;color:#64748b}
                table{width:100%%;border-collapse:collapse;font-size:13px;margin-bottom:16px}
                th{background:#f8fafc;padding:8px 12px;text-align:left;border-bottom:2px solid #e2e8f0;color:#64748b;font-size:12px}
                td{padding:8px 12px;border-bottom:1px solid #f8fafc}
                tr:hover td{background:#fafafa}
                .stat-row{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:20px}
                .stat{flex:1;min-width:120px;background:#f8fafc;border-radius:10px;padding:14px 18px;text-align:center}
                .stat-n{font-size:26px;font-weight:700;color:#6366f1}
                .stat-l{font-size:12px;color:#94a3b8;margin-top:2px}
                .tip{background:#fffbeb;border:1px solid #fde68a;border-radius:10px;padding:12px 16px;font-size:13px;color:#92400e;line-height:1.8;margin-bottom:14px}
                .btn{display:inline-block;padding:9px 20px;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer;border:none;text-decoration:none}
                .btn-primary{background:#6366f1;color:white}
                .btn-warn{background:#f59e0b;color:white}
                .btn-back{background:#f3f4f6;color:#555}
                .actions{display:flex;gap:10px;flex-wrap:wrap;margin-top:4px}
            </style></head>
            <body><div class="page">

            <div class="card">
                <h1>🔍 笔记审计</h1>
                <p class="sub">检测哪些笔记是新格式（有AI质量分）、哪些需要重新导入</p>

                <div class="stat-row">
                    <div class="stat">
                        <div class="stat-n" style="color:#15803d">%d</div>
                        <div class="stat-l">✅ 最新格式（有质量分）</div>
                    </div>
                    <div class="stat">
                        <div class="stat-n" style="color:#6366f1">%d</div>
                        <div class="stat-l">📄 标准格式（无质量分）</div>
                    </div>
                    <div class="stat">
                        <div class="stat-n" style="color:#94a3b8">%d</div>
                        <div class="stat-l">📦 旧格式（无YAML）</div>
                    </div>
                </div>
            </div>

            <div class="card">
                <h2><span class="badge b-blue">%d 篇</span> 标准格式 · 需要重新导入才能有 AI 质量分和 H2 标题</h2>
                <div class="tip">
                    <b>为什么要重新导入？</b> 这些笔记是在今天的功能更新之前生成的，没有：质量评分、豆瓣 H2 标题结构、最新的图片格式。<br>
                    <b>微信/B站（%d 篇）</b>：点下方按钮自动处理——系统会把它们加入待处理队列，<b>重启程序后自动重新生成</b>。<br>
                    <b>豆瓣/知乎/其他（%d 篇）</b>：只能清除记录后用书签手动重导（需要浏览器登录状态）。
                </div>
                <div class="actions">
                    <form method="POST" action="/batch-reimport-auto" style="margin:0"
                          onsubmit="return confirm('将把微信/B站笔记加入待处理队列。\\n重启程序后会自动重新生成（旧文件保留，会产生新版本）。\\n继续吗？')">
                        <button type="submit" class="btn btn-primary">⚡ 微信/B站 批量加入队列（重启后自动处理）</button>
                    </form>
                    <form method="POST" action="/reset-records?platform=all" style="margin:0"
                          onsubmit="return confirm('将清除全部导入记录（书签平台可重导）。继续？')">
                        <button type="submit" class="btn btn-warn">🔄 清除全部记录（豆瓣/知乎用书签重导）</button>
                    </form>
                </div>
                <br>
                <table>
                    <thead><tr><th>标题</th><th>分类</th><th>平台</th><th>备注</th></tr></thead>
                    <tbody>%s</tbody>
                </table>
            </div>

            <div class="card">
                <h2><span class="badge b-green">%d 篇</span> 最新格式 · 已有质量分，无需操作</h2>
                <table>
                    <thead><tr><th>标题</th><th>分类</th><th>平台</th><th>备注</th></tr></thead>
                    <tbody>%s</tbody>
                </table>
            </div>

            <div class="card">
                <h2><span class="badge b-gray">%d 篇</span> 旧格式 · 无 YAML，建议迁移</h2>
                <div class="tip">点首页「📦 迁移旧格式笔记」处理这些。迁移后需要重新导入才能获得完整 AI 分析。</div>
                <table>
                    <thead><tr><th>文件名</th><th colspan="3">—</th></tr></thead>
                    <tbody>%s</tbody>
                </table>
            </div>

            <div style="text-align:center;padding:4px 0">
                <a class="btn btn-back" href="/">← 返回首页</a>
                &nbsp;
                <a class="btn btn-back" href="/manage">📋 管理中心</a>
            </div>

            </div></body></html>
            """.formatted(
                latest.size(), standard.size(), legacy.size(),
                standard.size(), wechatBili, bookmarkPlatforms,
                buildRows.apply(standard),
                latest.size(), buildRows.apply(latest),
                legacy.size(), buildRows.apply(legacy)
            );
    }  // end noteAuditPageInternal

    /**
     * POST /batch-reimport-auto
     * 把 standard 格式的微信/B站笔记 URL 写入 pending_urls.txt，
     * 并清除这些 URL 的 tracker 记录。
     * 重启程序后 processPendingUrls() 会自动处理它们。
     *
     * 决策：不直接在这里调用 processUrl()，理由是可能有几十上百条，
     * 会导致 HTTP 请求超时。写入文件+重启的方式更稳健。
     */
    @PostMapping(value = "/batch-reimport-auto", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String batchReimportAuto() throws java.io.IOException {
        List<String> urlsToAdd = new ArrayList<>();

        for (MarkdownWriter.LogEntry e : markdownWriter.parseImportLog()) {
            // 只处理微信和B站（服务器可直接抓取，不需要登录）
            if (e.quality() > 0) continue;  // 已有质量分，跳过
            String normUrl = ArticleService.normalizeUrl(e.sourceUrl());
            String src = e.sourceUrl();
            boolean isAutoFetchable = src.contains("mp.weixin.qq.com")
                || src.contains("bilibili.com") || src.contains("b23.tv");
            if (!isAutoFetchable) continue;
            urlsToAdd.add(normUrl);
            urlTracker.removeUrl(normUrl);
        }

        // 写入 pending_urls.txt（从 Spring 注入的配置路径）
        // 修复(2026-06-20)：原代码把写入整段包在 if(Files.exists) 里，
        // 一旦该文件不存在，URL 不会落盘，但上面 1377 行已经清掉了 tracker 记录，
        // 导致这批笔记既无记录又无待处理队列 → 数据静默丢失。
        // 现改为：无论文件是否存在都写入（不存在则新建），且只在真有 URL 时才动文件。
        if (!urlsToAdd.isEmpty()) {
            java.nio.file.Path pendingFile = java.nio.file.Paths.get(pendingUrlsFile);
            String toAppend = urlsToAdd.stream().collect(java.util.stream.Collectors.joining("\n"));
            String existing = java.nio.file.Files.exists(pendingFile)
                ? java.nio.file.Files.readString(pendingFile, java.nio.charset.StandardCharsets.UTF_8)
                : "";
            String merged = existing.isBlank()
                ? toAppend + "\n"
                : existing.stripTrailing() + "\n" + toAppend + "\n";
            java.nio.file.Files.writeString(pendingFile, merged,
                java.nio.charset.StandardCharsets.UTF_8);
        }

        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>批量加入队列</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:680px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 12px;font-size:20px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:14px;margin-bottom:16px}
                .tip{background:#fffbeb;border:1px solid #fde68a;border-radius:10px;padding:12px 16px;font-size:13px;color:#92400e;line-height:1.8;margin-bottom:20px}
                .actions{display:flex;gap:12px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 24px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>⚡ 批量重导入队列</h2>
                <div class="res">已将 <b>%d 条</b>微信/B站链接加入待处理队列，已清除对应 tracker 记录</div>
                <div class="tip">
                    <b>下一步：</b><br>
                    1. 在 IntelliJ IDEA 里 <b>重启程序</b>（Stop → Run）<br>
                    2. 程序启动时会自动处理这 %d 条链接，逐一重新生成新版本笔记<br>
                    3. 旧版笔记文件保留（可在管理页删除旧的）
                </div>
                <div class="actions">
                    <a href="/note-audit">← 返回审计页</a>
                    <a href="/manage" style="background:#10b981">📋 管理中心</a>
                </div>
            </div></body></html>
            """.formatted(urlsToAdd.size(), urlsToAdd.size());
    }

    /**
     * POST /clean-duplicates
     * 扫描 vault，找到同一 URL 对应多个笔记文件的情况，保留最早的原始版本，删除副本。
     */
    @PostMapping(value = "/clean-duplicates", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String cleanDuplicates() {
        String result = markdownWriter.cleanDuplicateNotes();
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>清理重复文件</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:680px;margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 20px;font-size:20px}
                .res{background:#f0fdf4;color:#15803d;padding:16px 20px;border-radius:10px;font-size:15px;margin-bottom:24px}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>🧹 清理重复文件完成</h2>
                <p class="res">%s</p>
                <a href="/manage">← 返回管理中心</a>
            </div></body></html>
            """.formatted(result);
    }

    /**
     * POST /purge-history
     * 危险操作：同时清空 URL tracker 记录（processed_urls.txt）和导入日志（_导入记录.md）。
     * 不可恢复。前端要求二次确认后才可调用。
     */
    @PostMapping(value = "/purge-history", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String purgeHistory() {
        int before = urlTracker.getAllEntries().size();
        urlTracker.clearAll();
        markdownWriter.clearImportLog();
        log.warn("PURGE-HISTORY: cleared {} tracker entries + import log", before);
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>已清除历史</title>
            <style>
                body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;
                     margin:0;padding:48px 20px}
                .card{background:white;border-radius:16px;padding:36px 40px;max-width:600px;
                      margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h2{margin:0 0 16px;font-size:20px;color:#b91c1c}
                .res{background:#fef2f2;color:#b91c1c;padding:14px 18px;border-radius:10px;
                     font-size:14px;margin-bottom:20px;line-height:1.7}
                a{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                  padding:10px 24px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card">
                <h2>⚠️ 全部历史已清除</h2>
                <div class="res">
                    已清除 <b>%d 条</b> 处理记录 + 导入日志（_导入记录.md 已重置为空）。<br>
                    所有 Obsidian 笔记文件均未删除，仅记录层面清空。
                </div>
                <a href="/manage">← 返回管理中心</a>
            </div></body></html>
            """.formatted(before);
    }

    /**
     * POST /shutdown
     * 供 rebuild.bat 调用：优雅地停止程序（响应发出后 300ms 退出）。
     * 只监听 localhost，局域网无法访问，个人使用安全。
     */
    @PostMapping(value = "/shutdown", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String shutdown() {
        log.warn("=== Shutdown requested via /shutdown endpoint ===");
        new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            log.info("Executing System.exit(0) for clean shutdown");
            System.exit(0);
        }, "shutdown").start();
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>正在停止</title>
            <meta http-equiv="refresh" content="30;url=http://localhost:8080">
            <style>body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f0f2f5;
                        display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
                   .card{background:white;border-radius:16px;padding:36px 40px;text-align:center;
                         box-shadow:0 4px 20px rgba(0,0,0,.08)}
                   h2{color:#d97706;margin:0 0 12px}p{color:#6b7280;font-size:14px;margin:0}
            </style></head>
            <body><div class="card">
                <h2>⏳ 程序正在停止…</h2>
                <p>rebuild.bat 将自动重新编译并启动新版本<br>编译完成后请刷新此页面</p>
            </div></body></html>
            """;
    }

    // ── GET 防 405：所有纯 POST 操作端点，若用 GET 访问就跳回首页 ───────────
    @GetMapping({"/repair-backlinks", "/scan-recover", "/migrate-old-notes",
                 "/reset-records", "/reset-douban-records",
                 "/delete-entry", "/reprocess",
                 "/batch-reimport-auto", "/purge-history", "/clean-duplicates", "/shutdown"})
    public String postOnlyGetFallback() {
        return "redirect:/";
    }

    // ══════════════════════════════════════════════════════════════════════
    // 更新日志 / 版本说明页
    // ══════════════════════════════════════════════════════════════════════

    /**
     * GET /changelog
     * 展示版本历史、当前已实现功能、待解决问题，让用户随时知道系统现状。
     */
    @GetMapping(value = "/changelog", produces = "text/html;charset=UTF-8")
    @ResponseBody
    public String changelogPage() {
        return """
            <!DOCTYPE html><html lang="zh">
            <head><meta charset="UTF-8"><title>更新日志</title>
            <style>
                *{box-sizing:border-box}
                body{font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;
                     background:#f0f2f5;margin:0;padding:48px 20px}
                .page{max-width:800px;margin:0 auto;display:flex;flex-direction:column;gap:20px}
                .card{background:white;border-radius:16px;padding:32px 36px;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                h1{margin:0 0 6px;font-size:22px;color:#1a1a1a}
                .sub{color:#888;font-size:13px;margin:0 0 24px}
                h2{font-size:15px;color:#374151;margin:0 0 14px;padding-bottom:8px;border-bottom:1px solid #f1f5f9}
                .ver-badge{display:inline-block;background:#6366f1;color:white;font-size:11px;
                           font-weight:700;padding:2px 10px;border-radius:20px;margin-right:8px}
                .date{color:#aaa;font-size:12px}
                ul{margin:0 0 0 18px;padding:0;font-size:14px;color:#374151;line-height:2}
                li b{color:#1e293b}
                .tag-new{background:#ecfdf5;color:#059669;font-size:10px;font-weight:700;
                         padding:1px 6px;border-radius:10px;margin-left:6px;vertical-align:middle}
                .tag-fix{background:#fef3c7;color:#d97706;font-size:10px;font-weight:700;
                         padding:1px 6px;border-radius:10px;margin-left:6px;vertical-align:middle}
                .pending{background:#fafafa;border:1px solid #e4e4e4;border-radius:10px;
                         padding:16px 20px;font-size:13px;color:#555;line-height:2}
                .pending li{color:#555}
                .actions{text-align:center;padding:4px 0}
                a.btn{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                      padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="page">

            <div class="card">
                <h1>📋 更新日志</h1>
                <p class="sub">记录每次对话做了什么，现在系统能做什么，还有什么问题</p>

                <!-- ── v3.3 ── -->
                <div style="margin-bottom:28px">
                    <div style="margin-bottom:12px">
                        <span class="ver-badge">v3.3</span>
                        <span style="font-weight:600;font-size:15px">管理中心 500 修复 + quality 写入 YAML + 重导入不再产生副本</span>
                        <span class="date">&nbsp;·&nbsp;2026-06-04（本次）</span>
                    </div>
                    <ul>
                        <li><b>管理中心/笔记审计 500 错误修复</b><span class="tag-fix">修复</span>
                            — 根因：CSS 里 <code>width:90%</code> 在 Java 格式化模板中未转义为 <code>%%</code>，导致 UnknownFormatConversionException。已修复两处</li>
                        <li><b>quality 分写入笔记 YAML</b><span class="tag-new">新</span>
                            — Obsidian 属性面板和文件头现在可直接看到质量分，不再只在管理网页可见</li>
                        <li><b>重导入不再产生副本文件</b><span class="tag-fix">修复</span>
                            — 重导入时先用 URL 在 vault 里找原文件，读取原始 imported 日期作为文件名前缀，直接覆盖原文件。同一篇文章不再出现新旧两个版本并存</li>
                        <li><b>_导入记录.md 去重</b><span class="tag-fix">修复</span>
                            — appendToImportLog 先删旧行再追加，同一 URL 只保留最新一条记录</li>
                        <li><b>新增「清理重复文件」按钮</b><span class="tag-new">新</span>
                            — 维护工具区新增一键清理：扫描 vault，同 URL 的多个文件只保留日期最早的原始版本</li>
                        <li><b>重启后网页秒开</b><span class="tag-fix">修复</span>
                            — pending_urls.txt 的批量处理改为后台 daemon 线程，不再阻塞 Web 服务器启动；
                            有 100 篇文章也能秒开网页，处理进度在 IDEA 控制台可见</li>
                    </ul>
                </div>

                <!-- ── v3.2 ── -->
                <div style="margin-bottom:28px">
                    <div style="margin-bottom:12px">
                        <span class="ver-badge">v3.2</span>
                        <span style="font-weight:600;font-size:15px">imported 追溯日期 + 维护工具集中入口</span>
                        <span class="date">&nbsp;·&nbsp;2026-06-04</span>
                    </div>
                    <ul>
                        <li><b>imported: 日期追溯</b><span class="tag-new">新</span>
                            — 首次导入日期写入 YAML，重导入时读回原值不覆盖</li>
                        <li><b>维护工具集中入口</b><span class="tag-new">新</span>
                            — 管理中心新增「🔧 维护工具」区，4 个工具各有说明</li>
                        <li><b>彻底清除历史</b><span class="tag-new">新</span>
                            — /purge-history 端点，二次确认后清除全部记录</li>
                    </ul>
                </div>

                <!-- ── v3.1 ── -->
                <div style="margin-bottom:28px">
                    <div style="margin-bottom:12px">
                        <span class="ver-badge">v3.1</span>
                        <span style="font-weight:600;font-size:15px">405 修复 + 全平台重置</span>
                        <span class="date">&nbsp;·&nbsp;2026-05-31</span>
                    </div>
                    <ul>
                        <li><b>405 错误修复</b><span class="tag-fix">修复</span>
                            — 浏览器返回/刷新 POST 页面不再报 405，所有操作端点加了 GET → 首页重定向</li>
                        <li><b>重置记录支持全平台</b><span class="tag-new">新</span>
                            — 原"重置豆瓣记录"升级为支持：全部 / 豆瓣 / 微信 / B站 / 知乎等任意平台</li>
                        <li><b>quality 字段说明</b>
                            — quality 只出现在<b>本次之后新导入</b>的笔记 YAML 里；
                            旧笔记需重置记录并重新导入才有</li>
                    </ul>
                </div>

                <!-- ── v3 ── -->
                <div style="margin-bottom:28px">
                    <div style="margin-bottom:12px">
                        <span class="ver-badge">v3</span>
                        <span style="font-weight:600;font-size:15px">Agent 智能化 + 豆瓣完整支持</span>
                        <span class="date">&nbsp;·&nbsp;2026-05-31</span>
                    </div>
                    <ul>
                        <li><b>豆瓣 H2 标题自动生成</b><span class="tag-new">新</span>
                            — 导入豆瓣书评/影评时，AI 自动插入 ## 标题，消灭"文字墙"</li>
                        <li><b>Agent 反思自评</b><span class="tag-new">新</span>
                            — 每篇内容两次 AI：先分析，再自评质量（1-5分）；
                            质量=1 跳过不导入；质量=2 笔记顶部显示 ⚠️ 警告</li>
                        <li><b>分类自动纠错</b><span class="tag-new">新</span>
                            — 反思阶段发现分类错误时自动修正</li>
                        <li><b>旧格式笔记迁移</b><span class="tag-new">新</span>
                            — vault 根目录的旧笔记一键转为带 YAML 的新格式</li>
                        <li><b>quality 字段写入 YAML</b><span class="tag-new">新</span>
                            — Obsidian 可按 quality 过滤（Dataview 插件）</li>
                        <li><b>b23.tv 短链 + 正文重复</b><span class="tag-fix">修复</span>
                            — B站短链解析 + p/section 重复内容 Bug 修复</li>
                    </ul>
                </div>

                <!-- ── v2 ── -->
                <div style="margin-bottom:28px">
                    <div style="margin-bottom:12px">
                        <span class="ver-badge" style="background:#8b5cf6">v2</span>
                        <span style="font-weight:600;font-size:15px">豆瓣/知乎支持 + 双链 + Web UI</span>
                        <span class="date">&nbsp;·&nbsp;2026-05-26</span>
                    </div>
                    <ul>
                        <li><b>书签脚本</b> — 支持豆瓣/知乎/小红书等需要登录的平台</li>
                        <li><b>双向双链</b> — 共享标签的笔记自动互写 [[链接]]</li>
                        <li><b>分类内容地图</b> — 每个分类自动生成 _地图.md 索引</li>
                        <li><b>管理中心</b> — 查看、删除、重导入任意笔记</li>
                        <li><b>剪贴板自动监听</b> — 复制微信链接自动导入</li>
                        <li><b>系统托盘图标</b> — 后台常驻，右键菜单控制</li>
                    </ul>
                </div>

                <!-- ── v1 ── -->
                <div>
                    <div style="margin-bottom:12px">
                        <span class="ver-badge" style="background:#94a3b8">v1</span>
                        <span style="font-weight:600;font-size:15px">基础管道</span>
                        <span class="date">&nbsp;·&nbsp;2026-05</span>
                    </div>
                    <ul>
                        <li>微信公众号 URL 解析 → AI 摘要 → Obsidian Markdown</li>
                        <li>B 站视频解析（官方 API + 字幕提取）</li>
                        <li>阿里云百炼 Qwen 接入（摘要/标签/分类）</li>
                        <li>图片视觉描述（qwen-vl-plus，最多5张）</li>
                        <li>按分类自动创建子文件夹</li>
                    </ul>
                </div>
            </div>

            <div class="card">
                <h2>⚠️ 已知问题 / 待解决</h2>
                <div class="pending">
                    <ul>
                        <li>豆瓣旧笔记无 H2 标题 → <b>在首页点「重置豆瓣记录」，再用书签重新导入</b></li>
                        <li>B 站字幕不完整（未登录时只有简介）→ 加入 SESSDATA Cookie 可改善</li>
                        <li>application.properties 里有真实 API Key → <b>提交代码前需手动删除</b></li>
                        <li>长视频字幕截断（3000字上限）→ 需要分段处理</li>
                        <li>UP 主自动订阅未实现 → 目前需手动粘贴链接</li>
                    </ul>
                </div>
            </div>

            <div class="card">
                <h2>🔧 操作指南：如何验证功能是否正常</h2>
                <ul>
                    <li><b>豆瓣 H2 标题</b>：在浏览器打开任意豆瓣书评页 → 点书签「📥 导入到 Obsidian」
                        → 打开 Obsidian 查看生成的笔记，正文应有 ## 级别的标题</li>
                    <li><b>质量评分</b>：导入任意内容后，在 Obsidian 打开笔记，
                        查看最顶部 YAML 中的 <code>quality: 数字</code> 字段</li>
                    <li><b>低质量警告</b>：quality=2 的笔记，正文最顶部会显示橙色 ⚠️ 提示框</li>
                    <li><b>旧笔记迁移</b>：首页点「📦 迁移旧格式笔记」→ 查看 Obsidian 分类子目录</li>
                    <li><b>双链</b>：导入两篇有相同标签的笔记后，各自末尾会出现「相关笔记」区块</li>
                </ul>
            </div>

            <div class="actions">
                <a class="btn" href="/">← 返回首页</a>
            </div>

            </div></body></html>
            """;
    }

    private String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String shorten(String url) {
        return url.length() > 75 ? url.substring(0, 75) + "…" : url;
    }

    /** 成功条目：显示标题 + 分类路径；isRefresh=true 时加"重新生成"标记 */
    private String buildOkItem(ImportInfo info, String url, boolean isRefresh) {
        String tag = isRefresh ? " <span style='font-size:11px;background:#fef3c7;color:#92400e;"
            + "border-radius:4px;padding:1px 6px'>🔄 重新生成</span>" : "";
        return "<li class='ok'>"
            + "<span class='item-title'>《" + info.title() + "》" + tag + "</span>"
            + "<span class='item-path'>📁 " + info.category() + " / " + info.filename() + "</span>"
            + "<span class='item-url'>" + shorten(url) + "</span>"
            + "</li>";
    }

    /** 需要书签导入的平台（豆瓣/知乎/小红书），服务器无法登录 */
    private String buildLoginRequiredItem(String url, String platform) {
        return "<li class='skip'>"
            + "<span class='item-title'>⚠️ " + platform + " 需要用书签导入</span>"
            + "<span class='item-path' style='color:#d97706'>服务器无法登录 " + platform
            + "，请在浏览器打开该页面后点击「导入到 Obsidian」书签</span>"
            + "<span class='item-url'>" + shorten(url) + "</span>"
            + "</li>";
    }

    /** 跳过条目 */
    private String buildSkipItem(String url) {
        return "<li class='skip'>"
            + "<span class='item-title'>已处理，跳过</span>"
            + "<span class='item-url'>" + shorten(url) + "</span>"
            + "</li>";
    }

    /** 失败条目（带具体原因，2026-06-20 起原因可见） */
    private String buildFailItem(String url, String reason) {
        String safeReason = (reason == null || reason.isBlank())
            ? "未知原因，请查看程序后台日志" : reason;
        return "<li class='fail'>"
            + "<span class='item-title'>❌ 处理失败</span>"
            + "<span class='item-path' style='color:#b91c1c'>原因：" + safeReason + "</span>"
            + "<span class='item-url'>" + shorten(url) + "</span>"
            + "</li>";
    }

    /** 旧签名保留兼容（无原因时调用） */
    private String buildFailItem(String url) {
        return buildFailItem(url, "");
    }

    private String buildResultPage(String title, List<String> ok, List<String> fail) {
        StringBuilder items = new StringBuilder();
        for (String s : ok)   items.append(s);
        for (String s : fail) items.append(s);

        String summary = ok.isEmpty() && fail.isEmpty()
            ? title
            : title + " — 成功 " + ok.size() + " 条，失败 " + fail.size() + " 条";

        return """
            <!DOCTYPE html>
            <html lang="zh">
            <head>
                <meta charset="UTF-8">
                <title>处理结果</title>
                <style>
                    *{box-sizing:border-box}
                    body{font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;
                         background:#f0f2f5;margin:0;padding:48px 20px}
                    .card{background:white;border-radius:16px;padding:36px 40px;max-width:720px;
                          margin:0 auto;box-shadow:0 4px 20px rgba(0,0,0,.08)}
                    h2{margin:0 0 24px;font-size:20px;color:#1a1a1a}
                    ul{list-style:none;padding:0;margin:0 0 24px}
                    li{padding:12px 16px;border-radius:10px;margin-bottom:10px;line-height:1.6}
                    .item-title{display:block;font-size:15px;font-weight:600;margin-bottom:3px}
                    .item-path{display:block;font-size:13px;opacity:.85;margin-bottom:2px}
                    .item-url{display:block;font-size:12px;opacity:.55;word-break:break-all}
                    .ok{background:#f0fdf4;color:#15803d}
                    .skip{background:#f8fafc;color:#64748b}
                    .fail{background:#fef2f2;color:#b91c1c}
                    .empty{color:#aaa;font-size:14px;padding:20px 0}
                    .actions{display:flex;gap:12px;flex-wrap:wrap}
                    a.btn{display:inline-block;background:#6366f1;color:white;text-decoration:none;
                      padding:11px 28px;border-radius:10px;font-size:14px;font-weight:500}
                    a.btn:hover{background:#4f46e5}
                    a.btn-sec{background:#e0e7ff;color:#4338ca}
                    a.btn-sec:hover{background:#c7d2fe}
                </style>
            </head>
            <body>
                <div class="card">
                    <h2>%s</h2>
                    %s
                    <div class="actions">
                        <a class="btn" href="/">← 继续添加链接</a>
                        <a class="btn btn-sec" href="/import-log">查看导入记录</a>
                    </div>
                </div>
            </body>
            </html>
            """.formatted(
                summary,
                items.isEmpty()
                    ? "<p class='empty'>没有检测到有效链接，请确认链接以 http 开头</p>"
                    : "<ul>" + items + "</ul>"
            );
    }
}
