package com.knowledge.collector;

import com.knowledge.collector.service.ArticleService;
import com.knowledge.collector.service.ProcessedUrlTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;

/**
 * Clipboard auto-monitor for WeChat article URLs.
 *
 * Every 2 seconds, reads the clipboard. If it contains a WeChat article URL
 * that has not been imported yet, automatically kicks off the import pipeline
 * and shows a tray notification.
 *
 * Why WeChat only (not Douban)?
 *   WeChat article pages are publicly accessible — the server can fetch them directly.
 *   Douban requires browser login; clipboard monitoring can detect the URL but cannot
 *   fetch the content server-side.  Use the browser bookmarklet for Douban instead.
 *
 * Thread safety:
 *   lastSeen prevents the same clipboard content from triggering twice.
 *   The actual import runs on a virtual thread so the scheduler is never blocked
 *   (AI calls can take 30+ seconds).
 *   A volatile boolean 'importing' gate prevents concurrent imports of different URLs
 *   piling up if the user copies multiple links in quick succession.
 */
@Component
public class ClipboardMonitor {

    private static final Logger log = LoggerFactory.getLogger(ClipboardMonitor.class);

    private final ArticleService articleService;
    private final ProcessedUrlTracker urlTracker;
    private final TrayApp trayApp;

    private volatile String lastSeen   = "";
    private volatile boolean importing = false;

    public ClipboardMonitor(ArticleService articleService,
                            ProcessedUrlTracker urlTracker,
                            TrayApp trayApp) {
        this.articleService = articleService;
        this.urlTracker     = urlTracker;
        this.trayApp        = trayApp;
    }

    /**
     * fixedDelay (not fixedRate): next check starts 2 s AFTER the previous one ends.
     * This means if clipboard access throws, we don't hammer the system.
     */
    @Scheduled(fixedDelay = 2000)
    public void check() {
        if (importing) return; // previous import still in progress — skip

        String text = readClipboard();
        if (text == null || text.equals(lastSeen)) return;
        lastSeen = text;

        if (!isAutoImportUrl(text)) return;

        String normalizedUrl = ArticleService.normalizeUrl(text);
        if (urlTracker.isProcessed(normalizedUrl)) {
            log.debug("Clipboard URL already imported: {}", normalizedUrl);
            return;
        }

        log.info("Clipboard: detected WeChat URL → {}", normalizedUrl);
        importing = true;
        trayApp.showNotification("⏳ 检测到微信文章，导入中…",
            text.length() > 55 ? text.substring(0, 55) + "…" : text);

        // Run on a background thread so scheduler is never blocked
        final String urlToProcess = text;
        Thread t = new Thread(() -> {
            try {
                var result = articleService.processUrl(urlToProcess);
                if (result.isPresent()) {
                    trayApp.showNotification(
                        "✅ 导入成功",
                        "《" + result.get().title() + "》已写入 Obsidian");
                    log.info("Clipboard import OK: 《{}》", result.get().title());
                } else {
                    trayApp.showError("❌ 导入失败", "请查看控制台日志");
                    log.warn("Clipboard import failed for: {}", urlToProcess);
                }
            } finally {
                importing = false;
            }
        });
        t.setDaemon(true);
        t.setName("clipboard-import");
        t.start();
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    /**
     * Only auto-import URLs that are unambiguously WeChat articles.
     * Being conservative here avoids importing things the user didn't intend.
     */
    private boolean isAutoImportUrl(String url) {
        return url.startsWith("http")
            && (url.contains("mp.weixin.qq.com/s/")
             || url.contains("mp.weixin.qq.com/s?__biz"));
    }

    private String readClipboard() {
        try {
            Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (!cb.isDataFlavorAvailable(DataFlavor.stringFlavor)) return null;
            String raw = (String) cb.getData(DataFlavor.stringFlavor);
            return raw == null ? null : raw.trim();
        } catch (Exception e) {
            // Clipboard can throw when another process holds it — silently ignore
            log.trace("Clipboard read skipped: {}", e.getMessage());
            return null;
        }
    }
}
