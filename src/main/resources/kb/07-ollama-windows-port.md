# Windows 上 Ollama 端口绑定失败排查

## 现象
`ollama --version` 报 `could not connect to a running Ollama instance`，`ollama list` 报 `timed out waiting for server to start`；CLI 版本可见但服务不可用。

## 根因
`server.log` 刷屏：`listen tcp 127.0.0.1:11434: bind: An attempt was made to access a socket in a way forbidden by its access permissions`。
端口 `11434` 落在 Windows TCP 排除范围 `11428–11527` 内（由 Hyper-V / WSL2 / Docker 动态预留），系统禁止绑定，server 每秒重启失败。

> 区分：若端口被进程占用，报错为 `Only one usage of each socket address...`；报 `forbidden by its access permissions`（WSAEACCES 10013）在 Windows 上几乎都指向排除端口范围，而非防火墙或权限不足。

## 排查命令
```
netsh interface ipv4 show excludedportrange protocol=tcp
netstat -ano | findstr 11434
```
端口无占用记录 + 落在保留段内，即可确诊。

## 处置
改用保留段外的端口，如 `18134`，并设置用户变量 `OLLAMA_HOST=127.0.0.1:18134`。
备选 `11435` 虽空闲但仍在 `11428–11527` 段内，会复现同一故障。保留段在每次开机、Docker/WSL2 启停后可能变化，部署前应主动校验。

## 次要问题
`app.log` 出现 `models path not accessible, using default path` 说明托盘进程未继承 `OLLAMA_MODELS`（进程环境是启动时快照）。必须完全退出托盘进程再重启，否则模型写回 C 盘。
