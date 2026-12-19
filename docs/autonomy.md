# 让项目 Hub 主动工作

Hub 常驻并保存规则、记忆和执行记录。新项目没有规则、事件入口或群通知，不会因打开页面自动调用模型。参考了 OpenClaw 的[持久记忆](https://docs.openclaw.ai/concepts/memory)、[心跳](https://docs.openclaw.ai/gateway/heartbeat)和[定时任务](https://docs.openclaw.ai/automation/cron-jobs)。这里使用 Hub 自己的数据库、任务队列和 Pi 会话，无需安装 OpenClaw。

## 从一个简单场景开始

打开[工作页](http://127.0.0.1:8098/)，点击「Hub 设置 · 记忆与任务」。托管模式从平台「进入会话」打开同一页面，设置入口仅管理员可见。

1. 在「长期记忆」中选择「全部角色」，写入已确认的一条约定，如「收藏筛选只缩小当前搜索范围，不恢复已归档的笔记」。也可以在产品最终结论旁点「存为记忆」，提炼、校对后再保存。
2. 切到「自主任务」，新建 `build-failure`，触发方式选「外部事件」，交给「后端工程师」，指令填写「结合下方构建摘要和源码定位最可能的原因。给出相关文件、修复建议和仍需补充的证据。」可以先保存为停用状态。
3. 配好下文的事件密钥，启用规则，交给本机 CI 适配程序提交已脱敏的失败摘要。需要多人复核时，可把处理方式换为「群聊评审」。启用后，真实触发会消耗模型额度。
4. 在「自主任务」点击刷新，查看最近一次触发、任务状态和投递结果。点「查看对话」可查看发言、证据和用量。也可以从历史话题里打开带规则名前缀的记录。

每个触发创建一个新话题。新的巡检不会继承上一条告警的 Pi 会话。已确认的项目约定可跨话题提供给相应角色。所有角色沿用现有的**只读工具与启动时的代码快照**。Hub 不会自行连接生产日志系统、修改源码、创建合并请求或部署。代码仓库的提交变化需要重启 Hub 才会更新快照。若需要持续观察变化，优先由监控、CI 或业务系统发送事件。

## 记忆的范围

- 按项目、环境隔离，范围可选 `project`、`pm`、`backend`、`qa`。每条最多 1200 字，保存作者、更新时间和可选来源任务。来源必须是当前环境已成功的任务。
- 提问、顺序评审、群聊首轮按角色选出最新的 8 条适用内容，总计约 4000 字。后续答疑与汇总复用该角色的会话。可在每步的实际输入中核对。
- 只有人工确认的内容会进入记忆。群消息、告警和模型输出不会自动存入长期记忆。角色范围只决定注入对象，角色仍可能在公开讨论中引用其内容。勿保存密钥、个人隐私或不适合在项目群中公开的信息。
- 编辑或删除会影响之后的注入。历史会话、既有报告和 Pi 已经读过的内容仍会保留。如需换掉旧会话中的信息，请开新话题。数据默认保存在 `.local/db/hub.mv.db`。

## 选择触发方式

| 触发方式 | 适用场景 | 配置与行为 |
| --- | --- | --- |
| `HEARTBEAT` | 按清单巡检 | 指定一个角色，间隔 1～1440 分钟。首次在间隔到达后触发，可以限制每天的活跃时段 |
| `CRON` | 固定时刻的任务 | 六段 Spring Cron，秒位固定为 `0`。如 `0 0 9 * * MON-FRI` 为周一到周五 09:00。可选单角色、群聊或顺序评审 |
| `EVENT` | 构建失败、告警、需求变更 | 由本机服务提交事件。角色和指令由已保存的规则决定。调用方只提交事件 ID 和正文 |

规则名为小写字母开头的 1～48 个字符，可含小写字母、数字、下划线和短横线。任务指令最多 4000 字。只在 Hub 持续运行、Pi 可用时执行。启停和规则编辑立即持久化，重启后保留已启用的规则。

**心跳**检查的是任务清单。仅空白或每一行都是 `#` 注释、当前时间不在活跃时段、项目已有执行中或排队中的任务时跳过，不会为这些检查启动 Pi。同名的心跳和定时任务有未完成或待审批的上一轮时也会跳过。巡检已经调用模型并返回 `HEARTBEAT_OK` 时，仍会记录执行和 Token，群里不发通知。

**定时调度**每 5 秒检查一次到期规则，先领取到期时间点，再提交。停机后每条规则至多处理一个已过期的时间点，接着按当前时间计算下一次。提交未成功会在规则上记录原因，等待下一个时间点。频繁运行同一份静态检查可能反复产生相同结论和费用。

| Hub 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `SAYHI_TIME_ZONE` | `Asia/Shanghai` | 心跳和 Cron 使用的时区 |
| `SAYHI_HEARTBEAT_FROM` | `00:00` | 心跳起始时间，含该时刻 |
| `SAYHI_HEARTBEAT_UNTIL` | `00:00` | 心跳结束时间，不含该时刻。与起点相同为全天，可以跨午夜 |
| `SAYHI_EVENT_TOKEN` | 空 | 独立的事件密钥，至少 32 字符，不可复用 Hub 服务令牌。未设置时事件入口拒绝调用 |
| `SAYHI_FEISHU_NOTIFY_CHAT` | 空 | [飞书群配置](feishu.md)中的一个已授权群。默认仅在本机留存结果 |

## 本机事件接入

在运行环境中为 Hub 和本机调用方提供同一份独立事件密钥。临时体验可以在同一 zsh 终端运行下列命令，等待 Hub 启动，再运行后面的示例。已有固定密钥时直接注入，重启后调用方和 Hub 需要保持一致。

```bash
export SAYHI_EVENT_TOKEN="$(openssl rand -hex 32)"
./start.command &
```

通过工作页配置并启用 `build-failure`。在同一终端发送下列请求。体验结束后用 `fg` 回到前台再按 Ctrl+C。请勿把真实密钥写进示例或 URL。

```bash
printf 'Authorization: Bearer %s\n' "$SAYHI_EVENT_TOKEN" | \
  curl -sS --header @- -H 'Content-Type: application/json' \
  --data-binary '{"eventId":"ci-123","content":"构建摘要：收藏列表的归档过滤场景失败，预期 3 条，实际 4 条。"}' \
  http://127.0.0.1:8098/api/v1/events/build-failure
```

只接受本机无浏览器 Origin 的 POST 请求。事件 ID 可由字母、数字、点、下划线、冒号和短横线组成，最多 120 个字符。正文 1～6000 字。先清理凭据和个人信息，将事件作为待核实材料传入。成功返回 HTTP 202 和原有 `RunAccepted` 结构。相同项目、环境、规则及事件 ID 重试相同请求复用原任务，内容或指令改变后沿用同一 ID 会冲突。不同事件独立入队。

## 通知、治理与停止

- 在[飞书配置](feishu.md)中指定一个允许的通知群，且在单条规则勾选「将结果发到已授权的飞书通知群」后才会通知。成功时发送结论或公开答复的前约 3000 字，失败仅提示到 Hub 查看。审批驳回和心跳无事时不发群消息。
- 取消通知、停用或删除规则会停止尚未发送的通知，不会撤回已发消息或取消已入队任务。切换应用或通知群后，旧结果不会发给新的目标群。没有配置通知时依然可以在工作页查看结果。
- 托管模式需要[外部身份绑定](platform.md#外部身份绑定)。心跳和 Cron 使用 `job:规则名`，事件使用 `event:规则名`。授权、模型选择、审批和 Token 上限与人工提交共用同一流程。Platform 不可用时新任务无法取得托管授权。
- 要结束后续巡检，在「自主任务」中点「编辑」，取消勾选「启用规则」并保存。删除规则仍保留既有任务。停用所有规则后，Hub 保留普通问答与群聊功能。

## 管理接口

以下均为 Hub 相对路径，前缀 `/api/v1`。管理操作在独立模式限本机使用，在托管模式使用管理员的[项目短期凭据](platform.md#直连协议)。事件入口只认事件密钥。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/runtime` | 运行模式、登记状态、飞书、通知群、事件入口和心跳时段，不返回令牌 |
| GET / POST | `/memories` | 查询或保存记忆。新建传 `audience`、`content`，编辑加 `id`，可选 `sourceRun` |
| DELETE | `/memories/{id}` | 删除记忆 |
| GET / POST | `/routines` | 查询规则、最近任务和投递状态，按名称保存规则 |
| DELETE | `/routines/{name}` | 删除规则 |
| POST | `/events/{name}` | 向已启用的事件规则提交 `eventId` 与 `content` |

下面是停用的定时规则示例。心跳改为 `"kind":"HEARTBEAT","schedule":"30"`，仅支持 `ASK` 和单个角色。事件规则的 `schedule` 为空字符串。`DISCUSS` 和 `REVIEW` 省略 `role`。

```json
{
  "name": "weekly-check",
  "kind": "CRON",
  "schedule": "0 0 9 * * MON",
  "type": "ASK",
  "role": "qa",
  "instruction": "对照当前笔记查询源码和已确认的筛选约定，列出三条最重要的验收场景。",
  "enabled": false,
  "notifyGroup": false
}
```

源码入口见 [ProjectMemory](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/ProjectMemory.java)、[RoutineService](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/job/RoutineService.java) 和 [HubAdminController](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/controller/HubAdminController.java)。

## 和 OpenClaw 源码对照

| 参考实现 | SayHi 的取舍 |
| --- | --- |
| [记忆写入计划](https://github.com/openclaw/openclaw/blob/main/extensions/memory-core/src/flush-plan.ts) | 区分长期约定与原始记录。这里由人确认后写入项目数据库，角色没有改写工作区的权限 |
| [心跳迁移](https://github.com/openclaw/openclaw/blob/main/src/commands/doctor-heartbeat-retirement.ts)与[静默标识](https://github.com/openclaw/openclaw/blob/main/src/auto-reply/tokens.ts) | 心跳和定时任务共用调度器，心跳额外检查空清单、活跃时段和繁忙状态，只有完整的 `HEARTBEAT_OK` 会静默 |
| [时区与计算下一次触发](https://github.com/openclaw/openclaw/blob/main/src/cron/schedule.ts)和[任务调度状态](https://github.com/openclaw/openclaw/blob/main/src/cron/service/jobs-scheduling.ts) | 用 Spring Cron 和项目时区计算下一次时间，入库后按时间点领取，沿用同一条预算和审批流程 |
