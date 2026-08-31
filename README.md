# Deepseek转api

免费白嫖官方api

## 简介

DeepSeek 官方接口的一个中转/网关实现（AIDE 原生 Android 项目，Java 7 语法，无第三方依赖）。

## 功能

- 邮箱+密码登录获取 token
- 调用 DeepSeek 官方 `chat/completion` 接口（含 PoW 校验）
- SSE 流式输出转 OpenAI 兼容格式（`chatcmpl-*`）
- 免登录也可使用本地公共接口

## 构建

AIDE 直接打开本项目即可编译，或命令行使用 SDK 工具链。

## 说明

- 本项目仅供学习交流，token 由用户自行登录获取，不包含任何硬编码密钥。
