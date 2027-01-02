# SH-33 · 两台 Mac 分别接入

在 Cloudflare Access 中为 /fleet-sync/pro 和 /fleet-sync/air 各建一个仅限对应服务身份的应用。两者使用不同凭据和受众，与本人登录、旧采集通道完全分开。私有宿主根据受众与服务身份验证结果注入设备名。

## 设备配置

每台 Mac 单独安装 Node 24 或更高版本。将本机的服务凭据 JSON（client_id、client_secret）和配置 JSON 分开存入本人专用目录。目录权限 0700，文件权限 0600，不使用软链接，不放入 Git 或两台机器的同步目录。凭据轮换后重启对应 Worker。

配置的 origin 使用规范小写 HTTPS 域名，不包含路径、端口、查询或用户信息。device 填 pro 或 air，credentialsFile 填本机凭据文件的绝对路径。capabilities 仅填实际可用的 develop 或 probe。禁止将密钥放在启动参数、简报或日志中。

```sh
node deploy/fleet/transport.mjs --config "$CONFIG" --base "$(git rev-parse HEAD)"
```

仅在 Worker 未运行时使用该命令发送一次空闲心跳。心跳存储服务端时间、能力、基线和忙闲标记。超过 60 秒未收到心跳时设备显示离线。服务端使用已验证的身份确定设备名称。HTTP 客户端禁止跳转，限制响应大小和时间，不自动重试启动请求。
