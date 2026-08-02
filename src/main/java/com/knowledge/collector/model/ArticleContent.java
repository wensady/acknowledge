package com.knowledge.collector.model;

public class ArticleContent {

    private final String title;
    private final String author;
    private final String content;
    private final String publishTime;
    private final String sourceUrl;
    private final String platform;

    public ArticleContent(String title, String author, String content,
                          String publishTime, String sourceUrl) {
        this(title, author, content, publishTime, sourceUrl, "微信公众号");
    }

    public ArticleContent(String title, String author, String content,
                          String publishTime, String sourceUrl, String platform) {
        this.title = title;
        this.author = author;
        this.content = content;
        this.publishTime = publishTime;
        this.sourceUrl = sourceUrl;
        this.platform = platform;
    }

    public String getTitle()       { return title; }
    public String getAuthor()      { return author; }
    public String getContent()     { return content; }
    public String getPublishTime() { return publishTime; }
    public String getSourceUrl()   { return sourceUrl; }
    public String getPlatform()    { return platform; }

    @Override
    public String toString() {
        return "ArticleContent{title='" + title + "', author='" + author +
               "', publishTime='" + publishTime + "', chars=" + content.length() + "}";
    }
}
