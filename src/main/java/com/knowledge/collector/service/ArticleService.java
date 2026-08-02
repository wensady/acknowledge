package com.knowledge.collector.service;

import com.knowledge.collector.model.AiResult;
import com.knowledge.collector.model.ArticleContent;
import com.knowledge.collector.model.RssItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Service
public class ArticleService {

    private static final Logger log = LoggerFactory.getLogger(ArticleService.class);

    private final RssReader rssReader;
    private final ArticleParser articleParser;
    private final BilibiliParser bilibiliParser;
    private final GithubParser githubParser;
    private final DeepSeekClient deepSeekClient;
    private final MarkdownWriter markdownWriter;
    private final ProcessedUrlTracker urlTracker;

    @Value("${wechat.account.biz}")
    private String accountBiz;

    @Value("${pending.urls.file}")
    private String pendingUrlsFile;

    // ── 失败原因通道（2026-06-20 新增）──────────────────────────────────────
    // processUrl/processRawContent 失败时只能返回 Optional.empty()，原因会丢失。
    // 这里把"为什么失败"记在当前线程上，Controller 拿到 empty 后调用 lastFailReason()
    // 取出人类可读的原因展示给用户。每个 URL 在独立线程串行处理，ThreadLocal 互不干扰。
    private static final ThreadLocal<String> LAST_FAIL = new ThreadLocal<>();

    /** Controller 在 processUrl 返回空时调用，获取失败原因；无则给一句兜底 */
    public String lastFailReason() {
        String r = LAST_FAIL.get();
        return (r == null || r.isBlank()) ? "未知原因，请查看程序后台日志" : r;
    }

    /** 记录失败原因并返回空，让各失败分支一行收口 */
    private Optional<ImportInfo> failReason(String reason) {
        LAST_FAIL.set(reason);
        return Optional.empty();
    }

    public ArticleService(RssReader rssReader, ArticleParser articleParser,
                          BilibiliParser bilibiliParser, GithubParser githubParser,
                          DeepSeekClient deepSeekClient,
                          MarkdownWriter markdownWriter, ProcessedUrlTracker urlTracker) {
        this.rssReader = rssReader;
        this.articleParser = articleParser;
        this.bilibiliParser = bilibiliParser;
        this.githubParser = githubParser;
        this.deepSeekClient = deepSeekClient;
        this.markdownWriter = markdownWriter;
        this.urlTracker = urlTracker;
    }

    // 每天早 8 点自动抓取（方案 A）
    @Scheduled(cron = "0 0 8 * * ?")
    public void autoFetch() {
        log.info("=== Auto fetch start, biz: {} ===", accountBiz);
        List<RssItem> items = rssReader.fetchArticles(accountBiz);
        for (RssItem item : items) {
            if (urlTracker.isProcessed(item.getLink())) {
                log.info("Skip: {}", item.getTitle());
                continue;
            }
            processUrl(item.getLink());
        }
        log.info("=== Auto fetch done ===");
    }


    /**
     * 处理单篇文章链接（URL 抓取路径）。
     * 返回 Optional.empty() 表示失败；
     * 返回 Optional.of(ImportInfo) 表示成功，包含标题、分类、文件名，供前端展示和日志写入。
     */
    public Optional<ImportInfo> processUrl(String articleUrl) {
        String normalizedUrl = normalizeUrl(articleUrl);
        log.info("Processing URL: {}", normalizedUrl);
        LAST_FAIL.remove();   // 清空上一次的失败原因

        // 解析器优先级：GitHub（API）> B站（专用API）> 通用 HTML 解析
        Optional<ArticleContent> articleOpt;
        if (githubParser.canHandle(normalizedUrl)) {
            articleOpt = githubParser.parse(normalizedUrl);
            if (articleOpt.isEmpty()) {
                return failReason(githubParser.lastError().isBlank()
                    ? "GitHub 内容抓取失败" : githubParser.lastError());
            }
        } else if (bilibiliParser.canHandle(normalizedUrl)) {
            articleOpt = bilibiliParser.parse(normalizedUrl);
            if (articleOpt.isEmpty()) {
                return failReason("B站内容抓取失败：视频可能已失效、设为私密，或无可提取的简介/字幕");
            }
        } else {
            articleOpt = articleParser.extractContent(normalizedUrl);
            if (articleOpt.isEmpty()) {
                return failReason("网页正文抓取失败：该平台可能需要登录（请改用书签导入），"
                    + "或页面被反爬拦截、链接已失效");
            }
        }

        String contentType = ArticleParser.detectContentType(normalizedUrl);

        // ── 豆瓣内容结构化：平文本加 H2 标题，改善 Obsidian 阅读体验
        // GitHub / B站 内容已有结构，maybeRestructure() 内部会自动跳过
        articleOpt = maybeRestructure(articleOpt, contentType);

        Optional<AiResult> aiOpt = deepSeekClient.analyze(articleOpt.get().getContent(), contentType);
        if (aiOpt.isEmpty()) {
            log.warn("AI failed for: {}", articleOpt.get().getTitle());
            return failReason("AI 分析失败：可能是 API Key 失效/欠费、网络超时，或返回格式异常");
        }

        // ── Agent 反思：评估内容质量，必要时修正分类 ───────────────────────
        // 离线模式下不做反思（已通过规则分类器生成结果），也跳过质量检查
        if (!deepSeekClient.isOffline()) {
            applyReflection(articleOpt.get().getContent(), aiOpt.get());
            if (aiOpt.get().isTooLowQuality()) {
                log.warn("⚠ Content quality=1, import skipped: 《{}》| reason: {}",
                    articleOpt.get().getTitle(), aiOpt.get().getReflectionIssue());
                return failReason("内容质量评分过低（1分）已自动跳过：" + aiOpt.get().getReflectionIssue());
            }
        }

        try {
            MarkdownWriter.WriteResult wr = markdownWriter.write(articleOpt.get(), aiOpt.get());
            urlTracker.markProcessed(normalizedUrl, wr.path());

            String title    = articleOpt.get().getTitle();
            String category = wr.displayCategory();
            String filename = wr.path().getFileName().toString();
            // 传入首次导入日期，确保重导入后记录仍显示原始收藏时间，而非今天
            markdownWriter.appendToImportLog(title, category, filename, normalizedUrl,
                aiOpt.get().getReflectionScore(), wr.importedDate());

            log.info("Done: 《{}》→ {}/{}", title, category, filename);
            return Optional.of(new ImportInfo(title, category, filename));
        } catch (Exception e) {
            log.error("Write failed: {}", e.getMessage());
            return failReason("写入 Obsidian 文件失败：" + e.getMessage());
        }
    }

    /**
     * 处理 Bookmarklet 发来的预抓取 HTML（无需服务器网络请求）。
     * 浏览器已登录，反爬问题由用户侧浏览器解决。
     */
    public Optional<ImportInfo> processRawContent(String html, String url, String pageTitle) {
        String normalizedUrl = normalizeUrl(url);
        LAST_FAIL.remove();

        // GitHub：浏览器 HTML 不如 API 准确，直接走 API 路径
        if (githubParser.canHandle(normalizedUrl)) {
            log.info("GitHub URL via bookmarklet → using API path: {}", normalizedUrl);
            return processUrl(normalizedUrl);
        }

        if (urlTracker.isProcessed(normalizedUrl)) {
            log.info("Already processed (bookmarklet skipped): {}", normalizedUrl);
            return failReason("这篇之前已经导入过了（如需重新生成，请先在管理中心删除旧记录）");
        }

        Optional<ArticleContent> articleOpt =
            articleParser.extractFromRawHtml(html, normalizedUrl, pageTitle);
        if (articleOpt.isEmpty()) {
            log.warn("Bookmarklet extraction failed: {} | {}", pageTitle, normalizedUrl);
            return failReason("没能从页面提取到正文：页面可能未完全加载（下滑一下再点书签），"
                + "或该平台结构特殊暂不支持");
        }

        String contentType = ArticleParser.detectContentType(normalizedUrl);

        // ── 豆瓣内容结构化 ────────────────────────────────────────────────────
        articleOpt = maybeRestructure(articleOpt, contentType);

        Optional<AiResult> aiOpt =
            deepSeekClient.analyze(articleOpt.get().getContent(), contentType);
        if (aiOpt.isEmpty()) {
            log.warn("AI failed (bookmarklet): {}", pageTitle);
            return failReason("AI 分析失败：可能是 API Key 失效/欠费、网络超时，或返回格式异常");
        }

        // ── Agent 反思 ──────────────────────────────────────────────────────────────────
        // 离线模式下不做反思（已通过规则分类器生成结果），也跳过质量检查
        if (!deepSeekClient.isOffline()) {
            applyReflection(articleOpt.get().getContent(), aiOpt.get());
            if (aiOpt.get().isTooLowQuality()) {
                log.warn("⚠ Bookmarklet content quality=1, skipped: 《{}》| reason: {}",
                    articleOpt.get().getTitle(), aiOpt.get().getReflectionIssue());
                return failReason("内容质量评分过低（1分）已自动跳过：" + aiOpt.get().getReflectionIssue());
            }
        }

        try {
            MarkdownWriter.WriteResult wr = markdownWriter.write(articleOpt.get(), aiOpt.get());
            urlTracker.markProcessed(normalizedUrl, wr.path());

            String title    = articleOpt.get().getTitle();
            String category = wr.displayCategory();
            String filename = wr.path().getFileName().toString();
            markdownWriter.appendToImportLog(title, category, filename, normalizedUrl,
                aiOpt.get().getReflectionScore(), wr.importedDate());

            log.info("Bookmarklet done: 《{}》→ {}/{}", title, category, filename);
            return Optional.of(new ImportInfo(title, category, filename));
        } catch (Exception e) {
            log.error("Bookmarklet write failed: {}", e.getMessage());
            return failReason("写入 Obsidian 文件失败：" + e.getMessage());
        }
    }

    /**
     * 对豆瓣等无结构内容调用 AI 结构化（加 H2 标题）。
     * 非豆瓣类型或内容过短时直接返回原对象，不增加 API 调用。
     */
    private Optional<ArticleContent> maybeRestructure(
            Optional<ArticleContent> articleOpt, String contentType) {
        if (articleOpt.isEmpty()) return articleOpt;
        if (!"douban_review".equals(contentType)) return articleOpt;

        ArticleContent orig = articleOpt.get();
        if (orig.getContent().length() < 200) return articleOpt;

        // 短句/诗歌/逐条格式：超过 60% 的行少于 25 字，则跳过 AI 结构化。
        // 原因：AI 加标题时会把短行合并成段落，导致"5行变2行"的排版问题。
        if (isShortLineContent(orig.getContent())) {
            log.debug("Short-line Douban content detected, skip AI restructure to preserve line breaks");
            return articleOpt;
        }

        String structured = deepSeekClient.restructureMarkdown(orig.getContent());
        if (structured.equals(orig.getContent())) return articleOpt; // 未变化，原样返回

        return Optional.of(new ArticleContent(
            orig.getTitle(), orig.getAuthor(), structured,
            orig.getPublishTime(), orig.getSourceUrl(), orig.getPlatform()
        ));
    }

    /**
     * 判断内容是否以短句为主（诗歌、格言、逐条记录、短评等）。
     * 判断标准：非空行 ≥ 4 行，且其中超过 60% 的行字数 < 25。
     * 符合条件时跳过 AI 结构化，避免 AI 将短行合并成段落。
     */
    private boolean isShortLineContent(String content) {
        List<String> nonBlankLines = content.lines()
            .filter(l -> !l.isBlank())
            .filter(l -> !l.trim().startsWith("#"))   // 已有标题行不计入
            .collect(Collectors.toList());
        if (nonBlankLines.size() < 4) return false;   // 行数太少，无需保护
        long shortCount = nonBlankLines.stream()
            .filter(l -> l.trim().length() < 25)
            .count();
        return shortCount * 10 > nonBlankLines.size() * 6;   // > 60% 的行是短行
    }

    /**
     * 调用 AI 对刚才的分析做自评（反思），并将结果写回 aiResult。
     * 反思失败不阻断主流程（仅记录 warn 日志）。
     * 反思结果：
     *   - contentQuality==1 → 调用方应跳过导入（isTooLowQuality()=true）
     *   - 分类错误           → 自动修正 category
     *   - 其他问题           → 写入 reflectionIssue，在笔记中标注
     */
    private void applyReflection(String content, AiResult aiResult) {
        // analyze() 已内嵌质量评估时跳过额外的 reflect 调用，节省约 15s/篇
        if (aiResult.getReflectionScore() > 0) {
            log.debug("Quality already embedded (score={}), skipping separate reflect call",
                aiResult.getReflectionScore());
            return;
        }
        // fallback：旧版模型不支持内嵌字段时仍走单独调用
        String preview = content.length() > 500 ? content.substring(0, 500) : content;
        deepSeekClient.reflect(preview, aiResult).ifPresent(refl -> {
            aiResult.setReflectionScore(refl.contentQuality());
            if (!refl.issue().isBlank()) {
                aiResult.setReflectionIssue(refl.issue());
            }
            // 分类错误：自动采用 AI 建议的分类
            if (!refl.categoryCorrect() && !refl.suggestedCategory().isBlank()) {
                log.info("Category corrected by reflection: {} → {}",
                    aiResult.getCategory(), refl.suggestedCategory());
                aiResult.setCategory(refl.suggestedCategory());
            }
        });
    }

    /**
     * Strip common tracking/share parameters so the same article imported via
     * different share links is recognised as duplicate.
     *
     * Removed params: dt_platform, dt_dapp, _i (Douban share),
     *                 utm_* (UTM tracking), chksm (WeChat signature)
     */
    private static final Set<String> TRACKING_PARAMS = Set.of(
        // 通用 UTM 参数
        "utm_source", "utm_medium", "utm_campaign", "utm_content", "utm_term",
        // 豆瓣追踪参数（_spm_id 是分享链接附带的随机串，不同人分享同一帖子会不同）
        "dt_platform", "dt_dapp", "_i", "_spm_id",
        // B 站追踪参数（spm_id_from / vd_source 是推荐来源标识）
        "spm_id_from", "vd_source",
        // 微信公众号参数
        "chksm", "scene", "subscene", "search_click_id"
    );

    public static String normalizeUrl(String url) {
        try {
            URI uri = new URI(url);
            String query = uri.getQuery();
            if (query == null || query.isBlank()) return url;

            String cleaned = Arrays.stream(query.split("&"))
                .filter(param -> {
                    String key = param.contains("=") ? param.substring(0, param.indexOf('=')) : param;
                    return !TRACKING_PARAMS.contains(key);
                })
                .collect(Collectors.joining("&"));

            return new URI(uri.getScheme(), uri.getAuthority(), uri.getPath(),
                           cleaned.isBlank() ? null : cleaned, null).toString();
        } catch (Exception e) {
            return url; // malformed URI: return as-is
        }
    }

    /** 导入结果，供 Controller 展示和日志记录 */
    public record ImportInfo(String title, String category, String filename) {}

    // 启动时读取 pending_urls.txt，在后台线程批量处理，让 Web 服务器立即可用
    @jakarta.annotation.PostConstruct
    public void processPendingUrls() {
        Path file = Paths.get(pendingUrlsFile);
        if (!Files.exists(file)) {
            try {
                Files.writeString(file, "# 把微信文章链接粘贴到这里，每行一个，保存后重启程序\n# 例：https://mp.weixin.qq.com/s/xxxxx\n");
                log.info("Created pending_urls.txt at {}", file.toAbsolutePath());
            } catch (IOException e) {
                log.warn("Cannot create pending_urls.txt: {}", e.getMessage());
            }
            return;
        }

        List<String> urls;
        try {
            urls = Files.readAllLines(file).stream()
                .map(String::trim)
                .filter(l -> l.startsWith("http"))
                .toList();
        } catch (IOException e) {
            log.warn("Cannot read pending_urls.txt: {}", e.getMessage());
            return;
        }

        if (urls.isEmpty()) {
            log.info("No pending URLs. Paste article links into: {}", file.toAbsolutePath());
            return;
        }

        // 后台并行处理：最多 3 篇同时进行，不阻塞 Spring 启动
        int concurrency = Math.min(urls.size(), 3);
        log.info("Found {} pending URLs — starting {} parallel workers (web server available immediately)",
            urls.size(), concurrency);
        Thread thread = new Thread(() -> {
            log.info("=== Background batch started: {} URLs x {} workers ===", urls.size(), concurrency);
            AtomicInteger ok   = new AtomicInteger();
            AtomicInteger fail = new AtomicInteger();
            List<String> failedUrls = Collections.synchronizedList(new ArrayList<>());

            ExecutorService pool = Executors.newFixedThreadPool(concurrency, r -> {
                Thread t = new Thread(r, "batch-worker");
                t.setDaemon(true);
                return t;
            });

            for (String url : urls) {
                pool.submit(() -> {
                    if (urlTracker.isProcessed(url)) {
                        log.info("Skip (already processed): {}", url);
                        ok.incrementAndGet();
                        return;
                    }
                    if (processUrl(url).isPresent()) ok.incrementAndGet();
                    else { fail.incrementAndGet(); failedUrls.add(url); }
                });
            }

            pool.shutdown();
            try {
                pool.awaitTermination(60, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Batch processing interrupted");
            }

            log.info("=== Background batch done — success:{} failed:{} ===", ok.get(), fail.get());
            try {
                if (fail.get() > 0) {
                    Files.writeString(file, "# 以下链接处理失败，请检查后重新运行\n"
                        + String.join("\n", failedUrls) + "\n");
                } else {
                    Files.writeString(file, "# 上次处理完毕，继续粘贴新链接后重启程序\n");
                }
            } catch (IOException e) {
                log.warn("Cannot update pending_urls.txt: {}", e.getMessage());
            }
        }, "pending-url-processor");
        thread.setDaemon(true);  // JVM 关闭时不阻塞
        thread.start();
    }
}
