# sayhi-agent-cli

外部多 Agent 执行过程的时间线登记与发起工具。**与应用内部角色群聊、开发工单完全隔离**：只写自己的私有目录，不写内部工单，不调用 Codex API，不自动合并/推送/发布。

- 运行环境：Node 22.19+（原生运行 `.mts`），无第三方依赖。
- 类型检查：需本机已安装 `tsc` 和 `@types/node`，参考 `npx --no-install tsc --noEmit --target es2022 --module nodenext --allowImportingTsExtensions --strict --skipLibCheck *.mts`。
- 私有目录：优先让 CLI 与本机 Hub 显式使用同一个 `SAYHI_EXTERNAL_DIR` 绝对路径；CLI 未配置时默认 `~/.sayhi-agent-cli/`，`SAYHI_AGENT_HOME` 仅作旧版回退，CLI 私有存储权限为 0700/0600。
- Hub 未设置 `SAYHI_EXTERNAL_DIR` 则关闭外部入口。除原有 `decisions/` 外，明确启用自主调度时 Hub 还写 `autonomy/` 状态与固定调度事件；隔离副本和模型阶段记录由 CLI 管理（`git worktree` 会在原仓库的 Git 管理区 `.git/worktrees/` 写入关联元数据，但不修改原仓库工作区、索引或当前分支）。

## Hub 自主调度（默认关闭，仅 standalone 本机）

只有本机执行的 `autonomy submit` 会写入调度请求。`GET /`、未显式指定的历史任务、`run create`、普通 `run start` 和 Web 页面都不会因此自动调用模型；没有新增 Web 执行接口。固定路线为：

1. Antigravity `agy` + `gemini-4-neon-high`：采用本机支持的 `--mode accept-edits` 搭配不可覆盖的禁工具严格配置（`REVIEW_SETTINGS`）与单轮零工具校验，设计输入在顶部前置纯文本零工具硬约束并明确文件路径仅供后续开发定位参考，保存真实完整设计产物；若首轮设计仍仅因结构化只读工具权限被拒（如 `read_file`）而未通过零工具校验，CLI 仅在确认失败终态、真实模型与 UUID 会话、有效用量、零已执行工具与零副作用时写入 `reasonCode=DESIGN_READ_DENIED` 及结构化 `evidence`（绝不靠正文关键词、进程码或普通报错猜测，绝不将 `ACTIVE` 猜成未运行）。针对真实 `agy` `stream-json` 工具步骤事件，适配器兼容 `state`（如 `ACTIVE → ERROR`）及数字 `step_index`/`index`（含 `0`）同步骤归并（拒绝无标识匿名猜测归并），不将 `error_message` 视为可忽略步骤，保留原有明确拒权规则（`denied_actions` / 明确 `DENIED` 状态）。在无 `denied_actions` 的场景下，仅限首个自主设计且硬编码 `deny read_file(*)` 策略生效、子进程已确认退出且退出码 `0`、唯一 `result.status=SUCCESS` 与 `num_turns=1`、有效用量、受信模型与标准小写 UUID 会话、全流仅此单步 `read_file` 工具且无其他异常步骤时：若 `stream-json` 白名单原生错误字段已给出精确策略阻断原文则直接校验其指向当前项目公开文件；若 `stream-json` 缺少可靠错误文本且该步骤为 `step_index=2`，则在进程退出后经 Node 内置 `node:sqlite` 以只读方式核验固定路径 `os.homedir()/.gemini/antigravity-cli/conversations/<已验证UUID>.db`（严禁外部指定路径、软链、属主不符或非 `0600` 权限，严禁写库，绝不读正文与模型输出）：仅核对 `trajectory_meta` 唯一行 `cascade_id` 与本次会话一致、`steps` 表精确四步 `(0,14,3,0,0),(1,15,3,0,0),(2,132,7,0,0),(3,15,3,0,0)` 且仅 `idx=2` 含非空 `error_details` BLOB、两段变长 protobuf 长度分隔字段（`0x12` 与 `0x1a`，无多余字节）UTF-8 原文完全一致并精确匹配 `permission check failed for read_file "<path>": Permission denied for read_file(<path>). Matches user-configured deny rule.` 且 `<path>` 指向当前项目非软链公开普通文件，通过后才归入 `DESIGN_READ_DENIED`；二次 `--design-plain-retry`、普通 `ERROR`/泛化权限关键字/步骤或路径不符/额外工具/缺证据/状态不明/正文伪造一律暂停。若首轮 `agy` 设计因在线信息不足而以 `STAGE_NOT_CONFIRMED` 暂停，Hub 在子进程已退出且记录落盘后仅对本次新发生的待补核失败（或本机 `sayhi.hub.autonomy.recheck-design-run-id` 明确指定的单个历史工单）落盘 `designReadDeniedRecheck` 占用并调用可信本机只读 CLI `autonomy inspect-design --json` 补核；仅在原生证据、live 失败记录、限定模型与路线、请求、阶段及工单清单全部一致且无已执行工具、无在途、无重试时，Hub 先持久化 `designReadDeniedRetries=1` 与原失败引用再自动发起**最多 1 次**全新纯文本设计会话（`--design-plain-retry`）；首轮失败与离线补核结果永不当作模型成功或人工审批，原失败尝试、原因与真实用量完整保留，正常成功路径不增加模型调用，重启不重复补核、不重复调用或计量，证据不足、状态冲突、非只读拒绝或二次失败均保持人工暂停，后续仍沿用正常开发、收集、独立复核与人工审批流程；
2. Claude Code + `kimi-k3-1-pro-261024`：在本机私有目录中的独立 Git worktree 以新会话（`--no-session-persistence --restricted --setting-sources user --strict-mcp-config --disable-slash-commands --tools Read,Edit,Write,Glob,Grep --permission-mode acceptEdits`）开发，不读取项目/本地配置，禁 shell/MCP/网络且禁止提交；5h 限额切换到 `agy` 自主开发时同样使用 `--sandbox --mode accept-edits` 搭配不可覆盖的 `--settings`（禁命令/网络/MCP，仅保留工作区只读与源码编辑）；`prepare` 记录原仓库受信 `commonDir`/`gitDir` 及敏感文件与符号链接基线，每次开发和采集前先以纯文件 API 只读核验 `.git`、symlink 及 `.claude/`、`.gitattributes` 等敏感配置（含未追踪与被 ignore 文件），异常即保留现场暂停；仅对该自主开发精确放行 `assistant` 别名 `kimi-k3.1-pro`（`--model`、`init`、唯一 `modelUsage` 须严格为 `kimi-k3-1-pro-261024`，复核从不放宽）；
3. 所有 worktree Git 命令统一清除继承 `GIT_*`、显式绑定受信 `--git-dir`/`--work-tree`、禁用 hooks/fsmonitor/外部 diff/textconv 与外部属性文件，并在私有临时 `GIT_INDEX_FILE` 上先 `read-tree` 再 `git add --intent-to-add` 后生成 `git diff --binary --full-index --no-ext-diff --no-textconv --no-color --src-prefix=a/ --dst-prefix=b/`，因此保留全部新增普通文件且不污染工作区索引；检查完整补丁、反向 `git apply --check` 和既有 `hasSecret`，然后登记产物并使旧复核失效；
4. Claude Code 全新会话 + 完整模型 `glm-5-4-261123`：所有 Claude 复核（含普通非自主 `run start --stage review --client claude`）均禁止从项目/本地加载 settings（`--setting-sources user`、`--restricted`、`--strict-mcp-config`、`--no-session-persistence`、`--disable-slash-commands`、`--tools ""`、`--max-turns 1`）并清除继承的 `GIT_*`、`SAYHI_*` 环境变量；仅自主 GLM 独立复核额外附带 `--effort low`（普通请求不附带），沿用原生单轮、零工具、零拒绝、完整补丁 sha256 和独立会话严格协议；`PASS` 停在人工审批，`CHANGES_REQUESTED` 单独暂停待修改，绝不代批、合并或推送。

### 启动配置与一次提交

以下示例沿用已有 Hub 的打包产物；路径仅为占位，需换成本机绝对路径。程序和模型只读取这些启动配置，绝不读取事件、页面或需求中的命令路径/参数。

```bash
export SAYHI_EXTERNAL_DIR=/绝对路径/sayhi-external
java -jar /绝对路径/sayhi-agent-hub.jar \
  --sayhi.hub.mode=standalone \
  --sayhi.hub.project-id=P \
  --sayhi.hub.autonomy.enabled=true \
  --sayhi.hub.autonomy.project-id=P \
  --sayhi.hub.autonomy.node-bin=/绝对路径/node \
  --sayhi.hub.autonomy.cli=/绝对路径/sayhi-agent-cli/cli.mts \
  --sayhi.hub.autonomy.git-bin=/绝对路径/git \
  --sayhi.hub.autonomy.claude-bin=/绝对路径/claude \
  --sayhi.hub.autonomy.agy-bin=/绝对路径/agy \
  --sayhi.hub.autonomy.design-model=gemini-4-neon-high \
  --sayhi.hub.autonomy.develop-model=kimi-k3-1-pro-261024 \
  --sayhi.hub.autonomy.review-model=glm-5-4-261123

CLI=/绝对路径/sayhi-agent-cli/cli.mts
node "$CLI" project add --id P --root /绝对路径/Git仓库根 --name "项目名"
# 新需求一次提交：自动生成 run UUID，创建原工单并交给 Hub。
node "$CLI" autonomy submit --project P --title "实现某需求" --brief-file - <<'BRIEF'
公开目标、范围、约束和验收标准；不要放入密钥。
BRIEF

# 已有工单也只从真实证据接续；若已有完整补丁，只发起缺的独立复核。
node "$CLI" autonomy submit --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2
```

### 单一常驻 Hub、多历史项目审批与后续只提工单

固定使用同一个主机、端口（`SAYHI_HUB_PORT` / `SAYHI_HUB_BASE`）与共享记录目录（`SAYHI_EXTERNAL_DIR`），只需浏览器收藏 `${SAYHI_HUB_BASE}/external.html` 即可进入跨已授权项目的统一收件箱。

- **显式历史项目白名单（默认关闭）**：未配置时仍只开放 `sayhi.hub.project-id` 单一项目，不会自动遍历开放 `SAYHI_EXTERNAL_DIR` 下的其它目录。如需在外部工作台查看并人工审批历史外部项目，显式设置环境变量 `SAYHI_EXTERNAL_EXTRA_PROJECTS=历史项目1,历史项目2`（或启动参数 `--sayhi.hub.external.extra-projects=历史项目1,历史项目2`）。该配置**仅作用于外部工作台的列表、详情、汇总与人工决定**，自主调度仍严格只允许 `--sayhi.hub.autonomy.project-id=P` 单一受信项目，也不扩大内部 Hub 权限。
- **避免重复启动**：启动前先探测 `${SAYHI_HUB_BASE}/api/external/enabled`，已常驻时不要再起第二个 Hub、不要开新端口。

```bash
export SAYHI_HUB_PORT=8098
export SAYHI_HUB_BASE="http://127.0.0.1:${SAYHI_HUB_PORT}"
export SAYHI_EXTERNAL_DIR=/绝对路径/sayhi-external
# 可选：显式追加允许外部工作台查看与人工审批的历史外部项目 ID（逗号分隔）
export SAYHI_EXTERNAL_EXTRA_PROJECTS=历史项目1,历史项目2

# 1) 先检查常驻 Hub 是否已在运行；已返回 enabled:true 时跳过启动，避免重复启动
curl -sf "${SAYHI_HUB_BASE}/api/external/enabled" || \
java -jar /绝对路径/sayhi-agent-hub.jar \
  --sayhi.hub.mode=standalone \
  --sayhi.hub.project-id=P \
  --sayhi.hub.autonomy.enabled=true \
  --sayhi.hub.autonomy.project-id=P \
  --sayhi.hub.autonomy.node-bin=/绝对路径/node \
  --sayhi.hub.autonomy.cli=/绝对路径/sayhi-agent-cli/cli.mts \
  --sayhi.hub.autonomy.git-bin=/绝对路径/git \
  --sayhi.hub.autonomy.claude-bin=/绝对路径/claude \
  --sayhi.hub.autonomy.agy-bin=/绝对路径/agy

# 2) 浏览器只收藏统一入口：${SAYHI_HUB_BASE}/external.html
# 3) 以后常驻期间只提工单，不再重启或另开端口：
CLI=/绝对路径/sayhi-agent-cli/cli.mts
node "$CLI" autonomy submit --project P --title "新任务标题" --brief-file - <<'BRIEF'
公开任务简报……
BRIEF
```

可选配置 `sayhi.hub.autonomy.poll-ms`（默认 `2000`）、`sayhi.hub.autonomy.timeout-ms`（默认 `7200000`，`0` 表示不加 CLI 超时）、`sayhi.hub.autonomy.split-review`（默认 `false`）、`sayhi.hub.autonomy.neon-only`（默认 `false`）与 `sayhi.hub.autonomy.recheck-design-run-id`（默认空，仅允许单个 UUID）。其中设计拒权补核仅在两种受控范围启用：其一是本次运行期间新发生的首个 `agy` 设计 `STAGE_NOT_CONFIRMED` 暂停失败，在进程退出、记录落盘后由 Hub 触发单次只读补核；其二是本机通过 `sayhi.hub.autonomy.recheck-design-run-id=<runId>` 明确指定的一个历史暂停工单，其余历史工单绝不自动激活。补核前先落盘独立占用字段 `designReadDeniedRecheck`（历史配置项亦在进程内仅评估一次），原子重读请求与工单清单并校验全部一致后才持久化 `designReadDeniedRetries=1` 并发起唯一一次纯文本设计续跑，重启后不重复补核、不重发也不重复计量，绝不代用户审批。仅显式开启 `sayhi.hub.autonomy.neon-only=true` 时，Hub 跳过 `claude-bin` 等 Claude 依赖与调度，设计、开发、独立复核全流程均以全新独立会话运行 `agy / gemini-4-neon-high`（不触发任何 Claude 或 Opus 实测，复核仍维持同模型不同独立会话的零工具、整份补丁与审批校验门槛，工作台如实展示全 Neon 路线）。仅显式开启 `sayhi.hub.autonomy.split-review=true` 时，Hub 才会对 `claude` 与 `agy` 的 `review` 调用追加 `--split-review`：请求未超 `175000` 字节的小补丁仍走单次原生复核；超限时按 CLI 既有完整文件边界执行严格分片复核（`claude` 按原始 UTF-8 提示词预检，`agy` 按一行 stream-json 信封预检），各片独立会话且不跨客户端/模型复用中间片，任一前片出现 `CHANGES_REQUESTED` 或 `BLOCK` 立即停止并由 Hub 暂停，某片触发确证 5h 限额（`QUOTA_5H`）时立即停止并按既有规则单次切换备用复核，最后一片产出全量回执并通过审批闸门后才进入待批。用量上，每次调用（含已通过前片、失败与部分完成）均以独立终态各计量一次，最后一片仅在全量复核回执事件计量一次（不双算）。未开启 `split-review` 时，两种复核均沿用单轮 `175000` 字节上限，绝不截断、自动分片或静默换渠道。未开启 `neon-only` 时，三个模型配置若被改成其它值，调度会停下，不会静默换渠道；开发和复核仍使用本机已有 `claude` 及其火山方舟配置，不创建新客户端，也不降低凭证要求。

失败、中断、缺终态、缺交接产物、补丁/回执不一致都会暂停。Hub 进入 `awaiting_user` 前复用工作台详情审批闸门（`ExternalHubService.detail`）完整核验当前补丁与回执摘要匹配、`PASS`、零阻断、`gate.ready` 无问题且无已有用户决定；缺失、损坏、陈旧回执或 `CHANGES_REQUESTED` 均暂停，已有用户最终决定（`approved`/`rejected` 或当前补丁已绑定同意/拒绝决定）时，Hub、`run start` 及手动 `autonomy submit`/`retry`/`prepare`/`collect` 均拒绝执行或覆盖状态。待审批或暂停后，若用户在本机按现有新补丁重置规则登记了新补丁（补丁摘要变更且复核已重置为 `pending`，且非未知/未核实调用暂停），可再次执行 `autonomy submit --project P --run <runId>`，Hub 仅接力新版本补丁的独立复核，不重跑已完成开发，也绝不自动重跑旧补丁或恢复未知调用；若调度因 `CHANGES_REQUESTED` 暂停后，操作者按正规 CLI 在原工单登记了不同的新补丁并已单独完成该新补丁的独立复核（无活动/未明请求、旧 `launch` 或用户决定，设计/开发均 `done`，`review` 已 `done` 且与新补丁全量真实回执匹配、`PASS`、零阻断、`gate.ready` 无问题），再次执行 `autonomy submit --project P --run <runId>` 时 Hub 仅读取核验并直接同步至 `awaiting_user`，不启动任何客户端。其余失败或锁恢复仅允许在 Hub 已进入 `paused` 状态后使用下面这条显式本机命令重试首个未完成阶段；确认会绑定当次 `pauseId` 且必须晚于暂停时刻、仅消费一次，Hub 处于 `queued`/`launching`/`running` 期间到达的确认不会遗留到后续失败，已完成阶段也不会重跑：

```bash
node "$CLI" autonomy retry --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 --confirm-retry

# 只读离线核验：对因 STAGE_NOT_CONFIRMED 暂停的自主设计工单复用同一原生证据逻辑报告能否证实 DESIGN_READ_DENIED 与简短原因
node "$CLI" autonomy inspect-design --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 [--json]
```

独立 `autonomy inspect-design --project P --run R [--json]` 与 Hub 补核的职责边界：
- 独立 `autonomy inspect-design`（严格只读）：仅读取已有真实本机工单、自主状态与请求、受信 live `cli:agy` 终态/模型/attempt/session 与本机 `0600` 原生会话库元数据（与在线兜底共用同一套核验模块），兼容旧版记录同一步 `ACTIVE`/`ERROR` 发出 1 或 2 条工具提醒但绝不靠提醒次数判断安全，严格核验 `state.route` 与设计模型一致、无未消费或重试请求、无在途调用/状态冲突/已接续、原生步骤元组与项目公开文件目标一致；绝不调用模型、绝不写库、绝不修改原工单状态/事件/回执、绝不自动重发历史任务；仅输出脱敏结论与简短原因（不输出本机绝对路径、数据库路径或会话正文），且离线报告绝不等于模型成功或人工审批。
- Hub 受控单次接续（仅 Hub 侧写状态与调度）：仅对本次新发生的待补核设计失败暂停或 `sayhi.hub.autonomy.recheck-design-run-id` 明确指定的单个历史工单，在进程退出、记录落盘后先持久化 `designReadDeniedRecheck` 占用，再调用可信本机只读 `autonomy inspect-design --json` 并原子重读请求与清单复核全部一致性；只有全部通过才由 Hub 持久化配额并发起一次全新纯文本设计（`--design-plain-retry`），保留原失败与真实用量，重启不重发、不代审批，后续仍沿用正常开发、收集、独立复核与最终人工审批；未通过或异常时维持暂停态，等待人工处理。
### 5h 限额切换的严格边界

只有 **Claude 唯一可信失败终态**（`type=result`、`is_error=true`，已核验 UUID 会话、真实模型、单次 `init`、无冲突且未超时中断）满足以下之一时才写 `reasonCode=QUOTA_5H`（并与原生限额错误 `body` 一起落盘到 `terminal` 事件）：① `result` 严格匹配单行固定格式 `API Error: Request rejected (429) · You have exceeded the 5-hour usage quota. It will reset at ...` 且重置时刻与时区偏移合法；② 该 `result` 终态显式供应商字段同时证明「限流失败 + 明确 `5h`/`18000` 秒窗口 + 已耗尽」。绝不从 `type=error` 中间事件、无关工具、用户消息、普通正文、普通 429 或中断结果推断。Hub 每次发起绑定唯一 `--attempt-id`，防止旧 `attemptId` 或陈旧 `QUOTA_5H` 重复触发；触发后仅切换一次（开发转 `agy / gemini-4-neon-high`，复核转 `agy / claude-opus-5-5-high`），保留失败真实用量与已持久化备用路线，未恢复前重启或恢复继续走该路线。

Kimi 与 GLM 共用同一火山方舟套餐：在 Hub 准备发起独立复核时（仅选路时按需读取，不轮询全扫），若严格核实本工单内存在尚未过期的原生 `cli:claude` 开发 5h 限额失败终态（同项目与 `runId`、`type=terminal`、`stage=develop`、`agent=claude`、`source=cli:claude`、`provenance=live`、`nativeSession=true`、UUID 会话、真实 `attemptId`、`model=kimi-k3-1-pro-261024`、`title=阶段未成功：develop`、明确标记 `reasonCode=QUOTA_5H`（不能为空；旧 CLI 仅有错误正文而无明确标记的一律不采信）、单行固定错误前缀与按实际时区解析一致且在 5h 有效窗内尚未到期的重置时刻，且之后无同套餐 Claude 成功记录），同时当前 `develop` 已由 `agy / gemini-4-neon-high` 真实 `done` 完成，Hub 会直接持久化并派给固定备用独立复核 `agy / claude-opus-5-5-high`，不再请求受限 GLM，仍在真实全量原生回执通过审批闸门后停在人工审批。过重置时刻或确认恢复后再提交新复核版本，自动恢复主路线 `claude / glm-5-4-261123`；绝不因无 `QUOTA_5H` 标记的旧事件、导入事件、其它项目或子任务、对话正文、工具输出、模糊限流或过期证据切换。设计没有备用渠道；条件不完整、备用也失败或元数据形状不认识时只暂停。

默认路线下，若独立复核实际运行 `agy / claude-opus-5-5-high` 时收到可信的 Antigravity 供应商 5h 第三方额度耗尽失败终态（唯一 `result` 且 `status=ERROR`、非零退出如 `exit 3`、UUID 会话、模型与零工具/零拒绝核验通过，且仅由 `step_update` 的 `error_message` 或 `result` 错误元数据明确报告 `5-hour third-party usage limit reached` 或显式 5h 耗尽结构化字段，绝不依据正文、工具、普通 429 或断网推断），CLI 落盘 `reasonCode=QUOTA_5H` 并保留真实失败记录、会话与用量；Hub 核验该原生事件与 `attemptId` 后，仅针对当前补丁版本在同工单新会话切换一次到 `agy / gemini-4-neon-high` 接续独立复核（不重跑设计或开发，重启不重复发起，换补丁按现有规则重置；缺乏可信证据或身份不匹配时直接暂停）。

### 只读 API 与事件约定

原详情接口新增 `autonomy` 和 `waitingOn`，汇总中原工单链接追加 `#approval`：

- `autonomy.status=queued|launching|running|paused|awaiting_user`；`waitingOn=hub|human-check|user`。
- `sayhi.hub.max-events`（默认 `5000`）：控制单次详情返回的事件条数上限，并跳过非法文件名、符号链接与超大文件，按文件大小与修改时间缓存解析结果（含跳过项），避免每轮重读海量文件。当有效事件超过上限时，Hub 优先保留真实终态、复核、调度、计量、对话等必要事件，再保留最新普通 `step`/`tool` 步骤，并在返回列表中附一条只读提示（不落盘、无模型计量、不伪造系统状态）。但该机制并非完全无限：若目录文件数触达安全扫描上限、存在被跳过的异常/超大文件，或必要与计量事件本身超过 `max-events`，未扫描或超限裁剪的早期事件将不计入本次详情与汇总用量（审批闸门仍基于清单、产物与回执核验）。如需在预览中翻阅大工单完整动作，启动 Hub 时显式调大 `--sayhi.hub.max-events` 即可。
- `autonomy.action` 为当前 `design|prepare|develop|collect|review`，`route` 给出固定 Agent/模型路线，`detail` 为安全暂停说明。
- `events[].reasonCode=QUOTA_5H` 标橙，`WAITING_APPROVAL` 标紫；`autonomy.status=paused` 及其它暂停码标红。Hub 调度事件均标记 `source=hub-autonomy`，实际事件类型为 `type=step`（阶段交接，标题说明调度动作，正文说明 Agent、CLI 调用方式、模型和任务）与 `type=meta`（接单、核实、限额切换、暂停、等待审批等状态记录）。
- **设计阶段只读被拒自动接续查看说明**：当同一设计阶段存在真实结构化的 `DESIGN_READ_DENIED` 终态，或存在唯一 `live` `hub-autonomy` 设计 `step`（`reasonCode=DESIGN_READ_DENIED`）且可严格回溯其前唯一无原因码的 `live` `cli:agy` 设计终态（展示为「原生补核确认只读被拒」，不改写原事件）时，外部工作台工单概览区会自动展示「初次只读被拒 → 自动接续（最多一次）→ 最新结果」中文摘要；仅 `live` `hub-autonomy` 设计 `type=step` 的 `DESIGN_READ_DENIED` 交接才判定为已自动接续（`type=meta` 说明或暂停记录单独不计为自动接续），明确区分首轮历史失败与当前进度、说明是否重复发起，并分别列出首轮与自动接续两次真实终态已记录的 Token（不重复累计，缺失或进行中未回报项显示非 0 提示，不代表实际账单）。该说明完全基于持久化事件与阶段字段生成，Hub 重启后刷新页面仍可回看；未出现对应结构化证据的普通工单保持原有显示不变。
- 结论、模型真实终态和用量仍来自原 CLI 事件/回执；调度事件 `agent=Hub` 且用量未知，不能充当审批证据。公开事件不含程序路径、环境变量或完整命令。

持久化文件位于 `autonomy/requests/P/R.json`、`autonomy/state/P/R.json`，隔离副本工作区位于私有 `worktrees/P/R`（同时 `git worktree` 会在原仓库管理区 `.git/worktrees/` 写入 worktree 元数据，不改动原仓库工作区或 HEAD）。Hub 重启后先核对原 PID 与启动时刻，再读 CLI 清单；身份不明或可能仍有孤儿调用时不会自动重发。未显式开启 `sayhi.hub.autonomy.split-review=true` 时，超过原生复核请求上限的补丁会暂停而不截断，Claude 与 Antigravity 复核均不自动分片。

## 一、从 Codex 当前窗口使用的完整命令

```bash
CLI=/绝对路径/sayhi-agent-cli/cli.mts          # 用 node 直接运行
node "$CLI" help

# 1) 登记项目（根目录必须是绝对路径）
node "$CLI" project add --id P --root /绝对路径/项目根 --name "项目名" --external-id EXT-1

# 2) 创建 run：显式 projectId + 新 UUID runId + 经整理的公开任务简报（stdin）
node "$CLI" run create --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 \
  --brief-file - --title "外部协作为主页面增加外部执行入口" <<'BRIEF'
公开简报：目标、范围、约束、验收要点（不要粘贴 Codex 原始指令）。
BRIEF
# 创建后、启动前即可打开输出里的详情链接
# 新建子任务时可追加 --parent "$PARENT_RUN"；已有任务也可事后显式关联/解除。
# 先把 CHILD_RUN、PARENT_RUN 分别设为子任务和主任务的 UUID：
node "$CLI" run link --project P --run "$CHILD_RUN" --parent "$PARENT_RUN"
node "$CLI" run link --project P --run "$CHILD_RUN" --unlink
# 仅允许同项目单层主/子；跨项目、自指、成环、多层均拒绝，失败不改清单。
# 关联/解除已有子任务时，进行状态只检查被修改的子任务；其有进行中或尚未核实的尝试才拒绝。
# 主任务仅作只读校验，不要求空闲，也不修改其清单；--parent 不能为空，也不能与 --unlink 同用。
# 主任务详情页的“主/子任务汇总”可进入各原工单的按会话用量与对话，并查看合并时间线和汇总用量。
# 汇总只读；差异、复核和审批始终属于各原工单，不能在主单批量审批。

# 3) 发起一次 attempt（每次调用前都会打印可打开的 URL；新会话，不续跑）
node "$CLI" run start --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 \
  --stage design --client claude --bin /绝对路径/claude --prompt-file - <<'PROMPT'
公开任务简报……
PROMPT

# 4) 登记产物（设计文档 / Git 补丁 / 摘要 / 评审报告）
node "$CLI" artifact add --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 \
  --kind patch --stage develop --file /绝对路径/change.diff --label "开发补丁"

# 5) 登记独立复核回执（调度端单轮 JSON，CLI 会核对补丁真实 sha256；真实分片可传按序数组）
node "$CLI" import review --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 --file - < receipt.json
# 6) 查看状态 / 事件 / 链接
node "$CLI" run status --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2
node "$CLI" run events --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 --jsonl
node "$CLI" url --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2

# 进程消失后：标记中断，已完成阶段不重跑，新重试使用新 attempt
node "$CLI" run resume --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2
```

`--bin` 必须是本机可配置的可执行文件**绝对路径**，固定 argv、`shell:false`，不拼接 shell。
`--prompt-file -` 表示从 stdin 显式传入任务简报；原始提示词不落盘。

项目迁移后若仍保留旧入口，`project add --root` 可继续传用户提供的入口路径（如 `/workspace/link/project`）；CLI 记录规范词法入口，真实根与执行目录仍取 realpath。
祖先会话模式的 `--cwd` 可传该入口之上的工作目录（如 `/workspace`）；每次判定都会重验入口 realpath 必须仍等于登记真实根，链接改向即不再匹配，不扫描或猜测软链。

## 二、调度端如何调用客户端、拿最终正文与退出码

`run start` 由 CLI 直接 `spawn` 客户端并解析流式 JSON：

| 客户端 | 实际 argv（bin 之后） | 终态判定 | 规范化用量 |
| --- | --- | --- | --- |
| `claude` | `-p --output-format stream-json --verbose`（`--stage review` 固定启用只读单轮禁工具参数；仅显式传入时追加 `--model M`） | `type=result` 且 `is_error!=true`（严格复核要求 `is_error=false`）且退出码 0 | `input+output+cache_read+cache_creation` |
| `mcode` | `exec --input - --output-format stream-json --model minimax/MiniMax-M4 --advisor off --permission smart --no-ptc` | `exec.completed.result.status=succeeded` 且退出码 0 | `usage.totalTokens`（已含缓存，不再相加） |
| `agy` | `--no-server --sandbox --mode accept-edits --disable-slash-commands --input-format stream-json --output-format stream-json`（`--stage review` 时追加 `--settings <严格 JSON>`） | `result.status=SUCCESS` 且退出码 0 | `input+output+cache_read`（`total_tokens` 不含缓存） |

- 任务简报一律经 **stdin** 传入（`agy` 为一行 `{"event":"user","message":{"content":…}}`）。
- 最终正文：终态事件的 `body`（claude `result` / mcode `result.output` / agy `result.response`），也可用 `run status --json` 或 `run events --jsonl` 取。
- 退出码：CLI 自身在终态非成功时 `exit 1`；`run status` 中可见 `exitCode`、`terminal`、`reason`。
- **不会因为 exit=0 就认定成功**：必须收到真实终态事件且终态成功；缺终态记为 `unknown`→阶段 `interrupted`。
- 复核阶段只读：不授权 shell，用严格 `--settings` 关闭工具（固定内置值，禁止覆盖），受审补丁由调度端作为材料送入 stdin。
- 只抽取公开文本与工具名；思考块、工具输入输出、原始参数与环境一律不落盘。用量只在终态记录一次；`usageIncomplete` 或字段缺失记为「用量未知」。

### Claude 显式模型与原生复核

- 任意阶段显式传 `--model M` 时才给 `claude` 追加同名参数；未传不添加默认模型。开发与复核均遵守这一规则。
- 所有 `review + claude` 均维持只读启动限制（`--restricted --setting-sources user --strict-mcp-config --no-session-persistence --disable-slash-commands --permission-mode dontAsk --tools '' --max-turns 1`）。只有 `review + claude + 显式 --model + 当前 run 已登记补丁` 同时成立时，才将**完整 UTF-8 补丁原样置于 stdin** 并启用严格证据核验与审批回执登记；已登记补丁不可读或摘要与清单不符时会在启动模型前直接阻止，不会降级为无补丁讨论。最终原始 UTF-8 请求超过 175000 字节时默认在启动模型前拒绝，不截断、不自动分片；仅显式加 `--split-review` 时按既有完整文件边界执行严格分片复核并登记含 `coverage` 的 `CLAUDE_CODE` 原生回执。无补丁时即使指定模型也只作只读讨论，不注入补丁、不生成审批回执。
- 严格协议处理 `system/subtype=init`、`assistant` 与唯一 `type=result`：必须给出一致的 UUID `session_id` 和真实模型；终态 `model`（或唯一 `modelUsage` 键）、初始化模型、回复模型与显式请求模型必须一致，字段冲突、多个 `modelUsage` 模型、重复终态均拒绝。`result.subtype=success`、`is_error=false`、进程退出码 0、`num_turns=1`、工具数 0（含 `tool_use`、`server_tool_use`、`mcp_tool_use` 及服务端工具计数）、`permission_denials` 必须实际存在且为空数组；缺失或冲突证据均不默认成功。
- 模型回复第一行只能是 `PASS` 或 `CHANGES_REQUESTED`，第二行只能是被审补丁的完整 64 位 sha256，第三行起为复核正文；正文内以 `BLOCK:` 开头的行计为阻断项。CLI 登记前核对第二行与当前补丁真实字节摘要。
- 原生回执以 `source=native-review`、`runtime=CLAUDE_CODE`、`agent=claude` 登记，并绑定项目、run、本轮 review attempt、补丁摘要、显式请求模型和真实会话。复核会话不得复用本任务设计或开发会话；Hub 在展示审批状态及本人提交审批前都会重新核对当前清单、补丁与回执摘要，并核验 `turns`/`tools`/`denied`/`exitCode`/`blocking` 为真实整数。
- `usage` 四项齐全时才形成已知 Token 合计；回执只保留必要的模型与计量数字，不保存原始未筛选 JSON，不重复保存 `modelUsage`，缺字段记「未上报（非 0）」，不补零，也不阻断 Claude 回执登记。有效回执承担一次终态计量，同源 terminal 不重复累计；复核失败仍保留真实终态用量。页面展示的客户端和模型不代表套餐或计费归属。

## 三、Codex Hooks：配置、显式绑定、撤销

```bash
# 查看将写入的官方 project-hooks 模板
node "$CLI" hooks template

# 默认项目范围：生成/合并 <项目根>/.codex/hooks.json（已有设置不覆盖，原文件先备份为 hooks.json.sayhi-bak）
node "$CLI" hooks install --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2

# 只跟这一个 Codex 窗口（大工作区）：必须同时给 --project --run --session --cwd
# --cwd 必须是已存在的准确祖先工作目录；拒绝根目录、用户家目录、无关目录，缺 --run 或 --session 一律拒绝
node "$CLI" hooks install --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 --session "$CODEX_THREAD_ID" --cwd /绝对路径/workspace

# 显式绑定：单个会话 / 指定项目
node "$CLI" hooks bind --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2 --session "$CODEX_THREAD_ID" --cwd /准确/目录
node "$CLI" hooks bind --project P --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2

# 撤销
node "$CLI" hooks unbind --session "$CODEX_THREAD_ID"
node "$CLI" hooks unbind --project P
node "$CLI" hooks unbind --run 3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2
node "$CLI" hooks uninstall --project P
node "$CLI" hooks uninstall --project P --cwd /绝对路径/workspace   # 只移除本项目本目录本 CLI 的条目

# 自检（只绑会话也算通过）
node "$CLI" hooks doctor --project P
node "$CLI" hooks doctor --project P --cwd /绝对路径/workspace
```

生成的模板形如（顶层 `hooks`，五类事件）；请运行 `hooks install` 生成实际路径，不要直接复制下列占位路径配置：

```json
{"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"node /abs/hook.mts --data-dir /abs/private","timeout":5}]}],
"PreToolUse":[{"matcher":".*","hooks":[{"type":"command","command":"node /abs/hook.mts --data-dir /abs/private","timeout":5}]}],
"PostToolUse":[{"matcher":".*","hooks":[{"type":"command","command":"node /abs/hook.mts --data-dir /abs/private","timeout":5}]}],
"PostModelRequest":[{"hooks":[{"type":"command","command":"node /abs/hook.mts --data-dir /abs/private","timeout":5}]}],
"Stop":[{"hooks":[{"type":"command","command":"node /abs/hook.mts --data-dir /abs/private","timeout":5}]}]}}
```

**必须由用户按 `/hooks` 审查并信任该项目配置后才会生效**；CLI 不修改任何信任设置。

Hook 行为边界：
- 只从 stdin 读取 `session_id、cwd、turn_id、hook_event_name、tool_name、tool_use_id`；`PostModelRequest` 另收 `model、request_id、attempt_number、response_id、status、token_usage`，不读 error、原文、工具参数、输出、提示与思考内容。
- 默认严格核对 canonical `cwd` 必须位于登记的项目根内；未绑定或有冲突一律忽略，**绝不按“最近项目”猜测**。
- 显式会话绑定要求：绑定目录与项目根是「真祖先 / 同根 / 子目录」，或已登记词法入口严格位于绑定目录下且当次 realpath 等于登记真实根；Hook 送来的 canonical `cwd` 必须与绑定记录**逐字相等**，其余一律忽略（不匹配兄弟项目）。
- 祖先模式（`hooks install --project P --run R --session S --cwd <祖先工作目录>`）写出的命令带 `--scope-project P`：祖先会话匹配必须带该项目的 scope，且只认该项目、该会话、该精确目录的绑定；**没有匹配的会话绑定时完全忽略，绝不凭祖先项目级绑定兜底**；命令里不含会话 ID 与任何用户内容。
- 遇到已存在但形状不对的 JSON（顶层非对象、`hooks` 非对象、事件值非数组）、软链接 `.codex` 或软链接 `hooks.json` 时**一律不改**：先完整验证再写，不覆盖原配置，不 chmod 已有目录。
- 卸载只移除「本项目 + 本目录 + 当前 CLI」的条目（`--cwd` 可指定祖先目录），别人的命令与配置原样保留。
- 不联网、不调用模型、不等待 Hub、不输出阻塞决定或附加上下文；任何异常按非阻塞方式退出 0，只写脱敏错误码计数到 `diagnostics/`。
- 去重键 `hook|会话|turn|事件|toolUseId`，重复投递只忽略；用量事件优先按 `request_id+attempt_number` 去重，其次 `会话+turn+response_id`，同一 turn 的多个请求不合并。
- 计量协议固定：`type=usage`、`agent=Codex`、`stage=orchestrate`、`provenance=hook`；真实请求单独显示 Codex 用量，token 事件不改变设计/开发/复核的完成状态。
- `token_usage` 为 null 记未知；正常只计非负安全整数 `total_tokens` 一次，`input_tokens`、`cached_input_tokens`（属 input 的一部分）、`output_tokens` 仅作明细，不叠加 `reasoning_output_tokens`、`cached_input_tokens` 或 cacheRead；缺失稳定标识时记为用量未知。
- 项目层 Hook 只在准确 cwd 生效，默认不扩父目录、不注册全局；`.codex/hooks.json` 只在**用户本人已信任的项目层**加载，仍须由用户主动 `/hooks` 确认，CLI 不修改任何信任设置。

## 四、导入格式（JSONL，每行一条）

`import events --source <来源> --file -` 接受以下字段（其余字段一律丢弃，不落盘）：

```json
{"time":"2026-12-24T06:00:00.000Z","agent":"claude","type":"message","title":"公开回复","body":"……","model":"claude-sonnet-4","sessionId":"<原生会话或空>","stage":"design","nativeId":"原始事件标识","tokens":{"input":10,"output":20,"cacheRead":30,"cacheCreation":40}}
```

- `type` 取值：`meta | message | tool | step | terminal | review | handoff | file`。
- `tokens`：`{"known":false}` 表示未知；或给 `input/output/cacheRead/cacheCreation/total`，`cacheIncluded` 表示总量是否已含缓存。
- 落盘字段（每条事件一个不可变文件 `events/<eventId>.json`）：
  `version, namespace=external, eventId, time, receivedAt, projectId, runId, attemptId, agent, stage, type, title, body, model, tokens, sessionId, nativeSession, provenance(live|hook|import), source, nativeId, dedupKey`
- `eventId = sha256(dedupKey)` 前 32 位，重复投递天然幂等，不重复累计用量。
- 认证配置、密钥、原始命令与原始模型流都不落盘；正文会做脱敏与长度截断。
- 没有原生会话标识时 `sessionId` 为空、`nativeSession=false`，界面显示「无原生会话」，绝不补造。

复核回执（`import review`）必须满足：`runtime=ANTIGRAVITY`、`sessionId` 为 UUID、`status=SUCCESS`、`turns=1`、`tools=0`、`denied=0`、`execution.exitCode=0`、`model` 非空；`result` 首行 `PASS` 或 `CHANGES_REQUESTED`，第二行完整 patch sha256，其后为正文（以 `BLOCK:` 开头的行计为阻断项）。CLI 会重新计算补丁真实 sha256 并与回执比对，不一致直接拒绝。

### 大补丁分片复核：显式开关、完整覆盖与调用成本

大补丁不得静默截断，因此 `review + agy`（按**最终一行 stream-json UTF-8 请求**，含 JSON 信封）与 `review + claude + 显式 --model`（在已登记补丁时按**最终原始 UTF-8 提示词**）均按 **175000 字节**上限严格预检：

- 请求不超过 **175000 字节**：仍按原流程只调用一次；即使给了 `--split-review`，小补丁也不增加调用。
- 超过该值且未给开关：默认退出，不启动模型、不写运行状态，并提示 `--split-review`。绝不截断后发送。
- 显式给 `--split-review`：只在原始 `diff --git` 完整文件单元之间按原顺序分组，片文本目标约 **145000 字节**；单个文件单元超过 **155000 字节**会明确拒绝，不能从文件中间切断。全部片拼接必须与原补丁逐字一致。
- 最多 **8 片**，补丁原文最多 **1160000 字节**；所有片（包括最后一片的前片摘要预留）都在第一次调用前预检。任一片预计超过 175000 字节即整体中止。简报过大时请缩短简报，不能靠分片消化固定开销。
- 每片都是一次独立、真实、单轮、零工具的 `runClient` 调用，会产生相应模型调用费用。以 259738 字节补丁为例，若文件边界允许，通常分为 CLI 与 Java+Web 两片，即两次调用，而不是一次截断调用。

```bash
# 大补丁：显式启用分片；简报仍走 stdin
node "$CLI" run start --project "$P" --run "$R" --stage review --client agy \
  --bin /绝对路径/agy --split-review --prompt-file - <<'PROMPT'
公开复核简报：逐片完整审查，最后一片检查跨模块并给全量结论。
PROMPT

# 若进程消失，先按原流程 run resume；只有明确决定续验才加 --confirm-retry
node "$CLI" run start --project "$P" --run "$R" --stage review --client agy \
  --bin /绝对路径/agy --split-review --confirm-retry --prompt-file - < /绝对路径/review-brief.txt
```

每片请求都带完整补丁 sha256、片序号与原始 UTF-8 字节区间。该片原文之后附尾标和本片 sha256，回执必须满足：

1. 第一行 `PASS` 或 `CHANGES_REQUESTED`，第二行完整补丁 sha256；
2. 第三行严格为 `COVERED <本片sha256>`。摘要只在原文后的尾标提供，因此截掉后段就无法通过回显校验；
3. 最后一片另须第四行 `FULL_PATCH <完整补丁sha256>`。它收到前片真实 PASS 的只读摘要（真实会话、模型、终态、片 sha256、审查要点），必须检查跨模块并给全量结论。

前片无阻断 PASS 只登记公开独立 `terminal` 事件及真实用量，不生成 receipt、不进入 `awaiting_user`。每片都必须满足严格协议与独立会话约束（不得复用本任务设计/开发会话或前片会话，Claude 另须匹配显式 `requestedModel`）；前片失败、`CHANGES_REQUESTED` 或含 `BLOCK:` 会立即停止，后续片不发送、不自动重试，其中 Claude 确证 5h 限额记录 `reasonCode=QUOTA_5H`。只有最后一片通过严格协议和覆盖校验的真实全量结论才进入 `saveReceipt`（`agy` 记 `ANTIGRAVITY`，`claude` 记 `CLAUDE_CODE` 及 `requestedModel` 等完整严格字段）；最后一片为 `CHANGES_REQUESTED` 时仍保持该结论。有效全量回执的 `coverage` 记录片数及所有片 sha256。

显式续验仅复用同一客户端、同一模型、同一完整补丁与分片边界下由本 CLI 已核实的 live 无阻断 PASS 前片，不自动重发这些片，也不跨模型或混入外部导入/失败结果；同补丁已有 `CHANGES_REQUESTED` 或 `BLOCK` 时禁止原补丁重试。失败片及后续片仍须真实调用，每次调用真实用量只记一次：最终有效 live 回执承担最后一片用量，终态事件不重复计量。

调度端也可导入真实分片回执：`import review --file -` 接受按序 JSON 数组，每项字段与单份回执相同，`result` 使用上述三行/四行协议。数组片数、顺序、每片 sha256 必须与当前补丁按同一算法重新计算的完整文件分组完全一致，会话不得重复。所有项先验证完毕再登记；前片必须是无阻断 PASS，最终只采用最后一份带 `FULL_PATCH` 的回执。前片记为独立终态与用量，live 与 import 以会话、补丁和片摘要去重，避免重复记费。

```json
[
  {
    "runtime":"ANTIGRAVITY",
    "sessionId":"11111111-1111-4111-8111-111111111111",
    "model":"实际模型",
    "status":"SUCCESS",
    "turns":1,
    "tools":0,
    "denied":0,
    "exitCode":0,
    "usage":{"input_tokens":100,"output_tokens":20,"cache_read_tokens":0},
    "result":"PASS\n<完整patch sha256>\nCOVERED <第1片sha256>\n第1片审查要点"
  },
  {
    "runtime":"ANTIGRAVITY",
    "sessionId":"22222222-2222-4222-8222-222222222222",
    "model":"实际模型",
    "status":"SUCCESS",
    "turns":1,
    "tools":0,
    "denied":0,
    "exitCode":0,
    "usage":{"input_tokens":120,"output_tokens":30,"cache_read_tokens":0},
    "result":"PASS\n<完整patch sha256>\nCOVERED <第2片sha256>\nFULL_PATCH <完整patch sha256>\n跨模块与全量结论"
  }
]
```

```bash
node "$CLI" import review --project "$P" --run "$R" --file - < split-receipts.json
```

## 五、人工审批与限制

- 审批由本机 Hub 写入 `decisions/<projectId>/<runId>/<decisionId>.json`，只记录外部意见；**不授予内部执行权，不合并、不推送、不发布**。
- 只有「补丁存在 + 回执存在 + 回执 patch sha256 与补丁真实字节一致 + 回执 PASS + 无阻断项」时，页面才提供同意/驳回。
- 只读时间线导入（`provenance=import` 的事件）不能伪造放行：放行只依据回执产物与补丁真实字节。
- 新补丁或新评审会使旧决定自动失效；同一（补丁, 评审）组合只能写入一次决定。
- 外部复核「通过」同样不等于内部完成。

## 六、目录结构

```
~/.sayhi-agent-cli/
  projects/P.json
  projects/P/runs/R/manifest.json
  projects/P/runs/R/events/<eventId>.json     # 不可变事件
  projects/P/runs/R/artifacts/<sha256>.*       # design/patch/summary/review/receipt
  bindings/session-*.json, project-*.json      # 显式绑定
  decisions/P/R/<decisionId>.json              # Hub 写
  inbox-archives/P/R.json                      # Hub 写（可撤销归档标记，独立于运行记录）
  diagnostics/<code>.count                     # 脱敏错误计数
```

## 七、从 Codex 调度：Claude 设计 → M4 开发 → 登记 git diff → agy 独立复核

```bash
CLI=/绝对路径/sayhi-agent-cli/cli.mts
P=myproj
R=3f1c0f2a-9c7d-4c1e-8b2a-5d6e7f8091a2

# 0) 登记项目与 run（简报走 stdin，只写公开简报，不落盘原始提示）
node "$CLI" project add --id "$P" --root /绝对路径/项目根 --name "项目名"
node "$CLI" run create --project "$P" --run "$R" --brief-file - --title "外部协作：为主页面增加外部执行入口" <<'BRIEF'
公开简报：目标、范围、约束、验收要点
BRIEF

# 1) 设计：Claude
node "$CLI" run start --project "$P" --run "$R" --stage design --client claude \
  --bin /绝对路径/claude --prompt-file - <<'PROMPT'
公开任务简报……
PROMPT

# 2) 开发：MiniMax Code M4（每次调用都是新会话，不续跑）
node "$CLI" run start --project "$P" --run "$R" --stage develop --client mcode \
  --bin /绝对路径/mcode --prompt-file - <<'PROMPT'
公开任务简报……（含设计产物路径）
PROMPT

# 3) 登记 git diff（只登记字节，不自动合并、不推送）
git -C /绝对路径/项目根 diff > /绝对路径/change.diff
node "$CLI" artifact add --project "$P" --run "$R" --kind patch --stage develop \
  --file /绝对路径/change.diff --label "开发补丁"

# 4) agy 直接复核（只读、零工具；补丁作为材料送入 stdin）
node "$CLI" run start --project "$P" --run "$R" --stage review --client agy \
  --bin /绝对路径/agy --prompt-file - <<'PROMPT'
公开复核简报……
PROMPT

# 5) 查看用量与可审批时间线
node "$CLI" run status --project "$P" --run "$R"            # 各阶段状态与终态用量（一次）
node "$CLI" run events --project "$P" --run "$R" --jsonl    # 事件明细
node "$CLI" url --project "$P" --run "$R"                   # 打开详情链接 = 可审批的时间线页面
```

绑定 / 撤销「当前大工作区窗口」的会话（Codex 窗口 cwd 是多项目 workspace，项目在其下的 `app/…`）：

```bash
# 只跟这一个 Codex 窗口：四个参数必须齐全，--cwd 是已存在的准确祖先工作目录
node "$CLI" hooks install --project "$P" --run "$R" --session "$CODEX_THREAD_ID" --cwd /绝对路径/workspace
node "$CLI" hooks doctor  --project "$P" --cwd /绝对路径/workspace     # 只绑会话也算通过，不再误报退出 1
node "$CLI" hooks unbind  --session "$CODEX_THREAD_ID"                 # 撤销该窗口
node "$CLI" hooks uninstall --project "$P" --cwd /绝对路径/workspace   # 只移除本项目本目录本 CLI 的条目
```

边界（先读再跑）：

- 只登记经本 CLI 发起的调用与显式 Hook 事件；**不抓取绕过 CLI 的外部会话**，不读 Codex 日志；除上述自主设计 `cli:agy` 单步 `read_file` 拒权核验及 `autonomy inspect-design` 仅只读核对对应 UUID 原生会话库固定元数据列外，不读取任何客户端本地会话文件或会话正文。
- 审批只记录外部意见：**不自动改原仓库**，不合并、不推送、不发布；补丁只作为只读材料登记。
- 复核「通过」不等于内部完成；新补丁或新评审会使旧决定自动失效，同一（补丁, 评审）只能决定一次。
- 导入回执已通过且 `manifest=awaiting_user` 时，同一 patch 不会再直接调用任何客户端；换补丁后需重新独立复核。
- 恢复锁由 recovery guard 保护：并发 `run resume` 只有一个能进入，另一个直接拒绝；只有确凿死进程才回收旧锁。
- 公开回复按 4k 分段输出在对话里可展开，不做同步截断、不重复发言；终态用量仍只记一次。
- Hook 的 `.codex/hooks.json` 只在**用户本人已信任的项目层**加载，CLI 不改任何信任设置，仍须在受信工作区执行 `/hooks` 确认。

## 怎样核对设计接续有没有重复调用

在工作台查看工单概览、时间线或只读记录时，可按以下清单核对：

1. **先分清拒权与补核**：首次尝试被拒绝仍可能产生用量；只读补核只核验既有记录，本身不启动模型。
2. **核对合法接续与重启记录**：合法的自动接续是一次新尝试，应分别查看两次用量；以页面可见的阶段、状态、时间与记录为准（页面未必展示全部底层信息），若可见则对照同一 `attemptId`、`sessionId` 与同一回执，区分重启前后是同一调用还是额外调用。
3. **区分新补丁复核与重复启动**：登记新补丁后触发的是针对新补丁的独立复核，不要与原阶段重复启动混淆。
4. **正确看待缺失用量**：没有用量数据时仅按未上报处理，不可当零，也不能保证服务商未计费。
5. **分清触发范围**：新工单才会按规则自动处置，历史工单仅在显式指定时才纳入补核，注意区分来源。

## 统一收件箱异常工单的可撤销归档

- **适用范围**：仅允许对已停止、且原本位于「异常与待处理」（含失败、复核退回等）的单张工单手动填写非空原因后归档（支持写入后续工单号或合入依据）；不提供自动归档或批量归档，正在运行/排队、待审批或已有有效审批决定的工单不可归档。
- **与原始记录的关系**：归档标记独立保存在外部数据目录 `inbox-archives/<projectId>/<runId>.json`，绝不修改原运行目录、`manifest.json`、事件、原生会话、回执、审批决定、自主调度状态、请求、Token 用量、时间戳或原始失败状态。归档后工单移入「已处理 / 历史」并醒目标注「已归档」、归档原因及原始异常状态，绝不伪装为已审批、重试或删除；在历史中仍可搜索并打开原工单查看完整时间线、会话与用量。
- **恢复与自动失效**：已归档工单可随时单张确认恢复，恢复仅移除独立归档标记，使工单回到「异常与待处理」，不触发重试或调度。归档标记与当前工单状态版本绑定：页面过期时服务端拒绝写入并提示刷新；一旦工单产生新尝试、状态变化或新补丁，旧归档标记会自动失效，不再遮挡新的待处理异常。若归档标记文件损坏，该工单会降级按原分类正常展示，不会导致工单或列表消失。

## 工单详情动态运行图（执行泳道 / 协作架构 / 八图总览）

- **三视图与共用时间轴**：工单详情顶部默认展示深蓝色「执行泳道」，可切换暖白色「协作架构」与深青色「八图总览」，切换视图保留当前选中步骤。运行中工单默认实时跟随最新步骤，人工暂停、回看、拖动或定位异常后不被增量轮询拉回，可一键回到实时；历史工单默认总览全程并支持从头回放。
- **只读与真实性边界**：动态运行图仅复用外部工作台现有详情、聚合事件与增量轮询数据，纯只读不触发任何模型、写接口或外网请求，不将原始数据写入浏览器持久存储；按项目、工单与身份严格隔离并在切单/离页时清空状态与计时器。缓存用量归属总量不重复累加，未知用量标「未上报（非 0）」，独立复核与人工审批严格分离，无回执子单不冒充主单通过，回放历史早期步时不提前揭示后续登记补丁。

## Token 用量账本与双口径边界（SH-01）

- **同源只读账本**：`detail.usage.ledger` 与 `aggregate.usage.ledger` 由 Hub 同一套只读账本构建逻辑产出，沿用既有执行（`terminal`/`review`）与调度（Codex `orchestrate` 计量）去重分类口径，保留既有正确总量不二次累加；支持单单与整组清晰切换，不因浏览页面或轮询增记用量。
- **三态与缓存双口径**：严格区分「无调用」「真实已报零」「未知 / 未上报（含启动/阶段失败缺回执）」，已有真实回执自动消解同槽位未知占位；将「输入已含缓存」与「缓存单独计入」分开列清，仅在细分字段可信时展示非缓存输入与缓存占比，避免重复加。当前均为客户端观测回执口径，缺失预算不造数、不估算金额，供应商实际扣费与套餐占用以供应商账单为准。

## 统一收件箱按需求归组与归档隔离（SH-02）

- **严格基于 `parentRunId` 归组**：统一收件箱（`/external.html`）默认按「按需求分组」展示，仅在同一已授权项目内依据明确的 `parentRunId` 组装根需求与多层子工单树，支持一键切换「平铺清单」并保留项目筛选、状态分桶、搜索、轮询刷新、详情深链与手动展开状态。绝不按标题、简报线索或时间猜测归属，也不逐单读取详情；无父标识的等待单、父单不存在、跨项目指向或循环引用均保持独立可追溯并标注核对提示。
- **需求卡片、待批防隐藏与归档隔离**：需求卡片基于收件箱已有只读字段优先列出目标、当前处理、最近完成、下一步与待你处理，默认折叠历史关联子单并保留原始 `waiting` 状态、归档原因与明确有依据的后继链接；未归档与已归档分区严格隔离，跨归档边界仅以只读上下文头呈现且不重复计数。任何真实待审批或异常子单均在卡片「待你处理」区或顶部提示条中保留直达原工单的操作入口，严格定位子单本身，不由根单代批；用量明细继续以 SH-01 单单/整组账本为准，不在收件箱自行相加多单 Token。

## 长任务顺序队列（SH-03，默认关闭、可控接力）

队列草稿与状态独立保存在 `<SAYHI_EXTERNAL_DIR>/queue/`，不污染原收件箱计数与分组；仅在配置的主项目与已授权仓库生效，历史项目严禁执行。创建草稿、查看列表、刷新页面或重启 Hub 均不会启动草稿或产生收费调用；原有单工单 `autonomy submit` 在队列关闭或暂停时照常可用。

### 常用可复制命令

```bash
CLI=/绝对路径/sayhi-agent-cli/cli.mts
P=myproj

# 1) 仅保存本地草稿（不入队、不启动模型、零计费）
node "$CLI" queue draft --project "$P" --id task-a \
  --title "任务 A：基础能力改造" --goal "完成 A 的公开目标" \
  --scope "限定模块范围" --deliverables "补丁与简短说明" \
  --priority high --budget-runs 1 --base-branch main --base-commit <40位基线SHA>

# 依赖 A 实际合入的任务 B，以及独立任务 C
node "$CLI" queue draft --project "$P" --id task-b \
  --title "任务 B：基于 A 扩展" --goal "等待 A 合入后继续实现 B" \
  --scope "模块 B" --depends-on task-a:MERGED --priority normal --base-branch main
node "$CLI" queue draft --project "$P" --id task-c \
  --title "任务 C：独立改动" --goal "与 A/B 独立的需求 C" \
  --scope "模块 C" --priority normal --base-branch main --base-commit <40位基线SHA>

# 2) 显式幂等入队（同标识/同键重复提交同内容只保留 1 项；不同内容直接报错拒绝覆盖）
node "$CLI" queue submit --project "$P" --id task-a
node "$CLI" queue submit --project "$P" --id task-b
node "$CLI" queue submit --project "$P" --id task-c

# 3) 只读查看队列与单条详情（不触发执行）
node "$CLI" queue list --project "$P"
node "$CLI" queue show --project "$P" --id task-a

# 4) 显式开启持续顺序领取，或只单次领取 1 条就绪任务
node "$CLI" queue enable --project "$P"
# 或：node "$CLI" queue claim --project "$P"

# 5) 暂停/恢复领取新任务、撤回未领取项
node "$CLI" queue pause --project "$P" --reason "先处理线上紧急单"
node "$CLI" queue resume --project "$P"
node "$CLI" queue withdraw --project "$P" --id task-c --reason "暂缓"

# 6) 人工合入 A 后登记可核对合入提交（Hub 仍会核对仓库真实 HEAD/祖先与基线，不猜测）
node "$CLI" queue mark-merged --project "$P" --id task-a --commit <实际合入后的40位SHA> --branch main
# 若 B 的声明基线因 A 合入已变化，人工核对后显式更新 B 基线（系统绝不偷偷改基线）
node "$CLI" queue update-base --project "$P" --id task-b --base-commit <当前HEAD的40位SHA> --base-branch main

# 7) 异常中断停在待核对（NEEDS_RECONCILE）时，人工核对收口（绝不自动重跑收费步骤）
node "$CLI" queue reconcile --project "$P" --id task-a --action check
# 若已人工确认外部未收到请求：
node "$CLI" queue reconcile --project "$P" --id task-a --action withdraw
```

### 状态说明与边界区分

| 状态 | 含义 | 说明 |
| --- | --- | --- |
| `DRAFT` 草稿 | 仅保存在本地 | 不会自动入队或执行，刷新、重启零计费 |
| `QUEUED` 排队中 | 已显式入队，等待领取 | 队列开启且未暂停、仓库空闲时按优先级与入队顺序领取 |
| `BLOCKED` 等待前置条件 | 前置依赖未实际合入、基线变化、预算受限或历史项目 | 释放执行槽，不无故堵住其他独立候选 |
| `RUNNING` 正在执行 | 已持久化关联并交给既有渠道 | 可在工作台点开原工单、SH-01 用量与审批 |
| `AWAITING_APPROVAL` 待本人审批 | 已通过独立复核，等待本人审批 | 依赖它的下游 B 仍保持阻塞，直到实际合入并核对基线 |
| `APPROVED` 已同意（待合入） | 本人已审批同意但尚无实际合入证据 | 仍不放行需要 `MERGED` 的下游 B |
| `NEEDS_RECONCILE` 待人工核对 | 领取占位后中断且无法确认下游是否收到 | 停在核对，绝不超时猜测重试 |
| `WITHDRAWN` 已撤回 | 未领取前已显式撤回 | 不会再被领取 |

- **区分「暂停领取 / 撤回未领取」与「中止当前执行」**：`queue pause` 仅暂停领取新任务，`queue withdraw` 仅撤回尚未领取的 `DRAFT`/`QUEUED`/`BLOCKED` 任务，二者**均不会中止**正在执行的工单；正在执行的调用如需处置，仍沿用原单工单流程（核查原工单进程后使用 `run resume` / `autonomy retry`）。
- **合入登记与人工确认范围**：保留人工登记（`queue mark-merged`），不做自动合并或完整补丁等价性判定；Hub 仅核验领取基准有效、分支匹配且登记提交严格晚于并包含领取基准并在当前 `HEAD` 可达，人工登记前须确认该提交确实包含已审批改动、未误填旧提交或无关提交且已合入目标分支。
- **预算诚实边界**：当前仅在领取前按运行次数上限（`--budget-runs`）与项目级累计已观测 Token 阈值（`sayhi.hub.queue.max-project-tokens`）检查；单任务 Token 上限（`--budget-tokens`）与精确费用上限（`--budget-cost`）因底层不支持运行中硬截断，Hub 将在领取前返回 `BUDGET_UNSUPPORTED` 阻止执行并跳过，绝不静默突破。

### 安全回退方法（一键退回纯单工单模式）

```bash
# 1) 暂停并关闭项目队列自动领取（不影响正在运行的工单与历史审批）
node "$CLI" queue pause --project "$P" --reason "回退到单工单模式"
node "$CLI" queue disable --project "$P"
# 2) 按需撤回队列中尚未领取的任务
node "$CLI" queue withdraw --project "$P" --id <未领取任务ID>
# 3) 继续照常使用原单工单提交，无需重启 Hub
node "$CLI" autonomy submit --project "$P" --title "单工单需求" --brief-file - < brief.txt
```

## 统一断线、进程退出与额度耗尽恢复操作（SH-04）

在沿用 8206 外部协作、动态运行图、Token 用量账本、按需求分组与长任务顺序队列的前提下，为中断工单提供统一、只读派生、防重复调用的诊断与恢复入口。所有操作严格落在同一项目、同一工单与原审批门槛内，绝不产生第二张主单，绝不改写原始执行事件、回执或产物。

### 七类可信恢复分类

服务端按 `(projectId, runId, stage, nativeSessionId, attemptNo)` 可信记录从严判定：

| 分类 | 含义 | 默认行为与限制 |
| --- | --- | --- |
| `TERMINAL_SUCCESS` | 已有受信任原生成功终态 | 仅执行只读补读收口（不重新调用模型），已成功阶段锁定不重跑 |
| `QUOTA_EXHAUSTED` | 确切额度受限回执（含 `QUOTA_5H` 与明确供应商限额元数据） | **全 Neon 路线强制暂停并展示已知恢复条件或等待提示，绝不擅自换模型**；其他路线仅在确切 5h 额度回执且配置允许时沿用既有单次切换 |
| `AUTH_ERROR` | 确切登录或鉴权失效回执 | 保持暂停，提示先在对应客户端重新登录后再由本人确认重试 |
| `REJECTED` | 确切策略/权限拒绝或复核 `CHANGES_REQUESTED` | 保留既有设计阶段只读拒权 1 次自动接续；`CHANGES_REQUESTED` 禁止原补丁直接重试，需登记新补丁 |
| `TERMINAL_FAILED` | 收到明确失败终态 | 仅允许在确认计费风险后针对单个失败阶段重试 |
| `NOT_SENT_CONFIRMED` | 有明确发包前阻断证据（如启动进程前同步失败或收口后尚未发起的新阶段） | 排查后可确认发起；**缺证据绝不推定为未发送** |
| `DISPATCHED_NO_TERMINAL` | 已发起未见终态（断线、进程退出、超时、孤儿或旧记录缺字段） | **保持暂停**，重启、刷新、轮询与并发均不自动重发；必须先只读回查原会话 |

### 实际操作（工作台与 CLI）

1. **Web 工作台（`/external.html?project=<P>&run=<R>`）**：打开中断工单后，概览区自动呈现「中断恢复」卡片，集中展示停滞阶段与尝试号、有无原生结果、简短原因、脱敏证据类型与安全定位、推荐下一步和计费风险（绝不展示密钥、原始请求、本机绝对路径或未脱敏日志）：
   - **安全动作（无模型调用）**：「回查原会话（不重新调用模型）」或「补读结果并收口（不重新调用模型）」。若回查发现已有受信任原生终态，直接完成只读收口（复核 PASS 且过闸门时进入待本人审批）。
   - **等待提示（无重发按钮）**：全 Neon 限额暂停、登录异常、存活进程运行中、`CHANGES_REQUESTED` 或只读历史项目仅展示状态与等待/处理提示。
   - **高风险单阶段重试**：「仅重试当前阶段（可能再次计费）」仅对符合条件的单个失败阶段开放，必须经弹窗确认计费风险并由服务端复核项目白名单、非只读历史项目、阶段、证据、尝试号、`pauseId` 与防重键；复用既有互斥、用量与审批绑定。
   - 已完成工单、已审批工单与审批就绪工单不展示恢复或重试按钮。
2. **CLI 等价命令**：

```bash
CLI=/绝对路径/sayhi-agent-cli/cli.mts

# 1) 只读回查原会话与中断证据（不调用模型、不写原始记录）
node "$CLI" autonomy probe --project "$P" --run "$R" [--stage design|develop|review] [--json]

# 2) 已有本地受信任原生终态时只读补读并收口（不调用模型、不改写原事件）
node "$CLI" autonomy reconcile --project "$P" --run "$R" --stage design|develop|review [--expected-attempt <attemptId>] [--json]

# 3) 明确确认后仅重试当前单个暂停阶段（绑定当前 pauseId 与尝试号）
node "$CLI" autonomy retry --project "$P" --run "$R" --confirm-retry [--stage design|develop|review] [--expected-attempt-no N]
```

### 证据不足时的限制与回退方式

- **证据不足与计费边界**：断线、进程异常退出、超时或缺少字段的历史记录均按 `DISPATCHED_NO_TERMINAL` 保守暂停，不会猜成未发送，也不会自动重试。原生会话库仅在 `agy` 且本机 `0600` 文件与属主校验通过时只读检查固定元数据列，绝不读取会话正文或凭数据库伪造成功终态。系统无法提供供应商侧不重复计费的保证。
- **权限与只读边界**：只读历史项目（含历史附加项目或标记 `historical`/`archived`/`readOnly` 的项目）在界面与服务端均禁止写入、补读改写与重派；本人审批始终是唯一代码审批入口，队列领取与暂停边界保持不变。
- **安全回退**：任何中断工单均可保持暂停态不做页面操作，原始 `manifest.json`、不可变 `events/` 与 `artifacts/` 均未被改写；如需人工接管，可直接使用原有 `run status` / `run resume` / `autonomy retry --confirm-retry` 或新建工单，无需修改基础设施或部署配置。

## 单单预算软上限与下发前生效（SH-05）

在现有 8206 单 Hub 与全部既有使用方式保持不变的前提下，为单个工单提供「下发前生效」的可见、可停软上限与独立复核预留能力；未配置时完全沿用原行为，绝不从历史工单、示例或其他项目继承额度，重新打开页面或刷新绝不增加额度。

### 统计口径与可追溯快照（沿用 SH-01 账本）

单单预算配置独立存储在 `<SAYHI_EXTERNAL_DIR>/budgets/<projectId>/<runId>.json`（不回写 `manifest.json`、事件、产物或用于开发本单的运行记录），快照字段与 SH-01 只读账本保持同一去重和三态口径：

- **计入范围**：
  - **执行用量（默认计入）**：本单全部已去重的执行终态（`terminal`/`review`），含同单修订、显式重试、失败终态回执及分片独立复核各片与全量回执（同会话/同槽位去重，不重复加总）。
  - **缓存（计入方式随 SH-01 回执总计）**：输入已含缓存口径不重复相加；缓存单独计入口径按回执总计计入。
  - **调度用量（默认不含，可单单显式开启）**：Codex `orchestrate` 计量默认单独列示，不挤占执行软上限；仅在本单预算显式勾选/传入 `--include-scheduling` 时计入。
  - **关联修订子单（默认不含，可单单显式开启）**：同单内的新补丁修订与重审始终计入本单；通过 `parentRunId` 关联的同项目直接子工单默认独立计算且不继承父单预算，仅当主单显式开启 `--include-linked-revisions` 且主单未审批决定时，才按 SH-01 整组去重口径共同受控。
- **未确认量与超限展示**：
  - 缺少有效 Token 回执的调用计入 `unconfirmedCount` 与 `unconfirmedRefs`，**绝不折算为已报 0**，并在快照、CLI 与页面醒目标注「含 N 条未确认（未计为 0）」。
  - 单次长调用可能跨过软上限；结束后快照如实展示 `overrunTokens`（已知超出值），不隐藏、不归零。
- **供应商五小时限额独立显示**：供应商 5h 限额在独立区块展示，不混入单单软预算计算；未配置时不替用户做充值或切换决定。

### 下发前闸门、单单调整与恢复

- **覆盖入口**：
  - Hub 自主调度：设计（含纯文本续跑与补核接续）、开发（含 worktree 准备前与 5h 切换）、修订/新补丁复核、独立复核（含 5h 与 Opus→Neon 切换）、SH-04 网页/CLI 恢复重试；
  - CLI 直调：`run start`（设计/开发/修订/复核）、`run start --split-review` 每个实际外发分片调用前、`autonomy retry`；
  - 顺序队列（SH-03 路径）：保留 `--budget-tokens` / `--budget-cost` 原有硬上限 `BUDGET_UNSUPPORTED` 语义不变；新增可选软上限 `--soft-budget-tokens` / `--review-reserve-tokens` / `--budget-include-scheduling`，领取前校验并在首次派发到该新单时写入单单预算；运行中因预算暂停时队列任务转入 `BUDGET_PAUSED` 并释放仓库执行槽，不丢原任务、不泄漏已入队状态。
- **阶段判定**：非复核阶段检查 `softLimit - reviewReserve - countedUsage > 0`（保护复核预留）；独立复核阶段检查 `softLimit - countedUsage > 0`（允许使用复核预留）。余额不足时仅暂停下一次调用并展示**唯一一条**清晰提示（含差额/超出值、待完成步骤、下一步）。
- **不受影响的操作**：查看已完成调用、SH-01 回执与用量明细、非付费原会话回查（`PROBE`）、只读补读收口（`RECONCILE`）和人工审批均不受预算暂停阻断。
- **单单调整与并发防重**：Web 工作台（`POST /api/external/projects/{P}/runs/{R}/budget`）与 CLI 均要求传入目标绝对值、当前版本号 `expectedVersion`（乐观锁 + 跨进程锁文件，旧页面或并发提交返回 409 冲突并刷新，杜绝反复加额）和必填变更依据 `reason`，变更历史留痕；调整仅作用于当前单，**历史附加/只读项目和已审批/已决定工单禁止预算写入**。调整后不会静默自动开跑，恢复仍沿用 SH-04 本人明确确认要求。

### CLI 离线核算与单单调整命令

```bash
CLI=/绝对路径/sayhi-agent-cli/cli.mts

# 1) 离线按本地已有 SH-01 回执计算预留后可用量、未确认项与超出值（纯只读、不调模型）
node "$CLI" autonomy budget --project "$P" --run "$R" [--stage design|develop|review] [--json]

# 2) 对单个未审批工单明确设置或调整软预算（目标绝对值 + 乐观锁版本号 + 必填依据）
node "$CLI" autonomy budget-set --project "$P" --run "$R" \
  --soft-limit 300000 --review-reserve 60000 \
  --expected-version 0 --reason "为本单独立复核预留 60000 Token"

# 3) 队列草稿可选声明单单软上限（不改变 --budget-tokens 原有硬上限语义）
node "$CLI" queue draft --project "$P" --id task-soft --title "带软预算任务" \
  --goal "公开目标" --soft-budget-tokens 300000 --review-reserve-tokens 60000 --base-branch main
```

### 真实限制

- 软上限仅在**下一次模型调用下发前**生效，无法截断已经在供应商侧执行中的单次长调用。
- 绕过当前 8206 Hub 与本 CLI 的外部旁路调用无法被自动拦截或计入。
- 缺少有效 Token 回执的调用在补齐前无法获知真实消耗，系统仅能基于当前可核实的已知回执判断并醒目提示未确认项；客户端观测回执不等同于供应商账单。

## 8206 审批提醒与标签页状态提示

沿用外部工作台现有的详情刷新与统一收件箱接口结果，不新增后台轮询、定时任务、第三方服务或浏览器通知权限弹窗，不代审批，也不调用或操控 macOS 系统通知与 Codex 会话未读状态。

- **浏览器标签页标题前缀（不改原工单标题与历史）**：
  - 详情页动态展示 `[待审批] <原标题>`、`[预算暂停] <原标题>`、`[执行中] <原标题>`；复核退回、失败、已决定、只读不可操作或空闲状态不加前缀，恢复原始标题。
  - 收件箱页存在真正待本人审批的未归档工单时，标签页标题显示 `(<N> 待审批) 统一收件箱 · 外部执行`；归零后自动恢复原标题。
- **真正待本人审批的文字 + 蓝点与直达定位**：
  - 仅在「当前补丁与复核回执版本有效（`PASS`、零阻断、`gate.ready` 无问题）+ 本人尚未决定 + 非复核退回/失败/预算暂停/执行中 + 非只读/非归档可操作记录」同时成立时，展示明确文字「待本人审批」与可访问蓝点（`aria-hidden` 装饰点 + 文本与 `role="status"`）。
  - 收件箱点击待审批条目，或在详情页顶部/快速导航点击「待本人审批 · 定位到审批区」，均可直接展开并滚动聚焦至 `#approval` 审批区。
  - 切换工单、返回收件箱、刷新状态变更或提交审批决定后，立即清除旧的标签页前缀、蓝点与直达提示。
