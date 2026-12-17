# 一次评审如何执行

## 单项目入口与可选平台

[Hub](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/AgentHubApplication.java) 是项目智能体中心。每个项目在每个环境运行一个 Hub，同一环境的业务实例共用它的角色、任务队列和会话。Hub 注册 Worker、组装 Bot、加载 Web 资源，统一使用 [application.yml](../sayhi-agent-hub/src/main/resources/application.yml) 中的 `sayhi.hub` 配置。

单项目可以直接访问 Hub。接入[管理平台](platform.md)后，平台按项目和环境把请求转给对应的 Hub。Hub 从数据库领取任务，按工作流将每个角色的步骤交给 Worker 执行。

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
- [Bot](../sayhi-agent-bot/src/main/java/dev/sayhi/agent/bot/AgentBot.java) 的 `receive` 方法接收请求编号、话题编号、角色和正文。省略角色时发起三角色评审，指定角色时发起单角色问答。它直接调用 Hub 的提交逻辑，`reply(runId)` 返回状态和公开答复。飞书和 Slack 的消息接收、身份校验、外部话题映射和发送尚未接入。
- [Worker](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/RunWorker.java) 接收 Hub 分配的角色步骤，通过 [StepRecorder](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/StepRecorder.java) 复用会话、更新进度和保存结果。Hub 的 [RunManager](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java) 实现该接口，Worker 无需访问数据库。
- [Tools](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/) 提供 Git 导出、文档解析、内容摘要和脱敏。Worker 通过 [ReadOnlyTools](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/pi/ReadOnlyTools.java) 设置 Pi 的工具白名单和读取范围。

[sayhi-agents](../sayhi-agents/) 是单独的角色资料目录。Worker 在执行时加载角色说明和项目知识，调用本机 Pi。

## 从提交到报告

1. [RunController](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/controller/RunController.java) 接受请求。[RunManager](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java) 将任务写入数据库，返回 HTTP 202 与查询地址。
2. [RunScheduler](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/job/RunScheduler.java) 只领取 `QUEUED` 任务。平台要求审批时先进入 `PENDING_APPROVAL`，批准后排队，驳回后为 `REJECTED`。已领取的任务进入 `RUNNING`，最终为 `SUCCEEDED`、`FAILED` 或 `INTERRUPTED`。重启会把上次未完成的运行中任务标为中断，避免重复计费。
3. [AgentWorkflow](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/workflow/AgentWorkflow.java) 先让产品经理阅读需求。后端收到原始需求与产品意见，QA 收到需求与前两份意见。选择 `ASK` 时只调用指定角色。两种模式都会交接同一话题、同一版本中其他角色最近的公开问答，最多 8 条回复、约 12,000 字符。每个角色用自己的 Pi 会话保留更早的交流。
4. Worker 中的 [PiCommand](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/runtime/pi/PiCommand.java) 为当前角色准备会话、项目说明和工具限制。[PiRpcClient](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/runtime/pi/PiRpcClient.java) 通过标准输入输出与 Pi 交换 JSON 消息，记录模型回复、工具事件和 token 增量。
5. [RunReportWriter](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/report/RunReportWriter.java) 将本次任务保存为 Markdown、HTML 和 JSON 文件。HTML 报告按模型轮次展示可见输出与工具调用，Markdown 适合直接阅读需求、角色输入和结论。

## 话题与会话

| 标识 | 复用规则 |
| --- | --- |
| `requestId` | 同一项目和环境下重试相同请求时沿用。内容不同会返回 HTTP 409 |
| `threadId` | 首次提交可省略。继续讨论时使用受理结果中的话题编号 |
| `runId` | 每轮消息有独立的执行编号，用来排队、查询进度和计算本轮用量 |
| `sessionId` | 每个话题中的每个角色有自己的 Pi 会话。进程结束后会话文件仍保留 |

[WorkspaceProvider](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/workspace/WorkspaceProvider.java) 在启动时固定快照。示例使用文件内容摘要，外部仓库通过 [GitRepository](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/git/GitRepository.java) 读取提交号并导出指定文件。代码、角色资料或配置指纹变化后，追问会为相应角色创建新会话。若任务执行中断，已完成步骤可以继续查阅。

每步用量按 Pi 会话结束与开始时的累计值之差计算，包含输入、输出、缓存读取和缓存写入。本次任务用量是各步增量之和。会话累计值包含历史轮次，不能再次加进本次消耗。不同模型的计费规则可能不同。

## HTTP 接口

前缀为 `http://127.0.0.1:8098/api/v1`。纯文字提交使用 `application/json`，上传文件使用 `multipart/form-data`。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/project`、`/roles` | 查看项目、环境和可用角色 |
| POST | `/attachments/preview` | 表单传入单个 `file`，仅返回本机解析的纯文本 |
| POST | `/runs` | 发起三角色评审或单角色问答 |
| GET | `/runs/{runId}` | 查询进度、各步用量和结论 |
| GET | `/runs/{runId}/attachments/{fileNo}` | 查看本轮某份附件的提取正文，编号从 1 开始 |
| GET | `/runs/{runId}/report` | 下载 Markdown 对话 |
| GET | `/runs/{runId}/report.html` | 查看可离线保存的 HTML 报告 |
| GET | `/threads` | 列出话题 |
| GET | `/threads/{threadId}` | 查看话题、会话累计和任务列表 |
| GET | `/threads/{threadId}/dialogue` | 下载按时间排列的整段 Markdown 对话，包含附件名称、回复和用量 |
| POST | `/threads/{threadId}/close` | 关闭空闲话题并保留记录，有未结束任务时返回 HTTP 409 |

三角色评审使用 [REVIEW 示例](../examples/review.json)。追问时，将下列 `threadId` 换成受理接口返回的值。`role` 可选 `pm`、`backend` 或 `qa`。

```json
{
  "requestId": "notes-follow-up-001",
  "threadId": "<threadId>",
  "type": "ASK",
  "role": "backend",
  "message": "如果关闭只看收藏，如何保持已有的搜索结果和排序？"
}
```

## 附件与只读范围

带文件的 `POST /runs` 使用一个类型为 `application/json` 的 `request` 表单项和一个或多个 `files` 表单项。使用[提交示例](../README.md#使用-http-提交)可直接上传笔记 PRD。[DocumentReader](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/DocumentReader.java) 校验上传内容，调用 [DocumentTextExtractor](../sayhi-agent-tools/src/main/java/dev/sayhi/agent/tools/document/DocumentTextExtractor.java) 提取文字。文件名和原始字节摘要参与请求去重。相同 `requestId` 变更文件后再次提交会返回 HTTP 409。

每轮只授权读取该话题相同版本、本轮及以前的附件。待审批和已驳回的材料不会进入模型的附件列表。Hub 将正文路径列在角色消息中，提示先读本轮资料，历史附件按需读取。Pi 对附件只开放 `read` 和 `grep`，不会将整个存储目录开放给模型。角色之间只交接公开问答，不共享私有会话文件。

Worker 仅启用 Pi 的 `read`、`grep`、`find`、`ls`。发送需求前会检查[路径限制扩展](../sayhi-agent-tools/src/main/resources/pi/read-scope.mjs)是否已加载。它限制工具接收的路径范围，不能代替操作系统级隔离。请仅在受信任的环境里运行。
