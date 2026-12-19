# SayHi AI

> 给每个软件项目配备一支专属的 AI 团队。

SayHi AI 用 Spring Boot 和 Pi 组织有源码依据的群聊评审。产品经理、后端工程师和 QA 在同一个话题里交换意见、点名提问、答疑，最后由产品经理汇总决策和验收条件。你可以继续追问任一角色，查看各次发言、工具记录与 token 用量。

同一项目、同一环境的多个业务实例共用一个常驻的 **Project Agent Hub（项目智能体中心）**。Hub 管理角色、任务、会话和用量，轮到某个角色发言才启动 Pi，发言结束就释放进程。业务应用可以通过 HTTP 或可选的 Spring Boot Starter 提交任务。

[飞书接入](docs/feishu.md) · [长期记忆与自主任务](docs/autonomy.md) · [多项目平台](docs/platform.md) · [模块与接口](docs/modules.md) · [运行配置](deploy/README.md) · [角色定义](sayhi-agents/) · [群聊请求](examples/discuss.json)

## 第一次运行

准备 JDK 21、Maven 3.9 和 Node.js 22.19 或更高版本。项目通过 npm 锁定 Pi 1.10.0。自带的笔记示例可以从源码压缩包直接启动，无需外部仓库。

在项目根目录执行以下命令。已有 Pi 登录和默认模型时，可以跳过第一行。

```bash
./pi-login.command
./start.command
```

登录时在 Pi 里依次执行 `/login`、`/model`，选择模型，再用 `/quit` 退出。脚本使用 zsh。也可以按[手动启动步骤](deploy/README.md)运行。

打开 [SayHi AI 本机工作页](http://127.0.0.1:8098/)，点击 **填入「只看收藏」示例**。此时可以先阅读需求和[笔记查询代码](examples/notes/src/main/java/dev/sayhi/notes/NoteService.java)。

> 笔记列表新增「只看收藏」开关。开启时应看到所有已收藏笔记，但不能打破当前列表的搜索和归档规则。请产品、后端、QA 相互核对「所有」的边界、取消收藏后的列表行为和排序，必要时向能核实的角色提问，最后给出评审结论和可验收的场景。

新话题默认选择 **群聊评审**。点击「发送」，在工作页查看谁在发言、问题交给了谁、每个角色用了多少 token。点击问题旁的「查看答复」可以跳到对应发言。按 Ctrl+C 停止服务。

## 让 SayHi AI 评审自己的源码

需要从一条文字需求推进到代码与 PR 时，先按[开发工作台指南](docs/workbench.md)设置本机文件范围和预算。进入项目页的 **开发工作台**，可查看角色讨论和用量、按具体版本批准代码、推送候选并跟踪 PR。默认不开启，普通项目会话仍为只读。

在本仓库根目录执行 `./start.command --self`，打开 [Hub 工作页](http://127.0.0.1:8098/)。选择「自主协作」提出一个需要拆解的问题，例如「从真实代码核对断点恢复和审批边界，给出改动清单与验收条件」。启动时会为当前工作区的源码和角色资料生成只读快照，包含符合清单的未提交文件。改完代码后重启以更新快照。自评数据默认单独保存在 `.local/self/`。

需要从评审推进到开发时，可以再按 [本机交接指南](docs/collaboration.md) 依次使用 Kun 和 Claude Code。评审和实施分别授权，实施改动先落在独立副本。

在仓库根目录用 `node scripts/handoff-report.mjs "$RUN_ID"` [核对本机各阶段](docs/collaboration.md#只读交接报告)。命令只读已有文件，不会调用模型。需要查看公开发言时再加 `--dialogue`。

同一轮交接有进程互斥和发起记录。超时后请先[核对回执并恢复](docs/collaboration.md#中断后恢复交接)，避免重复发送。收到有效成功回执但缺少交接正文时，可以离线补齐。

自评开发时，可在 Claude Code 完成实施后执行 `node scripts/handoff-git.mjs "$RUN_ID" prepare`，将改动导入单独的 Git 工作树。核对补丁并编译后，按[候选分支与本地合并](docs/development.md)批准具体版本。默认不推送。

也可以用一份本机作业单[从需求走到 GitHub PR](docs/automation.md)。`node scripts/develop.mjs start .local/brief.json` 发起三方协作，`node scripts/develop.mjs "$JOB" resume --to-review` 继续到候选补丁。实际补丁复核、批准编译、推分支和创建 PR 分别执行。未确认的模型请求不会自动重发。

## 四种协作方式

| 工作页 | API 类型 | 一次提交的执行过程 |
| --- | --- | --- |
| 群聊评审 | `DISCUSS` | 产品、后端、QA 各发言一次，按实际问题邀请同伴答复，最后产品汇总 |
| 自主协作 | `COLLAB` | 产品拆任务，各角色按依赖执行或请求协助，需要用户决定时暂停，补答后继续，最后产品汇总 |
| 顺序评审 | `REVIEW` | 产品 → 后端 → QA，各发言一次 |
| 单个角色 | `ASK` | 指定 `pm`、`backend` 或 `qa` 单独回答 |

群聊中，角色可以通过 `ask_peer` 向另一人提问。Hub 按提问顺序派发，收到问题的角色可以继续追问。没有待答问题时直接汇总。默认最多 6 次额外答疑，完整评审共 4 至 10 次发言。一次发言可能包含多次模型响应和工具调用，发言次数不等于模型调用次数。

讨论过程中可点 **提前汇总**。三人首轮和已开始的发言会完成，剩余问题列为待确认。最终结论包括推进建议、共识与分歧、实施建议、验收条件和待确认事项。任务失败或中断时保留已完成的发言，页面会标明状态。

自主协作可用 `SAYHI_COLLAB_PARALLELISM=2 ./start.command --self` 让不同角色[并行处理独立任务](docs/collaboration.md#并行处理独立任务)。默认串行。设置了本轮或项目 Token 限额时仍按串行处理。

提交有误时，原提交人或管理员可在审批或排队阶段点击 **撤回待执行任务**。运行中点击 **停止本轮**，已开始的步骤会继续到收尾，期间可能继续消耗 Token。Hub 不会再启动后续步骤。已中断的任务可在新话题中打开可编辑草稿，重新选择附件并确认发送。详见[撤回与续办](docs/collaboration.md#撤回与续办)。

想控制一次评审的开销，可以填写 **本轮 Token 软上限**。每步开始前检查，当前发言可能超出上限，已完成内容仍可下载。留空沿用 Hub 设置，默认不限。工作页与报告会区分暂计、已确认和未完整记录的用量。[查看计量口径与设置](docs/collaboration.md#每轮软上限)。

管理员可打开 **审计**，按项目或任务核对审批、执行、停止和恢复记录。托管 Hub 在每次分配步骤前重新确认提交身份和项目政策。[查看鉴权与审计说明](docs/platform.md#任务审计)。

## 在飞书群里讨论

先在飞书创建企业自建应用并开启机器人能力，再运行 `./start.command --feishu`。首次把群 ID 和用户 Open ID 留空，保存长连接订阅、发布应用、拉机器人入群后，使用 `@机器人 /绑定信息` 在本机取得 ID，重启并填入。详见[飞书配置与群指令](docs/feishu.md)。

```text
@项目机器人 /帮助
@项目机器人 /新话题 收藏列表增加筛选开关，请产品、后端和 QA 一起评审。
@项目机器人 /后端 如何处理分页？
@项目机器人 /汇总
```

一个项目使用一个机器人，产品、后端和 QA 的发言分别标明角色。消息直接进入本项目的 Hub。默认只启用本机工作页，飞书和自动触发都需要显式配置。

启用[飞书开发指令](docs/feishu.md#从群聊发起自动开发)后，群里可用 `@机器人 /开发 需求` 发起任务。用 `/开发讨论`、`/代码变更` 和 `/跟踪PR` 查看同一任务。代码审批绑定具体版本，推送和 PR 创建需管理员在 Web 工作台确认。

## 长期记忆与自主任务

在工作页打开「Hub 设置 · 记忆与任务」。确认后的群聊结论可以存为项目或单角色记忆。按需配置心跳巡检、Cron 定时和外部事件。每次触发沿用队列、只读工具、报告和 Token 统计。规则默认停用，启用后会使用模型额度。见[配置示例与数据范围](docs/autonomy.md)。

## 可选的多项目管理平台

默认 `SAYHI_MODE=standalone`，单个 Hub 可以独立工作。需要统一管理、服务发现、鉴权、审批或费用估算时，先停止独立实例，再用下面的命令一起启动平台和托管 Hub。从旧版升级时，请先查看[配置与数据迁移说明](deploy/README.md#从旧版升级到-hub)。

```bash
./start-platform.command --with-hub
```

打开 [SayHi AI 管理平台](http://127.0.0.1:8099/)，等待项目自动登记。点击 **进入会话** 即可沿用原话题。想先看审批流程，在项目设置里将「群聊评审、顺序评审与自主协作」改为 **审批后执行**，然后从项目工作页提交 PRD。

托管模式下，工作页和 Starter 从 Platform 获取项目授权，再直接连接 Hub 读写业务内容。Bot 仍在 Hub 内收发消息。给飞书或自主任务配置[身份绑定](docs/platform.md#外部身份绑定)后，可用 `./start-platform.command --with-hub --feishu` 启动。参阅[平台架构和配置](docs/platform.md)。

## 上传 PRD 并继续对话

1. 点击「附件」或把[示例 PRD](examples/notes-prd.md) 拖到工作页。点击文件名可预览提取的正文，点击 × 可移除。预览在本机完成，不创建任务。
2. 输入具体问题，或只发送附件。只发附件时，Hub 会请角色梳理需求、风险与待确认的问题。
3. 在同一话题继续输入，页面会保留最近选择的角色或评审模式。点击某条回复旁的「追问」可以切到该角色。新问题和回复会依次追加，向上滚动可查看历史。
4. 点击「下载整段对话」保存整段问答和每轮用量。需要查看某一轮的实际输入、工具调用和 token 详情时，打开「本轮报告」。讨论其他需求时再点「新建话题」。

支持 DOCX、文字型 PDF、UTF-8 编码的 Markdown、TXT 和 CSV。每轮最多 5 个文件，单个不超过 10 MB、正文不超过 50 万字符，合计不超过 20 MB。只提取文字，不解析图片或扫描件。上传后同一话题、同一版本中的角色可以继续引用正文。

**数据边界**　发送后，Pi 会把需求、角色资料和按需读取的附件正文、代码片段交给你选择的模型，可能消耗额度。只使用你有权提供给该模型的资料。默认的 `.local/` 保存本机记录，请勿公开。

## 跨话题找任务

打开工作页「项目任务」，筛选待补答、待审批、排队中、运行中、已中断或失败的任务。选择「打开原轮」在新标签页查看该轮的最新状态和可用操作。原页面的草稿、附件和预算输入会保留。已完成的任务仍在「历史话题」中。

独立 Hub 的「本机提交」包括共享 `local` 身份提交的任务。托管 Hub 的「我提交的」按当前账号筛选。审批、补答、撤回仍需分别鉴权。详见[项目任务与分页](docs/modules.md#项目任务与分页)。

## 查看项目 Token 用量

点击「Token 用量」，选择北京时间的起止时间和提交范围。默认查看今天，每次最多 31 天。按角色、供应商、实际模型与计量状态查看跨话题汇总。点击「下载本次 JSON」保存当前结果。下载不会重新查询，模型仍在运行时两处的数字也能对上。

已确认 Token 只计最终回执。暂计、不完整和历史来源未知的记录另列，未发送的步骤只计次数。这里只统计 Hub 管理的 Pi 步骤，Kun 和 Claude Code 可在[本机交接报告](docs/collaboration.md#只读交接报告)核对。参阅[用量协议与 SDK](docs/modules.md#跨话题用量)。

## 使用 HTTP 提交

以下示例用于本机独立模式。托管模式请先按[直连协议](docs/platform.md#直连协议)取得短期项目凭据。

```bash
curl -sS -H 'Content-Type: application/json' \
  --data-binary @examples/discuss.json http://127.0.0.1:8098/api/v1/runs
```

受理后返回 HTTP 202。用返回的 `statusUrl` 查询进度，用 `threadId` 继续对话。重复提交同一份示例会返回原任务。需要重新评审时，换一个 `requestId`。

用实际的任务编号替换下面的 `<runId>`。任务详情中的 `steps[].turn` 保存提问和答复关系，`discussion.conclusion` 是最终评审结论。

```bash
curl -sS 'http://127.0.0.1:8098/api/v1/runs/<runId>'
# 如需提前结束答疑，在群聊运行期间调用
curl -sS -X POST 'http://127.0.0.1:8098/api/v1/runs/<runId>/summarize'
```

带附件时使用 multipart 表单，`request` 是 JSON，多个文件重复传入 `files`。

```bash
curl -sS -F 'request={"requestId":"notes-prd-discuss-001","type":"DISCUSS","message":"请三方讨论验收条件和技术风险"};type=application/json' \
  -F 'files=@examples/notes-prd.md' http://127.0.0.1:8098/api/v1/runs
```

## 从 Spring Boot 应用调用

在 `sayhi-ai` 根目录执行 `mvn -DskipTests -pl sayhi-agent-spring-boot-starter -am install`，再在调用方引入 Starter。

```xml
<dependency>
    <groupId>dev.sayhi</groupId>
    <artifactId>sayhi-agent-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

```yaml
sayhi:
  agent:
    enabled: true
    endpoint: http://127.0.0.1:8098
```

注入 `ProjectAgentClient` 后即可提交。上例使用独立 Hub，托管模式使用[平台项目地址和账号令牌](docs/platform.md#从业务应用调用)。调用方无需启动 Pi 进程。

```java
var request = new SubmitRunRequest(eventId, null, RunType.DISCUSS, null, requirement);
RunAccepted accepted = client.submit(request);
RunDetail current = client.getRun(accepted.runId());
```

提交后异步执行。运行中可以调用 `client.requestSummary(accepted.runId())` 提前汇总。任务成功后重新读取详情，通过 `current.discussion().conclusion()` 获取结论。

撤回排队或待审批任务时使用 `client.cancel(current)`，停止运行中任务时使用 `client.stop(current)`，都传入用户确认时看到的详情。停止回执为 `RUNNING` 表示正在收尾。自主协作在等待确认时，可调用 `client.answerQuestion(runId, questionId, answer)` 补答或 `client.terminate(runId, questionId)` 终止。

使用 `client.runs(true, RunStatus.WAITING_USER, null, 20)` 查看当前提交人待补答的任务。把第一个参数改为 `false` 可查看项目的所有来源。

同一话题追加 PRD 并交给产品经理时，沿用前一轮返回的 `threadId`，给新消息分配独立的 `requestId`。

```java
var followUp = new SubmitRunRequest(nextEventId, accepted.threadId(), RunType.ASK, "pm",
        "结合刚才的讨论和附件，列出还需要确认的条件。");
client.submit(followUp, List.of(Path.of("examples/notes-prd.md")));
```

[Java 客户端示例](examples/ReviewClient.java)展示了如何读取任务和会话。构建完成后运行 `./scripts/example.command <runId>` 查询已有任务。给成功的评审追加参数 `ask` 会向后端角色提交一次复核，使用模型额度。

示例还支持两种只读查询。默认访问 `http://127.0.0.1:8098`，可通过 `SAYHI_AGENT_ENDPOINT` 指定 Hub 或托管项目地址。

```bash
./scripts/example.command tasks       # 最新 20 条项目任务
./scripts/example.command usage       # 最近 24 小时的 Pi 用量
# 指定北京时间范围，结束时刻不包含在内
./scripts/example.command usage 2026-06-01T00:00:00+08:00 2026-06-02T00:00:00+08:00
```

## 项目结构

根目录聚合八个 Maven 模块，另有一份可以直接编辑的角色资料。只启动 [AgentHubApplication](sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/AgentHubApplication.java) 即可使用单项目工作页和 HTTP 接口。Worker、Tools、Bot 和 Web 都随 Hub 加载。集中管理时另启 [AgentPlatformApplication](sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/AgentPlatformApplication.java)。

| 目录 | 职责 |
| --- | --- |
| [sayhi-agents](sayhi-agents/) | 示例项目说明、术语、评审约定和三个角色的 Markdown 定义 |
| [sayhi-agent-api](sayhi-agent-api/) | 请求、任务、话题、会话和用量的数据结构 |
| [sayhi-agent-spring-boot-starter](sayhi-agent-spring-boot-starter/) | 可按配置启用的 HTTP 客户端 |
| [sayhi-agent-hub](sayhi-agent-hub/) | 独立或托管运行，负责项目会话、群聊编排、记忆、任务调度与报告 |
| [sayhi-agent-worker](sayhi-agent-worker/) | 执行单个角色步骤，管理工作区、Pi 进程、RPC、执行记录和用量采集 |
| [sayhi-agent-tools](sayhi-agent-tools/) | Git 只读导出、文档正文提取、Pi 工具访问范围、内容摘要与脱敏 |
| [sayhi-agent-bot](sayhi-agent-bot/) | 飞书长连接、群指令、按角色回复和通知 |
| [sayhi-agent-web](sayhi-agent-web/) | 平台管理页、项目工作页、脚本、样式和离线 HTML 报告模板 |
| [sayhi-agent-platform](sayhi-agent-platform/) | 项目登记、服务发现、鉴权、角色和模型策略、审批、用量与成本估算 |
| [examples](examples/) | 笔记应用源码、请求样例和 Java 调用方 |

要替换笔记示例，请参阅[接入自己的项目](deploy/README.md#接入自己的项目)。当前版本在同一台机器运行服务，只开放只读评审工具。
