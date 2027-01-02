// SH-32. 只有私有宿主验证过的 Access 身份才可以进入这里。
const project = 'sayhi-ai-zero'
const devices = ['pro', 'air']
const actions = ['heartbeat', 'claim', 'start', 'renew', 'report', 'finish']
const idPattern = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const sourcePattern = /^[a-f0-9]{40}$/
const digestPattern = /^[a-f0-9]{64}$/
const timestampPattern = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,9})?(Z|[+-](\d{2}):(\d{2}))$/
const bodyLimit = 64 * 1024
const jobFields = ['id', 'project', 'title', 'brief', 'base', 'scope', 'kind', 'target']
const secret = /-----BEGIN [^-]*PRIVATE KEY-----|(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-)[\w-]{12,}|\bBearer\s+[\w.~+/=-]{10,}|(?:api[_-]?key|client[_-]?secret|password|access[_-]?token)\s*[:=]\s*["']?[\w.~+/=-]{8,}/i

function reply(data, status = 200) {
  return Response.json(data, {status, headers: {
    'cache-control': 'private, no-store', 'x-content-type-options': 'nosniff'
  }})
}
function reject(status, error) {
  return reply({ok: false, error}, status)
}

// Content-Length 可缺失或不准确，按实际接收的字节计数。
async function readJson(request) {
  if (!/^application\/json(?:\s*;|$)/i.test(request.headers.get('content-type') || '')) {
    return reject(415, 'unsupported_media_type')
  }
  if (Number(request.headers.get('content-length')) > bodyLimit) return reject(413, 'payload_too_large')
  if (!request.body) return reject(400, 'invalid_json')
  try {
    const decoder = new TextDecoder('utf-8', {fatal: true})
    let bytes = 0, text = ''
    for await (const chunk of request.body) {
      bytes += chunk.byteLength
      if (bytes > bodyLimit) return reject(413, 'payload_too_large')
      text += decoder.decode(chunk, {stream: true})
    }
    const body = JSON.parse(text + decoder.decode())
    if (!body || typeof body !== 'object' || Array.isArray(body)) return reject(400, 'invalid_json')
    return body
  } catch {
    return reject(400, 'invalid_json')
  }
}

async function enqueue(db, body) {
  if (body.action !== 'enqueue') return reject(400, 'invalid_action')
  if (Object.keys(body).some(k => k !== 'action' && !jobFields.includes(k))) return reject(400, 'unknown_field')
  const job = {scope: 'all', target: '', ...body}
  if (jobFields.some(k => typeof job[k] !== 'string')) return reject(400, 'invalid_input')
  if (!idPattern.test(job.id) || job.project !== project || !/^[a-f0-9]{40}$/.test(job.base)) {
    return reject(400, 'invalid_identity')
  }
  if (!['all', 'web', 'core', 'docs'].includes(job.scope) || !['develop', 'probe'].includes(job.kind)
      || (job.target && !devices.includes(job.target))) return reject(400, 'invalid_route')
  if (!job.title.trim() || job.title.length > 100 || /^\s*-|[\x00-\x1f\x7f/\\]|\.\./.test(job.title)) {
    return reject(400, 'invalid_title')
  }
  // 本机 CLI 会将整份简报截到 8000 字符，给范围、设备绑定和执行规则留出空间。
  if (!job.brief.trim() || job.brief.length > 6000 || /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(job.brief)) {
    return reject(400, 'invalid_brief')
  }
  if (secret.test(job.title + '\n' + job.brief)) return reject(400, 'sensitive_input')

  // ID 只能绑定第一次写入的内容，重发不会把运行中的工单重置为排队。
  const result = await db.prepare(`INSERT INTO fleet_jobs
    (id, project, title, brief, base, scope, kind, target, created, updated)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, unixepoch(), unixepoch())
    ON CONFLICT(id) DO NOTHING`).bind(...jobFields.map(k => job[k])).run()
  if (result.meta.changes === 1) return reply({ok: true, id: job.id, status: 'queued', deduplicated: false})
  const existing = await db.prepare('SELECT * FROM fleet_jobs WHERE id = ?').bind(job.id).first()
  if (!existing || jobFields.some(k => existing[k] !== job[k])) return reject(409, 'job_conflict')
  return reply({ok: true, id: job.id, status: existing.status, deduplicated: true})
}

function readField(target, key) {
  if (!target || typeof target !== 'object' || Array.isArray(target)) return undefined
  try {
    return target[key]
  } catch {
    return undefined
  }
}

function matchField(value, pattern) {
  return typeof value === 'string' && pattern.test(value) ? value : null
}

function validTimestamp(value) {
  if (typeof value !== 'string') return null
  const m = timestampPattern.exec(value)
  if (!m) return null
  const [year, month, day, hour, minute, second] = m.slice(1, 7).map(Number)
  if (hour > 23 || minute > 59 || second > 59) return null
  if (m[8] !== undefined && (Number(m[8]) > 23 || Number(m[9]) > 59)) return null
  const date = new Date(0)
  date.setUTCFullYear(year, month - 1, day)
  if (date.getUTCFullYear() !== year || date.getUTCMonth() !== month - 1 || date.getUTCDate() !== day) {
    return null
  }
  return value
}

// 仅投影平台版本绑定与构建宿主注入的部署元数据，不以心跳、工单、请求参数或当前时间冒充。
function hubMetadata(env) {
  const meta = readField(env, 'CF_VERSION_METADATA')
  return {
    platform: 'cloudflare',
    versionId: matchField(readField(meta, 'id'), idPattern),
    createdAt: validTimestamp(readField(meta, 'timestamp')),
    source: matchField(readField(env, 'SAYHI_HUB_SOURCE'), sourcePattern),
    digest: matchField(readField(env, 'SAYHI_HUB_DIGEST'), digestPattern)
  }
}

// 仅投影公开给本人的列，过期 running 在只读页面立即显示待核对。
// 服务端在领单/续约时持久化超期结果，不能因为刷新工作台而启动任务。
async function overview(db, env) {
  const [clock, machines, tasks] = await db.batch([
    db.prepare('SELECT unixepoch() AS now'),
    db.prepare('SELECT device, label, capabilities, base, busy, seen FROM fleet_devices ORDER BY device'),
    db.prepare(`WITH recent AS (
        SELECT id, project, title, base, scope, kind, target, status, device, lease_until, created, updated, run_id, result
        FROM fleet_jobs WHERE project = ? ORDER BY created DESC, rowid DESC LIMIT 60
      )
      SELECT j.*, COUNT(r.call_id) AS calls, MAX(r.recorded) AS last_recorded,
        SUM(CASE WHEN r.total < 0 THEN 1 ELSE 0 END) AS unknown,
        SUM(CASE WHEN r.total >= 0 THEN r.total ELSE 0 END) AS knownTokens,
        SUM(CASE WHEN r.input_tokens >= 0 THEN r.input_tokens END) AS input,
        SUM(CASE WHEN r.output_tokens >= 0 THEN r.output_tokens END) AS output,
        SUM(CASE WHEN r.cache_read >= 0 THEN r.cache_read END) AS cacheRead,
        SUM(CASE WHEN r.cache_write >= 0 THEN r.cache_write END) AS cacheWrite,
        COUNT(CASE WHEN r.input_tokens < 0 THEN r.call_id END) AS inputUnknown,
        COUNT(CASE WHEN r.output_tokens < 0 THEN r.call_id END) AS outputUnknown,
        COUNT(CASE WHEN r.cache_read < 0 THEN r.call_id END) AS cacheReadUnknown,
        COUNT(CASE WHEN r.cache_write < 0 THEN r.call_id END) AS cacheWriteUnknown
      FROM recent j LEFT JOIN fleet_receipts r ON r.job_id = j.id
      GROUP BY j.id ORDER BY j.created DESC, j.id`).bind(project)
  ])
  const {now} = clock.results[0]
  const devices = machines.results.map(d => ({...d, capabilities: JSON.parse(d.capabilities),
    busy: !!d.busy, online: d.seen > 0 && now - d.seen <= 60}))
  const jobs = tasks.results.map(row => {
    const {calls, last_recorded, knownTokens, unknown, input, output, cacheRead, cacheWrite,
      inputUnknown, outputUnknown, cacheReadUnknown, cacheWriteUnknown, result, ...job} = row
    if (job.status === 'running' && job.lease_until <= now) job.status = 'reconcile'
    job.progress = {calls, last_recorded, lease_active: job.lease_until > now && ['leased', 'running'].includes(job.status)}
    job.usage = {
      calls, knownTokens, unknown,
      input: input ?? -1, output: output ?? -1,
      cacheRead: cacheRead ?? -1, cacheWrite: cacheWrite ?? -1,
      inputUnknown, outputUnknown, cacheReadUnknown, cacheWriteUnknown
    }
    job.awaitingUser = result === 'awaiting_user'
    job.notStarted = result === 'not_started'
    return job
  })
  return reply({ok: true, now, devices, jobs, hub: hubMetadata(env)})
}

export async function fleetFetch(request, env, principal, handlers = {}) {
  try {
    const url = new URL(request.url)
    const origin = request.headers.get('origin')
    if (!principal) return reject(401, 'unauthorized')
    if (url.pathname === '/api/fleet') {
      if (principal.role !== 'owner' || Object.hasOwn(principal, 'device')) return reject(403, 'forbidden')
      if (origin !== null && origin !== url.origin) return reject(403, 'cross_origin')
      if (request.method === 'GET') return await overview(env.DB, env)
      if (request.method !== 'POST') return reject(405, 'method_not_allowed')
      if (origin !== url.origin) return reject(403, 'cross_origin')
      const body = await readJson(request)
      if (body instanceof Response) return body
      return await enqueue(env.DB, body)
    }

    const device = url.pathname.match(/^\/fleet-sync\/(pro|air)$/)?.[1]
    if (!device) return reject(404, 'not_found')
    if (principal.role !== 'device' || device !== principal.device || origin !== null) return reject(403, 'forbidden')
    if (request.method !== 'POST') return reject(405, 'method_not_allowed')
    const body = await readJson(request)
    if (body instanceof Response) return body
    if (Object.hasOwn(body, 'device') && body.device !== device) return reject(403, 'device_mismatch')
    if (!actions.includes(body.action)) return reject(400, 'invalid_action')
    if (!Object.hasOwn(handlers, body.action) || typeof handlers[body.action] !== 'function') {
      return reject(501, 'handler_missing')
    }
    const result = await handlers[body.action](env.DB, device, body)
    if (result?.ok === true) return reply(result)
    const code = result?.error
    return typeof code === 'string' && /^[a-z][a-z0-9_]{0,63}$/.test(code)
      ? reject(409, code) : reject(500, 'handler_failed')
  } catch {
    return reject(500, 'unavailable')
  }
}
