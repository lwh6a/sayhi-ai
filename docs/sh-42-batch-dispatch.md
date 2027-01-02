# SH-42 批量派单

浏览器与 Node 共用 `deploy/fleet/dispatch.mjs`。每批提交 1～20 张开发单，全部通过预检后才开始顺序派发。

## 调用示例

以下示例从仓库根目录的 ES 模块导入。宿主提供已鉴权的读取、保存和发送函数。

```js
import {preflightBatch, dispatchBatch, findDispatch} from './deploy/fleet/dispatch.mjs'

export async function submitBatch(jobs, readFleet, saveRequests, send) {
  const snapshot = await readFleet()
  const check = preflightBatch(jobs, snapshot)
  if (!check.ok) return check

  const originals = jobs.map(job => Object.assign({}, job))
  await saveRequests(originals)
  return dispatchBatch(originals, snapshot, send)
}

export async function lookupDispatch(id, readFleet) {
  const snapshot = await readFleet()
  if (snapshot?.ok !== true) return null
  return findDispatch(snapshot.jobs, id)
}
```

`readFleet()` 返回已解析的 `/api/fleet` 响应。`saveRequests()` 必须先持久化原 UUID 和完整原始请求，保存失败应抛出异常。`send(body)` 只提交一次传入的请求体，返回已解析的真实队列回执。宿主负责身份验证、授权、凭据管理和传输，关闭自动重试。工单中不得包含凭据。

## 预检规则

- 每单严格使用 SH-40 的七个字符串字段 `id`、`project`、`title`、`brief`、`base`、`scope`、`target`。沿用标题首行、最终正文长度及敏感信息校验。
- `target` 必须明确填写 `pro` 或 `air`。整批设备和 `base` 必须相同。
- 快照要求 `ok` 为真，`devices` 和 `jobs` 为数组。目标设备按 `device` 唯一匹配，要求 `online` 在线、`capabilities` 包含 `develop`、`base` 与请求一致。`busy` 为真时允许排队，返回 `device_busy` 提醒。
- 同时核对批内和当前队列窗口的 UUID 与标题开头的标准 SH 数字编号。例如 `SH-42 派单` 和 `SH-042 核对` 视为同号。没有标准编号的标题仍按 UUID 核对。

`preflightBatch()` 同步返回 `{ok, reasons, items}`。`reasons` 为整批错误，`items` 按输入顺序给出 `id`、`reasons` 和 `warnings`，不返回简报。无效批量大小返回空列表。任一阻断原因都会使整批不可发送。

`dispatchBatch()` 会重新固定原始请求副本并完成整批预检。调用后修改原数组或原对象不会改变后续发送内容。预检失败或发送函数无效时整批零发送。

## 派发结果与回查

派发结果沿用预检结构，每单增加 `result`。全部受理时整批 `ok` 为真。受理项同时返回队列 `status`。

| result | 含义 | 后续处理 |
| --- | --- | --- |
| `accepted` | 已接单 | 继续下一单 |
| `deduplicated` | 去重受理 | 继续下一单，不代表再次启动 |
| `rejected` | 明确拒绝 | 停止，核对授权及原编号 |
| `uncertain` | 异常、服务不可用或回执无法确认 | 停止，按原 UUID 回查 |
| `not_sent` | 未发送 | 检查预检原因或前一单结果 |

使用已持久化的原 UUID 调用 `lookupDispatch(id, readFleet)`。`findDispatch` 只有在新快照中存在唯一同号记录时才返回该记录。返回 `null` 表示证据不足，应继续核对，禁止自动重发或换号。

队列窗口可能截断，快照也可能过期。预检无法保证服务端全局唯一，顺序派发也不提供事务回滚。中途停止时，先前已受理的工单仍然有效。
