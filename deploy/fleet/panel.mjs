// SH-36. 本人工作台的只读组件。文本全部由 DOM 写入。
const labels = {pro: '主执行端 Pro', air: '备用执行端'}
const scopes = {all: '整个项目', web: '前端', core: '后端', docs: '文档'}
const states = {queued: '排队中', leased: '已领单', running: '执行中', reconcile: '待核对', done: '已完成', failed: '未完成'}
const known = n => Number.isSafeInteger(n) && n >= 0
const count = n => known(n) ? n.toLocaleString('zh-CN') : '未报告'

function abilities(value) {
  if (typeof value === 'string') {
    try { value = JSON.parse(value) } catch { return '' }
  }
  if (!Array.isArray(value)) return ''
  return value.filter(k => k === 'develop' || k === 'probe')
    .map(k => k === 'develop' ? '开发' : '只读验证').join('、')
}

function element(tag, text, className = '') {
  const node = document.createElement(tag)
  node.className = className
  node.textContent = text
  return node
}

// 版本只来自本次云端响应。设备基线和工单的提交号不能说明线上运行的版本。
function cloud(hub) {
  const panel = element('section', '', 'sh-hub')
  panel.append(element('strong', 'Cloudflare Hub'), element('small', '云端队列 · 一次启动许可'))
  const fields = [
    ['运行版本', hub?.versionId], ['版本创建时间', hub?.createdAt],
    ['构建提交', hub?.source], ['部署包摘要', hub?.digest]
  ]
  const details = element('details')
  details.append(element('summary', '查看完整版本信息'))
  for (const [label, raw] of fields) {
    const value = typeof raw === 'string' && raw.trim() ? raw : '未报告'
    const short = label === '版本创建时间' && Number.isFinite(Date.parse(value))
      ? new Date(value).toLocaleString('zh-CN', {hour12: false}) : value.slice(0, 12)
    panel.append(element('small', label + '　' + short))
    if (value !== '未报告') details.append(element('small', label + '　' + value))
  }
  if (details.childElementCount > 1) panel.append(details)
  return panel
}

function machine(key, {devices, jobs, now}) {
  const role = deviceRole(key)
  const record = devices.find(item => item?.device === key)
  const task = jobs.find(j => j?.device === key && (['running', 'reconcile'].includes(j.status)
    || (j.status === 'leased' && validTime(now) && validTime(j.lease_until) && j.lease_until > now)))
  const state = deviceState(record, task, now)
  const card = element('section', '', 'sh-machine')
  card.dataset.online = String(state.online)
  card.dataset.role = role.slot
  if (task?.status === 'reconcile') card.dataset.check = 'true'
  const line = element('div', '', 'sh-machine-line')
  line.style.flexWrap = 'wrap'
  line.style.gap = '0.25rem 0.5rem'
  line.append(element('strong', role.name), element('span', state.label))
  card.append(line)
  card.append(machineWork(task, state, record))
  card.append(machineMeta(role, record, state, now))
  return card
}

function taskRow(job, now) {
  const row = element('li', '', 'sh-task')
  const expired = job.status === 'leased' && validTime(now) && validTime(job.lease_until) && job.lease_until <= now
  const awaitingUser = job.awaitingUser ?? (job.result === 'awaiting_user')
  const notStarted = job.notStarted ?? (job.result === 'not_started')
  let label = expired ? '等待重新领取' : states[job.status] || '待核对'
  if (job.status === 'done' && awaitingUser) label = job.lifecycle?.label ? '已回传' : '已交审批'
  if (job.status === 'failed' && notStarted) label = '未启动'
  const badge = element('b', label, 'sh-badge')
  badge.dataset.state = job.status === 'done' && awaitingUser ? 'approval' : expired ? 'queued' : job.status
  const text = element('div', '', 'sh-description')
  text.append(element('strong', typeof job.title === 'string' && job.title ? job.title : '未命名工单'))
  const owner = jobOwner(job, expired)
  const role = job.kind === 'probe' ? '只读验证' : scopes[job.scope] || '待核对范围'
  const time = validTime(job.updated) ? new Date(job.updated * 1000).toLocaleString('zh-CN', {hour12: false}) : '时间未知'
  const shortId = typeof job.id === 'string' ? job.id.slice(0, 8) : ''
  const meta = element('small', [owner, role, time, shortId].filter(Boolean).join(' · '))
  meta.style.whiteSpace = 'normal'
  meta.style.overflowWrap = 'anywhere'
  text.append(meta)
  const placement = placementNode(job, now)
  if (placement) text.append(placement)
  if (job.status === 'reconcile') text.append(element('small', '已保留原执行编号。等待本机补传，云端不会重派。', 'sh-warning'))
  // 工单决定与租约是两份记录，始终保留上方的原始租约状态与异常。
  const lifecycle = job.lifecycle
  if (lifecycle?.label) {
    const progress = element('div', '', 'sh-lifecycle')
    if (lifecycle.label !== label) progress.append(element('b', lifecycle.label))
    if (lifecycle.detail) progress.append(element('small', lifecycle.detail))
    if (typeof lifecycle.href === 'string' && safeHref.test(lifecycle.href)) {
      const link = element('a', '查看工单 →')
      link.href = lifecycle.href
      progress.append(link)
    }
    text.append(progress)
  }
  const u = job.usage ?? job
  const meter = element('div', '', 'sh-meter')
  let tally = '用量未报告'
  if (notStarted && u.calls === 0) tally = '未调用模型'
  else if (u.calls === 0 && !['done', 'failed'].includes(job.status)) tally = '等待回执'
  else if (known(u.knownTokens) && known(u.calls) && known(u.unknown) && u.unknown < u.calls) {
    tally = count(u.knownTokens) + ' Token'
  }
  meter.append(element('strong', tally))
  if (known(u.calls) && u.calls > 0) {
    const details = [count(u.calls) + ' 笔回执']
    if (known(u.unknown) && u.unknown > 0) details.push('总量缺报 ' + count(u.unknown) + ' 笔')
    meter.append(element('small', details.join(' · ')))
    text.append(usageDetails(u))
  }
  row.append(badge, text, meter)
  return row
}

export function renderFleet(root, data) {
  const devices = Array.isArray(data?.devices) ? data.devices : []
  const jobs = Array.isArray(data?.jobs) ? data.jobs : []
  const state = {devices, jobs, now: data?.now}
  const machines = element('div', '', 'sh-machines')
  const keys = collectDeviceKeys(devices, jobs)
  machines.append(cloud(data?.hub))
  for (const key of keys) machines.append(machine(key, state))
  if (!keys.length) {
    machines.append(element('p', '尚无设备接入（主执行端 Pro 与备用执行端均未登记）。工单可在云端排队，等待已授权的执行端上线。', 'sh-tip'))
  }
  const missing = keys.length ? unregisteredHint(keys) : null
  const header = element('h3', '云端派单记录')
  const list = element('ol', '', 'sh-tasks')
  for (const job of jobs) if (job && typeof job === 'object') list.append(taskRow(job, data?.now))
  if (!jobs.length) list.append(element('li', '暂无云端派单。既有本机工单和审批仍在下方工单记录。'))
  const tip = element('p', '相同调用回执只计一次，缓存已单列。执行完成仍需在原工单确认代码变更。', 'sh-tip')
  const nodes = [machines]
  if (missing) nodes.push(missing)
  nodes.push(header, list, tip)
  root.replaceChildren(...nodes)
}

function usageDetails(usage) {
  const details = element('details', '', 'sh-usage-details')
  details.style.whiteSpace = 'normal'
  details.style.overflowWrap = 'anywhere'
  details.append(element('summary', '用量详情'))
  const fields = [
    ['非缓存输入', 'input'], ['输出', 'output'],
    ['缓存读', 'cacheRead'], ['缓存写', 'cacheWrite']
  ]
  for (const [label, key] of fields) {
    const value = usage[key]
    const missing = usage[key + 'Unknown']
    const amount = known(value) ? count(value) + ' Token' : '未报告'
    const missingText = known(missing) ? '缺报 ' + count(missing) + ' 笔' : '缺报笔数未报告'
    const line = element('div')
    line.append(element('small', label + '　' + amount + ' · ' + missingText))
    details.append(line)
  }
  details.append(element('small', '相同调用只计一次。各项仅累加已报告值，0 有效。总量按回执总计汇总，不重复加缓存。'))
  return details
}

// SH-49. 主备角色展示与工单 placement 消费（air 为备用执行端逻辑槽位，不绑定物理机型）。
const safeHref = /^(?:\/\?device=(?:pro|air))?#[a-f0-9]{20}$/
const validTime = n => Number.isFinite(n) && n > 0
const placementReasons = {
  pinned: '定向执行',
  primary_ready: '排队中，主机可领',
  primary_busy: '排队中，主机忙碌',
  primary_mismatch: '排队中，主机能力或基线不符',
  primary_unknown: '排队中，主机状态未知',
  standby_ready: '主机离线，备用可接手',
  standby_busy: '主机离线，备用忙碌',
  standby_mismatch: '主机离线，备用能力或基线不符',
  standby_offline: '主机离线，备用不可用',
  reserved: '已领单，待启动',
  running: '执行中',
  reconcile: '待核对',
  finished: '已结束',
  unknown: '调度状态待确认'
}
const candidateReasons = new Set(['pinned', 'primary_ready', 'standby_ready'])

function deviceLabel(key) {
  if (typeof key !== 'string' || !key.trim()) return ''
  return Object.hasOwn(labels, key) ? labels[key] : '执行端（' + key + '）'
}

function deviceRole(key) {
  if (key === 'pro') return {name: labels.pro, role: '主执行端', slot: 'primary'}
  if (key === 'air') return {name: labels.air, role: '备用执行端', slot: 'standby'}
  return {name: deviceLabel(key), role: '执行端', slot: 'other'}
}

function collectDeviceKeys(devices, jobs) {
  const seen = new Set()
  const add = key => {
    if (typeof key === 'string' && key.trim()) seen.add(key)
  }
  for (const d of devices) add(d?.device)
  for (const j of jobs) {
    add(j?.device)
    add(j?.target)
  }
  const rank = key => key === 'pro' ? 0 : key === 'air' ? 1 : 2
  return [...seen].sort((a, b) => rank(a) - rank(b))
}

function deviceState(record, task, now) {
  if (!record) return {kind: 'unregistered', online: false, label: '未登记'}
  if (!validTime(record.seen)) return {kind: 'unknown', online: false, label: '状态未知'}
  let online
  if (typeof record.online === 'boolean') online = record.online
  else if (validTime(now)) online = now - record.seen <= 60
  else return {kind: 'unknown', online: false, label: '状态未知'}
  if (!online) return {kind: 'offline', online: false, label: '离线'}
  if (task?.status === 'reconcile') return {kind: 'reconcile', online: true, label: '待核对'}
  if (task || record.busy) return {kind: 'busy', online: true, label: '忙碌'}
  return {kind: 'idle', online: true, label: '空闲'}
}

function machineWork(task, state, record) {
  const line = element('p', '', 'sh-machine-work')
  line.style.whiteSpace = 'normal'
  line.style.overflowWrap = 'anywhere'
  if (task) {
    const taskState = task.status === 'reconcile' ? '待核对' : task.status === 'leased' ? '已领单' : '执行中'
    const title = typeof task.title === 'string' && task.title.trim() ? task.title : '未命名工单'
    line.append(document.createTextNode('当前工作：' + taskState + ' · ' + title))
    const href = task.lifecycle?.href
    if (typeof href === 'string' && safeHref.test(href)) {
      line.append(document.createTextNode(' '))
      const link = element('a', '查看工单 →')
      link.href = href
      line.append(link)
    }
    return line
  }
  if (state.kind === 'unregistered') {
    line.textContent = '当前工作：暂无任务（尚未登记授权设备）'
    return line
  }
  if (state.kind === 'unknown') {
    line.textContent = '当前工作：暂无任务（等待心跳上报）'
    return line
  }
  if (state.kind === 'offline') {
    line.textContent = '当前工作：暂无任务（等待设备重新连接）'
    return line
  }
  const ability = abilities(record?.capabilities)
  if (state.kind === 'busy') {
    line.textContent = '当前工作：设备忙碌中' + (ability ? ' · 可执行 ' + ability : '')
    return line
  }
  line.textContent = '当前工作：暂无任务 · 可执行 ' + (ability || '暂停接单')
  return line
}

function machineMeta(role, record, state, now) {
  const line = element('small', '', 'sh-machine-meta')
  line.style.whiteSpace = 'normal'
  line.style.overflowWrap = 'anywhere'
  if (state.kind === 'unregistered') {
    line.textContent = '角色 ' + role.role + ' · 心跳 未登记 · 暂不可用'
    return line
  }
  const base = typeof record?.base === 'string' && record.base.trim() ? record.base.slice(0, 12) : '未报告'
  if (!validTime(record?.seen)) {
    line.textContent = '角色 ' + role.role + ' · 心跳 状态未知（未上报） · 源码基线 ' + base
    return line
  }
  if (!validTime(now)) {
    const at = new Date(record.seen * 1000).toLocaleString('zh-CN', {hour12: false})
    line.textContent = '角色 ' + role.role + ' · 心跳 ' + at + '（时钟未知） · 源码基线 ' + base
    return line
  }
  const elapsed = Math.floor(Math.max(0, now - record.seen))
  const age = elapsed < 60 ? elapsed + ' 秒前' : elapsed < 3600 ? Math.floor(elapsed / 60) + ' 分钟前'
    : new Date(record.seen * 1000).toLocaleString('zh-CN', {hour12: false})
  line.textContent = '角色 ' + role.role + ' · 心跳 ' + age + ' · 源码基线 ' + base
  return line
}

function unregisteredHint(keys) {
  const parts = []
  if (!keys.includes('pro')) parts.push('主执行端 Pro：未登记（不自动切到备用）')
  if (!keys.includes('air')) parts.push('备用执行端：未登记，当前不可用')
  if (!parts.length) return null
  const note = element('p', parts.join('；') + '。', 'sh-tip')
  note.style.whiteSpace = 'normal'
  note.style.overflowWrap = 'anywhere'
  return note
}

function jobOwner(job, expired) {
  if (typeof job?.device === 'string' && job.device.trim() && job.status !== 'queued' && !expired) {
    const prefix = job.status === 'leased' ? '已领：' : '实际执行：'
    return prefix + deviceLabel(job.device)
  }
  if (typeof job?.target === 'string' && job.target.trim()) {
    return '定向：' + deviceLabel(job.target)
  }
  return '主备自动分配'
}

function describePlacement(job, now) {
  const raw = job?.placement
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const mode = raw.mode === 'auto' || raw.mode === 'pinned' ? raw.mode : ''
  const reason = typeof raw.reason === 'string' && Object.hasOwn(placementReasons, raw.reason)
    ? raw.reason : 'unknown'
  const claimable = job.status === 'queued'
    || (job.status === 'leased' && validTime(now) && validTime(job.lease_until) && job.lease_until <= now)
  const candidate = claimable && candidateReasons.has(reason)
    && (raw.candidate === 'pro' || raw.candidate === 'air') ? raw.candidate : ''
  return {
    mode,
    modeTag: mode === 'pinned' && reason !== 'pinned' ? '定向' : '',
    reason,
    reasonText: placementReasons[reason],
    candidate,
    candidateText: candidate ? '候选：' + deviceLabel(candidate) + '（待领）' : ''
  }
}

function placementNode(job, now) {
  const info = describePlacement(job, now)
  if (!info) return null
  const line = element('div', '', 'sh-placement')
  line.style.display = 'flex'
  line.style.flexWrap = 'wrap'
  line.style.gap = '0.25rem 0.5rem'
  line.style.alignItems = 'baseline'
  line.style.whiteSpace = 'normal'
  line.style.overflowWrap = 'anywhere'
  line.dataset.reason = info.reason
  if (info.mode) line.dataset.mode = info.mode
  if (info.modeTag) line.append(element('small', info.modeTag, 'sh-placement-mode'))
  line.append(element('small', info.reasonText, 'sh-placement-reason'))
  if (info.candidateText) {
    const candidate = element('small', info.candidateText, 'sh-placement-candidate')
    candidate.style.opacity = '0.8'
    line.append(candidate)
  }
  return line
}
