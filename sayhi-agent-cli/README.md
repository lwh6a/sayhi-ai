# sayhi-agent-cli

外部多 Agent 执行过程的时间线登记与发起工具。**与应用内部角色群聊、开发工单完全隔离**：只写自己的私有目录，不写内部工单，不调用 Codex API，不自动合并/推送/发布。

- 运行环境：Node 22.19+（原生运行 `.mts`），无第三方依赖。
- 类型检查：需本机已安装 `tsc` 和 `@types/node`，参考 `npx --no-install tsc --noEmit --target es2022 --module nodenext --allowImportingTsExtensions --strict --skipLibCheck *.mts`。
- 私有目录：优先让 CLI 与本机 Hub 显式使用同一个 `SAYHI_EXTERNAL_DIR` 绝对路径；CLI 未配置时默认 `~/.sayhi-agent-cli/`，`SAYHI_AGENT_HOME` 仅作旧版回退，CLI 私有存储权限为 0700/0600。
- Hub 未设置 `SAYHI_EXTERNAL_DIR` 则关闭外部入口；Hub 仅向该目录追加 `decisions/`，其余私有存储由 CLI 管理。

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

### Claude 显式模型与原生单轮复核

- 任意阶段显式传 `--model M` 时才给 `claude` 追加同名参数；未传不添加默认模型。开发与复核均遵守这一规则。
- 所有 `review + claude` 均维持只读启动限制（`--restricted --strict-mcp-config --no-session-persistence --disable-slash-commands --permission-mode dontAsk --tools '' --max-turns 1`）。只有 `review + claude + 显式 --model + 当前 run 已登记补丁` 同时成立时，才将**完整 UTF-8 补丁原样置于 stdin** 并启用严格证据核验与审批回执登记；已登记补丁不可读或摘要与清单不符时会在启动模型前直接阻止，不会降级为无补丁讨论。最终请求超过 175000 字节会在启动模型前拒绝，不截断、不自动分片。无补丁时即使指定模型也只作只读讨论，不注入补丁、不生成审批回执。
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

Antigravity 可能对长输入静默截断，因此 `review + agy` 会按**最终一行 stream-json UTF-8 请求**（包含 JSON 信封，而非仅补丁文本）预检：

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

前片无阻断 PASS 只登记公开独立 `terminal` 事件及真实用量，不生成 receipt、不进入 `awaiting_user`。前片失败、`CHANGES_REQUESTED` 或含 `BLOCK:` 会立即停止，后续片不发送、不自动重试。只有最后一片通过严格协议和覆盖校验的真实全量结论才进入 `saveReceipt`；最后一片为 `CHANGES_REQUESTED` 时仍保持该结论。有效全量回执的 `coverage` 记录片数及所有片 sha256。

显式续验会复用同一完整补丁、同一分片边界下由本 CLI 已核实的 live 前片 PASS，不自动重发这些片；失败片及后续片仍须真实调用。每片真实用量只记一次：最终有效 live 回执承担最后一片用量，终态事件不重复计量。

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

- 只登记经本 CLI 发起的调用与显式 Hook 事件；**不抓取绕过 CLI 的外部会话**，不读 Codex 日志，不读任何客户端本地会话文件。
- 审批只记录外部意见：**不自动改原仓库**，不合并、不推送、不发布；补丁只作为只读材料登记。
- 复核「通过」不等于内部完成；新补丁或新评审会使旧决定自动失效，同一（补丁, 评审）只能决定一次。
- 导入回执已通过且 `manifest=awaiting_user` 时，同一 patch 不会再直接调用任何客户端；换补丁后需重新独立复核。
- 恢复锁由 recovery guard 保护：并发 `run resume` 只有一个能进入，另一个直接拒绝；只有确凿死进程才回收旧锁。
- 公开回复按 4k 分段输出在对话里可展开，不做同步截断、不重复发言；终态用量仍只记一次。
- Hook 的 `.codex/hooks.json` 只在**用户本人已信任的项目层**加载，CLI 不改任何信任设置，仍须在受信工作区执行 `/hooks` 确认。
