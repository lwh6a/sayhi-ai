# SH-37 · 云端 Hub 部署版本证据

已通过私有宿主鉴权的本人身份（`{role: 'owner'}` 且不含 `device` 字段、同源校验通过）请求 `GET /api/fleet` 时，响应在原有 `{ok, now, devices, jobs}` 之外新增顶层 `hub` 对象，用于只读展示当前承载请求的线上 Cloudflare Worker 部署证据。未授权请求、设备身份、`POST /api/fleet` 入队响应及 `/fleet-sync/*` 设备同步接口均不返回 `hub`；D1 表结构、租约与查询逻辑不变。

## 字段来源与校验规则

`hub` 固定只输出以下五个字段，每个动态字段按格式独立校验，合法时原值输出，缺失、类型不符或格式无效一律返回 `null`：

| 字段 | 唯一合法来源 | 有效格式要求 | 缺失或无效时 |
| --- | --- | --- | --- |
| `platform` | 服务端固定常量 | 固定字符串 `'cloudflare'` | 恒为 `'cloudflare'` |
| `versionId` | 平台运行时绑定 `env.CF_VERSION_METADATA.id` | 当前处理请求的 Worker 小写 UUID（`8-4-4-4-12` 十六进制） | `null` |
| `createdAt` | 平台运行时绑定 `env.CF_VERSION_METADATA.timestamp` | 带明确时区（`Z` 或 `±HH:MM`）及可选小数秒的有效公历 ISO-8601 时间字符串 | `null` |
| `source` | 构建宿主注入 `env.SAYHI_HUB_SOURCE` | 本次构建取材的 40 位小写十六进制 Git SHA | `null` |
| `digest` | 构建宿主注入 `env.SAYHI_HUB_DIGEST` | 构建宿主计算的 64 位小写十六进制 SHA256 | `null` |

安全与回退边界：

- 严禁使用设备心跳（`fleet_devices.base` / `seen`）、工单记录（`fleet_jobs.base` / `created`）、客户端请求参数或请求头，以及服务端当前时钟冒充线上部署元数据。
- 严禁回显整个 `env`、`CF_VERSION_METADATA.tag` 标签、访问令牌、密钥、客户端输入或任何多余字段。
- 未配置版本绑定或仅部分字段就绪时，缺失项返回 `null`，原有的 `devices` 与 `jobs` 队列正常返回，不阻塞工作台读取。
- 私有构建与部署宿主负责配置 Cloudflare 版本元数据绑定、在打包发布阶段注入真实的 `SAYHI_HUB_SOURCE` 与 `SAYHI_HUB_DIGEST`，并在发布或切流后核验版本流量。

## 服务边界与演进区分

Git 代码变更与各运行端的实际生效状态相互独立，核对时须按实际服务边界区分：

- **云端部署（Cloudflare Hub 上线）**：由 `GET /api/fleet` 返回的 `hub`（`versionId`、`createdAt`、`source`、`digest`）证明当前实际处理线上请求的云端 Worker 版本与构建产物。代码提交或合入主线仓库不会自动更新线上 Worker，须经部署宿主重新构建注入、发布并切流后，云端部署证据才会变化。
- **本机执行组件升级（Mac 执行端服务）**：每台 Mac 独立运行常驻的 `deploy/fleet/worker.mjs`、本机 Hub 及 CLI 组件。云端 Hub 重新部署或仓库拉取新提交后，本机既有常驻进程仍运行内存中的旧版本代码，需在对应设备上按维护流程更新并重启本机执行组件后才生效。
- **工作树基线同步（本地干净副本与隔离副本）**：设备心跳上报的 `devices[].base` 表示该台 Mac 干净仓库副本当前的 Git `HEAD`，决定设备能否领取同基线工单（`jobs[].base`）；开发阶段在独立隔离 worktree 中基于指定基线编码。同步本地工作树基线仅更新磁盘上的 Git 提交快照，既不代表云端 Worker 已上线该提交，也不代表本机常驻执行服务已完成重启升级。
- **审批、合入与上线分离**：隔离副本产出补丁并通过独立复核后，仍须本人审批代码并合入主线仓库才形成正式 Git 提交；合入主线后，本地工作树基线同步、Mac 执行组件升级与云端宿主部署核验仍属各自独立步骤，不能以单一环节的状态推断其余环节已生效。
