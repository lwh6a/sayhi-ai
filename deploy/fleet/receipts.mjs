// SH-36. 仅原机可以填回原轮次的用量和结果。这里没有人工决定的写入入口。
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const outcomes = {
  done: ['completed', 'awaiting_user'],
  failed: ['failed', 'not_started', 'interrupted'],
  reconcile: ['unknown', 'interrupted']
}
const amounts = ['input', 'output', 'cacheRead', 'cacheWrite', 'total']
const receiptKeys = ['callId', 'model', ...amounts]

function validRequest(device, body, action, fields) {
  const keys = ['action', 'id', 'attempt', ...fields]
  return ['pro', 'air'].includes(device) && body?.action === action
    && typeof body.id === 'string' && uuid.test(body.id)
    && typeof body.attempt === 'string' && uuid.test(body.attempt)
    && Object.keys(body).every(k => keys.includes(k))
}

export async function report(db, device, body) {
  if (!validRequest(device, body, 'report', ['receipt'])) return {ok: false, error: 'invalid_attempt'}
  const {id, attempt, receipt: r} = body
  if (!r || typeof r.callId !== 'string' || !uuid.test(r.callId)
      || typeof r.model !== 'string' || !/^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}$/.test(r.model)
      || !amounts.every(k => Number.isSafeInteger(r[k]) && r[k] >= -1 && r[k] <= 1e12)
      || Object.keys(r).some(k => !receiptKeys.includes(k))) {
    return {ok: false, error: 'invalid_receipt'}
  }

  // 以本机原生 attemptId 作为 call_id，而非事件序号。落库后永不覆盖旧值。
  const inserted = await db.prepare(`INSERT INTO fleet_receipts
    (attempt, call_id, job_id, device, model, input_tokens, output_tokens, cache_read, cache_write, total, recorded)
    SELECT attempt, ?, id, device, ?, ?, ?, ?, ?, ?, unixepoch() FROM fleet_jobs
    WHERE id = ? AND device = ? AND attempt = ? AND project = 'sayhi-ai-zero'
      AND status IN ('running', 'reconcile')
    ON CONFLICT DO NOTHING`).bind(r.callId, r.model, r.input, r.output, r.cacheRead, r.cacheWrite,
      r.total, id, device, attempt).run()
  if (inserted.meta.changes === 1) return {ok: true, duplicate: false}

  // 终态仍可确认最后一次补传的回包，不能插入一笔新的调用。
  const prior = await db.prepare(`SELECT call_id AS callId, model, input_tokens AS input, output_tokens AS output,
    cache_read AS cacheRead, cache_write AS cacheWrite, total FROM fleet_receipts
    WHERE job_id = ? AND device = ? AND attempt = ? AND call_id = ?`).bind(id, device, attempt, r.callId).first()
  if (prior && receiptKeys.every(k => prior[k] === r[k])) return {ok: true, duplicate: true}
  return {ok: false, error: prior ? 'receipt_conflict' : 'attempt_mismatch'}
}

export async function finish(db, device, body) {
  if (!validRequest(device, body, 'finish', ['runId', 'status', 'result'])
      || body.runId !== body.id || typeof body.status !== 'string'
      || !Object.hasOwn(outcomes, body.status) || !outcomes[body.status].includes(body.result)) {
    return {ok: false, error: 'invalid_finish'}
  }
  const {id, attempt, status, result} = body
  const updated = await db.prepare(`UPDATE fleet_jobs
    SET status = ?1, result = ?2, run_id = id, updated = unixepoch(), lease_until = 0
    WHERE id = ?3 AND device = ?4 AND attempt = ?5 AND project = 'sayhi-ai-zero'
      AND (status = 'running' OR (status = 'reconcile' AND (run_id = '' OR ?1 <> 'reconcile')))`)
    .bind(status, result, id, device, attempt).run()
  if (updated.meta.changes === 1) return {ok: true, duplicate: false}
  const same = await db.prepare(`SELECT 1 FROM fleet_jobs
    WHERE id = ? AND device = ? AND attempt = ? AND project = 'sayhi-ai-zero'
      AND run_id = id AND status = ? AND result = ?`).bind(id, device, attempt, status, result).first()
  if (same) return {ok: true, duplicate: true}
  // 启动回包丢失且从未调用本机 CLI。只有确认旧租约已失效才能清掉请求中的意图。
  if (result === 'not_started') {
    const retired = await db.prepare(`SELECT 1 FROM fleet_jobs WHERE id = ? AND project = 'sayhi-ai-zero'
      AND (attempt <> ? OR (device = ? AND status = 'leased' AND lease_until <= unixepoch()))`)
      .bind(id, attempt, device).first()
    if (retired) return {ok: false, error: 'retired_lease'}
  }
  return {ok: false, error: 'finish_conflict'}
}

export async function usage(db, id) {
  if (typeof id !== 'string' || !uuid.test(id)) throw Error('invalid_job')
  const row = await db.prepare(`SELECT COUNT(*) AS calls,
    SUM(CASE WHEN total >= 0 THEN total ELSE 0 END) AS knownTokens,
    SUM(CASE WHEN total < 0 THEN 1 ELSE 0 END) AS unknown,
    SUM(CASE WHEN cache_read >= 0 THEN cache_read END) AS cacheRead,
    SUM(CASE WHEN cache_write >= 0 THEN cache_write END) AS cacheWrite
    FROM fleet_receipts WHERE job_id = ?`).bind(id).first()
  const summary = {calls: row.calls, knownTokens: row.knownTokens ?? 0, unknown: row.unknown ?? 0,
    cacheRead: row.cacheRead ?? -1, cacheWrite: row.cacheWrite ?? -1}
  if (!Object.values(summary).every(Number.isSafeInteger)) throw Error('token_overflow')
  return summary
}
