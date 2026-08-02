# 安全配置

公开仓库不提交 `.env`、API Key、本机路径、知识库内容和运行记录。所有敏感配置都通过环境变量或本地 `.env` 注入。

## 主要环境变量

```properties
OBSIDIAN_VAULT_PATH=./vault
PROCESSED_URLS_FILE=./data/processed_urls.txt
PENDING_URLS_FILE=./data/pending_urls.txt
AI_OFFLINE=false
AI_API_KEY=replace_with_your_api_key
AI_API_URL=https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions
AI_MODEL=qwen-plus
VISION_MODEL=qwen-vl-plus
GITHUB_TOKEN=
SERVER_PORT=8080
```

## 本地配置步骤

```powershell
copy .env.example .env
```

然后编辑 `.env`。`.env` 已被 `.gitignore` 忽略，不应提交。

## 密钥处理原则

- 如果某个 API Key 曾经进入公开仓库或传给他人，应立即作废并重新生成。
- GitHub token 不是必填项；公开仓库解析在未配置 token 时仍可使用，只是 API 频率限制较低。
- 建议默认先用 `AI_OFFLINE=true` 验证文件写入流程，再配置真实 AI Key。

## 公开版已做处理

- 移除了原始 `application.properties` 中的真实 API Key。
- 移除了原始本机绝对路径。
- 禁止提交 `data/`、`vault/`、日志、构建产物和 `.env`。
- 不复制个人知识库、ASR 模型、PDF/epub 和临时脚本。