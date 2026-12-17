# SayHi AI · Agent 管理平台

[平台入口](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/AgentPlatformApplication.java) · [管理页](../sayhi-agent-web/src/main/resources/platform/) · [平台配置](../sayhi-agent-platform/src/main/resources/application.yml) · [单项目运行说明](../deploy/README.md)

## 先接入一个项目

已有旧版数据时，请先完成[配置与数据迁移](../deploy/README.md#从旧版升级到-hub)，再一起更新平台和 Hub。保留原来的项目标识、环境和数据目录，以便继续使用之前的话题、会话和附件。

| 场景 | 项目根目录中的命令 |
| --- | --- |
| Hub 已在运行，只启动平台 | `./start-platform.command` |
| 首次体验，同时启动平台和一个 Hub | `./start-platform.command --with-hub` |
| 仅运行原来的单项目工作页 | `./start.command` |

单独构建平台只需要 JDK 21 和 Maven 3.9。执行 Agent 的机器还要安装 Node.js 和 Pi，首次登录见[项目首页](../README.md#第一次运行)。平台和 Hub 默认都只接受本机访问。

1. 打开 [管理页](http://127.0.0.1:8099/)，点击 **接入项目**，输入 `8098`。系统向 Hub 读取真实的项目、环境、角色与资料版本。默认示例标识为 `notes-demo~local`。
2. 在 **项目与角色 → 设置** 中选择角色和模型。默认单角色问答与三角色评审均直接执行。需要人工确认时，将对应流程改为 **审批后执行**。
3. 点击 **进入会话**，打开旧话题或新建话题，上传 [PRD](../examples/notes-prd.md)。选择三角色评审并提交。待审批时，Hub 已保存需求和提取正文，尚未向模型发出本轮请求。
4. 在 **任务审批** 打开详情，检查需求、附件、代码与角色版本、模型。点击 **通过并排队** 会实际调用模型并消耗额度。也可以填写原因并驳回。
5. 从 **任务列表** 打开原话题查看执行步骤，下载对话或 HTML 报告。在 **Token 与成本** 中按项目和角色核对增量，按需补充模型单价。

## 运行架构

```mermaid
flowchart LR
    App[业务应用 + Starter] --> Platform
    Web[管理页和项目工作页] --> Platform
    Platform[Platform 8099] --> Config[(项目配置与价格)]
    Platform -->|项目 A / 本机 HTTP| A[Hub 8098]
    Platform -->|项目 B / 本机 HTTP| B[Hub 8100]
    A --> WA[Worker + Tools + Pi]
    B --> WB[Worker + Tools + Pi]
    A --> DA[(A 的任务、会话、附件)]
    B --> DB[(B 的任务、会话、附件)]
```

平台以 `项目标识~环境` 作为路由键，地址采用 `/projects/{key}/api/v1`。项目和环境标识可使用英文字母、数字、下划线、短横线及非首位的点。各项目的请求编号、话题、任务和角色会话仍由所属 Hub 识别。每次路由都携带目标项目键，端口被其他项目复用时会拒绝转发。

| 模块 | 负责的工作 |
| --- | --- |
| [ProjectRegistry](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/project/ProjectRegistry.java) | 登记或更换 Hub 端口，保存每个项目的角色、模型、审批、资料版本和用量上限 |
| [ProjectGateway](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/gateway/ProjectGateway.java) | 校验访问范围，转发问答、评审、PRD、审批和查询，返回平台内可访问的任务地址 |
| [ControlController](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/control/ControlController.java) | 给平台提供项目信息、任务概览和受项目策略约束的提交及审批入口 |
| [RunManager](../sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java) | 请求去重、会话归属、审批状态变更、领取任务和事务写入 |
| [RunWorker](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/RunWorker.java) | 使用角色会话和获准的模型运行 Pi，逐步记录实际消耗 |
| [PriceBook](../sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/billing/PriceBook.java) | 使用实际供应商和模型匹配单价，估算已知部分并单列未定价用量 |

平台数据库只保存项目设置和价格表。平台通过 HTTP 在读取时汇总任务、会话和用量，转发附件及报告，不在平台库中另存正文。仅 Hub 领取队列，平台不会重试提交。平台离线时，已入队的任务可继续执行，待审批任务会等待处理。Hub 离线时对应项目会标为离线，暂时不参与汇总。

## 审批与协作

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

- `ASK` 使用指定角色。`REVIEW` 固定按产品经理、后端、QA 顺序交接。两个流程可分别直接执行、要求审批或停用。停用任一必需角色会阻止三角色评审。
- 审批使用原 `runId`。同一项目环境下重试沿用原 `requestId`，相同请求只对应一个任务。审批通过前不能继续向同一话题提交或关闭话题。驳回后可以追问，驳回的附件不进入模型上下文。
- 项目设置可固定本次批准的角色资料版本。角色 Markdown 仍由资料仓库管理。运行前会核对代码、角色与执行配置。等待审批期间执行版本发生变化，需驳回原任务后按新版本提交。
- `SAYHI_ALLOWED_MODELS` 是 Hub 允许选择的逗号分隔模型标识，格式为 `provider/model`。各角色已配置的模型也会进入允许列表。平台能选择允许范围内的模型，不能写入模型密钥。未覆盖时使用 Hub 的角色配置或 Pi 当前默认模型。需要确定的模型版本时请显式配置。
- 平台按任务保存模型覆盖设置，排队后修改项目设置只影响之后的提交。模型覆盖设置变化会改变该项目话题的执行配置指纹，后续角色建立新的 Pi 会话，旧问答仍可查看。
- **暂停** 阻止经平台提交和批准新任务，保留历史查询及驳回能力。**解除登记** 移除平台配置，不会停止 Hub、清理历史或取消在途任务。重新登记后请重新设置审批和模型策略。**停止 Hub** 会中断执行，重启后保留已完成步骤。

## 同一台电脑管理多个项目

不同项目分别使用独立的端口、项目标识和数据目录。以下示例用两个终端运行两个项目，第二个实例也使用内置的笔记资料。实际接入时按[运行配置](../deploy/README.md#接入自己的项目)给每个实例分别提供源代码和角色仓库。

```bash
# 先在根目录完成一次构建
mvn -B -ntp -DskipTests package

# 终端 A
java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar

# 终端 B
SAYHI_PROJECT_ID=notes-team SAYHI_ENVIRONMENT=dev SAYHI_HUB_PORT=8100 \
SAYHI_DATA_DIR="$PWD/.local/notes-team-dev" \
java -jar sayhi-agent-hub/target/sayhi-agent-hub.jar

# 终端 C
java -jar sayhi-agent-platform/target/sayhi-agent-platform.jar
```

在管理页依次登记 `8098` 和 `8100`。同一项目的两个环境也需要两个 Hub 和独立的数据目录。当前版本仅支持在同一台主机上直连回环端口，不提供跨主机部署或自动创建 Hub。

在 IDEA 中重新加载根 Maven 工程，分别运行 `AgentHubApplication` 和 `AgentPlatformApplication`，两者工作目录均设为 `$PROJECT_DIR$`。无需启动其他模块。

## 访问权限

**默认是本机单人模式。** 不设置 `SAYHI_PLATFORM_ADMIN_TOKEN` 时，本机使用者拥有管理员权限。未设置服务令牌的 Hub 仍支持直接访问原工作页，直连请求不经过平台审批。需要限制提交与审批权限时，同时启用平台账号和对应 Hub 的服务令牌。

| 身份 | 查看授权项目全部会话、附件、报告 | 发起任务、关闭话题 | 批准或驳回 | 项目与价格设置 |
| --- | --- | --- | --- | --- |
| ADMIN 管理员 | 全部 | 可以 | 可以 | 可以 |
| MEMBER 项目成员 | 可以 | 可以 | 不可 | 不可 |
| REVIEWER 审批人 | 可以 | 不可 | 可以 | 不可 |
| VIEWER 只读用户 | 可以 | 不可 | 不可 | 不可 |

授权粒度是项目和环境，项目内所有话题对该项目获授权的账号可见。管理员可自行提交并审批。需要分开经办人和审批人时，为两方分别配置 MEMBER 和 REVIEWER。这里没有外部账号系统或单个话题的私有成员列表。

1. 通过本机私有运行环境为平台注入 `SAYHI_PLATFORM_ADMIN_TOKEN`。为每个 Hub 配置独立的 `SAYHI_HUB_TOKEN`，只向平台提供相应的服务令牌。平台默认从同名环境变量读取端口 `8098` 的服务令牌。配置后，从平台工作页访问项目。
2. 需要额外账号或端口时，将下列配置放在仓库外的 `platform-private.yml`。使用不同的环境变量注入各账号和服务令牌，示例中各变量都需要有值。按需删除未使用的段落。
3. 在平台进程使用 `--spring.config.additional-location=file:/绝对路径/platform-private.yml` 加载私有文件。登录页面输入对应账号的令牌。Starter 使用项目成员令牌，业务系统无需持有 Hub 服务令牌。

```yaml
sayhi:
  platform:
    hub-tokens:
      8098: "${SAYHI_HUB_TOKEN}"
      8100: "${SAYHI_SECOND_HUB_TOKEN}"
    accounts:
      - name: developer
        role: MEMBER
        token: "${SAYHI_MEMBER_TOKEN}"
        projects: ["notes-demo~local", "notes-team~dev"]
      - name: reviewer
        role: REVIEWER
        token: "${SAYHI_REVIEWER_TOKEN}"
        projects: ["notes-team~dev"]
```

在账号模式下，平台只访问已配置服务令牌的端口。浏览器登录使用本机 HTTP 会话。不要将平台或 Hub 端口转发到公网，不要把令牌放入源码、链接或提交给模型的资料。

## 从业务应用调用

从项目设置中复制 Starter 接入地址，原有 `ProjectAgentClient` 和 `SubmitRunRequest` 的使用方式保持一致。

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

项目累计 Token 上限用于提交和审批时检查，0 表示不设上限。已入队和执行中的任务会继续完成，累计值可能超过上限。该值覆盖所属 Hub 当前项目与环境的全部历史步骤，包含直连产生的已记录用量。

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

已有的[项目 HTTP 接口](modules.md#http-接口)统一使用 `/projects/{key}/api/v1` 作为前缀。Hub 的 `/api/v1/control` 仅用于平台和执行端通信。
