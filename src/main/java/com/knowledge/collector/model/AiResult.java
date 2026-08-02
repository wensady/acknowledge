package com.knowledge.collector.model;

import java.util.List;

public class AiResult {

    private String summary;
    private List<String> keywords;
    private List<String> tags;
    private String keyInsight;
    private String category; // AI分类：AI与技术 / 商业与产品 / 认知与思维 / 设计与创意 / 生活与社会 / 资讯速递

    // ── 反思字段（Agent 自评，-1 = 未评估）────────────────────────────────
    /** 内容质量分 1-5：1=无价值/广告，3=普通，5=高质量深度内容 */
    private int    reflectionScore = -1;
    /** 反思发现的问题描述（空字符串表示无问题） */
    private String reflectionIssue = "";

    public String       getSummary()    { return summary; }
    public List<String> getKeywords()   { return keywords; }
    public List<String> getTags()       { return tags; }
    public String       getKeyInsight() { return keyInsight; }
    public String       getCategory()   { return category != null ? category : "资讯速递"; }
    public int          getReflectionScore() { return reflectionScore; }
    public String       getReflectionIssue() { return reflectionIssue; }

    public void setSummary(String summary)               { this.summary = summary; }
    public void setKeywords(List<String> keywords)       { this.keywords = keywords; }
    public void setTags(List<String> tags)               { this.tags = tags; }
    public void setKeyInsight(String keyInsight)         { this.keyInsight = keyInsight; }
    public void setCategory(String category)             { this.category = category; }
    public void setReflectionScore(int reflectionScore)  { this.reflectionScore = reflectionScore; }
    public void setReflectionIssue(String reflectionIssue) { this.reflectionIssue = reflectionIssue; }

    /** 内容质量是否过低（被反思判定为不值得导入）*/
    public boolean isTooLowQuality() { return reflectionScore == 1; }
}
