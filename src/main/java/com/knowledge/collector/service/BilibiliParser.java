package com.knowledge.collector.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledge.collector.model.ArticleContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

@Component
public class BilibiliParser {

    private static final Logger log = LoggerFactory.getLogger(BilibiliParser.class);
    private static final String VIDEO_API = "https://api.bilibili.com/x/web-interface/view?bvid=%s";
    private static final String PLAYER_API = "https://api.bilibili.com/x/player/v2?bvid=%s&cid=%s";

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private final ObjectMapper mapper = new ObjectMapper();

    /** 无字幕时的语音识别兜底服务（未配置则内部 isEnabled()=false，不影响原流程）*/
    private final AsrService asrService;

    public BilibiliParser(AsrService asrService) {
        this.asrService = asrService;
    }

    public boolean canHandle(String url) {
        return url.contains("bilibili.com"); // b23.tv short links need redirect resolution, not yet supported
    }

    public Optional<ArticleContent> parse(String url) {
        String bvid = extractBvid(url);
        if (bvid == null) {
            log.warn("Cannot extract BVid from: {}", url);
            return Optional.empty();
        }
        try {
            JsonNode data = fetchJson(String.format(VIDEO_API, bvid)).path("data");
            if (data.isMissingNode()) {
                log.warn("Bilibili API returned no data for: {}", bvid);
                return Optional.empty();
            }

            String title   = data.path("title").asText();
            String author  = data.path("owner").path("name").asText();
            String desc    = data.path("desc").asText().trim();
            long   ctime   = data.path("ctime").asLong();
            long   cid     = data.path("cid").asLong();
            String pubTime = Instant.ofEpochSecond(ctime)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

            String subtitleText = fetchSubtitle(bvid, cid);
            boolean isAsr = false;

            // 官方API无字幕（含未登录拿不到AI字幕、以及硬字幕视频）→ 语音识别兜底
            if (subtitleText.isBlank() && asrService.isEnabled()) {
                log.info("Bilibili no subtitle for {}, falling back to ASR (speech-to-text)...", bvid);
                String asrText = asrService.transcribe(bvid, url).orElse("");
                if (!asrText.isBlank()) {
                    subtitleText = asrText;
                    isAsr = true;
                }
            }

            String content = buildContent(title, desc, subtitleText, isAsr, url);

            log.info("Bilibili parsed: '{}' by {}, {} chars", title, author, content.length());
            return Optional.of(new ArticleContent(title, author, content, pubTime, url, "B站"));

        } catch (Exception e) {
            log.error("Bilibili parse failed for {}: {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    private String fetchSubtitle(String bvid, long cid) {
        try {
            JsonNode playerData = fetchJson(String.format(PLAYER_API, bvid, cid)).path("data");
            JsonNode subtitles  = playerData.path("subtitle").path("subtitles");
            if (!subtitles.isArray() || subtitles.isEmpty()) return "";

            // 优先取中文字幕
            JsonNode chosen = null;
            for (JsonNode s : subtitles) {
                String lan = s.path("lan").asText();
                if (lan.startsWith("zh") || lan.startsWith("ai-zh")) { chosen = s; break; }
            }
            if (chosen == null) chosen = subtitles.get(0);

            String subtitleUrl = chosen.path("subtitle_url").asText();
            if (!subtitleUrl.startsWith("http")) subtitleUrl = "https:" + subtitleUrl;

            JsonNode body = fetchJson(subtitleUrl).path("body");
            if (!body.isArray()) return "";

            String text = StreamSupport.stream(body.spliterator(), false)
                .map(s -> s.path("content").asText())
                .collect(Collectors.joining(" "));
            log.info("Subtitle fetched: {} chars", text.length());
            return text;

        } catch (Exception e) {
            log.warn("Subtitle fetch failed for {}: {}", bvid, e.getMessage());
            return "";
        }
    }

    private String buildContent(String title, String desc, String subtitle, boolean isAsr, String url) {
        StringBuilder sb = new StringBuilder();
        sb.append("【视频标题】").append(title).append("\n\n");
        if (!desc.isBlank()) sb.append("【视频简介】\n").append(desc).append("\n\n");
        if (!subtitle.isBlank()) {
            // 用不同标记区分来源：AI语音转写 vs B站官方字幕，供 MarkdownWriter 排版时识别
            if (isAsr) {
                sb.append("【字幕内容（AI语音转写）】\n").append(subtitle);
            } else {
                sb.append("【字幕内容】\n").append(subtitle);
            }
        } else {
            sb.append("【注意】该视频暂无字幕，以下仅基于标题和简介分析。");
        }
        return sb.toString();
    }

    private JsonNode fetchJson(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .header("Referer", "https://www.bilibili.com/")
            .timeout(Duration.ofSeconds(15))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(resp.body());
    }

    private String extractBvid(String url) {
        // b23.tv 是 B 站短链，需要先跟随重定向拿到真实 URL 再提取 BVid
        if (url.contains("b23.tv")) {
            url = resolveShortLink(url);
        }
        Matcher m = Pattern.compile("BV[a-zA-Z0-9]+").matcher(url);
        return m.find() ? m.group() : null;
    }

    /**
     * 跟随 HTTP 重定向一次，返回 Location header 中的真实 URL。
     * 使用不自动跟随重定向的独立 HttpClient 读取 Location header。
     */
    private String resolveShortLink(String shortUrl) {
        try {
            HttpClient noRedirect = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(shortUrl))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .header("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .timeout(Duration.ofSeconds(5))
                .build();
            HttpResponse<Void> resp =
                noRedirect.send(req, HttpResponse.BodyHandlers.discarding());
            String location = resp.headers().firstValue("Location").orElse("");
            if (!location.isBlank()) {
                log.info("Resolved short link {} → {}", shortUrl, location);
                return location;
            }
        } catch (Exception e) {
            log.warn("Cannot resolve short link {}: {}", shortUrl, e.getMessage());
        }
        return shortUrl; // 解析失败则返回原始 URL，extractBvid 继续尝试
    }
}
