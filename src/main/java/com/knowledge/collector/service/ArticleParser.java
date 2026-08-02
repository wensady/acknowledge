package com.knowledge.collector.service;

import com.knowledge.collector.model.ArticleContent;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class ArticleParser {

    private static final Logger log = LoggerFactory.getLogger(ArticleParser.class);

    private final DeepSeekClient deepSeekClient;

    @org.springframework.beans.factory.annotation.Value("${vision.max.images:5}")
    private int maxImages;

    private static final Set<String> BLOCK_TAGS = Set.of(
        "p", "div", "section", "h1", "h2", "h3", "h4", "h5", "h6",
        "li", "td", "th", "blockquote", "pre", "ul", "ol", "table"
    );

    /** 豆瓣/通用网页 UI 噪音文字，导入时需要过滤掉 */
    private static final Set<String> UI_NOISE = Set.of(
        "赞", "回复", "加载更多", "继续回复", "添加到豆列",
        "+ 添加内容", "修改", "展开", "收起", "举报", "分享",
        "全部", "图文", "来自学词", "推荐"
    );

    public ArticleParser(DeepSeekClient deepSeekClient) {
        this.deepSeekClient = deepSeekClient;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Platform helpers (public so ArticleService can use them)
    // ═══════════════════════════════════════════════════════════════════════

    public static String detectPlatform(String url) {
        if (url == null || url.isBlank()) return "其他";
        if (url.contains("mp.weixin.qq.com"))  return "微信公众号";
        if (url.contains("douban.com"))         return "豆瓣";
        if (url.contains("bilibili.com"))       return "B站";
        if (url.contains("zhihu.com"))          return "知乎";
        if (url.contains("github.com"))         return "GitHub";
        if (url.contains("xiaohongshu.com") || url.contains("xhslink.com")) return "小红书";
        return "网页";
    }

    /** Maps a URL to a content-type key used for prompt selection. */
    public static String detectContentType(String url) {
        // GitHub Issue / PR：讨论型，类似 Q&A
        if (url.matches(".*github\\.com/[^/]+/[^/]+/(?:issues|pull)/\\d+.*"))
            return "github_issue";
        // GitHub 仓库：项目介绍型
        if (url.contains("github.com"))
            return "github_repo";
        // 豆瓣小组帖子（含评论的讨论型内容）
        if (url.contains("douban.com/group/topic"))  return "forum_post";
        // 所有其他豆瓣内容（书评/影评/笔记/日记/豆列等）统一用 douban_review
        // 让 AI 自己判断具体类型，而不是用固定模板
        if (url.contains("douban.com"))              return "douban_review";
        // 知乎问答
        if (url.contains("zhihu.com/question"))      return "qa";
        return "article";
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Shared image processing — used by BOTH the URL-fetch path and the
    // bookmarklet path so image AI descriptions are always consistent.
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Process all {@code <img>} elements inside {@code root} in-place:
     * <ul>
     *   <li>GIF → TextNode "【动图】"</li>
     *   <li>First {@code maxImages} real images → AI description via DeepSeek</li>
     *   <li>Remaining images → TextNode "【图片】"</li>
     *   <li>Blank / data-URI src → removed silently</li>
     * </ul>
     * Handles WeChat lazy-loading: falls back to {@code data-src} when {@code src} is empty.
     */
    /**
     * 把文章里的 img 元素替换为 Obsidian 可渲染的 Markdown 图片语法 ![alt](url)。
     * 联网状态下 Obsidian 会直接显示图片；断网时只显示 alt 文字。
     *
     * 决策说明：
     *   - 用 ![desc](url) 而非下载到本地，理由：外部图片随时可能失效，
     *     下载到 vault 会导致文件体积膨胀；URL 方式轻量且 Obsidian 原生支持。
     *   - GIF 单独标注为 ![动图](url)，Obsidian 会直接播放动图。
     *   - 超出 maxImages 的图片保留 URL 但不调 AI 描述（节省 token）。
     */
    private void processImagesInPlace(Element root) {
        List<Element> imgList = new ArrayList<>(root.select("img"));
        if (imgList.isEmpty()) return;

        List<CompletableFuture<String>> descFutures = new ArrayList<>();
        List<Element> toDescribe = new ArrayList<>();

        for (Element img : imgList) {
            String src = img.attr("src");
            if (src.isBlank() || src.startsWith("data:")) src = img.attr("data-src");
            if (src.isBlank() || src.startsWith("data:")) {
                img.replaceWith(new TextNode(""));
                continue;
            }

            boolean isGif = src.toLowerCase().contains(".gif")
                || "gif".equalsIgnoreCase(img.attr("data-type"));

            if (isGif) {
                // GIF：Obsidian 联网时直接播放动图
                img.replaceWith(new TextNode("![动图](" + src + ")"));
            } else if (toDescribe.size() < maxImages) {
                final String finalSrc = src;
                log.info("Queuing image description {}/{}", toDescribe.size() + 1, maxImages);
                descFutures.add(CompletableFuture.supplyAsync(
                    () -> deepSeekClient.describeImage(finalSrc, "")));
                toDescribe.add(img);
            } else {
                // 超出上限：保留 URL，无 AI 描述
                img.replaceWith(new TextNode("![](" + src + ")"));
            }
        }

        if (!descFutures.isEmpty()) {
            try {
                CompletableFuture.allOf(descFutures.toArray(new CompletableFuture[0]))
                    .get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("Some image descriptions timed out: {}", e.getMessage());
            }
            for (int i = 0; i < toDescribe.size(); i++) {
                String rawDesc = "";
                try { rawDesc = descFutures.get(i).getNow(""); } catch (Exception ignored) {}

                // describeImage() 返回 "【图片：xxx】" 格式，提取纯描述作为 alt 文字
                String altText = rawDesc.replace("【图片：", "").replace("】", "").trim();

                // 从 img 元素取回原始 src（WeChat 可能在 data-src）
                String imgSrc = toDescribe.get(i).attr("src");
                if (imgSrc.isBlank() || imgSrc.startsWith("data:"))
                    imgSrc = toDescribe.get(i).attr("data-src");

                toDescribe.get(i).replaceWith(new TextNode("![" + altText + "](" + imgSrc + ")"));
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Bookmarklet path: parse pre-fetched HTML sent by the browser.
    // The browser is already authenticated → no anti-scrape issues.
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Extract content from HTML already fetched by the bookmarklet.
     * No network call is made; platform-specific selectors are applied.
     *
     * @param html         Raw HTML fragment (or full page) from the browser
     * @param sourceUrl    Canonical URL (tracking params already stripped)
     * @param fallbackTitle Page title from the browser, used if DOM extraction fails
     */
    public Optional<ArticleContent> extractFromRawHtml(String html, String sourceUrl,
                                                        String fallbackTitle) {
        // Jsoup.parse(html, baseUri) resolves relative links correctly
        Document doc = org.jsoup.Jsoup.parse(html, sourceUrl);
        String platform = detectPlatform(sourceUrl);

        if (sourceUrl.contains("douban.com/doulist")) {
            return extractDoulist(doc, sourceUrl, fallbackTitle, platform);
        }
        if (sourceUrl.contains("douban.com/group/topic")) {
            return extractDoubanGroupTopic(doc, sourceUrl, fallbackTitle, platform);
        }
        // 豆瓣书评/影评/日记/广播：用专属选择器，准确保留段落结构
        // 覆盖：/review/xxx  /note/xxx  /people/xxx/status/yyy
        if (sourceUrl.contains("douban.com")
                && (sourceUrl.contains("/review/")
                    || sourceUrl.contains("/note/")
                    || sourceUrl.contains("/status/"))) {
            return extractDoubanReview(doc, sourceUrl, fallbackTitle, platform);
        }
        if (sourceUrl.contains("mp.weixin.qq.com")) {
            return extractWechat(doc, sourceUrl, fallbackTitle, platform);
        }
        return extractGeneric(doc, sourceUrl, fallbackTitle, platform);
    }

    // ── Douban doulist（豆列/收藏单）────────────────────────────────────────

    /**
     * 解析豆列页面：提取每条收藏项的标题、简介、用户评注。
     * 书签发来的 HTML 是多个 .doulist-item 片段拼接而成。
     */
    private Optional<ArticleContent> extractDoulist(Document doc, String sourceUrl,
                                                     String fallbackTitle, String platform) {
        Elements items = doc.select(".doulist-item");
        if (items.isEmpty()) {
            log.warn("No .doulist-item found, falling back to generic: {}", sourceUrl);
            return extractGeneric(doc, sourceUrl, fallbackTitle, platform);
        }

        // 豆列标题
        String title = fallbackTitle;
        Element titleEl = doc.selectFirst("h1.doulist-title, .doulist-title, h1");
        if (titleEl != null && !titleEl.text().isBlank()) title = titleEl.text().trim();

        StringBuilder sb = new StringBuilder();
        sb.append("## 豆列内容（共 ").append(items.size()).append(" 项）\n\n");

        for (Element item : items) {
            // 条目标题（书名/影名）
            Element itemTitle = item.selectFirst(".title a, .title, h2 a, .info h2 a");
            String iTitle = itemTitle != null ? itemTitle.text().trim() : "";

            // 作者/导演/年份等简介行
            Element abstractEl = item.selectFirst(".abstract");
            String iAbstract = abstractEl != null ? abstractEl.text().trim() : "";

            // 用户的备注/评注
            Element noteEl = item.selectFirst(".doulist-note, .comment, .note, p");
            String iNote = noteEl != null ? noteEl.text().trim() : "";

            if (iTitle.isBlank() && iAbstract.isBlank() && iNote.isBlank()) continue;

            if (!iTitle.isBlank())    sb.append("### 《").append(iTitle).append("》\n\n");
            if (!iAbstract.isBlank()) sb.append(iAbstract).append("\n\n");
            if (!iNote.isBlank())     sb.append("> ").append(iNote).append("\n\n");
            sb.append("---\n\n");
        }

        String content = sb.toString().trim();
        if (content.isBlank()) return extractGeneric(doc, sourceUrl, fallbackTitle, platform);

        String author = extractGenericAuthor(doc, sourceUrl);
        log.info("Parsed doulist: '{}', {} items, {} chars", title, items.size(), content.length());
        return Optional.of(new ArticleContent(title, author, content, "", sourceUrl, platform));
    }

    // ── Douban review / note / status（书评、影评、豆记、广播）─────────────────
    /**
     * 豆瓣个人创作类页面的专属解析器（与小组帖子不同，这里没有评论区要采集）。
     * 覆盖 URL 类型：
     *   /review/xxx   — 书评、影评、剧评
     *   /note/xxx     — 豆记（日记）
     *   /people/xxx/status/yyy — 广播（长文状态）
     *
     * 关键设计：只取正文容器，不回落到 body，避免把侧边栏/导航栏混入正文。
     */
    private Optional<ArticleContent> extractDoubanReview(Document doc, String sourceUrl,
                                                          String fallbackTitle, String platform) {
        // 按优先级依次尝试各豆瓣正文容器（从最精确到最宽泛）
        Element contentEl = doc.selectFirst(
            ".review-content, .article-body, .note-content, " +
            ".status-saying .content, .status-article, #link-report .bd");

        if (contentEl == null || contentEl.text().length() < 30) {
            log.warn("Douban review selectors matched nothing, falling back to generic: {}", sourceUrl);
            return extractGeneric(doc, sourceUrl, fallbackTitle, platform);
        }

        removeNoiseElements(contentEl);
        processImagesInPlace(contentEl);
        String content = htmlToMarkdown(contentEl);
        if (content.isBlank()) return Optional.empty();

        // 标题：书评/日记标题在专属元素里；实在找不到用浏览器传来的 fallbackTitle
        String title = fallbackTitle;
        Element titleEl = doc.selectFirst(
            ".review-hd h2, h1.note-title, h1.title, #link-report h2, h2.title");
        if (titleEl != null && !titleEl.text().isBlank()) title = titleEl.text().trim();

        // 作者
        String author = "";
        Element authorEl = doc.selectFirst(
            ".author-info a[href*='/people/'], .name a, [rel='author']");
        if (authorEl != null) author = authorEl.text().trim();

        log.info("Parsed Douban review/note: '{}' by {}, {} chars", title, author, content.length());
        return Optional.of(new ArticleContent(title, author, content, "", sourceUrl, platform));
    }

    // ── Douban group post ────────────────────────────────────────────────────

    private Optional<ArticleContent> extractDoubanGroupTopic(Document doc, String sourceUrl,
                                                              String fallbackTitle, String platform) {
        StringBuilder sb = new StringBuilder();

        // Main post body.
        // Selectors cover: direct server fetch (original Douban class names)
        // AND bookmarklet path (.main-post / .mp = wrapper the bookmarklet adds).
        Element mainPost = doc.selectFirst(
            ".topic-content, .topic-richtext, #topic-content, .rich-text, .main-post, .mp");
        if (mainPost != null) {
            removeNoiseElements(mainPost);    // ← 清除"赞"/"回复"等 UI 噪音
            processImagesInPlace(mainPost);   // ← 图片 AI 描述（与微信路径一致）
            sb.append(htmlToMarkdown(mainPost));
        } else if (doc.body() != null && doc.body().text().length() > 20) {
            removeNoiseElements(doc.body());
            processImagesInPlace(doc.body());
            sb.append(htmlToMarkdown(doc.body()));
        }

        // Comments — covers direct fetch (.comment-item) and bookmarklet wrapper (.cm)
        Elements comments = doc.select(".comment-item, .comment, .cm > .comment-item, .cm > .comment");
        if (!comments.isEmpty()) {
            sb.append("\n\n---\n\n## 评论（").append(comments.size()).append(" 条）\n\n");
            for (Element c : comments) {
                // Author name: try multiple selectors used across Douban layouts
                String name = "";
                for (String ns : List.of(".user-face", ".author a", "a[href*='/people/']", ".name a")) {
                    Element nameEl = c.selectFirst(ns);
                    if (nameEl != null) {
                        name = nameEl.attr("title");
                        if (name.isBlank()) name = nameEl.text().trim();
                        if (!name.isBlank()) break;
                    }
                }
                // Comment text（先过滤噪音再提取，防止把"赞/回复"计入内容）
                removeNoiseElements(c);
                Element textEl = c.selectFirst(".reply-content, p");
                String commentText = textEl != null ? textEl.text().trim() : c.text().trim();
                // Skip very short entries (likes/emojis/timestamps)
                if (commentText.length() > 8 && !UI_NOISE.contains(commentText)) {
                    if (!name.isBlank()) sb.append("**").append(name).append("**：");
                    sb.append(commentText).append("\n\n");
                }
            }
        }

        String content = sb.toString().trim();
        if (content.isBlank()) {
            log.warn("No usable content from Douban topic: {}", sourceUrl);
            return Optional.empty();
        }

        // Title
        Element titleEl = doc.selectFirst("h1, .topic-doc h1, #link-report h1");
        String title = titleEl != null ? titleEl.text().trim() : fallbackTitle;
        if (title.isBlank()) title = fallbackTitle;

        // Author (topic poster)
        String author = "";
        Element authorEl = doc.selectFirst(".topic-doc .user-face, .topic-doc .name a");
        if (authorEl != null) {
            author = authorEl.attr("title");
            if (author.isBlank()) author = authorEl.text().trim();
        }

        log.info("Parsed Douban topic: '{}', {} comment(s), {} chars",
                 title, comments.size(), content.length());
        return Optional.of(new ArticleContent(title, author, content, "", sourceUrl, platform));
    }

    // ── WeChat (pre-fetched) ────────────────────────────────────────────────

    /**
     * 微信公众号作者名提取：按优先级尝试多个已知选择器。
     * 微信页面结构不统一，作者名可能出现在不同的 HTML 元素中。
     * 包含 #js_name 作为第一优先级，保证与原逻辑向后兼容。
     */
    private String extractWechatAuthor(Document doc) {
        // 1. 公众号名称（最常见）
        String author = text(doc, "#js_name");
        if (!author.isBlank()) return author;
        // 2. 新版公众号名片
        author = text(doc, ".profile_nickname");
        if (!author.isBlank()) return author;
        author = text(doc, "#profileBt .profile_nickname");
        if (!author.isBlank()) return author;
        // 3. 原创声明中的作者
        author = text(doc, ".original_panel_primary_link");
        if (!author.isBlank()) return author;
        // 4. meta 区域
        author = text(doc, "#meta_content .rich_media_meta_text");
        if (!author.isBlank()) return author;
        author = text(doc, ".rich_media_meta_list .rich_media_meta_text");
        if (!author.isBlank()) return author;
        // 5. 可点击的公众号链接
        author = text(doc, "a.wx_tap_link.weui-wa-hotarea");
        if (!author.isBlank()) return author;
        author = text(doc, "a.weui-wa-hotarea");
        if (!author.isBlank()) return author;
        return "";
    }

    private Optional<ArticleContent> extractWechat(Document doc, String sourceUrl,
                                                    String fallbackTitle, String platform) {
        Element contentEl = doc.selectFirst("#js_content");
        if (contentEl == null) {
            log.warn("No #js_content in pre-fetched WeChat HTML: {}", sourceUrl);
            return Optional.empty();
        }
        processImagesInPlace(contentEl);   // ← 与 extractContent() 服务器路径保持一致
        String content = htmlToMarkdown(contentEl);
        String title   = text(doc, "#activity-name");
        if (title.isBlank()) title = fallbackTitle;
        String author  = extractWechatAuthor(doc);
        String pubTime = text(doc, "#publish_time");
        return Optional.of(new ArticleContent(title, author, content, pubTime, sourceUrl, platform));
    }

    // ── Generic (any other site) ────────────────────────────────────────────

    /**
     * 通用作者名提取：按 URL 平台尝试各自的选择器，最后回退到 meta 标签。
     * 覆盖知乎、小红书、豆瓣等没有专属解析器的平台。
     * 之前 extractGeneric/extractDoulist 把 author 硬编码为 ""，导致这些平台
     * 的笔记全部落入「未知作者」目录。此方法修复该缺陷。
     */
    private String extractGenericAuthor(Document doc, String sourceUrl) {
        if (sourceUrl == null) sourceUrl = "";
        String author = "";

        // 知乎：专栏/回答/文章的作者
        if (sourceUrl.contains("zhihu.com")) {
            author = text(doc, ".AuthorInfo-name a");
            if (author.isBlank()) author = text(doc, ".UserLink-link");
            if (author.isBlank()) author = text(doc, ".author-info .name");
            if (author.isBlank()) author = text(doc, "meta[property='og:author']");
            if (author.isBlank()) author = metaContent(doc, "author");
            if (!author.isBlank()) return author;
        }
        // 小红书：笔记作者
        if (sourceUrl.contains("xiaohongshu.com") || sourceUrl.contains("xhslink.com")) {
            author = text(doc, ".author-info .username");
            if (author.isBlank()) author = text(doc, ".user-name");
            if (author.isBlank()) author = text(doc, ".author-wrapper .name");
            if (author.isBlank()) author = text(doc, "a.name");
            if (!author.isBlank()) return author;
        }
        // 豆瓣（豆列/小组等走到 generic 时的兜底）
        if (sourceUrl.contains("douban.com")) {
            author = text(doc, ".from a");
            if (author.isBlank()) author = text(doc, ".author");
            if (author.isBlank()) author = text(doc, "a.lnk");
            if (author.isBlank()) author = text(doc, ".user-info a");
            if (!author.isBlank()) return author;
        }

        // 通用回退：meta 标签
        author = metaContent(doc, "author");
        if (!author.isBlank()) return author;
        Element itemprop = doc.selectFirst("[itemprop='author']");
        if (itemprop != null) {
            author = itemprop.text().trim();
            if (!author.isBlank()) return author;
        }
        return "";
    }

    /** 读取 <meta name="key" content="value"> 的 content 值 */
    private String metaContent(Document doc, String name) {
        Element el = doc.selectFirst("meta[name='" + name + "']");
        if (el == null) el = doc.selectFirst("meta[property='og:" + name + "']");
        return el != null ? el.attr("content").trim() : "";
    }

    private Optional<ArticleContent> extractGeneric(Document doc, String sourceUrl,
                                                     String fallbackTitle, String platform) {
        // Try progressively broader selectors; pick the first with enough text.
        // 豆瓣专属选择器放最前（高优先级），防止通用路径走到这里时找不到正文。
        Element contentEl = null;
        for (String sel : List.of(
                ".review-content", ".article-body", ".note-content", // 豆瓣书评/日记
                "article", "[role='main']", "main .content", ".post-content",
                ".article-content", ".entry-content", "#content", ".content", "main")) {
            Element el = doc.selectFirst(sel);
            if (el != null && el.text().length() > 300) { contentEl = el; break; }
        }
        // Last resort: full body
        if (contentEl == null) contentEl = doc.body();
        if (contentEl == null) return Optional.empty();

        removeNoiseElements(contentEl);    // ← 清除"赞"/"回复"等 UI 噪音（豆列等页面）
        processImagesInPlace(contentEl);   // ← 图片 AI 描述，覆盖知乎/小红书等所有平台
        String content = htmlToMarkdown(contentEl);
        if (content.isBlank()) return Optional.empty();

        String author = extractGenericAuthor(doc, sourceUrl);
        return Optional.of(new ArticleContent(fallbackTitle, author, content, "", sourceUrl, platform));
    }

    // ─────────────────────────────────────────────────────────────────────────

    /**
     * 仅抓取页面并提取作者名，不做完整内容解析或 AI 图片处理。
     * 用于 reorganizeVault 对历史 author 为空的笔记进行补全。
     * 设置较短超时（5s），失败返回空字符串，不影响迁移流程。
     */
    public String fetchAuthorFromUrl(String url) {
        if (url == null || url.isBlank()) return "";
        try {
            var connection = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                           "AppleWebKit/537.36 (KHTML, like Gecko) " +
                           "Chrome/120.0.0.0 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .referrer("https://mp.weixin.qq.com/")
                .timeout(5_000);
            Document doc = connection.get();

            // 微信公众号
            if (url.contains("mp.weixin.qq.com")) {
                return extractWechatAuthor(doc);
            }
            // 其他平台
            return extractGenericAuthor(doc, url);
        } catch (Exception e) {
            log.warn("fetchAuthorFromUrl failed for {}: {}", url, e.getMessage());
            return "";
        }
    }

    public Optional<ArticleContent> extractContent(String articleUrl) {
        return extractContent(articleUrl, null);
    }

    public Optional<ArticleContent> extractContent(String articleUrl, String cookieHeader) {
        try {
            var connection = Jsoup.connect(articleUrl)
                .userAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                           "AppleWebKit/537.36 (KHTML, like Gecko) " +
                           "Chrome/120.0.0.0 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .referrer("https://mp.weixin.qq.com/")
                .timeout(10_000);

            if (cookieHeader != null && !cookieHeader.isBlank()) {
                connection.header("Cookie", cookieHeader);
            }

            Document doc = connection.get();

            Element contentEl = doc.selectFirst("#js_content");
            if (contentEl == null) {
                log.warn("Blocked or invalid page at: {}", articleUrl);
                return Optional.empty();
            }

            // ── Image processing ──────────────────────────────────────────────
            // Shared with the bookmarklet path via processImagesInPlace().
            processImagesInPlace(contentEl);

            // ── Content extraction: HTML → Markdown ───────────────────────────
            // Converts WeChat HTML structure to proper Markdown so Obsidian renders
            // headings, tables, and bold text with visual hierarchy.
            String content = htmlToMarkdown(contentEl);

            if (content.isBlank()) {
                log.warn("Empty content at: {}", articleUrl);
                return Optional.empty();
            }

            String title       = text(doc, "#activity-name");
            String author      = extractWechatAuthor(doc);
            String publishTime = text(doc, "#publish_time");

            log.info("Parsed: '{}' by {}, {} chars", title, author, content.length());
            return Optional.of(new ArticleContent(title, author, content, publishTime, articleUrl));

        } catch (IOException e) {
            log.error("Network error at {}: {}", articleUrl, e.getMessage());
            return Optional.empty();
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // UI noise removal + paragraph recovery helpers
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * 删除已知的 UI 噪音元素（"赞"、"回复"、"加载更多" 等按钮文字）。
     * 在调用 htmlToMarkdown 之前执行，防止噪音混入正文。
     */
    private void removeNoiseElements(Element root) {
        new ArrayList<>(root.getAllElements()).forEach(el -> {
            String t = el.text().trim();
            // 只删短文字、且整个元素的内容就是噪音（不误删含噪音子节点的大容器）
            if (!t.isBlank() && t.length() <= 10 && UI_NOISE.contains(t)
                    && !el.tagName().equalsIgnoreCase("body")) {
                el.remove();
            }
        });
        // 同样清除"纯噪音"文本节点（作为直接子节点时无法用 select 找到）
        root.traverse(new org.jsoup.select.NodeVisitor() {
            @Override public void head(org.jsoup.nodes.Node node, int depth) {
                if (node instanceof TextNode tn) {
                    String t = tn.text().trim();
                    if (!t.isBlank() && t.length() <= 10 && UI_NOISE.contains(t)) {
                        tn.remove();
                    }
                }
            }
            @Override public void tail(org.jsoup.nodes.Node node, int depth) {}
        });
    }

    /**
     * 把文本追加到 StringBuilder，自动恢复段落结构。
     * 优先按 &lt;br&gt; 衍生的 \n 分段；
     * 其次对长中文文本按句末标点+空格推断段落边界。
     */
    private void appendParagraphs(StringBuilder md, String text) {
        if (text == null || text.isBlank()) return;
        if (text.contains("\n")) {
            // <br> 产生的换行 → 每行作为独立段落
            for (String line : text.split("\\n+")) {
                line = line.trim();
                if (!line.isBlank()) md.append(line).append("\n\n");
            }
        } else if (text.length() > 60) {
            // 中文段落恢复：句末标点 + 空格 + 下一段首字 → 插入空行
            // 例："帮助。 哪怕" → "帮助。\n\n哪怕"
            String[] parts = text.split(
                "(?<=[。？！…])\\s+(?=[\\u4e00-\\u9fa5A-Z「『（【《〈\"'])");
            for (String part : parts) {
                part = part.trim();
                if (!part.isBlank()) md.append(part).append("\n\n");
            }
        } else {
            md.append(text).append("\n\n");
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // HTML → Markdown converter
    // Handles: headings (H1-H6 + style-detected), paragraphs, bold/italic,
    // links, HTML tables, WeChat CSS-flex tables, lists.
    // ═══════════════════════════════════════════════════════════════════════

    private String htmlToMarkdown(Element root) {
        StringBuilder md = new StringBuilder();
        convertChildren(root, md);
        return md.toString()
                 .replaceAll("(?m)^[ \t]+$", "")   // clear whitespace-only lines
                 .replaceAll("\n{3,}", "\n\n")       // max one blank line between paragraphs
                 .trim();
    }

    private void convertChildren(Element parent, StringBuilder md) {
        for (Element child : parent.children()) {
            convertElement(child, md);
        }
    }

    private void convertElement(Element el, StringBuilder md) {
        String tag = el.tagName().toLowerCase();

        // ── Standard HTML headings ──────────────────────────────────────────
        if (tag.matches("h[1-6]")) {
            String text = el.text().trim();
            if (!text.isBlank()) {
                md.append("#".repeat(tag.charAt(1) - '0')).append(" ").append(text).append("\n\n");
            }
            return;
        }

        // ── Line break ──────────────────────────────────────────────────────
        if ("br".equals(tag)) { md.append("\n"); return; }

        // ── Lists ───────────────────────────────────────────────────────────
        if ("ul".equals(tag)) {
            for (Element li : el.children()) {
                if ("li".equals(li.tagName())) {
                    md.append("- ").append(extractInline(li)).append("\n");
                }
            }
            md.append("\n");
            return;
        }
        if ("ol".equals(tag)) {
            int[] n = {1};
            for (Element li : el.children()) {
                if ("li".equals(li.tagName())) {
                    md.append(n[0]++).append(". ").append(extractInline(li)).append("\n");
                }
            }
            md.append("\n");
            return;
        }

        // ── HTML native table ───────────────────────────────────────────────
        if ("table".equals(tag)) {
            md.append(htmlTableToMarkdown(el));
            return;
        }

        // ── Paragraph / section / div ───────────────────────────────────────
        if ("p".equals(tag) || "section".equals(tag) || "div".equals(tag)) {

            // WeChat CSS-flex tables: nested sections that form rows/cells
            if (looksLikeFlexTable(el)) {
                md.append(flexTableToMarkdown(el));
                return;
            }

            // Container with block children → recurse
            if (hasBlockChildren(el)) {
                convertChildren(el, md);
                return;
            }

            // Leaf block: determine if heading or paragraph
            String text = el.text().trim();
            if (!text.isBlank()) {
                // 过滤 UI 噪音（如"赞"、"回复"等按钮文字独立成段的情况）
                if (UI_NOISE.contains(text)) return;
                int level = detectHeadingLevel(el);
                if (level > 0) {
                    md.append("#".repeat(level)).append(" ").append(text).append("\n\n");
                } else {
                    String inline = extractInline(el);
                    // appendParagraphs：恢复因 <br> 或中文句末标点丢失的段落分隔
                    appendParagraphs(md, inline.isBlank() ? text : inline);
                }
            }
            return;
        }

        // ── All other elements: recurse if has block children, else emit text ─
        if (hasBlockChildren(el)) {
            convertChildren(el, md);
        } else {
            String text = el.text().trim();
            if (!text.isBlank() && !UI_NOISE.contains(text)) {
                appendParagraphs(md, text);
            }
        }
    }

    // ── Heading detection ────────────────────────────────────────────────────
    // WeChat headings use inline CSS font-size and font-weight rather than H1-H6 tags.

    private static final Pattern FONT_SIZE_PATTERN = Pattern.compile("font-size:\\s*(\\d+)px");

    private int detectHeadingLevel(Element el) {
        String style = el.attr("style").toLowerCase();

        Matcher m = FONT_SIZE_PATTERN.matcher(style);
        int fontSize = m.find() ? Integer.parseInt(m.group(1)) : 0;

        // WeChat body text is typically 14-17px; only treat 18px+ as headings.
        // Do NOT use hasBold alone — WeChat wraps entire paragraphs in <strong>
        // for styling, making every paragraph appear "bold".
        if (fontSize >= 22) return 2;                          // 22px+ → ##
        if (fontSize >= 18) {
            boolean hasBold = style.contains("font-weight:bold")
                || style.contains("font-weight: bold")
                || el.selectFirst("strong") != null
                || el.selectFirst("b") != null;
            return hasBold ? 2 : 3;                            // 18-21px bold→##, plain→###
        }
        return 0;                                              // ≤17px → always paragraph
    }

    // ── Inline Markdown extraction ────────────────────────────────────────────
    // Converts <strong>, <em>, <a>, <br> etc. to Markdown equivalents.

    private String extractInline(Element el) {
        // Determine if bold is used as inline emphasis (mixed with plain text) or
        // as block-level styling (entire content is bold). Only apply ** in the former case.
        int plainLen = 0, boldLen = 0;
        for (Node node : el.childNodes()) {
            if (node instanceof TextNode tn) {
                plainLen += tn.text().replaceAll("\\s", "").length();
            } else if (node instanceof Element child) {
                String t = child.tagName().toLowerCase();
                if ("strong".equals(t) || "b".equals(t)) {
                    boldLen += child.text().replaceAll("\\s", "").length();
                } else if (!"br".equals(t)) {
                    plainLen += child.text().replaceAll("\\s", "").length();
                }
            }
        }
        boolean inlineEmphasis = plainLen > 0 && boldLen > 0;

        StringBuilder sb = new StringBuilder();
        for (Node node : el.childNodes()) {
            if (node instanceof TextNode tn) {
                sb.append(tn.text());
            } else if (node instanceof Element child) {
                String t = child.tagName().toLowerCase();
                String inner = extractInline(child);
                switch (t) {
                    case "strong", "b" -> {
                        if (!inner.isBlank()) {
                            // 只有"混排加粗"且粗体内容 ≥5 字符时才加 **
                            // 避免产生 **直接把**SOP 这类碎片加粗
                            boolean substantive = inner.trim()
                                .replaceAll("\\s", "").length() >= 5;
                            if (inlineEmphasis && substantive) {
                                sb.append("**").append(inner.trim()).append("**");
                            } else {
                                sb.append(inner);
                            }
                        }
                    }
                    case "em", "i" -> {
                        if (!inner.isBlank()) sb.append("*").append(inner.trim()).append("*");
                    }
                    case "a" -> {
                        String href = child.attr("href");
                        if (!inner.isBlank()) {
                            if (!href.isBlank() && href.startsWith("http")) {
                                sb.append("[").append(inner).append("](").append(href).append(")");
                            } else {
                                sb.append(inner);
                            }
                        }
                    }
                    case "br" -> sb.append("\n");
                    default   -> sb.append(inner);
                }
            }
        }
        return sb.toString().trim();
    }

    // ── Table conversion ─────────────────────────────────────────────────────

    /**
     * Detect if a section looks like a WeChat CSS-flex table container.
     * Pattern: 2+ direct children that each contain 2+ leaf sections (rows → cells).
     * Cell content must be short (table cells, not paragraphs).
     */
    private boolean looksLikeFlexTable(Element el) {
        Elements children = el.children();
        if (children.size() < 2) return false;

        int consistentRows = 0;
        Integer expectedCols = null;

        for (Element row : children) {
            String t = row.tagName().toLowerCase();
            if (!"section".equals(t) && !"div".equals(t)) return false;

            // Count non-empty cell candidates (short text = table cell)
            int cellCount = (int) row.children().stream()
                .filter(c -> {
                    String ct = c.tagName().toLowerCase();
                    return ("section".equals(ct) || "div".equals(ct))
                        && !c.text().trim().isBlank()
                        && c.text().trim().length() < 200;   // cells are short
                })
                .count();

            if (cellCount >= 2) {
                if (expectedCols == null) expectedCols = cellCount;
                if (cellCount == expectedCols) consistentRows++;
            }
        }

        return consistentRows >= 2 && expectedCols != null;
    }

    /** Convert a CSS-flex table (nested sections) to Markdown table syntax. */
    private String flexTableToMarkdown(Element container) {
        List<List<String>> rows = new ArrayList<>();
        for (Element row : container.children()) {
            List<String> cells = row.children().stream()
                .map(c -> c.text().trim())
                .filter(t -> !t.isBlank())
                .collect(Collectors.toList());
            if (!cells.isEmpty()) rows.add(cells);
        }
        return renderMarkdownTable(rows);
    }

    /** Convert a standard HTML <table> to Markdown table syntax. */
    private String htmlTableToMarkdown(Element table) {
        List<List<String>> rows = new ArrayList<>();
        for (Element row : table.select("tr")) {
            List<String> cells = row.select("th, td").stream()
                .map(c -> c.text().trim())
                .collect(Collectors.toList());
            if (!cells.isEmpty()) rows.add(cells);
        }
        return renderMarkdownTable(rows);
    }

    /** Render a list-of-rows as a Markdown table string. First row becomes the header. */
    private String renderMarkdownTable(List<List<String>> rows) {
        if (rows.isEmpty()) return "";
        int cols = rows.stream().mapToInt(List::size).max().orElse(0);
        if (cols == 0) return "";

        StringBuilder sb = new StringBuilder();
        List<String> header = rows.get(0);
        sb.append("|");
        for (int i = 0; i < cols; i++) {
            sb.append(" ").append(i < header.size() ? header.get(i) : "").append(" |");
        }
        sb.append("\n|");
        for (int i = 0; i < cols; i++) sb.append("---|");
        sb.append("\n");
        for (int r = 1; r < rows.size(); r++) {
            sb.append("|");
            List<String> row = rows.get(r);
            for (int i = 0; i < cols; i++) {
                sb.append(" ").append(i < row.size() ? row.get(i) : "").append(" |");
            }
            sb.append("\n");
        }
        sb.append("\n");
        return sb.toString();
    }

    // ── Utility ──────────────────────────────────────────────────────────────

    private boolean hasBlockChildren(Element el) {
        return el.children().stream()
            .anyMatch(c -> BLOCK_TAGS.contains(c.tagName().toLowerCase()));
    }

    private String text(Document doc, String selector) {
        Element el = doc.selectFirst(selector);
        return el != null ? el.text().trim() : "";
    }
}
