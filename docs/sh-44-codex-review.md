# SH-44 独立 Codex 复核

## 启用

默认关闭。受信管理员为 Hub 进程同时设置以下环境变量。

| 环境变量 | 内容 |
| --- | --- |
| `SAYHI_CODEX_REVIEW_DIR` | 独立证据目录的规范绝对路径 |
| `SAYHI_CODEX_REVIEW_SCOPE` | `scope.json` 原始文件字节的完整小写 SHA-256，64 位 |

目录及其父目录由管理员控制。仅允许受信采集端写入，Hub 只需读取权限。禁止工单提交者、模型进程和公开导入端写入或替换证据目录。采集完成后保持文件稳定。

缺少配置、摘要不符、证据不可读或格式错误时，Codex 复核不能放行。校验在读取复核材料时执行，配置错误不会阻止服务启动。

## 授权清单

`scope.json` 是非空 JSON 数组，每项明确授权一份补丁。相同 `runId` 和 `patch` 组合只能出现一次。

| 字段 | 约定 |
| --- | --- |
| `projectId` | 当前清单的项目标识 |
| `runId` | 当前清单的规范小写 UUID |
| `patch` | 补丁实际字节的完整小写 SHA-256 |
| `model` | 明确指定的 Codex 模型名 |
| `title` | 当前清单标题原文 |
| `brief` | 原工单正文 UTF-8 字节的完整小写 SHA-256 |

清单 `brief` 必须以 `云端调度标识 `、受信调用意图中的 24 位小写十六进制 `tag` 和一个 LF 组成的首行开头。逐字核实后，仅移除该首行及其 LF。剩余正文保留全部空格、换行和结尾字符，严格按 UTF-8 编码后计算摘要。遇到孤立代理项等非法字符直接拒绝复核。不得裁剪、替换字符、转换换行或删除其他行。

## 证据目录

所有文件使用 UTF-8，每个文件最多 1 MiB。只接受目录内的普通文件，禁止符号链接。JSON 禁止重复字段及尾随内容。以下路径中的 `runId`、`patch` 和 `attemptId` 分别取当前工单 UUID、补丁摘要和本轮尝试 UUID。

| 相对路径 | 内容 |
| --- | --- |
| `scope.json` | 管理员授权清单 |
| `runId/patch.intent.json` | 受信采集端保存的调用意图 |
| `runId/attemptId/invocation.json` | 实际进程参数及标准输入摘要 |
| `runId/attemptId/response-schema.json` | 本轮 CLI 实际使用的结构化答复约束，必须为 JSON 对象 |
| `runId/attemptId/native.jsonl` | 原生 CLI 输出的完整事件流 |
| `runId/attemptId/exit.json` | 进程退出记录 |
| `runId/attemptId/verified.json` | 独立采集端记录的归属和产物摘要 |

`intent.json` 对应的实际文件名为补丁摘要加 `.intent.json`。调用意图和 `verified.json` 都必须包含与回执一致的 `projectId`、`runId`、`patchSha256`、`attemptId`、`model`。

调用意图另含 `tag`、`brief`、`promptSha256`、`sandbox` 和 `ephemeral`。其中 `brief` 与授权清单正文摘要相同，`sandbox` 为 `read-only`，`ephemeral` 为布尔值 `true`。

`invocation.json` 仅包含以下四个字段。采集端必须原样记录实际进程调用，不得事后改写参数。

| 字段 | 约定 |
| --- | --- |
| `binary` | 本机实际启动的 Codex 可执行文件的规范绝对路径 |
| `args` | 实际传入进程的字符串数组，不包含 `binary` |
| `promptSha256` | 实际送入标准输入的完整提示词字节的 SHA-256，必须与调用意图一致 |
| `start` | 实际启动时间，使用非空时间字符串或正整数时间戳 |

`args` 按以下顺序逐项核对。表中的授权模型名取自 `scope.json`，约束文件路径取本轮证据目录下 `response-schema.json` 的完整绝对路径。每个参数独立占用一个数组元素。

| 参数 | 值 |
| --- | --- |
| `exec` | 无 |
| `--model` | 授权模型名 |
| `--effort` | `medium` |
| `--sandbox` | `read-only` |
| `--ephemeral` | 无 |
| `--ignore-user-config` | 无 |
| `--no-read-memories` | 无 |
| `--no-subagents` | 无 |
| `--web-search` | `disabled` |
| `--reasoning-summary` | `none` |
| `--disable` | `shell_tool` |
| `--disable` | `hooks` |
| `--disable` | `plugins` |
| `--disable` | `apps` |
| `--disable` | `unified_exec` |
| `-c` | `approval_policy="never"` |
| `-c` | `project_doc_max_bytes=0` |
| `--skip-git-repo-check` | 无 |
| `--color` | `never` |
| `--output-schema` | 本轮约束文件路径 |
| `--json` | 无 |
| `-` | 无 |

参数数量、顺序及内容必须完全一致。禁止恢复会话、追加参数、重复覆盖配置或引用其他尝试的约束文件。旧版 `argv` 记录不能用于放行。Hub 不执行 `binary`，可执行文件身份和 CLI 版本由受信采集端核实。

`verified.json` 另含 `receiptSha256`、`streamSha256`、`invocationSha256` 和 `exitSha256`，分别绑定当前回执、原生事件流、实际调用记录和退出记录的原始文件字节。各摘要均为完整的 64 位小写 SHA-256。

`exit.json` 必须包含与当前回执完全一致的 `attemptId`，使用规范小写 UUID。`code` 和 `parseErrors` 均为整数零，`signal` 为 JSON null，`fault` 为空字符串。

受信采集端在本轮进程退出后写入 `exit.json`，对该文件的原始字节计算摘要并写入 `verified.json` 的 `exitSha256`。缺少任一绑定字段、尝试标识不一致或摘要不符时，即使事件流给出 `PASS` 也不得放行。

## 会话与回执

原生事件流每行一个 JSON 对象，按顺序接受以下事件。

1. `thread.started` 的 `thread_id` 与回执会话一致。
2. `turn.started` 开始唯一一轮。
3. `item.completed` 的 `item.type` 为 `agent_message`，`item.text` 为结构化 JSON 答复。答复前允许本轮 `reasoning` 的 `item.started` 和 `item.completed`。
4. `turn.completed` 提供与回执完全相同的 `usage`。

禁止额外轮次、工具事件、错误事件和其他输出。`usage` 必须包含正整数 `input_tokens`、`output_tokens` 和非负整数 `cached_input_tokens`，缓存数不得超过输入数，其他计量值也必须为非负整数。

答复必须包含与回执一致的 `projectId`、`runId`、`patchSha256`、`attemptId` 和 `verdict`，并提供非空 `summary` 和空数组 `blockers`。

当前清单的复核阶段必须为 `done`，客户端为 `codex`，终态为 `result`，退出码为整数零。会话、尝试和模型必须与回执一致。设计和开发阶段必须保留会话标识，复核不得复用这两个阶段的会话。已有历史事件也用于检查会话复用。

回执要求 `source` 为 `native-review`，`runtime` 为 `CODEX_CLI`，`agent` 为 `codex`，`status` 为 `SUCCESS`，`requestedModel` 和 `model` 均为授权模型。`sessionId` 和 `attemptId` 使用规范小写 UUID。`turns` 为整数一，`tools`、`denied`、`exitCode`、`blocking` 均为整数零。数字字符串不能替代整数。

只有 `PASS` 且通过所有现有复核检查的补丁才能送本人审批。`CHANGES_REQUESTED`、普通时间线事件和自报结论均不能解锁。

## 修订与撤销

1. 对修订后的补丁实际字节重新计算摘要。
2. 管理员为新摘要登记完整授权项，需要撤销旧授权时删除旧项。
3. 使用新的独立会话和尝试生成完整证据，更新当前清单及回执。
4. 重新计算 `scope.json` 的文件摘要，更新 Hub 环境变量并重启进程。

旧回执、修订说明和历史事件不能替代新补丁授权。删除环境配置并重启可关闭 Codex 放行。

## 范围与限制

本次仅接入 Java Hub 的证据校验。受信采集端负责进程隔离、真实参数及输入采集、模型执行和证据保管。Hub 校验记录之间的一致性，无法独立证明已被篡改的采集端所报告的执行事实。管理员必须保护目录及环境配置。

本次不提供采集器、模型调度、自动审批或部署能力，不改变 Claude、Antigravity、公开导入及其他阶段的规则。未覆盖端到端执行验证。
