# SH-43 · Pro 的 Codex 隔离阶段

仅限受信的 Pro Worker 在获得本次启动许可后显式调用。模块只负责一次 `design` 或 `develop` 调用。现有调度、默认客户端、复核及人工审批流程保持不变。

## 本机准备

使用 macOS 和 Node 24+。由本机安装者提供以下配置，禁止从派单内容合并配置。

| 字段 | 要求 |
| --- | --- |
| `codexBin` | 受信本机 Codex 可执行文件的绝对路径 |
| `model` | 本机选定的 Codex 模型名 |
| `stateDir` | 仓库外独立、持久、不同步的私有目录绝对路径，归当前用户所有，权限 0700 |

状态文件权限为 0600。状态目录及其父目录应由受信本机管理，不与其他 Worker 状态混用。每次启动使用空工作目录和单独的临时 HOME、CODEX_HOME，不继承宿主密钥、代理或用户配置。安装者需确认指定程序支持全部隔离参数，并能在该环境下使用已授权的本机认证机制。依赖原用户目录登录文件或环境密钥的安装无法直接使用。认证失败时不得放宽隔离参数或切换客户端。

## 显式接入

`await runCodexStage(config, request)` 只接收五个请求字段。`projectId` 固定为 `sayhi-ai-zero`，`runId` 和 `attemptId` 使用项目约定的小写 UUID，`stage` 只接受 `design`、`develop`。`prompt` 是非空字符串，最多 1 MiB，不含空字符。额外字段、路径参数、模型覆盖及 CLI 参数均不接受。

以下示例用于同目录的 Pro Worker。`localConfig` 来自本机可信安装配置，`job` 来自已核验的本次派单。启动许可及许可与尝试的绑定由调用方先行核验。

```js
import {runCodexStage, readCodexStage} from './codex-stage.mjs'

export async function startPermittedStage(localConfig, job, prompt) {
  const request = {
    projectId: 'sayhi-ai-zero',
    runId: job.id,
    attemptId: job.attempt,
    stage: job.stage,
    prompt
  }
  const result = await runCodexStage(localConfig, request)
  if (result.status === 'reconcile') {
    return readCodexStage(localConfig, {
      projectId: request.projectId,
      runId: request.runId,
      attemptId: request.attemptId
    })
  }
  return result
}
```

恢复流程直接调用 `await readCodexStage(config, {projectId, runId, attemptId})`，无需提示词，也不会启动模型。设计、开发与复核使用独立会话，每个获许可的阶段使用自己的尝试编号。复核由原流程负责。

## 返回与回查

| `status` | 调用方处理 |
| --- | --- |
| `done` | 原生事件完整且进程正常退出。首次执行返回 `text`，按项目规则脱敏后再交付 |
| `failed` | 启动失败、原生事件不合规或异常退出，不使用正文 |
| `unknown` | 意图、执行或终态无法确认，或回查时尚无可核实的记录，保留原编号继续核对 |
| `reconcile` | 已存在同一 `runId` 和 `attemptId` 的意图，只回查 |

参数或私有目录校验失败会抛出异常。执行前独占创建意图并刷盘，终态通过原子替换保存。记录包含项目、运行、尝试、阶段、配置模型、时间、状态、`sessionId`、`usage` 及适用的固定错误码。缺失的会话编号为 `null`。不保存提示词、正文、推理、原始事件、标准错误或密钥。回查无法恢复正文，调用方应在首次成功时及时脱敏并保存所需产物。不得删除意图、修改编号或自动重发来恢复正文。

`usage.inputTokens` 包含缓存读取，`nonCachedInputTokens` 为输入减去 `cacheReadTokens`。`outputTokens` 包含 `reasoningOutputTokens`。`totalTokens` 只计算输入与输出之和。缓存写入 `cacheWriteTokens` 仅采用原生报告。未报告或无法核实的字段为 `null`，总量状态为 `KNOWN`、`REPORTED_ZERO` 或 `UNKNOWN`。回查同一次尝试时不得重复入账。

## 隔离与限制

模块通过无 shell 的 `spawn` 执行一次 `codex exec --model`，提示仅通过 stdin 传递。启用临时会话、只读沙箱，禁用用户配置、记忆、子代理、搜索、命令工具、钩子、插件和应用，不使用 resume。超时为 10 分钟，标准输出和标准错误合计上限为 8 MiB。超限或超时会终止子进程并保留未知状态。

只接受单一原生线程和轮次、唯一的 `agent_message` 完成项及轮次完成事件。正文项的 `id` 必须是非空字符串，且不得与推理项编号冲突。推理项不交付。工具项、混合会话及已报告模型与配置不符均拒绝。

工具项、重复正文或正文编号无效时，调用返回 `failed`，不返回正文。若能核实单一线程、轮次及其完成事件，仍保存 `sessionId` 和原生报告的 `usage`，可按原尝试编号回查并计量。会话混杂、轮次不完整或模型不匹配时，计量标为 `UNKNOWN`。

原生事件未报告模型时，只能确认启动参数指定的模型，无法独立核实供应商实际路由。客户端防重也无法证明供应商侧没有重试或扣费。

模型只产出设计或编辑建议。Worker 负责输入材料筛选、正文脱敏、文件范围核验、实际补丁、编译、计量及提交人工审批。该入口不授予写入或审批权限。
