# 一次评审如何执行

## 单项目入口与可选平台

[Hub](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/AgentHubApplication.java) 是项目智能体中心。每个项目在每个环境运行一个 Hub，同一环境的业务实例共用它的角色、任务队列和会话。Hub 注册 Worker、组装 Bot、加载 Web 资源，统一使用 [application.yml](../sayhi-agent-hub/src/main/resources/application.yml) 中的 `sayhi.hub` 配置。

独立模式直接访问 Hub。在[托管模式](platform.md)下，客户端通过平台发现项目并获得短期凭据，随后直连 Hub。Bot 始终在 Hub 内接入，正文、附件和报告无需经过平台。Hub 从数据库领取任务，按工作流将每个角色的步骤交给 Worker 执行。

下图表示 Maven 依赖。Web 只提供运行时资源，Starter 由业务应用引入。

```text
sayhi-agent-spring-boot-starter → api
sayhi-agent-platform → api、web
sayhi-agent-hub
├── api
├── worker → api、tools
├── tools
├── bot → api
└── web
```

- [API](../sayhi-agent-api/src/main/java/dev/sayhi/agent/api/) 定义请求和返回值。[Starter](../sayhi-agent-spring-boot-starter/src/main/java/dev/sayhi/agent/starter/ProjectAgentAutoConfiguration.java) 在 `sayhi.agent.enabled=true` 且容器里没有自定义 `ProjectAgentClient` 时注册 HTTP 客户端。
- [Web](../sayhi-agent-web/src/main/resources/static/) 通过同一组 HTTP 接口提交和查询任务。[离线报告模板](../sayhi-agent-web/src/main/resources/report.html) 由 Hub 从类路径读取。
- [Bot](../sayhi-agent-bot/src/main/java/dev/sayhi/agent/bot/AgentBot.java) 负责消息提交与公开答复。[飞书适配器](feishu.md)建立长连接，解析被 @ 的群消息。Hub 中的 [FeishuBridge](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/bot/FeishuBridge.java) 负责允许名单、去重、话题映射和投递进度。飞书直接发需求默认三人群聊。当前没有 Slack 适配器。
- [长期记忆与自主任务](autonomy.md)使用同一组角色、队列与工作流。事件和定时规则每次开独立话题，Hub 在角色首次发言时提供适用的记忆。
- [Worker](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/RunWorker.java) 接收 Hub 分配的角色步骤，通过 [StepRecorder](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/StepRecorder.java) 复用会话、更新进度和保存结果。Hub 的 [RunManager](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java) 实现该接口，Worker 无需访问数据库。
- [Tools](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/) 提供 Git 导出、文档解析、内容摘要和脱敏。Worker 通过 [ReadOnlyTools](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/pi/ReadOnlyTools.java) 设置 Pi 的工具白名单和读取范围。

[sayhi-agents](../sayhi-agents/) 是单独的角色资料目录。Worker 在执行时加载角色说明和项目知识，调用本机 Pi。

## 从提交到报告

1. [RunController](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/controller/RunController.java) 接受请求。[RunManager](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java) 将任务写入数据库，返回 HTTP 202 与查询地址。
2. [RunScheduler](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/job/RunScheduler.java) 只领取 `QUEUED` 任务。平台要求审批时先进入 `PENDING_APPROVAL`，批准后排队，驳回后为 `REJECTED`。已领取的任务进入 `RUNNING`。[自主协作](collaboration.md) 可进入 `WAITING_USER`，补答后回到队列，终止后为 `CANCELLED`。其他终态有 `SUCCEEDED`、`FAILED` 和 `INTERRUPTED`。重启仅中断上次仍在执行的任务，保留已提交的等待与排队状态。
3. [AgentWorkflow](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/workflow/AgentWorkflow.java) 按任务类型派发。`ASK` 只调用指定角色，`REVIEW` 依次交接产品、后端和 QA 意见，`DISCUSS` 启用下文的群聊调度。各模式都会交接同一话题、同一版本中其他角色最近的公开问答，最多 8 条回复、约 12,000 字符。每个角色用自己的 Pi 会话保留更早的交流。
4. Worker 中的 [PiCommand](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/runtime/pi/PiCommand.java) 为当前角色准备会话、项目说明和工具限制。[PiRpcClient](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/runtime/pi/PiRpcClient.java) 通过标准输入输出与 Pi 交换 JSON 消息，记录模型回复、工具事件和 token 增量。
5. [RunReportWriter](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/report/RunReportWriter.java) 将本次任务保存为 Markdown、HTML 和 JSON 文件。HTML 报告按模型轮次展示可见输出与工具调用，Markdown 适合直接阅读需求、角色输入和结论。

## 群聊如何决定下一位发言人

[DiscussionWorkflow](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/workflow/DiscussionWorkflow.java) 串行安排发言。角色从各自的 `AGENTS.md` 加载职责，自己判断何时提问、向谁提问。Hub 负责分发公开信息、安排发言人和结束讨论。每次发言只启动一个 Pi RPC 进程，结束后关闭，下一次发言恢复该角色的会话。

1. **首轮观点**（`OPENING`）依次邀请 `pm`、`backend`、`qa`。后发言的角色能看到先前的观点和提问。每次发言可调用一次 `ask_peer(to, text)` 向另一人提问，正文最多 400 个字符。普通文本里的 @ 不触发调度。
2. **定向答疑**（`REPLY`）按提问先后分发。发言人看到原问题和自己上次发言之后的公开内容，可以继续向同伴提问。相同接收人和问题正文在本轮只派发一次。发言和提问一起保存，只有成功的答复才会移除对应的待答项。
3. **评审结论**（`SUMMARY`）没有待答项、达到答疑上限或收到提前汇总请求时，由产品经理汇总三方观点。汇总阶段关闭提问工具。Hub 给出所有未答问题的编号，记录中单独保留这些问题。每条公开发言交接时最多传入 1,200 个字符，完整内容保存在原步骤中。

例如，产品在 #1 向后端提问，QA 在 #3 向产品提问。#4 由后端回答 #1。如果后端此时又向 QA 提问，产品仍先在 #5 回答 #3，之后 QA 才在 #6 回答 #4。实际人选由本轮的工具事件决定。

群聊详情使用以下字段。步骤编号从 1 开始，仅在本次任务中有效。

| 字段 | 含义 |
| --- | --- |
| `steps[].turn.phase` | 首轮观点、定向答疑或最终汇总 |
| `steps[].turn.question` | 发给同伴的问题，包含接收角色 `to` 和正文 `text` |
| `steps[].turn.replyTo` | 所答问题的来源步骤编号 |
| `discussion.replyLimit` | 提交时确定的额外答疑次数上限 |
| `discussion.summaryRequested` | 用户是否要求提前汇总 |
| `discussion.pendingQuestions` | 仍未收到答复的来源步骤编号，按提问顺序排列 |
| `discussion.conclusion` | 产品经理成功汇总后的公开正文，汇总完成前为空 |

群聊的所有发言使用同一个 `runId`。工作页每两秒更新运行中的任务，显示已完成的公开发言和当前步骤用量。用户在群聊进行中再发送消息，会在同一话题排入下一轮。若某一步失败，保留已完成的发言与未答项，本轮终止。

## 话题与会话

| 标识 | 复用规则 |
| --- | --- |
| `requestId` | 同一项目和环境下重试相同请求时沿用。内容不同会返回 HTTP 409 |
| `threadId` | 首次提交可省略。继续讨论时使用受理结果中的话题编号 |
| `runId` | 每轮消息有独立的执行编号，用来排队、查询进度和计算本轮用量 |
| `sessionId` | 每个话题中的每个角色有自己的 Pi 会话。进程结束后会话文件仍保留 |

[WorkspaceProvider](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/workspace/WorkspaceProvider.java) 在启动时固定快照。示例使用文件内容摘要，外部仓库通过 [GitRepository](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/git/GitRepository.java) 读取提交号并导出指定文件。代码、角色资料或配置指纹变化后，追问会为相应角色创建新会话。若任务执行中断，已完成步骤可以继续查阅。

每步用量按 Pi 会话结束与开始时的累计值之差计算，包含输入、输出、缓存读取和缓存写入。本次任务用量是各步增量之和。群聊中同一角色的多次发言在 `usage.json` 和 Markdown 用量表中合并，`run.json` 保留每一步的明细。会话累计值包含历史轮次，不能再次加进本次消耗。不同模型的计费规则可能不同。

## HTTP 接口

前缀为 `http://127.0.0.1:8098/api/v1`。纯文字提交使用 `application/json`，上传文件使用 `multipart/form-data`。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/project`、`/roles` | 查看项目、环境和可用角色 |
| GET | `/runtime` | 管理员查看登记、飞书、心跳和事件配置状态 |
| GET / POST / DELETE | `/memories`、`/routines` | 管理员维护记忆和规则，删除时追加 `/{id}` 或 `/{name}`，见[管理接口](autonomy.md#管理接口) |
| POST | `/events/{name}` | 本机事件系统使用独立密钥触发已启用的规则 |
| POST | `/runs/titles` | 项目客户端批量查询任务标题，请求体为最多 200 个任务 ID 组成的 JSON 数组 |
| GET | `/runs` | [跨话题查看项目任务](#项目任务与分页)，支持按提交来源和状态筛选 |
| GET | `/usage` | [跨话题用量](#跨话题用量)，按步骤开始时间筛选项目内的 Pi 计量记录 |
| POST | `/attachments/preview` | 表单传入单个 `file`，仅返回本机解析的纯文本 |
| POST | `/runs` | 发起群聊评审、自主协作、顺序评审或单角色问答 |
| GET | `/runs/{runId}/usage` | 下载[用量明细](collaboration.md#token-口径)，含角色汇总、四项增量、每步确认状态及实际软上限 |
| POST | `/runs/{runId}/collab/questions/{questionId}/answer` | 对等待中的自主协作补答，传 `{"answer":"决定内容"}`，继续相同轮次 |
| POST | `/runs/{runId}/collab/terminate` | 终止等待中的自主协作，传当前 `questionId`，保留历史用量 |
| POST | `/runs/{runId}/cancel` | [撤回待审批或排队任务](collaboration.md#撤回与续办)，传 `expectedStatus`，协作轮另传 `expectedVersion` |
| GET | `/runs/{runId}/can-manage` | 当前身份可否撤回、停止或终止该任务。真实操作仍会核对状态和权限 |
| GET | `/audit` | [管理员查询操作记录](platform.md#任务审计)，可选 `runId`、`before`、`limit` |
| POST | `/runs/{runId}/stop` | [停止运行中的任务](collaboration.md#停止运行中的任务)，传页面看到的 `executionId`，200 已停止，202 正在收尾 |
| POST | `/runs/{runId}/summarize` | 运行中的群聊请求提前汇总，返回 HTTP 204。完成三人首轮和已开始的发言后进入汇总 |
| GET | `/runs/{runId}` | 查询进度、各步用量和结论。可传 `threadId` 核对所属话题，不匹配返回 HTTP 404 |
| GET | `/runs/{runId}/attachments/{fileNo}` | 查看本轮某份附件的提取正文，编号从 1 开始 |
| GET | `/runs/{runId}/report` | 下载 Markdown 对话 |
| GET | `/runs/{runId}/report.html` | 查看可离线保存的 HTML 报告 |
| GET | `/threads` | 列出话题 |
| GET | `/threads/{threadId}` | 查看话题、会话累计和任务列表 |
| GET | `/threads/{threadId}/dialogue` | 下载按时间排列的整段 Markdown 对话，包含附件名称、回复和用量 |
| POST | `/threads/{threadId}/close` | 关闭空闲话题并保留记录，有未结束任务时返回 HTTP 409 |

群聊评审使用 [DISCUSS 示例](../examples/discuss.json)，顺序评审使用 [REVIEW 示例](../examples/review.json)。两种评审都省略 `role`。单独追问时，将下列 `threadId` 换成受理接口返回的值。`role` 可选 `pm`、`backend` 或 `qa`。

```json
{
  "requestId": "notes-follow-up-001",
  "threadId": "<threadId>",
  "type": "ASK",
  "role": "backend",
  "message": "如果关闭只看收藏，如何保持已有的搜索结果和排序？"
}
```

## 项目任务与分页

在独立 Hub 的工作页点击「项目任务」，或通过 SDK、HTTP 直连当前项目与环境的 Hub。托管模式沿用[短期项目凭据](platform.md#直连协议)。查看列表和打开原轮均不启动 Pi。

```bash
curl -sS 'http://127.0.0.1:8098/api/v1/runs?view=mine&status=WAITING_USER&limit=20'
```

| 参数 | 语义 |
| --- | --- |
| `view` | 默认 `activity` 包括所有来源。`mine` 只查当前身份提交的任务，提交人由服务端取值。独立模式共用 `local`，托管模式使用项目账号 |
| `status` | 留空查全部六种状态，或指定一种 `WAITING_USER`、`PENDING_APPROVAL`、`QUEUED`、`RUNNING`、`INTERRUPTED`、`FAILED` |
| `limit` | 默认 20，可选 1 到 50 |
| `cursor` | 首页省略。下一页原样传回 `nextCursor`，使用相同筛选条件。游标是正整数的十进制字符串 |

响应中的 `items` 只含 `runId`、`threadId`、`type`、`status` 和 `createdAt`。不包含标题、正文、附件、账号或失败详情。没有匹配项时返回 HTTP 200 和空数组。没有后续页时 `nextCursor` 为 `null`。非法筛选项或越界参数返回 HTTP 400。

查询按数据库内唯一的提交序号倒序，每次只取一页和判断是否有下一页所需的一条记录。同一毫秒提交的任务也有稳定顺序。列表随任务进度变化，刷新首页可看到新提交或刚转入对应状态的任务。

```java
RunPage page = client.runs(false, null, null, 20);
for (RunPage.Item item : page.items()) {
    System.out.println(item.runId() + " " + item.status());
}
if (page.nextCursor() != null) {
    RunPage older = client.runs(false, null, page.nextCursor(), 20);
}
```

工作页通过 `#<threadId>/<runId>` 在新标签页打开原轮。页面核对话题和轮次，找不到目标时不展示其他轮的操作区。点击「查看完整话题」可继续对话。提交来源只用于筛选，打开任务后仍按最新权限和状态判断能否补答、终止或撤回。审批由托管平台处理。

## 跨话题用量

`GET /api/v1/usage` 与项目任务共用项目授权和 `view=activity|mine`。默认查看当前项目和环境的所有来源。`mine` 只按服务端的提交身份筛选，不接受客户端指定账号。

`from` 和 `to` 为必填的 Unix 时间戳，单位为毫秒。按步骤开始时间选择 `[from,to)`，开始时间必须早于结束时间，最多 31 天。页面按北京时间设置范围。跨越日期边界的步骤始终归入开始时段，已开始的步骤也会出现。进行中的结果可能变化，重新查询可更新快照。

在独立 Hub 查询最近 24 小时，用本次响应保存 JSON。

```bash
TO_MS=$(($(date +%s) * 1000))
FROM_MS=$((TO_MS - 86400000))
curl -fsS "http://127.0.0.1:8098/api/v1/usage?from=$FROM_MS&to=$TO_MS&view=activity" -o pi-usage.json
```

Java 客户端使用 `java.time.Instant`。传 `true` 只统计当前身份提交的任务。

```java
Instant to = Instant.now();
var usage = client.usage(false, to.minusSeconds(86400), to);
long confirmed = usage.confirmed().getTotal();
long pendingSteps = usage.unconfirmedSteps();
```

[UsageReport](../sayhi-agent-api/src/main/java/dev/sayhi/agent/api/UsageReport.java) 按角色、供应商、实际模型和[计量状态](collaboration.md#token-口径)聚合，使用步骤增量。它不累加会话累计值，也不根据当前配置推断历史模型。返回的是计量汇总，不含任务编号、提交账号、正文、附件或失败详情。

| 字段 | 读取方法 |
| --- | --- |
| `from`、`to`、`view`、`generatedAt` | 查询范围、提交范围和生成时间。时间均以毫秒计 |
| `steps`、`groups` | 总步数和分组列表。没有步骤时返回 0 和空数组 |
| `finalSteps`、`confirmed` | 仅计 `FINAL`。有确认步骤且 `confirmed.total=0` 才表示确认量为零 |
| `unconfirmedSteps`、`unconfirmed` | `PENDING`、`PROVISIONAL`、`INCOMPLETE`、`UNKNOWN` 的步数与已记录增量。历史状态为空归入 `UNKNOWN`，保留数值。即使合计为 0 也不表示没有消耗 |
| `notSentSteps` | 确认未发送，只计步数 |
| `groups[].tokens` | 记录值按 `input`、`output`、`cacheRead`、`cacheWrite` 和 `total` 返回。同一角色可以有多种模型或计量状态 |

页面查询一次后保留原始响应，修改条件后须重新查询才能下载。跨话题汇总不能反查具体任务，单轮仍可通过 `GET /api/v1/runs/{runId}/usage` 获取步骤详情。平台的累计费用估算和本机外部客户端用量分别统计。

## 附件与只读范围

带文件的 `POST /runs` 使用一个类型为 `application/json` 的 `request` 表单项和一个或多个 `files` 表单项。使用[提交示例](../README.md#使用-http-提交)可直接上传笔记 PRD。[DocumentReader](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/DocumentReader.java) 校验上传内容，调用 [DocumentTextExtractor](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/document/DocumentTextExtractor.java) 提取文字。文件名和原始字节摘要参与请求去重。相同 `requestId` 变更文件后再次提交会返回 HTTP 409。

每轮只授权读取该话题相同版本、本轮及以前的附件。待审批和已驳回的材料不会进入模型的附件列表。Hub 将正文路径列在角色消息中，提示先读本轮资料，历史附件按需读取。Pi 对附件只开放 `read` 和 `grep`，不会将整个存储目录开放给模型。角色之间只交接公开问答，不共享私有会话文件。

文件工具仅启用 `read`、`grep`、`find`、`ls`。群聊首轮和答疑阶段额外开放 `ask_peer`，它只向 Hub 返回提问内容，不执行命令、写入工作区或直接联系外部服务。发送需求前会检查[路径限制扩展](../sayhi-agent-tools/src/main/resources/pi/read-scope.mjs)是否已加载。它限制工具接收的路径范围，不能代替操作系统级隔离。请仅在受信任的环境里运行。
