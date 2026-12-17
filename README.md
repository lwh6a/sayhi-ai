# SayHi AI

> 给每个软件项目配备一支专属的 AI 团队。

SayHi AI 用 Spring Boot 和 Pi 组织一次有源码依据的需求评审。产品经理梳理目标与验收条件，后端工程师查阅代码，QA 工程师独立复核。你可以在同一个话题里追问任一角色，查看输入、回复、工具记录与 token 用量。

同一项目、同一环境的多个业务实例共用一个 **Project Agent Hub（项目智能体中心）**。Hub 统一管理角色、任务、会话和用量。业务应用可以通过 HTTP 或可选的 Spring Boot Starter 提交任务，只有 Hub 需要启动 Pi。

[示例 PRD](examples/notes-prd.md) · [请求示例](examples/review.json) · [角色定义](sayhi-agents/) · [模块与接口](docs/modules.md) · [多项目平台](docs/platform.md) · [运行配置](deploy/README.md)

## 第一次运行

准备 JDK 21、Maven 3.9 和 Node.js 22.19 或更高版本。项目通过 npm 锁定 Pi 1.10.0。自带的笔记示例可以从源码压缩包直接启动，无需外部仓库。

在项目根目录执行以下命令。已有 Pi 登录和默认模型时，可以跳过第一行。

```bash
./pi-login.command
./start.command
```

登录时在 Pi 里依次执行 `/login`、`/model`，选择模型，再用 `/quit` 退出。脚本使用 zsh。也可以按[手动启动步骤](deploy/README.md)运行。

打开 [SayHi AI 本机工作页](http://127.0.0.1:8098/)，点击 **填入「只看收藏」示例**。此时可以先阅读需求和[笔记查询代码](examples/notes/src/main/java/dev/sayhi/notes/NoteService.java)。

> 笔记列表增加「只看收藏」开关。请评审它如何与关键词搜索、归档状态和排序配合，并给出验收场景。

选择「三角色评审」并发送。页面会显示当前步骤和用量。按 Ctrl+C 停止服务。

## 可选的多项目管理平台

如果 Hub 已在运行，另开终端执行 `./start-platform.command`。首次使用可以用下面的命令一起启动平台和一个 Hub。从旧版升级时，请先查看[配置与数据迁移说明](deploy/README.md#从旧版升级到-hub)。

```bash
./start-platform.command --with-hub
```

打开 [SayHi AI 管理平台](http://127.0.0.1:8099/)，点击 **接入项目**，填写端口 `8098`。平台会读取现有 Hub 的身份、角色、任务和累计用量。点击 **进入会话** 即可沿用原话题。想先看审批流程，在项目设置里将三角色评审改为 **审批后执行**，然后从平台工作页提交 PRD。

平台默认仅供本机单人使用。项目策略作用于平台入口，开启账号与 Hub 服务令牌后再做权限隔离。参阅[平台架构和配置](docs/platform.md)。

## 上传 PRD 并继续对话

1. 点击「附件」或把[示例 PRD](examples/notes-prd.md) 拖到工作页。点击文件名可预览提取的正文，点击 × 可移除。预览在本机完成，不创建任务。
2. 输入具体问题，或只发送附件。只发附件时，Hub 会请角色梳理需求、风险与待确认的问题。
3. 在同一话题继续输入，页面会保留最近选择的角色或三角色评审模式。点击某条回复旁的「追问」可以切到该角色。新问题和回复会依次追加，向上滚动可查看历史。
4. 点击「下载整段对话」保存整段问答和每轮用量。需要查看某一轮的实际输入、工具调用和 token 详情时，打开「本轮报告」。讨论其他需求时再点「新建话题」。

支持 DOCX、文字型 PDF、UTF-8 编码的 Markdown、TXT 和 CSV。每轮最多 5 个文件，单个不超过 10 MB、正文不超过 50 万字符，合计不超过 20 MB。只提取文字，不解析图片或扫描件。上传后同一话题、同一版本中的角色可以继续引用正文。

**数据边界**　发送后，Pi 会把需求、角色资料和按需读取的附件正文、代码片段交给你选择的模型，可能消耗额度。只使用你有权提供给该模型的资料。默认的 `.local/` 保存本机记录，请勿公开。

## 使用 HTTP 提交

```bash
curl -sS -H 'Content-Type: application/json' \
  --data-binary @examples/review.json http://127.0.0.1:8098/api/v1/runs
```

受理后返回 HTTP 202。用返回的 `statusUrl` 查询进度，用 `threadId` 继续对话。重复提交同一份示例会返回原任务。需要重新评审时，换一个 `requestId`。

带附件时使用 multipart 表单，`request` 是 JSON，多个文件重复传入 `files`。

```bash
curl -sS -F 'request={"requestId":"notes-prd-001","type":"REVIEW","message":"梳理验收条件和技术风险"};type=application/json' \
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

注入 `ProjectAgentClient` 后即可提交。Starter 通过 HTTP 访问本机独立运行的 Hub。调用方无需启动 Pi 进程。

```java
var request = new SubmitRunRequest(eventId, null, RunType.REVIEW, null, requirement);
RunAccepted accepted = client.submit(request);
RunDetail current = client.getRun(accepted.runId());
```

同一话题追加 PRD 并交给产品经理时，沿用前一轮返回的 `threadId`，给新消息分配独立的 `requestId`。

```java
var followUp = new SubmitRunRequest(nextEventId, accepted.threadId(), RunType.ASK, "pm",
        "结合刚才的讨论和附件，列出还需要确认的条件。");
client.submit(followUp, List.of(Path.of("examples/notes-prd.md")));
```

[Java 客户端示例](examples/ReviewClient.java)展示了如何读取任务和会话。构建完成后运行 `./scripts/example.command <runId>` 查询已有任务。给成功的评审追加参数 `ask` 会向后端角色提交一次复核，使用模型额度。

## 项目结构

根目录聚合八个 Maven 模块，另有一份可以直接编辑的角色资料。只启动 [AgentHubApplication](sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/AgentHubApplication.java) 即可使用单项目工作页和 HTTP 接口。Worker、Tools、Bot 和 Web 都随 Hub 加载。集中管理时另启 [AgentPlatformApplication](sayhi-agent-platform/src/main/java/dev/sayhi/agent/platform/AgentPlatformApplication.java)。

| 目录 | 职责 |
| --- | --- |
| [sayhi-agents](sayhi-agents/) | 示例项目说明、术语、评审约定和三个角色的 Markdown 定义 |
| [sayhi-agent-api](sayhi-agent-api/) | 请求、任务、话题、会话和用量的数据结构 |
| [sayhi-agent-spring-boot-starter](sayhi-agent-spring-boot-starter/) | 可按配置启用的 HTTP 客户端 |
| [sayhi-agent-hub](sayhi-agent-hub/) | 项目智能体中心，负责 HTTP 接口、任务调度、角色编排、会话存储和报告导出 |
| [sayhi-agent-worker](sayhi-agent-worker/) | 执行单个角色步骤，管理工作区、Pi 进程、RPC、执行记录和用量采集 |
| [sayhi-agent-tools](sayhi-agent-tools/) | Git 只读导出、文档正文提取、Pi 工具访问范围、内容摘要与脱敏 |
| [sayhi-agent-bot](sayhi-agent-bot/) | 进程内消息提交与结果查询。当前未连接飞书或 Slack |
| [sayhi-agent-web](sayhi-agent-web/) | 平台管理页、项目工作页、脚本、样式和离线 HTML 报告模板 |
| [sayhi-agent-platform](sayhi-agent-platform/) | 多项目路由、角色和模型策略、会话与任务查询、审批、用量和成本估算 |
| [examples](examples/) | 笔记应用源码、请求样例和 Java 调用方 |

要替换笔记示例，请参阅[接入自己的项目](deploy/README.md#接入自己的项目)。当前版本面向单用户本机使用，只开放只读评审工具。
