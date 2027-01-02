# SH-32 · Cloudflare 云端 Hub

私有站点将调度状态放在同一个 D1 数据库。按顺序执行 `deploy/fleet/schema.sql` 中的增量建表语句，绑定 `env.DB`。首次发布前先核对现有表结构，脚本只创建缺少的表和索引。

## 请求入口

宿主使用 Cloudflare Access 校验签名、签发方、有效期、应用受众和具体身份。派单仅允许本人，设备账号没有管理权限。验证完成后，宿主调用 `fleetFetch(request, env, principal, handlers)`。

| 请求 | 身份与用途 |
| --- | --- |
| GET /api/fleet | 本人查看设备、最近 60 单、进度及用量。无简报、租约凭据、日志或回答原文 |
| POST /api/fleet | 本人同源提交 JSON，动作固定为 enqueue |
| POST /fleet-sync/pro 或 /fleet-sync/air | 设备携带各自的服务身份。只允许同名设备，不接收浏览器 Origin |

本人身份为 `{role:'owner'}`，设备为 `{role:'device',device:'pro'}` 或对应的 air。设备动作由宿主注入同名的 heartbeat、claim、start、renew、report、finish 函数。缺少处理器时请求被拒绝。私有宿主还应校验浏览器来源、自定义请求头和所有者白名单。

## 从派单到回执

- 派单包含小写 UUID 的 id、固定项目 sayhi-ai-zero、title、brief、40 位 Git 基线 base、kind（develop 或 probe）、scope（默认 all，或 web、core、docs）、target（默认留空自动选择，或 pro、air）。标题最多 100 字符，简报最多 6000 字符，总请求上限 64 KiB。避免放入凭据、个人信息或生产日志。
- 相同 id 和内容只入队一次。内容不同返回冲突，原状态不变。机器离线时保留队列，重新上线后按基线和能力领取。
- 工单标为 reconcile 时先核对原机回执。页面在读取时会识别已超期的运行项，不发起执行。usage 只累计已知 total，unknown 另列，缓存明细不重复加总。
- 云端负责队列、身份、租约和用量。本地 Hub 负责模型、工具和代码工作区。执行完毕后仍需本人在工单页核对并审批。
