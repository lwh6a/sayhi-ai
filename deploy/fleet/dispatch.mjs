// SH-40. 浏览器和受信维护端共用。身份验证、编号持久化和传输均由宿主负责。
const fields = ['id', 'project', 'title', 'brief', 'base', 'scope', 'target']
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const states = ['queued', 'leased', 'running', 'reconcile', 'failed', 'done']
const sensitive = /-----BEGIN [^-]*PRIVATE KEY-----|(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-)[\w-]{12,}|\bBearer\s+[\w.~+/=-]{10,}|(?:api[_-]?key|client[_-]?secret|password|access[_-]?token)\s*[:=]\s*["']?[\w.~+/=-]{8,}/i

function requestBody(job) {
  if (!job || typeof job !== 'object' || Array.isArray(job)
      || Reflect.ownKeys(job).length !== fields.length || !fields.every(k => Object.hasOwn(job, k))) return null
  const {id, project, title, brief, base, scope, target} = job
  if (![id, project, title, brief, base, scope, target].every(v => typeof v === 'string')) return null
  if (!uuid.test(id) || project !== 'sayhi-ai-zero' || !/^[a-f0-9]{40}$/.test(base)) return null
  if (!['all', 'web', 'core', 'docs'].includes(scope) || !['', 'pro', 'air'].includes(target)) return null
  if (!title.trim() || title.length > 100 || /^\s*-|[\x00-\x1f\x7f/\\]|\.\./.test(title)) return null
  if (!brief.trim() || brief.length > 6000 || /[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/.test(brief)) return null

  // 本机阶段提示词只读取正文。将完整工单名带入正文，再按最终内容复核。
  const heading = '工单 ' + title
  const firstLine = brief.split(/\r?\n/, 1)[0]
  const text = firstLine === heading ? brief : heading + '\n' + brief
  if (text.length > 6000 || sensitive.test(title + '\n' + text)) return null
  return {action: 'enqueue', kind: 'develop', id, project, title, brief: text, base, scope, target}
}

export async function dispatchDevelopment(job, send) {
  let body
  try {
    body = requestBody(job)
  } catch {
    throw Error('invalid_job')
  }
  if (!body || typeof send !== 'function') throw Error('invalid_job')

  const expected = body.id
  let rejected = false
  try {
    const reply = await send(body)
    if (!reply || typeof reply !== 'object' || Array.isArray(reply)) throw Error('dispatch_uncertain')
    const {ok, id, status, deduplicated, error} = reply
    if (ok === true && id === expected && states.includes(status) && typeof deduplicated === 'boolean'
        && Reflect.ownKeys(reply).length === 4
        && ['ok', 'id', 'status', 'deduplicated'].every(k => Object.hasOwn(reply, k))) {
      return {ok, id, status, deduplicated}
    }
    rejected = ok === false && typeof error === 'string' && !!error && error !== 'unavailable'
  } catch {
    // 收不到可核对的回执时，绝不能假设请求没有到达。
  }
  throw Error(rejected ? 'enqueue_rejected' : 'dispatch_uncertain')
}

// 只有唯一同号记录能确认已受理。返回 null 表示无法确认，不能据此再发一单。
export function findDispatch(jobs, id) {
  if (!Array.isArray(jobs) || typeof id !== 'string' || !uuid.test(id)) return null
  const matches = jobs.filter(job => job?.id === id)
  return matches.length === 1 ? matches[0] : null
}

// SH-42. 只识别标题开头独立的 SH 数字编号，忽略数字前导零。
function ticketNumber(title) {
  if (typeof title !== 'string') return null
  const text = title.trimStart()
  if (!text.startsWith('SH-')) return null
  let end = 3
  while (end < text.length && text[end] >= '0' && text[end] <= '9') end++
  if (end === 3) return null
  const next = text[end]
  if (next && ((next >= 'a' && next <= 'z') || (next >= 'A' && next <= 'Z') || next === '_')) return null
  let start = 3
  while (start < end - 1 && text[start] === '0') start++
  return text.slice(start, end)
}

function copyBatchJob(job) {
  if (!job || typeof job !== 'object' || Array.isArray(job)) return null
  const keys = Reflect.ownKeys(job)
  if (keys.length !== fields.length || !fields.every(k => Object.hasOwn(job, k))) {
    // 字段结构错误时仅保留原编号，供逐单核对，仍由 requestBody 判定为无效请求。
    return Object.hasOwn(job, 'id') ? Object.freeze({id: job.id}) : null
  }
  const copy = Object.fromEntries(fields.map(k => [k, job[k]]))
  return Object.freeze(copy)
}

function checkBatchDevice(devices, target, base, item) {
  const matches = devices.filter(row => row?.device === target)
  if (matches.length !== 1) {
    item.reasons.push(matches.length ? 'duplicate_device' : 'device_missing')
    return
  }
  const device = matches[0]
  if (device.online !== true && device.online !== 1) item.reasons.push('device_offline')
  let capabilities = device.capabilities
  if (typeof capabilities === 'string') {
    try {
      capabilities = JSON.parse(capabilities)
    } catch {
      capabilities = null
    }
  }
  if (!Array.isArray(capabilities) || !capabilities.includes('develop')) item.reasons.push('develop_unavailable')
  if (device.base !== base) item.reasons.push('base_mismatch')
  if (device.busy === true || device.busy === 1) item.warnings.push('device_busy')
  else if (device.busy !== false && device.busy !== 0) item.reasons.push('invalid_device_state')
}

function markDuplicate(seen, key, item, reason) {
  if (key === null) return
  const first = seen.get(key)
  if (!first) {
    seen.set(key, item)
    return
  }
  if (!first.reasons.includes(reason)) first.reasons.push(reason)
  item.reasons.push(reason)
}

function prepareBatch(jobs, snapshot) {
  const requests = []
  const report = {ok: false, reasons: [], items: []}
  if (!Array.isArray(jobs) || jobs.length < 1 || jobs.length > 20) {
    report.reasons.push('invalid_batch_size')
    return {requests, report}
  }

  const queuedIds = new Set()
  const queuedNumbers = new Set()
  let devices = null
  try {
    if (snapshot?.ok !== true || !Array.isArray(snapshot.devices) || !Array.isArray(snapshot.jobs)) {
      throw Error('invalid_snapshot')
    }
    for (const row of snapshot.jobs) {
      if (!row || typeof row.id !== 'string' || !row.id || typeof row.title !== 'string') {
        throw Error('invalid_snapshot')
      }
      queuedIds.add(row.id)
      const number = ticketNumber(row.title)
      if (number !== null) queuedNumbers.add(number)
    }
    devices = snapshot.devices
  } catch {
    report.reasons.push('invalid_snapshot')
  }

  const ids = new Map()
  const numbers = new Map()
  const targets = new Set()
  const bases = new Set()
  const autoItems = []
  const count = jobs.length
  for (let index = 0; index < count; index++) {
    const item = {id: null, reasons: [], warnings: []}
    report.items.push(item)
    let job = null
    try {
      job = copyBatchJob(jobs[index])
    } catch {
      // 无法读取的请求也必须阻止整批发送。
    }
    requests.push(job)
    if (devices === null) item.reasons.push('invalid_snapshot')
    if (typeof job?.id === 'string' && uuid.test(job.id)) item.id = job.id
    if (!requestBody(job)) {
      item.reasons.push('invalid_job')
      continue
    }
    const number = ticketNumber(job.title)
    markDuplicate(ids, job.id, item, 'duplicate_id')
    markDuplicate(numbers, number, item, 'duplicate_number')
    if (devices !== null) {
      if (queuedIds.has(job.id)) item.reasons.push('queued_id')
      if (number !== null && queuedNumbers.has(number)) item.reasons.push('queued_number')
    }
    bases.add(job.base)
    targets.add(job.target)
    if (!job.target) {
      item.candidate = null
      autoItems.push(item)
      continue
    }
    if (devices !== null) {
      try {
        checkBatchDevice(devices, job.target, job.base, item)
      } catch {
        item.reasons.push('invalid_snapshot')
      }
    }
  }

  if (autoItems.length && devices !== null && targets.size === 1 && bases.size === 1) {
    const auto = resolveAutoBatch(snapshot, devices, [...bases][0])
    for (const item of autoItems) {
      item.candidate = auto.candidate
      item.reasons.push(...auto.reasons)
      item.warnings.push(...auto.warnings)
    }
  }

  for (const item of report.items) {
    if (targets.size > 1) item.reasons.push('mixed_targets')
    if (bases.size > 1) item.reasons.push('mixed_bases')
  }
  report.ok = report.reasons.length === 0 && report.items.every(item => item.reasons.length === 0)
  return {requests, report}
}

export function preflightBatch(jobs, snapshot) {
  return prepareBatch(jobs, snapshot).report
}

export async function dispatchBatch(jobs, snapshot, send) {
  const {requests, report} = prepareBatch(jobs, snapshot)
  for (const item of report.items) item.result = 'not_sent'
  if (typeof send !== 'function') {
    report.ok = false
    report.reasons.push('invalid_send')
  }
  if (!report.ok) return report

  for (let index = 0; index < requests.length; index++) {
    const item = report.items[index]
    try {
      const reply = await dispatchDevelopment(requests[index], send)
      item.result = reply.deduplicated ? 'deduplicated' : 'accepted'
      item.status = reply.status
    } catch (error) {
      const rejected = error.message === 'enqueue_rejected'
      item.result = rejected ? 'rejected' : 'uncertain'
      item.reasons.push(rejected ? 'enqueue_rejected' : 'dispatch_uncertain')
      report.ok = false
      break
    }
  }
  return report
}

// SH-50. 自动主备预检按 D1 时钟判定，主机未确认离线时不检查备用。
function readDeviceCapabilities(value) {
  if (typeof value !== 'string') return value
  try {
    return JSON.parse(value)
  } catch {
    return null
  }
}

function inspectHeartbeat(device, now) {
  if (!Number.isSafeInteger(device.seen) || device.seen <= 0 || device.seen > now) return null
  const online = now - device.seen <= 60
  if (device.online !== undefined) {
    if (device.online !== true && device.online !== 1 && device.online !== false && device.online !== 0) return null
    if ((device.online === true || device.online === 1) !== online) return null
  }
  return online
}

function checkAutoCandidate(device, base, result) {
  const capabilities = readDeviceCapabilities(device.capabilities)
  if (!Array.isArray(capabilities) || !capabilities.includes('develop')) result.reasons.push('develop_unavailable')
  if (device.base !== base) result.reasons.push('base_mismatch')
  if (device.busy === true || device.busy === 1) result.warnings.push('device_busy')
  else if (device.busy !== false && device.busy !== 0) result.reasons.push('invalid_device_state')
  return result.reasons.length === 0
}

function resolveAutoBatch(snapshot, devices, base) {
  const result = {candidate: null, reasons: [], warnings: []}
  try {
    const now = snapshot.now
    if (!Number.isSafeInteger(now) || now <= 0) {
      result.reasons.push('invalid_snapshot')
      return result
    }
    const primaryMatches = devices.filter(row => row?.device === 'pro')
    if (primaryMatches.length !== 1) {
      result.reasons.push(primaryMatches.length ? 'duplicate_device' : 'device_missing')
      return result
    }
    const primaryOnline = inspectHeartbeat(primaryMatches[0], now)
    if (primaryOnline === null) {
      result.reasons.push('invalid_device_state')
      return result
    }
    if (primaryOnline) {
      if (checkAutoCandidate(primaryMatches[0], base, result)) result.candidate = 'pro'
      return result
    }

    const backupMatches = devices.filter(row => row?.device === 'air')
    if (backupMatches.length !== 1) {
      result.reasons.push(backupMatches.length ? 'duplicate_device' : 'device_missing')
      return result
    }
    const backupOnline = inspectHeartbeat(backupMatches[0], now)
    if (backupOnline === null) {
      result.reasons.push('invalid_device_state')
      return result
    }
    if (!backupOnline) {
      result.reasons.push('device_offline')
      return result
    }
    if (checkAutoCandidate(backupMatches[0], base, result)) result.candidate = 'air'
    return result
  } catch {
    return {candidate: null, reasons: ['invalid_snapshot'], warnings: []}
  }
}
