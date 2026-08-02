package com.knowledge.collector.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledge.collector.model.ArticleContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import org.springframework.beans.factory.annotation.Value;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub 内容解析器。
 *
 * 与微信/豆瓣最大的不同：
 *   1. 使用 GitHub API + raw URL，无需登录、无需 Cookie
 *   2. README 本身已是 Markdown，完全跳过 restructureMarkdown() 步骤（节省 15s）
 *   3. 保留代码块边界，截断时不截进代码块中间
 *
 * 支持的 URL 类型：
 *   github.com/{user}/{repo}              → 仓库首页（README + 元数据）
 *   github.com/{user}/{repo}/issues/{n}   → Issue 详情
 *   github.com/{user}/{repo}/pull/{n}     → PR 详情（同 Issue 处理）
 *   github.com/{user}/{repo}/blob/...     → 视为仓库首页，拉 README
 *   github.com/{user}/{repo}/tree/...     → 视为仓库首页，拉 README
 */
@Component
public class GithubParser {

    private static final Logger log = LoggerFactory.getLogger(GithubParser.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    // ── 失败原因通道（2026-06-20 新增）──────────────────────────────────────
    // 解析失败时，把"为什么失败"记在当前线程上，供 ArticleService 读取后展示给用户。
    // 用 ThreadLocal 是因为每个 URL 在单独线程里串行处理，互不干扰。
    private static final ThreadLocal<String> LAST_ERROR = new ThreadLocal<>();

    /** 供 ArticleService 读取最近一次失败的人类可读原因；无则返回空串 */
    public String lastError() {
        String e = LAST_ERROR.get();
        return e == null ? "" : e;
    }

    /** 记录失败原因并返回空结果，让调用处一行搞定 */
    private Optional<ArticleContent> fail(String reason) {
        LAST_ERROR.set(reason);
        log.warn("GitHub parse failed: {}", reason);
        return Optional.empty();
    }

    /** 可选：GitHub 个人访问令牌，填入后 API 限制从 60次/小时 → 5000次/小时 */
    @Value("${github.token:}")
    private String githubToken;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    // 匹配 github.com/{user}/{repo}（忽略后续子路径）
    private static final Pattern REPO_PATTERN =
        Pattern.compile("github\\.com/([\\w.-]+)/([\\w.-]+?)(?:[/?#].*)?$");

    // 匹配 Issue 或 PR（比 REPO_PATTERN 更精确，必须先判断）
    private static final Pattern ISSUE_PATTERN =
        Pattern.compile("github\\.com/([\\w.-]+)/([\\w.-]+)/(?:issues|pull)/(\\d+)");

    // 匹配 Gist：gist.github.com/{user}/{id} 或 gist.github.com/{id}
    private static final Pattern GIST_PATTERN =
        Pattern.compile("gist\\.github\\.com/(?:[\\w.-]+/)?([0-9a-f]+)");

    public boolean canHandle(String url) {
        return url != null
            && (url.contains("github.com/") || url.contains("gist.github.com/"))
            && !url.contains("raw.githubusercontent.com");
    }

    public Optional<ArticleContent> parse(String url) {
        LAST_ERROR.remove();   // 每次解析前清空上一次的失败原因
        // Gist 优先（gist.github.com 域名与 REPO_PATTERN 不冲突，但要先判断）
        if (url.contains("gist.github.com")) {
            return parseGist(url);
        }

        // Issue / PR 优先判断（URL 也包含 user/repo，必须先于 REPO_PATTERN）
        Matcher issueMatcher = ISSUE_PATTERN.matcher(url);
        if (issueMatcher.find()) {
            return parseIssue(issueMatcher.group(1), issueMatcher.group(2),
                              issueMatcher.group(3), url);
        }

        // 仓库首页或子路径（blob/tree/...）
        Matcher repoMatcher = REPO_PATTERN.matcher(url);
        if (repoMatcher.find()) {
            String user = repoMatcher.group(1);
            String repo = repoMatcher.group(2).replaceAll("\\.git$", "");
            return parseRepo(user, repo, url);
        }

        return fail("无法识别的 GitHub 链接格式：" + url);
    }

    // ─── 仓库首页 ──────────────────────────────────────────────────────────

    private Optional<ArticleContent> parseRepo(String user, String repo, String url) {
        // 1. GitHub API：获取元数据（description / stars / language / topics / 创建时间）
        String description = "";
        String createdAt   = "";
        int    stars       = 0;
        String language    = "";
        String topics      = "";

        try {
            HttpResponse<String> apiResp = get("https://api.github.com/repos/" + user + "/" + repo);
            if (apiResp.statusCode() == 404) {
                return fail("GitHub 仓库不存在或为私有：" + user + "/" + repo
                    + "（私有仓库需在 application.properties 配置 github.token）");
            }
            if (apiResp.statusCode() == 403 || apiResp.statusCode() == 429) {
                return fail("GitHub API 调用次数超限（匿名仅 60 次/小时）。"
                    + "解决：在 application.properties 填入 github.token，额度提升到 5000 次/小时");
            }
            if (apiResp.statusCode() == 200) {
                JsonNode meta = mapper.readTree(apiResp.body());
                description = meta.path("description").asText("").trim();
                createdAt   = meta.path("created_at").asText("").replace("T", " ").replace("Z", "");
                stars       = meta.path("stargazers_count").asInt(0);
                language    = meta.path("language").asText("").trim();
                // topics 是数组，拼成 "tag1 tag2 tag3"
                JsonNode topicArr = meta.path("topics");
                if (topicArr.isArray() && !topicArr.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode t : topicArr) sb.append(t.asText()).append(" ");
                    topics = sb.toString().trim();
                }
            } else {
                log.warn("GitHub API {} for {}/{}", apiResp.statusCode(), user, repo);
            }
        } catch (Exception e) {
            return fail("连接 GitHub 失败（检查网络/代理）：" + e.getMessage());
        }

        // 2. README（优先 main → master → HEAD）
        String readme = fetchReadme(user, repo);
        if (readme.isBlank() && description.isBlank()) {
            return fail("该仓库没有 README，也没有简介，无可导入内容：" + user + "/" + repo);
        }

        // 3. 拼装笔记内容
        String title = repo.replace("-", " ").replace("_", " ")
                       + (description.isBlank() ? "" : " — " + description);

        StringBuilder content = new StringBuilder();

        if (!description.isBlank()) {
            content.append("## 项目简介\n\n").append(description).append("\n\n");
        }

        // 元数据行（⭐ / 语言 / 话题 / 创建时间）
        StringBuilder meta = new StringBuilder("> ⭐ ").append(stars);
        if (!language.isBlank())  meta.append("  ·  ").append(language);
        if (!topics.isBlank())    meta.append("  ·  `").append(topics.replace(" ", "` `")).append("`");
        if (createdAt.length() >= 10) meta.append("  ·  创建 ").append(createdAt, 0, 10);
        content.append(meta).append("\n\n");

        if (!readme.isBlank()) {
            // README 已是 Markdown，直接保留；过长则在代码块边界安全截断
            content.append("## README\n\n").append(truncateAtCodeBlock(readme, 6000));
        }

        return Optional.of(new ArticleContent(
            title, user, content.toString(),
            createdAt.length() >= 10 ? createdAt.substring(0, 10) : createdAt,
            url, "GitHub"
        ));
    }

    // ─── Gist（代码片段）──────────────────────────────────────────────────

    /**
     * 解析 GitHub Gist 页面。
     * 支持：gist.github.com/{user}/{id}  或  gist.github.com/{id}
     * Gist 内可以包含多个文件，全部提取并以代码块格式写入笔记。
     *
     * 注意：私有 Gist 需要在 application.properties 中配置 github.token 才能访问。
     */
    private Optional<ArticleContent> parseGist(String url) {
        Matcher m = GIST_PATTERN.matcher(url);
        if (!m.find()) {
            log.warn("Cannot extract Gist ID from: {}", url);
            return Optional.empty();
        }
        String gistId = m.group(1);

        try {
            HttpResponse<String> resp = get("https://api.github.com/gists/" + gistId);
            if (resp.statusCode() == 404) {
                return fail("Gist 不存在或为私有：" + gistId + "（私有需配置 github.token）");
            }
            if (resp.statusCode() == 403 || resp.statusCode() == 429) {
                return fail("GitHub API 调用次数超限（匿名仅 60 次/小时）。"
                    + "解决：在 application.properties 填入 github.token");
            }
            if (resp.statusCode() != 200) {
                return fail("GitHub Gist 接口返回 " + resp.statusCode() + "：" + url);
            }

            JsonNode gist = mapper.readTree(resp.body());
            String description = gist.path("description").asText("").trim();
            String author      = gist.path("owner").path("login").asText("");
            String created     = gist.path("created_at").asText("").replace("T", " ").replace("Z", "");
            JsonNode files = gist.path("files");

            String title = description.isBlank() ? "Gist " + gistId.substring(0, 8) : description;

            StringBuilder content = new StringBuilder();
            if (!description.isBlank()) {
                content.append("## 简介\n\n").append(description).append("\n\n");
            }
            content.append("> 作者：`").append(author).append("`");
            if (created.length() >= 10) content.append("  ·  创建：").append(created, 0, 10);
            content.append("  ·  文件数：").append(files.size()).append("\n\n");

            // 遍历所有文件，每个文件一个代码块
            files.fields().forEachRemaining(entry -> {
                String filename  = entry.getKey();
                JsonNode fileNode = entry.getValue();
                String lang      = fileNode.path("language").asText("").toLowerCase();
                String fileContent = fileNode.path("content").asText("").stripTrailing();
                boolean truncated  = fileNode.path("truncated").asBoolean(false);

                content.append("## ").append(filename).append("\n\n");
                if (!fileContent.isBlank()) {
                    content.append("```").append(lang.isBlank() ? "" : lang).append("\n")
                           .append(fileContent).append("\n```\n\n");
                    if (truncated) {
                        content.append("> ⚠️ 文件内容过长，已被 GitHub API 截断。"
                            + "完整内容请访问原始链接。\n\n");
                    }
                } else {
                    content.append("_（文件内容为空）_\n\n");
                }
            });

            log.info("Parsed Gist: '{}', {} file(s)", title, files.size());
            return Optional.of(new ArticleContent(
                title, author, content.toString(),
                created.length() >= 10 ? created.substring(0, 10) : created,
                url, "GitHub"
            ));

        } catch (Exception e) {
            log.warn("Gist parse failed {}: {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    // ─── Issue / PR ────────────────────────────────────────────────────────

    private Optional<ArticleContent> parseIssue(String user, String repo,
                                                  String number, String url) {
        try {
            String apiType  = url.contains("/pull/") ? "pulls" : "issues";
            String typeLabel = url.contains("/pull/") ? "PR" : "Issue";

            HttpResponse<String> resp = get(
                "https://api.github.com/repos/" + user + "/" + repo + "/" + apiType + "/" + number);
            if (resp.statusCode() != 200) {
                log.warn("GitHub Issue API {} → {}", resp.statusCode(), url);
                return Optional.empty();
            }

            JsonNode issue = mapper.readTree(resp.body());
            String title   = issue.path("title").asText("（无标题）");
            String body    = issue.path("body").asText("（无正文）");
            String author  = issue.path("user").path("login").asText("");
            String created = issue.path("created_at").asText("").replace("T", " ").replace("Z", "");
            String state   = issue.path("state").asText("open");
            String stateZh = "closed".equals(state) ? "已关闭" : "开放中";
            int comments   = issue.path("comments").asInt(0);

            String content = "## " + title + "\n\n"
                + "> 仓库：`" + user + "/" + repo + "` · "
                + typeLabel + " #" + number + " · **" + stateZh + "**"
                + (comments > 0 ? " · " + comments + " 条评论" : "") + "\n\n"
                + "## 描述\n\n"
                + (body.isBlank() ? "（无正文）" : body.trim());

            return Optional.of(new ArticleContent(
                typeLabel + " #" + number + "：" + title,
                author, content,
                created.length() >= 10 ? created.substring(0, 10) : created,
                url, "GitHub"
            ));
        } catch (Exception e) {
            log.warn("GitHub Issue parse failed {}: {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    // ─── 工具方法 ──────────────────────────────────────────────────────────

    /** 依次尝试 main / master / HEAD 分支，返回第一个找到的 README 内容 */
    private String fetchReadme(String user, String repo) {
        String[] branches = {"main", "master", "HEAD"};
        String[] names    = {"README.md", "Readme.md", "readme.md", "README.MD"};
        for (String branch : branches) {
            for (String name : names) {
                try {
                    HttpResponse<String> r = get(
                        "https://raw.githubusercontent.com/" + user + "/" + repo
                        + "/" + branch + "/" + name);
                    if (r.statusCode() == 200 && r.body().length() > 50) {
                        log.info("README fetched: {}/{} [{}]", user, repo, branch);
                        return r.body();
                    }
                } catch (Exception ignored) {}
            }
        }
        log.warn("README not found for {}/{}", user, repo);
        return "";
    }

    /**
     * 在 Markdown 代码块边界处安全截断。
     * 若截断位置恰好在 ``` 代码块内部（奇数个 ``` 前缀），
     * 退到上一个 ``` 之前，避免 Obsidian 渲染异常。
     */
    private String truncateAtCodeBlock(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        String candidate = text.substring(0, maxLen);
        long fenceCount = countOccurrences(candidate, "```");
        if (fenceCount % 2 != 0) {
            int lastFence = candidate.lastIndexOf("```");
            if (lastFence > maxLen / 3) {
                candidate = candidate.substring(0, lastFence).stripTrailing();
            }
        }
        return candidate + "\n\n_（README 超长，已截取前 " + maxLen + " 字符）_";
    }

    private long countOccurrences(String text, String sub) {
        long count = 0;
        int  idx   = 0;
        while ((idx = text.indexOf(sub, idx)) != -1) { count++; idx += sub.length(); }
        return count;
    }

    private HttpResponse<String> get(String url) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", "KnowledgeCollector/3.3 (personal-use)")
            .timeout(Duration.ofSeconds(15));
        // 若配置了 Token，附上授权头（限制从 60次/小时 → 5000次/小时）
        if (githubToken != null && !githubToken.isBlank()) {
            builder.header("Authorization", "Bearer " + githubToken);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
