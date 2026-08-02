# 本地运行与排查

## 构建

```powershell
cd D:\acknowledge
.\mvnw.cmd -q -DskipTests package
```

## 启动

```powershell
cd D:\acknowledge
copy .env.example .env
.\mvnw.cmd spring-boot:run
```

访问：`http://localhost:8080`

## 无 AI Key 运行

编辑 `.env`：

```properties
AI_OFFLINE=true
```

离线模式不会调用 AI API，适合先验证 Web UI、抓取和 Markdown 写入流程。

## 常见问题

### AI 分析失败

检查：

- `AI_API_KEY` 是否填写。
- `AI_API_URL` 是否和模型服务兼容。
- 模型服务是否欠费或限流。
- 临时验证时可设置 `AI_OFFLINE=true`。

### 笔记没有写入

检查：

- `OBSIDIAN_VAULT_PATH` 是否存在或应用是否有写入权限。
- `data/` 目录是否可创建。
- 控制台日志中是否有文件路径错误。

### 微信、豆瓣、知乎抓不到正文

这类平台常见登录/反爬限制。优先使用 bookmarklet 方式，让浏览器把已打开页面的 HTML 发给本地服务。

### Bilibili 字幕为空

视频可能没有公开字幕。可配置 ASR，但公开版默认关闭，需要自己准备 Python、脚本和模型。

### GitHub 请求受限

可以在 `.env` 中配置 `GITHUB_TOKEN` 提高 API rate limit。