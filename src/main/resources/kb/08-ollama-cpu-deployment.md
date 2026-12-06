# 本机 Ollama 私有化部署要点

## 两层路径必须分别控制
| 层面 | 默认位置 | 控制方式 |
|---|---|---|
| 程序本体 | `%LOCALAPPDATA%\Programs\Ollama` | 安装包 `OllamaSetup.exe /DIR=`（Inno Setup，仅重装时生效） |
| 模型权重 | `%USERPROFILE%\.ollama\models` | 用户变量 `OLLAMA_MODELS` |

只设环境变量会让程序留在 C 盘；`OLLAMA_MODELS` 必须在服务启动前设置，已运行进程读不到新变量。

## 落盘判定
`ollama pull` 只是 CLI 客户端，把请求发给本机 server；真正写文件的是 server 进程。落盘位置由 server 的 `OLLAMA_MODELS` 决定，与 CLI 的当前工作目录无关。

## 性能实测（i7-1260P / 40 GB / 无独显）
- `qwen2.5:7b` Q4_K_M，权重 4.36 GiB，`size_vram=0`，纯 CPU。
- 冷启动 `load_duration` 115.5 s（外接 exFAT 移动盘顺序读 4.7 GB）；模型驻留后 0.02 s。
- `eval_rate` 3.00 tok/s，`prompt_eval` 约 20 tok/s。
- `keep_alive` 默认 5 分钟，闲置后需重新加载。

## 客户端三个必改项
1. 端口改 `18134`，不是默认 `11434`。
2. 显式 UTF-8：PowerShell 5.1 的 `Invoke-RestMethod` 默认按 ANSI 发送、ISO-8859-1 解码，会导致中文 prompt 与回答双双乱码。
3. `readTimeout ≥ 3 min`：80 token 实测约 27 s。

## 运维提醒
`ollama serve` 是前台阻塞进程，窗口关闭即退出；常驻需托盘 app 或注册为服务。外接移动盘拔盘会导致 `/api/tags` 500，长期应放内置 NTFS 盘。
