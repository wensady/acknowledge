package com.knowledge.collector.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;

@Service
public class FileWatcherService {

    private static final Logger log = LoggerFactory.getLogger(FileWatcherService.class);

    @Value("${obsidian.vault.path}")
    private String vaultPath;

    private final MarkdownWriter markdownWriter;
    private ExecutorService watcherExecutor;
    private WatchService watchService;
    private volatile boolean running = false;

    public FileWatcherService(MarkdownWriter markdownWriter) {
        this.markdownWriter = markdownWriter;
    }

    @PostConstruct
    public void start() {
        try {
            watchService = FileSystems.getDefault().newWatchService();
            Path root = Paths.get(vaultPath);
            Files.walk(root)
                .filter(Files::isDirectory)
                .forEach(dir -> {
                    try {
                        dir.register(watchService,
                                StandardWatchEventKinds.ENTRY_DELETE,
                                StandardWatchEventKinds.ENTRY_CREATE);
                    } catch (IOException e) {
                        log.warn("Cannot watch directory: {}", dir);
                    }
                });

            running = true;
            watcherExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "vault-watcher");
                t.setDaemon(true);
                return t;
            });
            watcherExecutor.submit(this::watchLoop);
            log.info("Vault watcher started: {}", vaultPath);
        } catch (IOException e) {
            log.warn("Failed to start vault watcher: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (watchService != null) {
            try {
                watchService.close();
            } catch (IOException e) {
                log.warn("Failed to close watch service: {}", e.getMessage());
            }
        }
        if (watcherExecutor != null) {
            watcherExecutor.shutdownNow();
            try {
                watcherExecutor.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("Vault watcher stopped");
    }

    private void watchLoop() {
        while (running) {
            try {
                WatchKey key = watchService.take();
                boolean hasChanges = false;

                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();
                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> pathEvent = (WatchEvent<Path>) event;
                    Path fileName = pathEvent.context();

                    if (kind == StandardWatchEventKinds.OVERFLOW) continue;
                    if (!fileName.toString().endsWith(".md")) continue;
                    if (fileName.toString().startsWith("_")) continue;

                    log.info("Vault file change: {} - {}", kind.name(), fileName);
                    hasChanges = true;
                }

                key.reset();

                if (hasChanges) {
                    try {
                        Thread.sleep(1000);
                        markdownWriter.syncAllTrackers();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException e) {
                break;
            }
        }
    }
}
