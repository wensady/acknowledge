package com.knowledge.collector.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

@Component
public class ProcessedUrlTracker {

    private static final Logger log = LoggerFactory.getLogger(ProcessedUrlTracker.class);

    @Value("${processed.urls.file}")
    private String processedUrlsFile;

    // URL → 输出文件路径（旧格式只有URL没有路径，存 null）
    // 并行批量时多线程访问，使用 ConcurrentHashMap 保证线程安全
    private final Map<String, Path> urlToFile = new java.util.concurrent.ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        Path path = Paths.get(processedUrlsFile);
        if (!Files.exists(path)) return;

        // 每次启动先备份一份，防止意外数据丢失
        // 备份文件：processed_urls.txt.bak，下次启动时覆盖（只保留最近一次）
        try {
            Files.copy(path, path.resolveSibling("processed_urls.txt.bak"),
                StandardCopyOption.REPLACE_EXISTING);
            log.info("Backup created: processed_urls.txt.bak");
        } catch (IOException e) {
            log.warn("Cannot create backup: {}", e.getMessage());
        }

        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isBlank() || line.startsWith("#")) continue;
                if (line.contains("|")) {
                    String[] parts = line.split("\\|", 2);
                    urlToFile.put(parts[0], Paths.get(parts[1]));
                } else {
                    urlToFile.put(line, null); // 旧格式，文件路径未知
                }
            }
            log.info("Loaded {} processed URLs", urlToFile.size());
        } catch (IOException e) {
            log.warn("Cannot read processed URLs file: {}", e.getMessage());
        }
    }

    /**
     * 三种状态：
     * DONE       - 已处理且 Obsidian 文件存在，真正完成
     * FILE_LOST  - 记录在册但文件不见了，需要重新处理
     * NEW        - 从未处理过
     */
    public enum Status { DONE, FILE_LOST, NEW }

    public Status check(String url) {
        if (!urlToFile.containsKey(url)) return Status.NEW;
        Path filePath = urlToFile.get(url);
        if (filePath == null || !Files.exists(filePath)) return Status.FILE_LOST;
        return Status.DONE;
    }

    /** 保留给 RSS 自动抓取用（只需要知道处理过没有）*/
    public boolean isProcessed(String url) {
        return check(url) == Status.DONE;
    }

    /**
     * 从记录中删除指定 URL，并重写持久化文件。
     * 用于 /reprocess 端点：让已失败但被记住的链接可以重新导入。
     */
    public synchronized void removeUrl(String url) {
        if (!urlToFile.containsKey(url)) return;
        urlToFile.remove(url);
        try {
            Path path = Paths.get(processedUrlsFile);
            String content = urlToFile.entrySet().stream()
                .map(e -> e.getKey() + (e.getValue() != null ? "|" + e.getValue().toAbsolutePath() : ""))
                .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
            Files.writeString(path, content.isEmpty() ? "" : content + System.lineSeparator(),
                StandardCharsets.UTF_8);
            log.info("Removed URL from tracker: {}", url);
        } catch (IOException e) {
            log.error("Cannot rewrite processed URLs file: {}", e.getMessage());
        }
    }

    /** 返回所有记录，供管理页面展示 */
    public Map<String, Path> getAllEntries() {
        return java.util.Collections.unmodifiableMap(urlToFile);
    }

    /**
     * 清除全部记录，同步覆写持久化文件为空。
     * 用于"全部重新导入"场景：清除后下次导入视为全新。
     * 注意：不会删除 Obsidian 文件，只是让 tracker 忘记处理过它们。
     */
    public synchronized void clearAll() {
        int count = urlToFile.size();
        urlToFile.clear();
        try {
            Files.writeString(Paths.get(processedUrlsFile), "", StandardCharsets.UTF_8);
            log.info("Cleared all {} processed URL records", count);
        } catch (IOException e) {
            log.error("Cannot clear processed URLs file: {}", e.getMessage());
        }
    }

    /** 返回所有已追踪的 URL（不含路径），供批量操作使用 */
    public java.util.Set<String> getAllUrls() {
        return java.util.Collections.unmodifiableSet(urlToFile.keySet());
    }

    /** 返回指定 URL 对应的 Obsidian 文件路径（可能为 null） */
    public Path getFilePath(String url) {
        return urlToFile.get(url);
    }

    /** 返回所有 URL 到文件路径的映射（用于清理和修复） */
    public synchronized Map<String, Path> getUrlToFileMap() {
        return new HashMap<>(urlToFile);
    }

    public synchronized void markProcessed(String url, Path outputFile) {
        urlToFile.put(url, outputFile);
        try {
            Path path = Paths.get(processedUrlsFile);
            Files.createDirectories(path.getParent());
            String line = url + "|" + outputFile.toAbsolutePath() + System.lineSeparator();
            Files.writeString(path, line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("Cannot write processed URL: {}", e.getMessage());
        }
    }

    public synchronized void updateFilePath(String url, Path newPath) {
        if (!urlToFile.containsKey(url)) {
            markProcessed(url, newPath);
            return;
        }
        urlToFile.put(url, newPath);
        try {
            Path path = Paths.get(processedUrlsFile);
            String content = urlToFile.entrySet().stream()
                .map(e -> e.getKey() + (e.getValue() != null ? "|" + e.getValue().toAbsolutePath() : ""))
                .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
            Files.writeString(path, content.isEmpty() ? "" : content + System.lineSeparator(),
                StandardCharsets.UTF_8);
            log.info("Updated file path for URL: {} -> {}", url, newPath);
        } catch (IOException e) {
            log.error("Cannot update file path: {}", e.getMessage());
        }
    }
}
