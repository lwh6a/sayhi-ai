// SH-41. 只在当前设备的目录中关联主单，不根据标题、时间或最近一次审批猜测。
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const stages = {design: '设计中', develop: '开发中', revision: '修订中', review: '独立复核中'}

async function matchJob(job, catalog, device) {
  if (!['pro', 'air'].includes(device) || job.device !== device || !Array.isArray(catalog)) return null
  if (typeof job.id !== 'string' || !uuid.test(job.id)) return null
  if (job.run_id !== undefined && job.run_id !== '' && job.run_id !== job.id) return null

  const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(job.id))
  const id = Array.from(new Uint8Array(bytes, 0, 10), n => n.toString(16).padStart(2, '0')).join('')
  const matches = catalog.filter(row => row?.id === id)
  if (matches.length !== 1) return null
  const row = matches[0]
  if (row.parent || (row.device !== undefined && row.device !== device)) return null
  if (row.run_id && row.run_id !== job.id) return null
  return row
}

export async function describeJob(job, catalog, device, hub) {
  if (!job || typeof job !== 'object' || Array.isArray(job)) {
    return {label: '待核对', detail: '缺少云端记录。', href: ''}
  }
  const canMatch = isKnownDevice(device) && isKnownDevice(job.device) && job.device === device
    && deviceRole(job.target) !== '未知设备'
  const row = canMatch ? await matchJob(job, catalog, device) : null
  const show = (label, detail) => ({label, detail, href: row ? '#' + row.id : ''})

  // 先保留云端异常。目录可能仍在展示暂停前的某个阶段。
  if (job.status === 'reconcile' || (job.status === 'running' && job.progress?.lease_active === false)) {
    const info = describeInterrupted(job, row, device)
    return show(info.label, info.detail)
  }
  if (job.notStarted === true || job.result === 'not_started') return show('未启动', '设备没有启动本次执行。')
  if (job.status === 'failed') return show('执行失败', '请核对失败阶段和已记录的用量。')
  if (job.status === 'queued') return show('排队中', '等待可用的执行设备。')
  if (job.status === 'leased') {
    const info = describeLeased(job)
    return show(info.label, info.detail)
  }
  if (!['running', 'done'].includes(job.status)) return show('待核对', '暂时无法确认云端状态。')
  if (!row) {
    const info = describeUnmatched(job, device)
    return show(info.label, info.detail)
  }

  if (row.state === 'rejected') return show('已拒绝', '本人已拒绝本次变更。')
  if (row.stage === 'revision' && row.active) return show('修订中', '正在处理复核意见。')
  if (row.verdict === 'CHANGES_REQUESTED' || ['changes-requested', 'changes_requested'].includes(row.state)) {
    return show('待修订', '本版需要修订并重新复核。')
  }
  if (row.state === 'paused') return show('已暂停', '请核对当前阶段的回执。')
  if (row.state === 'approved') {
    const validCommit = value => typeof value === 'string' && value.length === 40
      && Array.from(value).every(char => '0123456789abcdef'.includes(char))
    const commit = row.commit
    if (!validCommit(commit)) {
      return show('已同意', '主线提交尚未确认，发布信息可能同步滞后。请在下次同步后刷新原工单核对。云端部署状态未知。')
    }

    const detail = '本人已同意，主线已发布提交 ' + commit.slice(0, 12) + '。主线发布与云端部署相互独立。'
    const source = hub?.source
    if (hub?.platform !== 'cloudflare' || !validCommit(source)) {
      return show('主线已发布', detail + '云端部署状态未知，请核对云端构建提交。')
    }
    if (source === commit) {
      return show('主线已发布', detail + '云端构建与该提交一致。')
    }
    return show('主线已发布', detail + '云端构建提交不同，可能存在后续提交，无法据此判断部署成败。')
  }
  if (row.canDecide === true) return show('待本人审批', '请打开原工单核对代码变更和复核结论。')
  if (row.active || row.bucket === 'running') {
    const label = Object.hasOwn(stages, row.stage) ? stages[row.stage] : '执行中'
    return show(label, '可在原工单查看运行进度。')
  }
  if (row.state === 'failed') return show('执行失败', '请在原工单核对失败原因。')
  if (row.patch && row.verdict !== 'PASS') return show('等待复核', '已收到补丁，尚未取得通过回执。')
  return show('等待同步', '尚未收到可以确认本次审批状态的记录。')
}

// SH-51. 区分实际主、备用执行端和未知设备，只读解释领取超时与执行中断。
function isKnownDevice(value) {
  return value === 'pro' || value === 'air'
}

function deviceRole(value) {
  if (value === 'pro') return '主执行端（pro）'
  if (value === 'air') return '备用执行端（air）'
  if (value === undefined || value === null || value === '') return ''
  return '未知设备'
}

function pageMismatch(jobDevice, viewDevice) {
  return isKnownDevice(jobDevice) && isKnownDevice(viewDevice) && jobDevice !== viewDevice
}

function describeLeased(job) {
  const holder = deviceRole(job.device)
  const actor = holder || '原领取端'
  if (job.progress?.lease_active !== false) {
    if (job.device === 'air') {
      return {
        label: '已领单',
        detail: actor + '已领单，尚未确认执行启动。有效租约期间不会被抢占，主执行端（pro）恢复也不会抢回。'
      }
    }
    if (holder === '未知设备') {
      return {
        label: '已领单',
        detail: '未知设备已领单，尚未确认执行启动。请核对设备归属，有效租约期间不会被抢占。'
      }
    }
    return {
      label: '已领单',
      detail: (holder ? holder + '已领单，' : '') + '尚未确认执行启动。有效租约期间不会被其他设备抢占。'
    }
  }

  const target = deviceRole(job.target)
  const prefix = actor + '未确认启动，领取租约已过期。'
  if (job.target === '') {
    if (holder === '未知设备') {
      return {
        label: '等待重新领取',
        detail: prefix + '请先核对设备归属，等待条件匹配的执行端按原工单编号重新领取；不会自动触发恢复，不承诺零计费。'
      }
    }
    return {
      label: '等待重新领取',
      detail: prefix + '等待按原工单编号重新领取；仅主执行端（pro）已登记且确认离线超过 60 秒、备用执行端（air）在线空闲且能力与基线匹配时，才可由备用执行端领取；不会自动触发恢复，不承诺零计费。'
    }
  }
  if (target) {
    const scope = target === '未知设备' || holder === '未知设备'
      ? '本单定向设备为' + target + '，请先核对设备归属，仅等待原指定设备按原工单编号重新领取；'
      : '本单定向' + target + '，请等待' + target + '按原工单编号重新领取；'
    return {
      label: '等待重新领取',
      detail: prefix + scope + '不会自动触发恢复，不承诺零计费。'
    }
  }
  return {
    label: '等待重新领取',
    detail: prefix + '等待按原工单编号重新领取，请核对工单定向设置；不会自动触发恢复，不承诺零计费。'
  }
}

function describeInterrupted(job, row, device) {
  const holder = deviceRole(job.device)
  const prefix = job.status === 'running' ? '执行租约已失效，' : ''
  const owner = holder === '未知设备'
    ? '归属设备为未知设备，请先核对设备归属并仅由原执行端核对回执'
    : '只能由原' + (holder || '执行端') + '核对并补传回执'
  const switched = pageMismatch(job.device, device) ? '请切换至原执行端页面核对原工单。' : ''
  const pending = row?.state === 'patch-unready' && row.patch && row.verdict !== 'PASS'
    ? '已有补丁，尚缺通过的独立复核回执。'
    : ''
  return {
    label: '待核对',
    detail: prefix + '本单已获启动许可，' + owner + '，不要重发，也不会切机重跑；不会自动触发恢复，不承诺零计费。'
      + switched + pending
  }
}

function describeUnmatched(job, device) {
  const holder = deviceRole(job.device)
  const switched = pageMismatch(job.device, device)
  if (job.status === 'running') {
    if (holder === '未知设备') {
      return {label: '执行中', detail: '未知设备执行中，请核对设备归属；阶段详情等待原设备同步。'}
    }
    const noPreempt = job.device === 'air' ? '主执行端（pro）恢复不会抢占。' : ''
    if (switched) {
      return {label: '执行中', detail: holder + '执行中，请切换至对应设备页核对原工单。' + noPreempt}
    }
    return {
      label: '执行中',
      detail: (holder ? holder + '执行中，' : '') + '阶段详情等待原设备同步。' + noPreempt
    }
  }
  if (holder === '未知设备') {
    return {label: '等待同步', detail: '未知设备已回传结果，请先核对设备归属，尚未核对原工单。'}
  }
  if (switched) {
    return {label: '等待同步', detail: holder + '已回传结果，请切换至对应设备页核对原工单。'}
  }
  return {label: '等待同步', detail: '云端已收到结果，尚未核对原工单。'}
}
