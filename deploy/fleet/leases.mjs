// SH-34. D1 是租约的唯一时钟。条件和写入在同一条 SQL 内，不能按先查后改派单。
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const leaseSeconds = 90

function valid(device, body, action) {
  return ['pro', 'air'].includes(device) && body?.action === action
    && (body.device === undefined || body.device === device)
    && (body.project === undefined || body.project === 'sayhi-ai-zero')
}

// 正在执行或待核对的工单即使租约过期也占用本机和相应写范围。
// SH-47. 未指定设备的工单由主槽位 pro 优先领取，仅确认 pro 离线超过 60 秒才放开备用领取。
const claimSql = `
  UPDATE fleet_jobs
  SET status = 'leased', device = ?1, attempt = ?2,
      lease_until = unixepoch() + ${leaseSeconds}, updated = unixepoch()
  WHERE id = (
    SELECT j.id FROM fleet_jobs j JOIN fleet_devices d ON d.device = ?1
    WHERE j.project = 'sayhi-ai-zero'
      AND (j.status = 'queued' OR (j.status = 'leased' AND j.lease_until <= unixepoch()))
      AND j.target IN ('', d.device) AND j.base = ?3 AND d.base = j.base
      AND d.seen >= unixepoch() - 60 AND d.busy = 0
      AND (j.target <> '' OR d.device = 'pro' OR EXISTS (
        SELECT 1 FROM fleet_devices p
        WHERE p.device = 'pro' AND p.seen > 0 AND unixepoch() - p.seen > 60
      ))
      AND EXISTS (SELECT 1 FROM json_each(d.capabilities) WHERE value = j.kind)
      AND NOT EXISTS (
        SELECT 1 FROM fleet_jobs a
        WHERE (a.status IN ('running','reconcile') OR (a.status = 'leased' AND a.lease_until > unixepoch()))
          AND (a.device = d.device OR (
            j.kind = 'develop' AND a.kind = 'develop' AND j.project = a.project
            AND (a.scope = 'all' OR j.scope = 'all' OR j.scope = a.scope)
          ))
      )
    ORDER BY j.created, j.rowid LIMIT 1
  )
  RETURNING id, project, title, brief, base, scope, kind, target, device, attempt, lease_until`

export async function claim(db, device, body) {
  if (!valid(device, body, 'claim') || typeof body.base !== 'string' || !/^[a-f0-9]{40}$/.test(body.base)) {
    return {ok: false, error: 'invalid_claim'}
  }
  const expire = db.prepare(`UPDATE fleet_jobs SET status = 'reconcile', updated = unixepoch()
    WHERE project = 'sayhi-ai-zero' AND status = 'running' AND lease_until <= unixepoch()`)
  const reserve = db.prepare(claimSql).bind(device, crypto.randomUUID(), body.base)
  const [, result] = await db.batch([expire, reserve])
  return {ok: true, job: result.results[0] ?? null}
}

// start 只消费 leased。即使第一次的响应丢失，也不能给相同请求第二次许可。
async function advance(db, device, body, action) {
  if (!valid(device, body, action) || typeof body.id !== 'string' || !uuid.test(body.id)
      || typeof body.attempt !== 'string' || !uuid.test(body.attempt)) {
    return {ok: false, error: 'invalid_attempt'}
  }
  const expected = action === 'start' ? 'leased' : 'running'
  const updated = await db.prepare(`UPDATE fleet_jobs
    SET status = 'running', lease_until = unixepoch() + ${leaseSeconds}, updated = unixepoch()
    WHERE id = ? AND device = ? AND attempt = ? AND status = ?
      AND project = 'sayhi-ai-zero' AND lease_until > unixepoch()
      AND target IN ('', device)
      AND EXISTS (
        SELECT 1 FROM fleet_devices d, json_each(d.capabilities) cap
        WHERE d.device = fleet_jobs.device AND d.base = fleet_jobs.base
          AND d.seen >= unixepoch() - 60 AND cap.value = fleet_jobs.kind
      )
    RETURNING lease_until`).bind(body.id, device, body.attempt, expected).first()
  if (updated) return action === 'start' ? {ok: true, granted: true} : {ok: true, lease_until: updated.lease_until}

  await db.prepare(`UPDATE fleet_jobs SET status = 'reconcile', updated = unixepoch()
    WHERE id = ? AND device = ? AND attempt = ? AND project = 'sayhi-ai-zero'
      AND status = 'running' AND lease_until <= unixepoch()`).bind(body.id, device, body.attempt).run()
  return {ok: false, error: 'not_granted'}
}

export function start(db, device, body) {
  return advance(db, device, body, 'start')
}

export function renew(db, device, body) {
  return advance(db, device, body, 'renew')
}
