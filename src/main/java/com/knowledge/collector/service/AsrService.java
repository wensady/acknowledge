package com.knowledge.collector.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * B站无字幕视频的语音识别（ASR）服务。
 *
 * 当 {@link BilibiliParser} 在官方API里找不到字幕时调用本服务：
 * 通过 ProcessBuilder 执行外部 Python 脚本 extract.py，
 * 脚本内部完成「下载音频 → faster-whisper 分段转写 → 繁转简 → 输出txt」，
 * 本服务读取生成的纯文本文件作为字幕返回。
 *
 * 设计要点：
 *   - 全部路径/开关走 application.properties，未配置则 isEnabled()=false，主流程零影响
 *   - 转写耗时长（CPU上几分钟到几十分钟），用可配置超时保护，超时强杀进程
 *   - 进度由脚本写入 output/<bvid>_progress.json，网页 /asr-progress 读取展示
 */
@Component
public class AsrService {

    private static final Logger log = LoggerFactory.getLogger(AsrService.class);

    @Value("${asr.enabled:false}")
    private boolean enabled;

    @Value("${asr.python:python}")
    private String python;

    @Value("${asr.script:}")
    private String script;

    /** extract.py 所在目录，output 子目录即结果目录。留空则用脚本所在目录 */
    @Value("${asr.workdir:}")
    private String workdir;

    @Value("${asr.model:medium}")
    private String model;

    @Value("${asr.threads:4}")
    private int threads;

    @Value("${asr.chunk:300}")
    private int chunkSec;

    @Value("${asr.timeout.minutes:40}")
    private int timeoutMinutes;

    /** 只有开关打开且脚本路径已配置时才启用 */
    public boolean isEnabled() {
        return enabled && script != null && !script.isBlank();
    }

    /** 结果与进度所在目录：优先 workdir/output，否则脚本同级 output */
    private Path outputDir() {
        String base = (workdir != null && !workdir.isBlank())
            ? workdir
            : Paths.get(script).getParent().toString();
        return Paths.get(base, "output");
    }

    /** 供 Controller 进度页读取：output 目录 */
    public Path getOutputDir() {
        return outputDir();
    }

    /**
     * 对指定 B站视频做语音识别，返回识别出的纯文本字幕。
     *
     * @param bvid 视频 BV 号（决定输出文件名 output/<bvid>_纯文本.txt）
     * @param url  视频链接（传给脚本用于下载音频）
     * @return 识别文本；失败/超时/未启用时返回 empty（调用方据此回退到"无字幕"）
     */
    public Optional<String> transcribe(String bvid, String url) {
        if (!isEnabled()) return Optional.empty();

        // 用"带时间戳"版本作为字幕：每句一行 + [mm:ss]，在 Obsidian 里可读性好，
        // 也方便你按时间点回视频核对（纯文本版是一大段无换行，阅读体验差）
        Path resultFile = outputDir().resolve(bvid + "_带时间.txt");
        List<String> cmd = new ArrayList<>(List.of(
            python, script, url,
            "--model", model,
            "--threads", String.valueOf(threads),
            "--chunk", String.valueOf(chunkSec)
        ));

        log.info("ASR 开始转写 {}（模型 {}，超时 {} 分钟）…", bvid, model, timeoutMinutes);
        long t0 = System.currentTimeMillis();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workdir != null && !workdir.isBlank()) {
                pb.directory(new File(workdir));
            }
            pb.environment().put("PYTHONIOENCODING", "utf-8");  // 保证中文输出不乱码
            pb.redirectErrorStream(true);
            p = pb.start();

            // 单独线程排空脚本输出，把进度打到日志（同时防止输出缓冲区写满卡死进程）
            final Process proc = p;
            Thread drainer = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith("[进度]") || line.startsWith("[1/2]")
                                || line.startsWith("[2/2]") || line.contains("完成")) {
                            log.info("ASR[{}] {}", bvid, line);
                        }
                    }
                } catch (Exception ignored) {}
            }, "asr-drain-" + bvid);
            drainer.setDaemon(true);
            drainer.start();

            boolean finished = p.waitFor(timeoutMinutes, TimeUnit.MINUTES);
            if (!finished) {
                p.destroyForcibly();
                log.warn("ASR 超时（>{}分钟），已终止：{}", timeoutMinutes, bvid);
                return Optional.empty();
            }
            if (p.exitValue() != 0) {
                log.warn("ASR 脚本退出码 {}（转写失败）：{}", p.exitValue(), bvid);
                return Optional.empty();
            }

            if (Files.exists(resultFile)) {
                String text = Files.readString(resultFile, StandardCharsets.UTF_8).trim();
                if (!text.isBlank()) {
                    long sec = (System.currentTimeMillis() - t0) / 1000;
                    log.info("ASR 完成 {}：{} 字，用时 {} 秒", bvid, text.length(), sec);
                    return Optional.of(text);
                }
            }
            log.warn("ASR 结束但未找到结果文件或内容为空：{}", resultFile);
            return Optional.empty();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) p.destroyForcibly();
            log.warn("ASR 被中断：{}", bvid);
            return Optional.empty();
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            log.error("ASR 执行异常 {}：{}", bvid, e.getMessage());
            return Optional.empty();
        }
    }
}
