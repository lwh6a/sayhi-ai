# 用 SayHi AI 评审和开发 SayHi AI

工作页里的角色通过 Pi 只读分析项目。开发者可以在本机确认后向 Kun 和 Claude Code 交接，也可以在显式启用的[开发工作台](workbench.md)提开发需求。普通会话、事件和定时任务不会启动能改代码的客户端。

## 让 Hub 读取自己的源码

在仓库根目录运行 `./start.command --self`。在 IDEA 启动 `AgentHubApplication` 时，把工作目录设为仓库根目录，启用 Spring Profile `self`。保留原来的笔记示例，使用 `./start.command` 即可。

- 自评默认使用 `sayhi-ai` 项目和 `.local/self/` 数据目录。使用 `SAYHI_DATA_DIR` 覆盖时，给不同项目分配不同目录。
- 启动时读取当前 Git 工作区已跟踪和未忽略的新文件，只复制 [WorkspaceProvider](../sayhi-agent-worker/src/main/java/dev/sayhi/agent/worker/workspace/WorkspaceProvider.java) 允许的源码、POM、页面、数据库结构、工具扩展和指定文档。配置、凭据、构建文件、运行记录和 Git 元数据都不在清单内。快照标识按内容计算，可能包含未提交改动，不能当成 Git 提交号。
- 三份角色定义与 [项目资料](../sayhi-agents/projects/sayhi-ai/) 单独生成快照。改完代码或角色后重启 Hub 才会读到新版本。提交前确认允许将相应资料发送给选定模型。
- 在 [工作页](http://127.0.0.1:8098/) 选择「群聊评审」收敛方案，或选择「自主协作」处理需要分工的需求。通过「下载整段对话」查看角色发言。每轮报告还能展开真实输入、工具调用、各步用量和会话编号。

## 自主协作如何推进

产品先通过 `propose_tasks` 提交计划。Hub 分配正式编号、核验负责人和依赖，拒绝非法引用、自委派和依赖环。每轮最多 12 个任务、16 个角色步骤，预留最后一步给产品汇总。一次 Pi 步骤可能包含多次模型响应。

### 并行处理独立任务

```sh
SAYHI_COLLAB_PARALLELISM=2 ./start.command --self
```

默认值为 1，可配置 1 至 3。只影响自主协作。拆解和汇总独占执行，任务按图中顺序领取。无依赖的后端和 QA 可以同时发言，依赖任务需等前置产出成功入库。每个角色同一时间只用一个会话。配置本轮或项目 Token 限额时，Hub 按串行处理，避免并行步骤同时占用剩余预算。已开始的一步仍可能超额。

编号按领取顺序分配，回执按实际完成顺序保存。详情的 `collaboration.piCalls` 表示已分配的步骤数。`cursorStep` 只推进到连续结算的最后一步。例如第 3 步先于第 2 步完成时，游标仍停在 1。工作页显示同时发言的角色，本机 `trace.jsonl` 的 `prompt` 事件包含进程号，可与 `usage` 的时间戳核对实际运行区间。

有角色提问、发生执行故障或收到停止请求时，Hub 暂停分配新步骤，等已领取的步骤收尾。不同角色可以各提一个问题。工作页依次展示，最后一个问题答完才重新排队。停止后保留回答与用量，忽略随后返回的协作指令。单步失败仍会记录其他在途步骤的结果。

| 角色决定 | Hub 的处理 |
| --- | --- |
| `complete_task` | 记录产出步骤，释放满足依赖条件的任务 |
| `delegate` | 交给其他角色一项独立工作，当前任务可继续 |
| `request_help` | 交给其他角色一项前置工作，原任务等它成功后继续 |
| `ask_user` | 记录待答问题，释放 Pi，保留当前轮次与角色会话 |

工作流只采纳成功步骤中的结构化工具决定。普通文字不能改任务、执行命令或提升权限。全部任务完成后由产品汇总。达到限额、运行中断、校验失败或用户终止时，保留已有结果和已确认用量。进程重启时不重放正在执行的步骤。

首次领取后，原话题独占至本轮结束。等待期间其他话题继续执行，同话题已排队的轮次暂缓。提交人可以在原页面补答，原提交人或管理员可以终止等待。补答需复核当前身份、策略、源码、角色和模型。

提交时要求审批或剩余步数不足以完成任务与汇总时，Hub 会保留所提问题、标明原因并结束本轮，释放话题。请另开话题提交完整需求。若等待期间策略改为需要审批，也不能直接补答，可先终止等待再提交。

### HTTP 调用

沿用 `POST /api/v1/runs` 和 `GET /api/v1/runs/{runId}`。网页与 API 都通过同一个 Hub 处理，托管项目沿用原项目授权。以下为独立 Hub 的请求示例。

```bash
curl -sS http://127.0.0.1:8098/api/v1/runs \
  -H 'Content-Type: application/json' \
  -d '{"requestId":"collab-docs-01","type":"COLLAB","message":"根据当前代码审查协作任务中断后的恢复流程，给出后端与 QA 的改进建议。"}'
```

详情中的 `collaboration.tasks` 记录任务和依赖，`outputStep` 指向 `steps` 中的发言，`questions` 保留问题和补答，`events` 记录流转。出现 `WAITING_USER` 时，使用当前状态为 `OPEN` 的 `questionId`。以下操作二选一。

| 路径，相对于 `/api/v1/runs/{runId}` | POST 正文 |
| --- | --- |
| `/collab/questions/{questionId}/answer` | `{"answer":"首版只支持原话题内续跑"}` |
| `/collab/terminate` | `{"questionId":"填入当前问题的完整编号"}` |

同一问题重发相同补答会得到原受理回执和当前状态，包括补答后已撤回的情况。内容不同则返回 HTTP 409。补答和终止本身不占用 Pi 步数。

### 撤回与续办

| 当前状态 | 可以进行的操作 |
| --- | --- |
| `PENDING_APPROVAL` 或 `QUEUED` | 原提交人仍有提交权限时，或管理员，可撤回本轮 |
| `RUNNING` | 四种任务均可[停止本轮](#停止运行中的任务)。希望保留产品汇总时，群聊可选提前汇总 |
| `WAITING_USER` | 使用上面的补答或终止接口处理当前开放问题 |
| `INTERRUPTED` | 点击「在新话题续办」，编辑草稿并确认提交 |

先读取详情，把用户确认时看到的 `status` 作为 `expectedStatus`。`COLLAB` 还须原样传递 `collaboration.stateVersion`，防止旧页面撤回补答后重新排队的任务。下面示例中的版本号仅作示意。

```bash
curl -sS -X POST "http://127.0.0.1:8098/api/v1/runs/$RUN_ID/cancel" \
  -H 'Content-Type: application/json' \
  -d '{"expectedStatus":"QUEUED","expectedVersion":4}'
```

成功返回 HTTP 200 和 `RunAccepted`，状态为 `CANCELLED`。普通任务省略 `expectedVersion`。参数缺失或状态不受支持返回 400，权限不足返回 403。审批、领取或补答已改变状态或版本时返回 409，应刷新后重新确认，客户端不要自动用新版本重试。撤回不会代替审批人写入驳回意见。

撤回和终止都保留已有发言、附件、回执和用量，释放话题，停用本轮用过的角色会话。后续任务自动选择附件与跨角色摘要时跳过本轮。已经交给模型的内容和已消耗的额度无法撤销。原 `requestId` 重发相同请求仍指向原轮次。

续办草稿只在当前页面保留需求正文和工作方式。旧话题、原会话、补答、历史发言和文件都不会自动带入。请补全必要的决策，再选择附件或确认不带附件发送。实际发送后会生成新的话题和请求编号，重新执行当前项目的权限与审批规则。

### 停止运行中的任务

单角色、顺序评审、群聊和自主协作均支持。工作页打开正在运行的轮次，点击 **停止本轮**。详情中的 `executionId` 标识这次领取，补答后重新领取会换号。使用 HTTP 时先读取任务详情，保留确认时所见的编号。

```sh
curl -X POST "http://127.0.0.1:8098/api/v1/runs/$RUN_ID/stop" \
  -H 'Content-Type: application/json' \
  -d "{\"executionId\":\"$EXECUTION_ID\"}"
```

- 仅限项目管理员或仍有提交权限的原提交人。第一次受理会持久保存 `stopBy` 和 `stopAt`。对于这次执行，重复停止只返回当前状态。
- HTTP 200 表示已经停止。HTTP 202 表示已受理，任务仍为 `RUNNING`。已经分配的步骤可以继续调用模型和工具，直到收尾或超时。工作页显示「停止中」，不会再分配新步骤或额外汇总。
- 结轮后状态为 `CANCELLED`，原因为 `USER_STOPPED`。保留已完成发言和真实用量，停用本轮使用的会话。收尾期间返回的协作指令不再执行。即使 Hub 重启，也不会重放步骤或补记未知用量。
- 未传编号返回 400，权限不足返回 403。完成或转入等待在先、执行编号已变化时返回 409。刷新并重新确认，不要自动换用新编号。已在等待补答的协作轮继续按问题编号终止。

### 飞书通知

按 [飞书配置](feishu.md) 绑定群和用户。需要发送协作状态时，显式设置 `SAYHI_FEISHU_NOTIFY_CHAT` 为允许的群，并启用 `SAYHI_FEISHU_COLLAB_NOTICES=true`，再运行 `./start.command --self --feishu`。默认关闭。通知只含状态、任务短编号和本机页面链接，须在运行服务的电脑上打开。通知失败不改变任务结果。飞书普通消息不能补答，也不会自动发起自主协作。

## 开发者按阶段交接

在本机打开已登录的 Kun 桌面端，确保 `claude` 已登录，且 `claude --help` 支持 [`--restricted`](https://code.claude.com/docs/en/cli-reference)。脚本优先使用 `~/.local/bin/claude`，并显式加载本机的 `~/.claude/settings.json`（若有）。请先核对受信任的本机配置和托管策略。客户端使用各自当前模型，客户端名和模型名需分别核对。每个阶段均会消耗该工具的模型额度。

先完成一次包含三个角色的群聊或协作。打开该轮的发言详情，复制「本轮」编号作为 `RUN_ID`。逐条运行下方命令，每一步完成后先审查产物。Claude Code 的文件参数请换成本次设计涉及的文件，路径相对于源码快照根目录。

```bash
RUN_ID='替换为已完成的评审编号'
node scripts/handoff.mjs "$RUN_ID" kun
node scripts/handoff.mjs "$RUN_ID" claude \
  sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/manager/RunManager.java \
  sayhi-agent-hub/src/main/java/dev/sayhi/agent/hub/business/workflow/CollabWorkflow.java
node scripts/handoff.mjs "$RUN_ID" implement
```

1. Kun 通过已运行的本机服务接收三方发言，在 `planning/` 内核对快照并给出设计。需要人工确认时回到 Kun 处理，再运行相同命令获取结果。
2. Claude Code 接收原讨论、Kun 方案和指定的带行号源码，不开放工具权限。检查它提出的修订和未核实事项。
3. Claude Code 在新会话中编辑 `implementation/` 副本。仅启用 Read、Glob、Grep、Edit、Write 文件工具，关闭 MCP、技能和会话持久化。实施最多 50 轮，两次只读复核各最多 3 轮。副本用于隔离工作文件。客户端会读取显式指定的用户设置和设备管理策略，其中的钩子仍可能执行命令。只使用可信本机配置，在独立的低权限开发环境中处理可信项目。

可选的 `SAYHI_HANDOFF_NOTE` 会把本次的额外要求写入该阶段输入。例如给实施会话指明允许修改的文件，或给 Kun 限定本轮关注点。只放可发送给模型的内容。这是文本要求，操作系统权限仍由客户端与本机环境决定。

数据保存在 `.local/self/handoff/<runId>/`。`history/` 放公开发言，`records/` 放阶段输入、模型与用量，已存在的阶段回执不会被新运行覆盖。可用以下命令查看差异，有差异时 `git diff --no-index` 返回 1 属正常行为。

```bash
cd ".local/self/handoff/$RUN_ID"
git diff --no-index -- planning implementation
```

如果使用本仓库自评，回到仓库根目录，按[候选分支与本地合并](development.md)导入改动、复核并编译。交接脚本不自动合入、提交、推送或部署。不要公开包含需求和源码片段的本机记录。

## 只读交接报告

在本机打开终端，切换到项目根目录。把 `RUN_ID` 设为工作页发言详情里的「本轮」编号。Hub 停止后仍可查看已落盘的记录。使用其他数据目录时请指定相同的 `SAYHI_DATA_DIR`。

```bash
node scripts/handoff-report.mjs "$RUN_ID"
node scripts/handoff-report.mjs "$RUN_ID" --dialogue
```

默认输出 Markdown，列出 Pi 步骤、各角色用量、外部客户端的原始统计项和交接状态。只有 `--dialogue` 会展开 Pi 公开发言和可以与回执核对的交接正文。用户原始消息、附件正文、步骤提示词、工具轨迹和原始交接输入不作为展示字段。发言本身仍可能引用代码或需求，请勿直接公开。需要查看完整话题时，请在 Hub 工作页下载整段对话。

| 看到的情况 | 可采取的操作 |
| --- | --- |
| 没找到记录 | 核实数据目录和任务编号。缺少文件无法证明从未调用过模型 |
| Kun 线程和轮次引用齐全，暂缺结果 | 在 Kun 里核对该轮。先确认原引用仍在，再从原线程回查 |
| 只有已保存的输入、孤立副本、损坏的文件或不一致的正文 | 先核对对应客户端，不要直接重发。孤立的输入不能证明已经发送 |
| 回执和交接正文一致 | 可以审阅该阶段产物。实施阶段仍需检查代码差异并编译 |

只读命令不会联网、启动子进程、修复文件或直接发起下一阶段。要保存文件，可用 shell 重定向到 Git 忽略的本机目录。

```bash
umask 077
node scripts/handoff-report.mjs "$RUN_ID" --dialogue > ".local/self/$RUN_ID-review.md"
```

## 中断后恢复交接

先运行上面的只读报告。脚本按项目根目录解析默认路径及相对的 `SAYHI_DATA_DIR`，同一数据根下每个 `runId` 同时只允许一个执行入口。锁不跨电脑或数据目录，也不约束手工打开的其他客户端。保留该轮目录，避免在同步副本同时执行。

| 只读报告 | 如何处理 |
| --- | --- |
| 执行锁占用 | 先查原进程和它启动的客户端。执行时间长不表示进程已退出 |
| 可人工回查 | 有线程和轮次引用，暂无 Kun 结果。原 `kun` 命令只读取已有轮次，不创建新线程 |
| 须人工核对 | 调用可能已发出，当前不能推定成功或安全重试。保留所有文件，先检查原客户端 |
| 正文缺失 | 核对前序、成功回执、尝试编号及输入摘要后，用 `--repair-history` 离线补缺 |
| 历史记录 | 可以查看已配对的正文和用量。旧版 CLI 缺少退出码等凭据，不能据此补写或放行 |

下列命令用于不同情形，不要按顺序全部执行。将 `claude` 换成要处理的阶段。

```bash
# 仅离线核对已有成功回执并补齐缺失的 history 文件。已有文件不覆盖
node scripts/handoff.mjs "$RUN_ID" claude --repair-history

# 已有 Kun 回执时，按原线程和轮次向本机 Kun 回查一次，保存核对结果
node scripts/handoff.mjs "$RUN_ID" kun --recheck
```

`--recheck` 只调用本机 Kun 的查询接口。结果与旧回执、线程、轮次和正文一致时，可继续复核旧版设计。存在分歧时另存回查结果，保留旧回执和原文。报告不会自动执行回查。

**手动解除占用**只用于异常退出。须先确认持锁进程和相关客户端都已停止，再从报告复制 `lockId`。脚本复核锁编号和原进程号，先留痕再解锁，不会清除尝试记录或触发任何收费请求。

```bash
node scripts/handoff.mjs "$RUN_ID" --unlock "$LOCK_ID"
```

**人工确认未发送**仅用于已从原客户端证实请求没有发出的情况。仍有疑问时不要运行。请确认尝试编号属于当前阶段，已有有效回执、Kun 轮次或交接正文时不能使用。缺少尝试编号的旧记录也不能这样放行。

```bash
node scripts/handoff.mjs "$RUN_ID" claude --resolve-unsent "$ATTEMPT_ID"
```

该操作把先前素材与人工确认记录保存在 `held/<attemptId>/`，不启动客户端。再次显式执行原阶段才会发出新请求。执行时在创建 Kun 线程、创建轮次及启动各 CLI 前分别记录凭据。CLI 返回后就地保存退出码、信号、所选结果字段和用量，不保存原始终端输出。网络或进程在返回回执前中断时，本机无法单独判断服务端是否计费。

## Token 口径

`steps[].usageState` 单独描述每个步骤的计量依据，任务是否成功看 `status`。例如模型没有给出有效答复，但已提供可核对的最终统计时，该步为 `FAILED` 和 `FINAL`。

| 计量状态 | 含义 |
| --- | --- |
| `NOT_SENT` | 尚未尝试发送本步需求，未产生本步模型消耗 |
| `PENDING` | 已进入发送阶段，尚未收到有效统计 |
| `PROVISIONAL` | 已收到一项或多项有效的模型响应用量，属于暂计 |
| `FINAL` | Pi 报告稳定结束后，会话的四项累计均有效且未回退，使用同会话执行前后的差值覆盖暂计 |
| `INCOMPLETE` | 已尝试调用但失败或中断，未拿到最终统计，保留已记录用量 |
| `UNKNOWN` | 历史记录没有计量来源，保留原始数字 |

除 `FINAL` 与 `NOT_SENT` 外的步骤均计入 `unconfirmedSteps`。未确认时，即使显示 0，也不能据此推断模型没有消耗。下载 `GET /api/v1/runs/{runId}/usage` 查看各角色、`total` 和 `metering` 明细。平台按记录值估算，未确认条目单独标识。

`runs/<runId>/usage.json` 按角色汇总当前轮次的增量。输入、输出、缓存读和缓存写相加为合计。多次发言会复用会话，不能把各步的累计会话值重复相加。Kun 的 `input_tokens` 已包含缓存命中，取 `total_tokens`。Claude Code 按设计、实施和每次补丁复核独立计量，每次只加普通输入、输出、缓存读写。历史 MiniMax Code 记录仍以 `totalTokens` 和 `usageIncomplete` 为准。发生中断时应保留已知用量，注明不完整。不同渠道的 Token 合计仅表示工具报告的用量，不等同于账单金额。

### 每轮软上限

在工作页填写本轮上限，或者在 JSON 请求或附件请求的 `request` 部分传 `runTokenLimit`。以下为指定上限的请求示例。

```json
{"requestId":"review-budget-01","type":"COLLAB","message":"评审任务状态流转并汇总改进建议","runTokenLimit":250000}
```

- `SAYHI_RUN_TOKEN_LIMIT` 设置 Hub 每轮的默认上限，0 表示不设限。请求中的上限须为正整数或整数字符串，留空时省略字段。两处都有设置时取较小值。Java 客户端可使用六参数 `SubmitRunRequest`，最后一项为 `Long`。
- 提交时保存有效值，详情里 `runTokenLimit` 为 0 表示本轮不限。审批、等待及补答均不改变该值。相同 `requestId` 换上限会被视为不同内容。需要另开一轮时，请重新确认本轮设置。
- ASK、REVIEW、DISCUSS 和 COLLAB 均在创建每个步骤前检查本轮的输入、输出和缓存读写合计。达到或超过上限时不再开始下一步，包含答疑和汇总。仍有后续步骤的任务进入 `INTERRUPTED`，原因为 `RUN_TOKEN_LIMIT_REACHED`，保留已完成内容并释放话题。
- 已经开始的步骤可能包含多次模型与工具调用。若最后一步完成时超额，保留原完成状态。缺少有效最终统计的步骤会停止工作流，保留已记录值。每轮限制、平台项目累计额度、协作步数是三项独立限制。后续外部客户端的用量另计。
