/**
 * 知识收集器 · Bookmarklet 核心逻辑
 *
 * 此文件是可读版本，供调试和修改使用。
 * 实际使用的是 index.html 中内嵌的压缩版，不依赖此文件加载。
 *
 * 支持平台：豆瓣小组帖子 / 微信公众号 / 知乎 / 通用网页
 */
(function () {
    'use strict';

    var url   = location.href;
    var title = document.title.trim();
    var html  = '';

    // ── 平台识别与内容提取 ────────────────────────────────────────────────

    if (url.indexOf('douban.com/group/topic') >= 0) {
        // 豆瓣小组帖子：提取主帖正文 + 当前页评论
        var topicEl = document.querySelector(
            '.topic-content, .topic-richtext, #topic-content, .rich-text'
        );
        var commentEls = document.querySelectorAll('.comment-item, .comment');

        if (!topicEl && commentEls.length === 0) {
            alert('未能识别豆瓣帖子内容，请确认页面完全加载后重试');
            return;
        }

        // Send outerHTML so original class names (.topic-content etc.) are preserved.
        // The backend selectors rely on these class names — do NOT rewrap in new divs.
        var parts = [];
        if (topicEl) {
            parts.push(topicEl.outerHTML);
        }
        if (commentEls.length > 0) {
            commentEls.forEach(function (c) { parts.push(c.outerHTML); });
        }
        html = parts.join('\n');

        // 清理标题：去掉"- 豆瓣"等后缀
        title = title.replace(/\s*[-|·—]\s*(豆瓣|Douban).*$/i, '').trim();

    } else if (url.indexOf('mp.weixin.qq.com') >= 0) {
        // 微信公众号
        var wxEl = document.getElementById('js_content');
        if (!wxEl) { alert('未找到微信文章正文，请确认页面已完全加载'); return; }
        html = wxEl.outerHTML;
        var wxTitle = document.getElementById('activity-name');
        if (wxTitle) title = wxTitle.textContent.trim();

    } else if (url.indexOf('zhihu.com') >= 0) {
        // 知乎文章或回答
        var zhEl = document.querySelector(
            '.RichText, .Post-RichTextContainer, article'
        );
        if (!zhEl) { alert('未能识别知乎内容，请确认页面已完全加载'); return; }
        html = zhEl.outerHTML;
        title = title.replace(/\s*[-|·—]\s*知乎.*$/i, '').trim();

    } else if (url.indexOf('douban.com') >= 0
               && (url.indexOf('/review/') >= 0
                   || url.indexOf('/note/') >= 0
                   || url.indexOf('/status/') >= 0)) {
        // 豆瓣书评/影评/日记/广播：精确提取正文，避免发送整个 body
        var dbEl = document.querySelector(
            '.review-content, .article-body, .note-content, ' +
            '.status-saying .content, .status-article'
        );
        // 找不到精确容器时回落到 body，服务端会用 extractDoubanReview() 再处理
        if (!dbEl) dbEl = document.body;
        html = dbEl.outerHTML;
        title = title.replace(/\s*[-|·—]\s*(豆瓣|Douban).*$/i, '').trim();

    } else {
        // 通用：尝试常见内容容器
        var genericSelectors = [
            'article', '[role="main"]', 'main',
            '.post-content', '.article-content', '.entry-content',
            '#content', '.content'
        ];
        var foundEl = null;
        for (var i = 0; i < genericSelectors.length; i++) {
            var el = document.querySelector(genericSelectors[i]);
            if (el && el.innerText && el.innerText.length > 300) {
                foundEl = el;
                break;
            }
        }
        if (!foundEl) {
            if (!confirm('未找到明确的文章区域，是否尝试导入整个页面？')) return;
            foundEl = document.body;
        }
        html = foundEl.outerHTML;
    }

    if (!html || html.trim().length < 100) {
        alert('提取到的内容过短，页面可能未完全加载');
        return;
    }

    // ── 状态浮层 ──────────────────────────────────────────────────────────

    var overlay = document.createElement('div');
    overlay.id  = '__kc_overlay__';
    overlay.style.cssText = [
        'position:fixed', 'top:20px', 'right:20px', 'z-index:2147483647',
        'background:#6366f1', 'color:#fff', 'padding:14px 22px',
        'border-radius:12px', 'font:500 14px -apple-system,PingFang SC,sans-serif',
        'box-shadow:0 4px 20px rgba(0,0,0,.28)', 'max-width:320px',
        'line-height:1.5', 'transition:background .3s'
    ].join(';');
    overlay.textContent = '⏳ 正在导入到 Obsidian…';
    document.body.appendChild(overlay);

    // ── 发送到本地收集器 ──────────────────────────────────────────────────

    fetch('http://localhost:8080/import-page', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json; charset=utf-8' },
        body: JSON.stringify({ url: url, title: title, html: html })
    })
    .then(function (r) { return r.json(); })
    .then(function (data) {
        if (data.ok) {
            overlay.style.background = '#16a34a';
            overlay.textContent = '✅ 已导入：《' + (data.title || title) + '》';
        } else {
            overlay.style.background = '#dc2626';
            overlay.textContent = '❌ ' + (data.message || '导入失败');
        }
        setTimeout(function () {
            if (overlay.parentNode) overlay.parentNode.removeChild(overlay);
        }, 5000);
    })
    .catch(function () {
        overlay.style.background = '#dc2626';
        overlay.textContent = '❌ 连接失败，请确认收集器程序正在运行（localhost:8080）';
        setTimeout(function () {
            if (overlay.parentNode) overlay.parentNode.removeChild(overlay);
        }, 5000);
    });
})();
