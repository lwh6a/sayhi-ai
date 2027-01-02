// SH-36. 本人工作台的只读组件。文本全部由 DOM 写入。
const labels = {pro: 'MacBook Pro', air: 'MacBook Air'}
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
  const info = devices.find(item => item.device === key && item.seen > 0)
  const task = jobs.find(j => j.device === key && (['running', 'reconcile'].includes(j.status)
    || (j.status === 'leased' && j.lease_until > now)))
  const online = info?.online ?? (info?.seen > 0 && now >= info.seen && now - info.seen <= 60)
  const status = !info ? '待接入' : !online ? '离线' : task?.status === 'reconcile' ? '待核对'
    : task || info.busy ? '忙碌' : '空闲'
  const card = element('section', '', 'sh-machine')
  card.dataset.online = String(online)
  if (task?.status === 'reconcile') card.dataset.check = 'true'
  const line = element('div', '', 'sh-machine-line')
  line.append(element('strong', labels[key] + ' · Mac Worker'), element('span', status))
  card.append(line)
  if (!info) {
    card.append(element('p', '尚未收到设备心跳'), element('small', '需要在这台 Mac 上安装并授权 Worker'))
    return card
  }
  const ability = abilities(info.capabilities)
  card.append(element('p', task?.title || (online ? '可执行范围 · ' + (ability || '暂停接单') : '等待设备重新连接')))
  const elapsed = Math.max(0, now - info.seen)
  const age = elapsed < 60 ? elapsed + ' 秒前' : elapsed < 3600 ? Math.floor(elapsed / 60) + ' 分钟前'
    : new Date(info.seen * 1000).toLocaleString('zh-CN')
  card.append(element('small', '设备心跳 ' + age + '　·　源码基线 ' + (info.base?.slice(0, 12) || '未报告')))
  return card
}

function taskRow(job, now) {
  const row = element('li', '', 'sh-task')
  const expired = job.status === 'leased' && job.lease_until <= now
  const awaitingUser = job.awaitingUser ?? (job.result === 'awaiting_user')
  const notStarted = job.notStarted ?? (job.result === 'not_started')
  let label = expired ? '等待重新领取' : states[job.status] || '待核对'
  if (job.status === 'done' && awaitingUser) label = job.lifecycle?.label ? '已回传' : '已交审批'
  if (job.status === 'failed' && notStarted) label = '未启动'
  const badge = element('b', label, 'sh-badge')
  badge.dataset.state = job.status === 'done' && awaitingUser ? 'approval' : expired ? 'queued' : job.status
  const text = element('div', '', 'sh-description')
  text.append(element('strong', job.title))
  const device = labels[job.device] || labels[job.target] || '自动分配'
  const role = job.kind === 'probe' ? '只读验证' : scopes[job.scope] || '待核对范围'
  const time = new Date(job.updated * 1000).toLocaleString('zh-CN', {hour12: false})
  text.append(element('small', [device, role, time, job.id.slice(0, 8)].join(' · ')))
  if (job.status === 'reconcile') text.append(element('small', '已保留原执行编号。等待本机补传，云端不会重派。', 'sh-warning'))
  // 工单决定与租约是两份记录，始终保留上方的原始租约状态与异常。
  const lifecycle = job.lifecycle
  if (lifecycle?.label) {
    const progress = element('div', '', 'sh-lifecycle')
    if (lifecycle.label !== label) progress.append(element('b', lifecycle.label))
    if (lifecycle.detail) progress.append(element('small', lifecycle.detail))
    if (typeof lifecycle.href === 'string' && /^(?:\/\?device=(?:pro|air))?#[a-f0-9]{20}$/.test(lifecycle.href)) {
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
  const machines = element('div', '', 'sh-machines')
  const keys = Object.keys(labels).filter(key => data.devices.some(d => d.device === key)
    || data.jobs.some(j => j.device === key || j.target === key))
  machines.append(cloud(data.hub))
  for (const key of keys) machines.append(machine(key, data))
  if (!keys.length) machines.append(element('p', '尚无设备接入。工单可在云端排队，等待匹配的 Mac Worker 上线。', 'sh-tip'))
  const header = element('h3', '云端派单记录')
  const list = element('ol', '', 'sh-tasks')
  for (const job of data.jobs) list.append(taskRow(job, data.now))
  if (!data.jobs.length) list.append(element('li', '暂无云端派单。既有本机工单和审批仍在下方工单记录。'))
  const tip = element('p', '相同调用回执只计一次，缓存已单列。执行完成仍需在原工单确认代码变更。', 'sh-tip')
  root.replaceChildren(machines, header, list, tip)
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
