# SayHi AI · Agent 管理平台

[平台入口](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/AgentPlatformApplication.java) · [管理页](../sayhi-agent-web/src/main/resources/platform/) · [平台配置](../sayhi-agent-platform/src/main/resources/application.yml) · [单项目运行说明](../deploy/README.md)

## 先接入一个项目

使用 JDK 21 和 Maven 3.9。运行 Hub 的机器还需要 Node.js 和 Pi，首次登录见[项目首页](../README.md#第一次运行)。已有数据请先阅读[升级说明](../deploy/README.md#从旧版升级到-hub)。切换模式时保持项目标识、环境和数据目录，先停止原有 Hub，避免同一数据目录被两个进程占用。

| 场景 | 项目根目录中的命令 |
| --- | --- |
| 单项目，独立运行 | `./start.command` |
| 独立运行并连接项目机器人 | `./start.command --feishu` |
| 托管运行，联合启动 Platform 和一个 Hub | `./start-platform.command --with-hub` |
| 托管运行并启用飞书 | `./start-platform.command --with-hub --feishu` |
| 只启动平台，连接已配置好服务令牌的托管 Hub | `./start-platform.command` |

1. 先用 `./start-platform.command --with-hub`。脚本设置 `SAYHI_MODE=managed`，未指定服务令牌时为两个进程临时生成同一份。无需把凭据写到仓库。
2. 打开[管理页](http://127.0.0.1:8099/)。托管 Hub 启动后自动登记，默认项目为 `notes-demo~local`。如果两个服务启动时间不同，稍等约 15 秒再刷新。默认的独立 Hub 不参与登记。
3. 在「项目与角色 → 设置」中选择角色和模型。默认问答和评审均直接执行。需要人工确认时，将对应流程改为「审批后执行」。
4. 点击「进入会话」，在工作页提交[示例 PRD](../examples/notes-prd.md)。也可以完成[飞书接入](feishu.md)及[身份绑定](#外部身份绑定)后在群里 @ 机器人。待审批期间材料保存在 Hub，Pi 尚未启动。
5. 在「任务审批」检查需求、附件、版本和模型。选择「通过并排队」会使用模型额度，驳回需要填写原因。从原话题查看发言、下载对话，在「Token 与成本」中按项目和角色核对用量。

## 协作方式

```mermaid
flowchart LR
    F[飞书群] <--> B[本项目 Bot]
    B <--> H[项目 Hub 8098]
    W[工作页 / Starter] -->|需求、附件、会话、报告| H
    W -->|登录、发现、审批| P[Platform 8099]
    H -->|登记、身份与操作授权| P
    P -->|短期授权、审批决定、统计查询| H
    P --> C[(项目策略与价格)]
    H --> D[(会话、记忆、规则、用量)]
    H --> R[Worker 按需启动 Pi]
```

- **独立模式**下 Hub 管理本项目入口、飞书白名单、规则、任务、资料与会话，直接在本机处理请求，无需 Platform。
- **托管模式**保留原有业务路径。每次提交仅用项目、来源身份、任务类型和角色向 Platform 查询执行策略。Platform 管理项目登记、账号、角色、模型、审批与单价。Hub 复核项目、角色版本、模型白名单和预算。需求、聊天内容、任务标题、附件和报告均由客户端向 Hub 直接读写。
- **平台可见的数据**包括项目和环境、角色及版本、执行状态、任务和话题 ID、提交身份、审批意见及用量。项目概览只提供编号作为标题占位，页面另向 Hub 请求真实标题。平台数据库持久化项目设置、解除登记记录与单价。
- **平台离线**时托管 Hub 保留已经放行的 Pi 步骤。需要再次授权时，Hub 停止派发，收齐在途回执后将任务标为中断。待审批任务继续等待。已签发的项目凭据可用于普通短期读取，最长 3 分钟。审计查询需要在线确认管理员权限，Hub 重启后需重新取得凭据。

## 审批与协作

已启用[自动开发工作台](workbench.md)时，项目的讨论审批与代码审批分开。工作台直接向 Hub 发送需求、获取差异和提交决策，Hub 在执行前向平台复核账户、项目权限和审批条件。跨项目发现得到的凭据不含代码审批和发布权限。

```mermaid
stateDiagram-v2
    [*] --> PENDING_APPROVAL : 需要审批
    [*] --> QUEUED : 直接执行
    PENDING_APPROVAL --> REJECTED : 驳回并说明原因
    PENDING_APPROVAL --> QUEUED : 批准原任务
    QUEUED --> RUNNING : Hub 领取
    QUEUED --> INTERRUPTED : 版本已变化
    RUNNING --> SUCCEEDED
    RUNNING --> FAILED
    RUNNING --> INTERRUPTED
```

- `ASK` 使用指定角色，遵循单角色问答策略。`REVIEW` 固定按产品经理、后端、QA 顺序交接。`DISCUSS` 支持[三人群聊、互相提问和汇总](modules.md#群聊如何决定下一位发言人)。`COLLAB` 支持[拆解、委派和人工补答](collaboration.md)。三种多人模式共用 `reviewMode` 和模型设置，停用任一必需角色都会阻止多人模式。需要审批的协作轮若缺少用户决定，Hub 会保留问题并中断本轮。请另开话题补充需求并重新提交审批。
- 群聊按整次任务审批。详情页显示额外答疑上限、各角色的累计用量与最终结论。在启用评审的项目中，有提交权限的成员可以从原话题请求提前汇总。直连 Hub 的接口为 `POST /api/v1/runs/{runId}/summarize`。
- 审批使用原 `runId`。同一项目环境下重试沿用原 `requestId`，相同请求只对应一个任务。审批通过前不能继续向同一话题提交或关闭话题。驳回后可以追问，驳回的附件不进入模型上下文。
- 项目设置可固定本次批准的角色资料版本。角色 Markdown 仍由资料仓库管理。运行前会核对代码、角色与执行配置。等待审批期间执行版本发生变化，需驳回原任务后按新版本提交。
- `SAYHI_ALLOWED_MODELS` 是 Hub 允许选择的逗号分隔模型标识，格式为 `provider/model`。各角色已配置的模型也会进入允许列表。平台能选择允许范围内的模型，不能写入模型密钥。未覆盖时使用 Hub 的角色配置或 Pi 当前默认模型。需要确定的模型版本时请显式配置。
- 平台按任务保存模型覆盖设置，排队后修改项目设置只影响之后的提交。模型覆盖设置变化会改变该项目话题的执行配置指纹，后续角色建立新的 Pi 会话，旧问答仍可查看。
- **暂停** 阻止所有托管入口提交和批准新任务，保留历史查询及驳回能力。**解除登记** 移除项目设置并阻止自动重新登记，保留 Hub、历史与在途任务。重新登记后请重新设置审批和模型策略。**停止 Hub** 会中断执行，重启后保留已完成步骤。

## 外部身份绑定

独立模式配置[飞书群和成员名单](feishu.md)即可。托管模式还要明确授权飞书发送者和[自主任务](autonomy.md)。即使在无登录的本机模式，外部身份也必须配置绑定。

Platform 启动时可选加载 `.local/platform-private.yml`，目录相对项目根目录，已排除版本控制。下面是仅供本机体验的最小示例。改成该应用下真实的 Open ID，按需保留规则名称，重启 Platform。匹配方式为项目键和身份精确匹配。不要在此处填写飞书 App Secret。

```yaml
sayhi:
  platform:
    bindings:
      - project: "notes-demo~local"
        subject: "feishu:ou_REPLACE_ME"
        account: admin
      - project: "notes-demo~local"
        subject: "job:weekly-check"
        account: admin
      - project: "notes-demo~local"
        subject: "event:build-failure"
        account: admin
```

| 外部身份 | 来源与用途 |
| --- | --- |
| `feishu:ou_…` | 已经过应用、群和成员检查的发送者，使用 `/绑定信息` 查看 |
| `job:规则名` | 心跳、Cron |
| `event:规则名` | 已校验事件密钥的外部事件 |
| `hub:来源项目键` | 显式允许某个已登记 Hub 发现目标 Hub，按绑定账号取得非管理员项目凭据 |

绑定将外部身份限制在相应操作里，飞书没有修改项目设置或批准任务的指令。审计保留原发起身份。多人场景建议绑定有目标项目权限的 MEMBER 账号。取消群成员的调用权限时同步移除 Hub 的允许列表和平台绑定。

## 访问权限

不设置 `SAYHI_PLATFORM_ADMIN_TOKEN` 时，平台为本机单人模式，打开页面即为管理员。多人配置时使用独立的管理员令牌和账号令牌。Hub 服务令牌只用于 Hub 与 Platform 之间，不交给浏览器、机器人用户或业务应用。当前版本只支持同一台机器上的回环访问，请勿把这些端口转发到公网。

| 身份 | 查看授权项目全部会话、附件、报告 | 发起任务、关闭话题 | 批准或驳回 | 项目与价格设置 |
| --- | --- | --- | --- | --- |
| ADMIN 管理员 | 全部 | 可以 | 可以 | 可以 |
| MEMBER 项目成员 | 可以 | 可以 | 不可 | 不可 |
| REVIEWER 审批人 | 可以 | 不可 | 可以 | 不可 |
| VIEWER 只读用户 | 可以 | 不可 | 不可 | 不可 |

授权粒度是项目和环境，项目内所有话题对该项目获授权的账号可见。默认允许管理员自行提交并审批。需要分开经办人和审批人时，在 Hub 设置 `SAYHI_SEPARATE_APPROVER=true`，为两方分别配置 MEMBER 和 REVIEWER。此时批准人不能与提交时绑定的账号相同，驳回仍允许。只使用本机单管理员时请保留默认设置。

在本机私有环境提供 `SAYHI_PLATFORM_ADMIN_TOKEN`、`SAYHI_MEMBER_TOKEN`、`SAYHI_REVIEWER_TOKEN`，将以下片段合入同一个 `sayhi.platform` 节点，并把对应的 `bindings[].account` 改为 `developer`。账号令牌不能重复。

```yaml
sayhi:
  platform:
    accounts:
      - name: developer
        role: MEMBER
        token: "${SAYHI_MEMBER_TOKEN}"
        projects: ["notes-demo~local"]
      - name: reviewer
        role: REVIEWER
        token: "${SAYHI_REVIEWER_TOKEN}"
        projects: ["notes-demo~local"]
```

## 同一台电脑管理多个项目

为各 Hub 配置不同的端口、项目环境、数据目录和服务令牌。每个服务令牌至少 32 字符。每个接入飞书的项目分别使用自己的应用。给 Platform 配置所有端口对应的令牌，各 Hub 只获得自己的一份。平台通过 `SAYHI_HUB_PORT` 和 `SAYHI_HUB_TOKEN` 读取默认 Hub，额外端口通过私有配置中的 `hub-tokens` 设置。

```yaml
sayhi:
  platform:
    hub-tokens:
      8098: "${SAYHI_FIRST_HUB_TOKEN}"
      8100: "${SAYHI_SECOND_HUB_TOKEN}"
```

先安装 Pi 并在根目录完成 `mvn -B -ntp -DskipTests package`。为平台终端注入两份独立令牌。两个 Hub 终端分别把对应令牌放进各自进程的 `SAYHI_HUB_TOKEN`，再按下列示例启动。实际项目的两个 Git 目录参阅[接入自己的项目](../deploy/README.md#接入自己的项目)。

```bash
# 平台
./start-platform.command

# 第一个 Hub
SAYHI_MODE=managed java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar

# 第二个 Hub
SAYHI_MODE=managed SAYHI_PROJECT_ID=notes-team SAYHI_ENVIRONMENT=dev \
SAYHI_HUB_PORT=8100 SAYHI_DATA_DIR="$PWD/.local/notes-team-dev" \
java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar
```

默认 Platform 地址由 `SAYHI_PLATFORM_PORT` 决定，也可以在 Hub 上用 `SAYHI_PLATFORM_ENDPOINT` 设置形如 `http://127.0.0.1:8099` 的本机地址。端口变更需管理员在项目设置里确认。解除登记后由管理员点击「接入项目」重新登记，并重新设置执行策略。

在 IDEA 中启动时，分别运行 `AgentHubApplication` 与 `AgentPlatformApplication`，两者工作目录均设为 `$PROJECT_DIR$`。使用上面相同的环境变量。

## 直连协议

以 `notes-demo~local` 为例。应用代码优先使用配套 Starter。自行调用 HTTP 时按下面的顺序操作。

1. 向平台 `POST /projects/notes-demo~local/access`，账号模式使用登录会话或账号的 `Authorization: Bearer …`。请求无需传业务正文。
2. 响应包含 `projectKey`、`port`、`grant.token`、`grant.expiresAt`（毫秒时间戳）。凭据由目标 Hub 随机签发，在本机内存中保存 3 分钟。校验项目键后，用 `http://127.0.0.1:{port}/api/v1` 作为[项目接口](modules.md#http-接口)前缀。每次带上 `X-SayHi-Project: notes-demo~local` 和 `Authorization: Bearer <grant.token>`。账号令牌只发给平台。不要把凭据拼到 URL。
3. 读取任务、报告、标题、会话和附件都走 Hub。凭据过期或 Hub 重启后重新申请，重试同一业务操作需保持 `requestId` 不变。审批决定仍发给平台下表的专属接口。旧客户端通过平台 `/projects/{key}/api/v1` 转发业务请求的方式已移除。

Hub 用服务令牌和 `X-SayHi-Project` 调用 Platform 的 `POST /api/hubs/{port}/register`、`/policy`、`/discover/{target}`（后两项同前缀）。目标项目未显式绑定来源时，跨项目发现被拒绝。Platform 通过 Hub 的 `/api/v1/control` 读取项目身份、汇总、任务类型及角色，签发项目凭据并送达审批决定。该入口不接收评审正文或文件。

## 从业务应用调用

从项目设置中复制 Starter 接入地址，使用配套版本的 `sayhi-agent-spring-boot-starter`。它会向 Platform 获取项目地址和短期凭据，再直连 Hub 上传材料、提交任务、读取报告。账号模式使用有权限的成员令牌，业务程序无需持有服务令牌。

```yaml
sayhi:
  agent:
    enabled: true
    endpoint: http://127.0.0.1:8099/projects/notes-demo~local
    token: "${SAYHI_MEMBER_TOKEN:}"
```

首次提交可以省略 `threadId`。需要审批时，接收结果为 HTTP 202 和 `PENDING_APPROVAL`。客户端应继续查询原任务，不能为等待审批的同一轮再次生成 `requestId`。跨轮追问时沿用 `threadId` 并生成新的 `requestId`。状态 `REJECTED` 表示本轮已结束，没有执行模型。

## 用量与存储

价格以美元 / 百万 Token 录入。按模型实际记录的供应商和名称匹配，按步骤增量分别计算输入、输出、缓存读取和缓存写入四项，再除以一百万。未定价部分单独列出，调价会重算历史估算值。实际费用以供应商结算为准。使用订阅额度时也可只查看 Token。

项目累计 Token 上限在提交、审批通过和每批步骤放行前检查，0 表示不限。覆盖所属 Hub 当前项目与环境的全部历史步骤，包含普通输入、输出和缓存读写。项目或本轮限额生效时，协作按单步放行。已经放行的步骤可超额，未确认的用量只计已记录值。独立的外部开发客户端另计。

| 配置 | 默认值或用途 |
| --- | --- |
| `SAYHI_PLATFORM_PORT` | `8099` |
| `SAYHI_PLATFORM_DATA_DIR` | `.local/platform`，默认 H2 文件库 |
| `SAYHI_HUB_PORT` | `8098` |
| `SAYHI_ENVIRONMENT` | `local` |
| `SAYHI_DATA_DIR` | 默认 `.local`，每个额外 Hub 必须另设数据目录 |
| `SAYHI_ALLOWED_MODELS` | Hub 额外允许的模型列表，用逗号分隔 |

平台可单独使用 `mysql` 配置，给平台进程提供 `SAYHI_PLATFORM_DB_URL`、`SAYHI_PLATFORM_DB_USER` 和 `SAYHI_PLATFORM_DB_PASSWORD`，见[数据库配置](../sayhi-agent-platform/src/main/resources/application-mysql.yml)和[表结构](../sayhi-agent-platform/src/main/resources/schema.sql)。平台和各 Hub 分别保管自己的数据库，不需要共享数据表。

## 平台接口

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/api/platform/login`、`/api/platform/logout` | 登录和退出 |
| GET | `/api/platform/me` | 当前身份、权限及项目范围 |
| GET / POST | `/api/platform/projects` | 列出可见项目或提交 `{"port":8098,"name":"笔记示例"}` 登记 |
| PUT / DELETE | `/api/platform/projects/{key}` | 更新设置或解除登记 |
| GET | `/api/platform/projects/{key}/overview` | 角色与版本、任务摘要、增量用量和费用估算 |
| GET / PUT | `/api/platform/prices` | 查询或保存单价 |
| GET | `/projects/{key}` | 在平台内打开项目工作页 |
| POST | `/projects/{key}/api/v1/runs/{runId}/decision` | 提交 `{"approve":true,"note":"范围已确认"}`，驳回时 `approve` 为 `false` 且需填写原因 |
| POST | `/projects/{key}/access` | 获取 Hub 端口和短期项目凭据 |

主要实现见 [HubDirectory](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/gateway/HubDirectory.java)、[ProjectGateway](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/gateway/ProjectGateway.java)、[HubAuthority](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/control/HubAuthority.java) 和 [浏览器直连代码](../sayhi-agent-web/src/main/resources/static/direct.js)。

## 任务审计

在 Hub 工作页点 **审计** 查看当前项目环境的操作，也可以从每轮的 **操作记录** 直接筛选。列表按编号倒序显示，支持加载更早的记录、下载当前已显示的 JSON。托管模式只对 Platform 的 ADMIN 开放。每次查询先经 Hub 的项目凭据检查，再由 Platform 在线确认项目和管理员身份。独立模式按当前本机管理员处理。

```http
GET /api/v1/audit?limit=40
GET /api/v1/audit?runId=<任务编号>&before=<上页的nextBefore>&limit=40
```

Java SDK 调用 `client.audit(runId, before, limit)`。项目视图省略 runId，首页省略 before，每页 1 至 200 条，默认 50 条。后续请求保持同样筛选条件，传上页的 `nextBefore`。值为 null 表示读完。刷新可查看新提交的记录。

每个操作与对应状态在同一事务内保存。重复的停止、补答、提交不会产生第二次成功记录。查询只提供事件序号、任务号、时间、动作、操作者、当时的任务状态、步骤号和原因码。操作者可能是外部身份、角色或 Hub。下载后按项目权限保存。流水不含需求、模型答复、审批意见、附件或凭据。历史数据不补记。失败回滚和被拒绝的 HTTP 请求不会留作成功操作。这是本机数据库中的业务记录，有数据库写权限的人仍可改动。

### 分配步骤前的检查

- 提交时固定原始来源、来源 ID 和绑定账户。撤回、停止与终止允许原绑定的提交账户或管理员操作。已批准的任务仍然按提交身份执行。审批决定由 Platform 根据已登录的 ADMIN 或 REVIEWER 生成，客户端不能传审批人。
- ASK、REVIEW、DISCUSS 每步前复核。COLLAB 在拆解、每批分派和汇总前复核，同批复用一次多人策略。Platform 会检查项目、流程、提交权限和所需角色。服务间不传需求和源码。远程复核后，Hub 在短事务中核对领取号、停止标记和最新用量。平台复核与本机提交之间仍存在时间差。
- 权限撤销、绑定变化、审批条件不满足或版本变化记为 `POLICY_CHANGED`，平台不可用记为 `POLICY_UNAVAILABLE`，项目累计用量触顶记为 `PROJECT_TOKEN_LIMIT_REACHED`。在途步骤保留可确认的用量。旧托管任务缺少来源信息时不能继续执行，请核对后重新提交。
- Hub 启动时逐轮处理上次仍在执行的任务，记录 `RECOVER`。已请求停止的任务转为取消，其他任务转为中断。保留已确认用量，未结算的在途请求标记为不完整，不自动重发。
