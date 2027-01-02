# SH-50 批量派单自动主备选择

在 SH-42 的 `preflightBatch` 和 `dispatchBatch` 基础上，支持整批工单将 `target` 设为严格空字符串 `""`，按主备优先级完成预检并在送往 Hub 时保持 `target: ""`。

- `pro` 为主执行端逻辑槽位，`air` 为备用执行端逻辑槽位，与具体物理机型无关。
- 整批明确指定同一非空 `target`（`pro` 或 `air`）的原预检逻辑、返回结构和输入字段边界保持不变。
- 不允许自动单（`""`）与指定设备单混批，也不允许批内存在不同非空 `target` 或不同源码基线 `base`。

## 简短预检与派单用法

以下示例从仓库根目录的 ES 模块导入。宿主负责鉴权、持久化原始请求和单次发送。

```js
import {preflightBatch, dispatchBatch} from './deploy/fleet/dispatch.mjs'

const jobs = [{
  id: '11111111-1111-4111-8111-111111111111',
  project: 'sayhi-ai-zero',
  title: 'SH-50 示例工单',
  brief: '按既有规范完成改动并等待人工审批。',
  base: '0123456789abcdef0123456789abcdef01234567',
  scope: 'all',
  target: ''
}]

const snapshot = await readFleet()
const check = preflightBatch(jobs, snapshot)
if (!check.ok) {
  // 检查 check.reasons 与 check.items[i].reasons
  return check
}

// 预览当前主备候选（'pro' 或 'air'）以及忙碌排队提醒（warnings 含 'device_busy'）
const preview = check.items.map(({id, candidate, warnings}) => ({id, candidate, warnings}))

// 派发前持久化原始请求；发往 Hub 的请求体中 target 仍保持 ""
const originals = jobs.map(job => Object.assign({}, job))
await saveRequests(originals)
const result = await dispatchBatch(originals, snapshot, send)
```

自动单的报告项在原有 `id`、`reasons`、`warnings` 基础上增加 `candidate`：

- 命中可排队的主或备执行端时为 `'pro'` 或 `'air'`；
- 校验失败或无匹配设备时为 `null`。

## 自动主备预检口径

- **批次与快照约束**：整批必须为合法 `target: ""` 且共享同一合法 40 位十六进制 `base`；快照须 `ok === true`，包含合法 `devices`、`jobs` 与正整数 D1 时钟 `now`（秒）。继续沿用原编号防重、全批校验、失败停发和异步期间固定输入副本。
- **主端可信与 60 秒边界**：`pro` 必须唯一登记且 `seen > 0`、`seen <= now`；若快照携带 `online`，须与 `now - seen <= 60` 一致。主机未登记、缺少可信 `seen` / `now` 或心跳矛盾时禁止自动派发，绝不切到 `air`。仅当 `now - pro.seen > 60`（严格超过 60 秒）时才视为确认离线。
- **主端在线不切备**：`pro` 在线时仅检查 `pro` 是否具备 `develop` 能力、基线是否一致及 `busy` 状态。缺能力或基线不符直接阻断，不切换到 `air`；匹配且忙碌时返回 `candidate: 'pro'` 与 `device_busy` 提醒，允许排队。
- **备用检查**：仅当确认 `pro` 离线后才检查 `air`。`air` 同样须唯一登记、心跳可信一致且在线（`now - air.seen <= 60`）、具备 `develop` 能力且基线一致。空闲或忙碌（返回 `device_busy` 提醒）时给出 `candidate: 'air'` 允许排队；离线、不可信或不匹配则阻断。

## 为何由服务端最终仲裁

1. **快照与领取存在时间窗**：预检只反映读取 `/api/fleet` 时的只读快照。派单入队到设备实际领取之间，主备在线状态、忙闲状态、源码基线及并发写范围冲突都可能变化。
2. **不把自动单写死为具体机器**：客户端仅用 `candidate` 做预检预览，送往 Hub 的请求载荷中 `target` 始终保持 `""`。若提前写死为 `pro` 或 `air`，主端恢复或备用离线时都会失去自动调度语义。
3. **以 D1 时钟统一执行领取与租约规则**：服务端在领取阶段按同一 D1 时钟执行最终仲裁——仍以 `pro` 优先，仅未领任务（`queued`）和未启动的过期 `leased` 可被领取，备用领取时须实时满足在线、空闲、具备对应能力、基线一致与冲突检查。
4. **保护已启动任务不重派不抢回**：进入 `running` 或 `reconcile` 的工单永不因换机重派；有效领取许可继续遵循原 `start` / `renew` / `finish` 规则，`pro` 恢复上线不会抢回已领或执行中的任务。
