package com.knowledge.collector.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledge.collector.model.AiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class DeepSeekClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekClient.class);

    /** 离线模式开关：true = 不调用任何云端 AI API，用本地规则降级运行 */
    @Value("${ai.offline:false}")
    private boolean offlineMode;

    @Value("${deepseek.api.key:}")
    private String apiKey;

    @Value("${deepseek.api.url:}")
    private String apiUrl;

    @Value("${deepseek.model:qwen-plus}")
    private String model;

    @Value("${vision.model:qwen-vl-plus}")
    private String visionModel;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        .build();

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 供 ArticleService 判断当前是否处于离线模式 */
    public boolean isOffline() {
        return offlineMode;
    }

    /** Analyze with default (article) content type. */
    public Optional<AiResult> analyze(String content) {
        return analyze(content, "article");
    }

    /**
     * Analyze content with a prompt tuned for the given content type.
     * In offline mode, returns a rule-based fallback AiResult without calling the API.
     *
     * @param contentType One of: "article" | "forum_post" | "review" | "qa"
     */
    public Optional<AiResult> analyze(String content, String contentType) {
        if (offlineMode) {
            AiResult fallback = createOfflineAiResult(content, contentType);
            log.info("Offline mode: analyze() returning rule-based result, category={}", fallback.getCategory());
            return Optional.of(fallback);
        }
        int limit = 8000;
        if (content.length() > limit) {
            log.warn("Content truncated: {} → {} chars (AI sees {}%)",
                content.length(), limit, Math.round(limit * 100.0 / content.length()));
        }
        String truncated = content.length() > limit ? content.substring(0, limit) + "..." : content;

        // ── Per-type field instructions ───────────────────────────────────
        String summaryHint = switch (contentType) {
            case "forum_post" ->
                "150字以内，概括帖子的讨论主题和核心观点，重点在主帖内容，可提及有价值的评论";
            case "review" ->
                "150字以内，概括评价对象、评价者的核心立场和主要论据";
            case "douban_review" ->
                "150字以内。第一步：判断内容类型（书评/影评/剧评/游记/随笔/日记等）。" +
                "第二步：概括评价或描述的对象（书名/影片名等，若有），" +
                "以及作者的核心态度和主要观点";
            case "qa" ->
                "150字以内，概括问题背景和最有价值答案的核心观点";
            case "github_repo" ->
                "100字以内，描述该开源项目的用途、核心功能和适用场景；" +
                "若 README 主要是英文，仍用中文摘要";
            case "github_issue" ->
                "100字以内，概括该 Issue/PR 的背景、问题焦点和当前状态（已解决/开放中）；" +
                "若内容主要是英文，仍用中文摘要";
            default ->
                "150字以内摘要，用简洁流畅的中文，突出核心价值";
        };
        String insightHint = switch (contentType) {
            case "forum_post"     -> "从帖子中提炼一句最有洞察价值的观点或结论，不超过50字";
            case "review"         -> "评价者最核心的判断，一句话，不超过50字";
            case "douban_review"  ->
                "作者最核心的判断或情感表达，一句话，不超过50字；" +
                "若内容为随笔/日记，提炼最有共鸣价值的一句话";
            case "qa"             -> "最有价值的答案观点，一句话，不超过50字";
            case "github_repo"    ->
                "该项目最值得收藏的理由：解决了什么核心问题、有什么独特之处，不超过50字";
            case "github_issue"   ->
                "该 Issue 最有参考价值的发现、解决思路或技术教训，一句话，不超过50字";
            default               -> "一句话点出最有价值的核心结论，不超过50字";
        };

        String prompt = """
            请对以下内容进行分析，只返回JSON，不要有其他文字：
            {
              "summary": "%s",
              "keywords": ["关键词1", "关键词2", "关键词3"],
              "tags": ["标签1", "标签2", "标签3"],
              "key_insight": "%s",
              "category": "从以下6个中选一个最合适的：AI与技术/产品与商业/认知与思维/设计与创意/生活与社会/资讯速递",
              "content_quality": 数字1-5（1=广告/无价值/纯导航页，2=内容稀少，3=普通，4=有价值，5=高质量深度内容），
              "category_correct": true或false（分类完成后做一次自我检查，确认是否准确），
              "suggested_category": "若category_correct为false则从上面6个中填正确分类，否则填空字符串",
              "issue": "若有明显问题（广告/正文未提取/无实质内容）请简述，否则填空字符串"
            }

            标签规则（重要）：
            第一步：从以下标准词库中选1-2个最匹配的宽泛标签（这些标签会用于笔记关联，必须严格使用原词）：
            AI工具、AI模型、产品设计、技术教程、商业策略、内容创作、认知成长、职场方法、设计美学、跨境电商、创业思维、工具效率
            第二步：再加1-2个描述具体内容的自定义标签
            共3-4个标签，宽泛标签放前面

            内容：%s
            """.formatted(summaryHint, insightHint, truncated);

        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "temperature", 0.3
            ));

            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofSeconds(60))
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.error("AI error [model={}] {}: {}", model, response.statusCode(), response.body());
                return Optional.empty();
            }

            JsonNode root = objectMapper.readTree(response.body());
            String aiContent = root.path("choices").get(0)
                .path("message").path("content").asText();

            aiContent = aiContent.replaceAll("(?s)```json\\s*", "").replaceAll("(?s)```\\s*", "").trim();

            JsonNode result = objectMapper.readTree(aiContent);

            AiResult aiResult = new AiResult();
            aiResult.setSummary(result.path("summary").asText());
            aiResult.setKeyInsight(result.path("key_insight").asText());
            aiResult.setKeywords(objectMapper.convertValue(
                result.path("keywords"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class)));
            aiResult.setTags(objectMapper.convertValue(
                result.path("tags"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class)));
            aiResult.setCategory(result.path("category").asText("资讯速递"));

            // 质量评估嵌入：直接从 analyze 结果读取，省去单独的 reflect() API 调用
            int quality = result.path("content_quality").asInt(0);
            if (quality > 0) aiResult.setReflectionScore(quality);
            String issue = result.path("issue").asText("").trim();
            if (!issue.isBlank()) aiResult.setReflectionIssue(issue);
            boolean catCorrect = result.path("category_correct").asBoolean(true);
            if (!catCorrect) {
                String suggested = result.path("suggested_category").asText("").trim();
                if (!suggested.isBlank()) {
                    log.info("AI self-corrected category: {} → {}", aiResult.getCategory(), suggested);
                    aiResult.setCategory(suggested);
                }
            }

            log.info("AI OK [model={}]: category={}, quality={}/5, {} chars summary",
                model, aiResult.getCategory(), quality, aiResult.getSummary().length());
            return Optional.of(aiResult);

        } catch (Exception e) {
            log.error("AI failed [model={}]: {}", model, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 内容结构化：为平文本添加 Markdown 标题层级（豆瓣等无结构内容专用）。
     * 离线模式下直接返回原始内容，不调用 AI。
     * 失败或结果异常时返回原始内容（non-fatal）。
     */
    public String restructureMarkdown(String content) {
        if (offlineMode) {
            log.debug("Offline mode: skip AI restructure, returning original content");
            return content;
        }
        if (content == null || content.length() < 200) return content;
        // 已有明显标题结构则跳过，避免重复处理
        long existingHeadings = content.lines()
            .filter(l -> l.startsWith("## ") || l.startsWith("### ")).count();
        if (existingHeadings >= 2) {
            log.debug("Content already has {} headings, skip restructure", existingHeadings);
            return content;
        }

        // 截断：只对前 4000 字做结构化，后续内容原样保留
        boolean truncated = content.length() > 4000;
        String toStructure = truncated ? content.substring(0, 4000) : content;
        String remainder   = truncated ? content.substring(4000) : "";

        String prompt = """
            以下是从网页提取的文本内容。请在适当位置添加 Markdown 二级标题（## ），
            使内容更有层次感，便于在笔记软件中阅读。

            严格要求：
            1. 不要改变任何原文字词、标点、换行，只能在段落之前插入以 ## 开头的标题行
            2. 必须保留所有段落之间的空白行（两个换行），不要合并任何段落
            3. 标题简洁（4-10个字），描述该段落的核心主题
            4. 内容明显分段时每段加一个标题，合适的标题数量为 2-5 个
            5. 内容过短或无明显分段则不必加标题，原样返回
            6. 只返回处理后的文本，不要有任何解释、JSON包装或额外输出

            原始内容：
            %s
            """.formatted(toStructure);

        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "temperature", 0.1
            ));

            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofSeconds(30))
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Restructure API error {}", response.statusCode());
                return content;
            }

            JsonNode root = objectMapper.readTree(response.body());
            String result = root.path("choices").get(0)
                .path("message").path("content").asText().trim();

            // 合理性校验1：结果长度不应比原文短20%以上（说明AI删了内容）
            if (result.length() < toStructure.length() * 0.8) {
                log.warn("Restructure result too short ({} vs {}), using original",
                    result.length(), toStructure.length());
                return content;
            }

            // 合理性校验2：非空行数不应减少超过15%（说明AI合并了段落/行）
            long origLines   = toStructure.lines().filter(l -> !l.isBlank()).count();
            long resultLines = result.lines().filter(l -> !l.isBlank()).count();
            if (resultLines < origLines * 0.85) {
                log.warn("Restructure merged lines ({} → {}), using original to preserve paragraph breaks",
                    origLines, resultLines);
                return content;
            }

            long addedHeadings = result.lines()
                .filter(l -> l.startsWith("## ") || l.startsWith("### ")).count();
            log.info("Content restructured: +{} headings, {} → {} lines", addedHeadings, origLines, resultLines);
            return result + (truncated ? "\n\n" + remainder : "");

        } catch (Exception e) {
            log.warn("Content restructure failed (non-critical): {}", e.getMessage());
            return content;
        }
    }

    public record ReflectionResult(
        int    contentQuality,
        int    summaryAccuracy,
        boolean categoryCorrect,
        String suggestedCategory,
        String issue
    ) {}

    /**
     * 让 AI 对自己刚才的分析做一次自评。
     * 离线模式下直接返回 empty，不调用 API。
     * 反思失败时返回 empty（不阻断主流程）。
     */
    public Optional<ReflectionResult> reflect(String contentPreview, AiResult result) {
        if (offlineMode) {
            log.debug("Offline mode: skip AI reflection");
            return Optional.empty();
        }
        String prompt = """
            你刚才分析了一段内容，现在请评估这次分析的质量。只返回JSON，不要有其他文字。

            原文前500字：
            %s

            你生成的分析：
            摘要：%s
            核心结论：%s
            分类：%s

            请评估并返回：
            {
              "content_quality": 数字1-5（1=无价值/广告/纯导航页，2=内容稀少，3=普通，4=较好，5=高质量深度内容），
              "summary_accuracy": 数字1-5（摘要是否准确反映原文核心），
              "category_correct": true或false,
              "suggested_category": "若category_correct为false，从以下选一个：AI与技术/商业与产品/认知与思维/设计与创意/生活与社会/资讯速递，否则填空字符串",
              "issue": "若有明显问题请简述（如：内容为广告/正文未完整提取/分类明显偏差），否则填空字符串"
            }
            """.formatted(
                contentPreview.length() > 500 ? contentPreview.substring(0, 500) : contentPreview,
                result.getSummary(),
                result.getKeyInsight(),
                result.getCategory()
            );

        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt)),
                "temperature", 0.1   // 低温：评估任务需要一致性，不需要创意
            ));

            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofSeconds(30))
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Reflection API error {}: {}", response.statusCode(), response.body());
                return Optional.empty();
            }

            JsonNode root = objectMapper.readTree(response.body());
            String raw = root.path("choices").get(0).path("message").path("content").asText();
            raw = raw.replaceAll("(?s)```json\\s*", "").replaceAll("(?s)```\\s*", "").trim();

            JsonNode r = objectMapper.readTree(raw);
            ReflectionResult refl = new ReflectionResult(
                r.path("content_quality").asInt(3),
                r.path("summary_accuracy").asInt(3),
                r.path("category_correct").asBoolean(true),
                r.path("suggested_category").asText(""),
                r.path("issue").asText("")
            );
            log.info("Reflection: quality={}/5, summary={}/5, category_ok={}, issue={}",
                refl.contentQuality(), refl.summaryAccuracy(),
                refl.categoryCorrect(), refl.issue().isBlank() ? "none" : refl.issue());
            return Optional.of(refl);

        } catch (Exception e) {
            log.warn("Reflection failed (non-critical): {}", e.getMessage());
            return Optional.empty();   // 反思失败不阻断主流程
        }
    }

    /**
     * 调用视觉模型描述图片，失败时返回 fallback。
     * 离线模式下直接返回 fallback，不调用 API。
     */
    public String describeImage(String imageUrl, String fallback) {
        if (offlineMode) {
            log.debug("Offline mode: skip image description, returning fallback");
            return fallback;
        }
        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                "model", visionModel,
                "messages", List.of(Map.of(
                    "role", "user",
                    "content", List.of(
                        Map.of("type", "image_url", "image_url", Map.of("url", imageUrl)),
                        Map.of("type", "text", "text",
                            "请简洁描述图片内容，30字以内。若是纯装饰图或背景图请只回答'装饰图'。")
                    )
                ))
            ));

            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .timeout(Duration.ofSeconds(8))  // kept short; caller uses parallel + 15s global cap
                .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                JsonNode root = objectMapper.readTree(response.body());
                String desc = root.path("choices").get(0).path("message").path("content").asText().trim();
                log.debug("Image described [{}]: {}", visionModel, desc);
                return "【图片：" + desc + "】";
            }
            log.warn("Vision API {} for image: {}", response.statusCode(), imageUrl);
        } catch (Exception e) {
            log.warn("Image description failed: {}", e.getMessage());
        }
        return fallback;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 离线降级：规则分类器（无需 API，本地直接运行）
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * 创建离线模式下的降级 AiResult：使用规则分类器猜分类，其余字段用占位符。
     */
    private AiResult createOfflineAiResult(String content, String contentType) {
        AiResult result = new AiResult();
        result.setCategory(guessCategory(content, contentType));
        result.setTags(generateTags(contentType));
        result.setKeywords(new ArrayList<>());
        result.setSummary("（离线模式：未生成摘要）");
        result.setKeyInsight("（离线模式：未生成核心结论）");
        result.setReflectionScore(0);
        result.setReflectionIssue("");
        return result;
    }

    /**
     * 规则分类器：根据内容类型和文本关键词猜测分类。
     * 优先级：contentType 专用规则 > 内容关键词匹配 > 默认分类。
     */
    private String guessCategory(String content, String contentType) {
        String lower = content.toLowerCase();
        return switch (contentType) {
            case "github_repo", "github_issue" -> "AI与技术";
            case "douban_review" -> {
                if (lower.contains("书") || lower.contains("小说") || lower.contains("读"))
                    yield "认知与思维";
                if (lower.contains("电影") || lower.contains("剧") || lower.contains("影视"))
                    yield "设计与创意";
                if (lower.contains("旅行") || lower.contains("游"))
                    yield "生活与社会";
                yield "认知与思维";
            }
            case "qa" -> {
                if (lower.contains("技术") || lower.contains("代码") || lower.contains("编程"))
                    yield "AI与技术";
                if (lower.contains("产品") || lower.contains("运营") || lower.contains("商业"))
                    yield "产品与商业";
                yield "认知与思维";
            }
            case "forum_post" -> {
                if (lower.contains("技术") || lower.contains("代码"))
                    yield "AI与技术";
                if (lower.contains("产品") || lower.contains("创业"))
                    yield "产品与商业";
                yield "生活与社会";
            }
            default -> {
                if (lower.contains("ai") || lower.contains("模型") || lower.contains("代码") ||
                    lower.contains("技术") || lower.contains("开发") || lower.contains("编程"))
                    yield "AI与技术";
                if (lower.contains("产品") || lower.contains("商业") || lower.contains("营销") ||
                    lower.contains("创业") || lower.contains("电商"))
                    yield "产品与商业";
                if (lower.contains("设计") || lower.contains("创意") || lower.contains("美学") ||
                    lower.contains("艺术"))
                    yield "设计与创意";
                if (lower.contains("认知") || lower.contains("思维") || lower.contains("学习") ||
                    lower.contains("成长") || lower.contains("心理"))
                    yield "认知与思维";
                if (lower.contains("生活") || lower.contains("社会") || lower.contains("旅行") ||
                    lower.contains("美食") || lower.contains("健康"))
                    yield "生活与社会";
                yield "资讯速递";
            }
        };
    }

    /** 根据内容类型生成默认标签（离线模式降级用）。 */
    private List<String> generateTags(String contentType) {
        List<String> tags = new ArrayList<>();
        switch (contentType) {
            case "github_repo" -> {
                tags.add("技术教程");
                tags.add("工具效率");
            }
            case "github_issue" -> tags.add("技术教程");
            case "douban_review" -> tags.add("认知成长");
            case "qa" -> tags.add("认知成长");
            case "forum_post" -> tags.add("内容创作");
            default -> tags.add("内容创作");
        }
        tags.add(contentType);
        return tags;
    }
}
