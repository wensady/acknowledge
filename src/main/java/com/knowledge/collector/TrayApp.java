package com.knowledge.collector;

import com.knowledge.collector.service.ArticleService;
import com.knowledge.collector.service.ProcessedUrlTracker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.swing.*;
import javax.swing.event.PopupMenuEvent;
import javax.swing.event.PopupMenuListener;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.net.URI;

/**
 * Windows system tray integration.
 *
 * Provides:
 *  1. A visible tray icon so the user always knows the program is running.
 *  2. Right-click menu: paste-and-import, open log, exit.
 *  3. showNotification() called by ClipboardMonitor to display toast-style alerts.
 *
 * The TrayIcon field is kept as a class member to prevent GC from collecting it,
 * which would silently remove the icon from the tray.
 */
@Component
public class TrayApp {

    private static final Logger log = LoggerFactory.getLogger(TrayApp.class);

    private final ArticleService articleService;
    private final ProcessedUrlTracker urlTracker;

    // Strong reference — must NOT be local variable (GC would remove the icon).
    private TrayIcon trayIcon;
    private boolean trayAvailable = false;

    public TrayApp(ArticleService articleService, ProcessedUrlTracker urlTracker) {
        this.articleService = articleService;
        this.urlTracker = urlTracker;
    }

    @PostConstruct
    public void init() {
        if (!SystemTray.isSupported()) {
            log.warn("SystemTray not supported on this platform — tray icon disabled");
            return;
        }

        try {
            SystemTray tray = SystemTray.getSystemTray();
            Image icon = buildIcon(Color.decode("#6366f1"));

            // ── Swing JPopupMenu（解决 AWT PopupMenu 在 Windows 上中文变方块的问题）──
            // AWT 原生菜单由 Windows GDI 渲染，setFont() 无效，只能用系统字体，中文无法保证显示。
            // Swing 菜单由 Java2D 渲染，显式设置 Microsoft YaHei 后中文完全正常。
            Font menuFont = new Font("Microsoft YaHei", Font.PLAIN, 13);

            JPopupMenu swingMenu = new JPopupMenu();

            JMenuItem manageItem = new JMenuItem("管理中心（查看 / 删除 / 重导）");
            manageItem.setFont(menuFont);
            manageItem.addActionListener(e -> openBrowser("http://localhost:8080/manage"));
            swingMenu.add(manageItem);

            swingMenu.addSeparator();

            JMenuItem importItem = new JMenuItem("粘贴链接导入（微信 / B站 / GitHub）");
            importItem.setFont(menuFont);
            importItem.addActionListener(e -> importFromClipboard());
            swingMenu.add(importItem);

            JMenuItem homeItem = new JMenuItem("打开主界面 / 安装书签");
            homeItem.setFont(menuFont);
            homeItem.addActionListener(e -> openBrowser("http://localhost:8080"));
            swingMenu.add(homeItem);

            swingMenu.addSeparator();

            JMenuItem exitItem = new JMenuItem("退出");
            exitItem.setFont(menuFont);
            exitItem.addActionListener(e -> {
                tray.remove(trayIcon);
                System.exit(0);
            });
            swingMenu.add(exitItem);

            // ── 透明幽灵窗口：Swing 菜单必须有父窗口才能保持在最顶层 ──────────
            JFrame ghost = new JFrame();
            ghost.setUndecorated(true);
            ghost.setAlwaysOnTop(true);
            ghost.setType(Window.Type.UTILITY); // 不在任务栏显示
            ghost.setSize(1, 1);
            ghost.setOpacity(0f);              // 完全透明，用户看不到

            // 菜单关闭时隐藏幽灵窗口
            swingMenu.addPopupMenuListener(new PopupMenuListener() {
                @Override public void popupMenuWillBecomeInvisible(PopupMenuEvent e) {
                    ghost.setVisible(false);
                }
                @Override public void popupMenuCanceled(PopupMenuEvent e) {
                    ghost.setVisible(false);
                }
                @Override public void popupMenuWillBecomeVisible(PopupMenuEvent e) {}
            });

            // ── TrayIcon 不带 AWT PopupMenu，改用鼠标监听触发 Swing 菜单 ──────
            trayIcon = new TrayIcon(icon, "知识收集器");
            trayIcon.setImageAutoSize(true);

            trayIcon.addMouseListener(new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e)  { handle(e); }
                @Override public void mouseReleased(MouseEvent e) { handle(e); }

                private void handle(MouseEvent e) {
                    if (e.getButton() == MouseEvent.BUTTON1 && e.getClickCount() == 2) {
                        // 双击：打开管理中心
                        openBrowser("http://localhost:8080/manage");
                    } else if (e.isPopupTrigger()) {
                        // 右键：用 SwingUtilities 确保在 EDT 线程执行
                        int sx = e.getXOnScreen();
                        int sy = e.getYOnScreen();
                        SwingUtilities.invokeLater(() -> {
                            ghost.setLocation(sx, sy);
                            ghost.setVisible(true);
                            ghost.toFront();
                            swingMenu.show(ghost, 0, 0);
                        });
                    }
                }
            });

            tray.add(trayIcon);
            trayAvailable = true;

            log.info("System tray icon initialised (Swing menu, Chinese-safe)");
            showNotification("知识收集器已启动", "右键托盘图标可导入 · 书签可在任意网页一键使用");

        } catch (AWTException e) {
            log.warn("Cannot add tray icon: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void destroy() {
        if (trayAvailable && trayIcon != null) {
            SystemTray.getSystemTray().remove(trayIcon);
        }
    }

    // ── Public API for ClipboardMonitor and other callers ─────────────────

    public void showNotification(String title, String text) {
        if (!trayAvailable || trayIcon == null) return;
        // TrayIcon.MessageType maps to Windows balloon / toast icons
        trayIcon.displayMessage(title, text, TrayIcon.MessageType.INFO);
    }

    public void showError(String title, String text) {
        if (!trayAvailable || trayIcon == null) return;
        trayIcon.displayMessage(title, text, TrayIcon.MessageType.ERROR);
    }

    // ── Internal helpers ──────────────────────────────────────────────────

    /**
     * Read URL from clipboard and import it.
     * Called by the right-click menu item and double-click on tray icon.
     */
    private void importFromClipboard() {
        try {
            Toolkit tk = Toolkit.getDefaultToolkit();
            java.awt.datatransfer.Clipboard cb = tk.getSystemClipboard();
            if (!cb.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.stringFlavor)) {
                showNotification("剪贴板为空", "请先复制一个文章链接");
                return;
            }
            String text = ((String) cb.getData(
                java.awt.datatransfer.DataFlavor.stringFlavor)).trim();

            if (!text.startsWith("http")) {
                showNotification("不是有效链接", "剪贴板内容不是 http 开头的链接");
                return;
            }

            String normalizedUrl = ArticleService.normalizeUrl(text);
            if (urlTracker.isProcessed(normalizedUrl)) {
                showNotification("已导入过", "这篇文章之前已经导入，跳过");
                return;
            }

            showNotification("⏳ 导入中...", text.length() > 60 ? text.substring(0, 60) + "…" : text);

            // Run in background thread so tray stays responsive
            Thread t = new Thread(() -> {
                var result = articleService.processUrl(text);
                if (result.isPresent()) {
                    showNotification("✅ 导入成功", "《" + result.get().title() + "》已写入 Obsidian");
                } else {
                    showError("❌ 导入失败", "请查看程序窗口中的日志了解原因");
                }
            });
            t.setDaemon(true);
            t.setName("tray-import");
            t.start();

        } catch (Exception e) {
            log.error("Tray import error: {}", e.getMessage());
            showError("导入出错", e.getMessage());
        }
    }

    private void openBrowser(String url) {
        try {
            Desktop.getDesktop().browse(new URI(url));
        } catch (Exception e) {
            log.warn("Cannot open browser: {}", e.getMessage());
        }
    }

    /**
     * Build a simple 16×16 coloured circle icon — no image file needed.
     */
    private Image buildIcon(Color color) {
        int size = 16;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(color);
        g.fillOval(1, 1, size - 2, size - 2);
        // White inner dot for style
        g.setColor(Color.WHITE);
        g.fillOval(5, 5, 6, 6);
        g.dispose();
        return img;
    }
}
