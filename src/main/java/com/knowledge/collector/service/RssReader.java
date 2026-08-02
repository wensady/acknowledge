package com.knowledge.collector.service;

import com.knowledge.collector.model.RssItem;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.io.SyndFeedInput;
import com.rometools.rome.io.XmlReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class RssReader {

    private static final Logger log = LoggerFactory.getLogger(RssReader.class);

    @Value("${rsshub.servers}")
    private String rsshubServers;

    public List<RssItem> fetchArticles(String accountBiz) {
        List<String> servers = Arrays.asList(rsshubServers.split(","));

        for (String server : servers) {
            String rssUrl = server.trim() + "/wechat/mp/article/" + accountBiz;
            try {
                log.info("Fetching RSS: {}", rssUrl);
                java.net.URLConnection conn = new URL(rssUrl).openConnection();
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                SyndFeed feed = new SyndFeedInput().build(new XmlReader(conn));
                List<RssItem> items = feed.getEntries().stream()
                    .map(e -> new RssItem(e.getTitle(), e.getLink(), e.getPublishedDate()))
                    .collect(Collectors.toList());
                log.info("RSS OK: {} articles", items.size());
                return items;
            } catch (Exception e) {
                log.warn("RSS server {} failed: {}", server.trim(), e.getMessage());
            }
        }

        log.error("All RSS servers failed for biz: {}", accountBiz);
        return Collections.emptyList();
    }
}
