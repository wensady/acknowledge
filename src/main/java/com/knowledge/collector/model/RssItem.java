package com.knowledge.collector.model;

import java.util.Date;

public class RssItem {

    private final String title;
    private final String link;
    private final Date publishedDate;

    public RssItem(String title, String link, Date publishedDate) {
        this.title = title;
        this.link = link;
        this.publishedDate = publishedDate;
    }

    public String getTitle()         { return title; }
    public String getLink()          { return link; }
    public Date   getPublishedDate() { return publishedDate; }

    @Override
    public String toString() {
        return "RssItem{title='" + title + "', link='" + link + "'}";
    }
}
