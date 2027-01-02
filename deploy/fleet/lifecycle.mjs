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
  if (!job) return {label: '待核对', detail: '缺少云端记录。', href: ''}
  const row = await matchJob(job, catalog, device)
  const show = (label, detail) => ({label, detail, href: row ? '#' + row.id : ''})

  // 先保留云端异常。目录可能仍在展示暂停前的某个阶段。
  if (job.status === 'reconcile') {
    const pending = row?.state === 'patch-unready' && row.patch && row.verdict !== 'PASS'
    return show('待核对', pending ? '已有补丁，尚缺通过的独立复核回执。' : '等待原设备补传结果。')
  }
  if (job.notStarted === true || job.result === 'not_started') return show('未启动', '设备没有启动本次执行。')
  if (job.status === 'failed') return show('执行失败', '请核对失败阶段和已记录的用量。')
  if (job.status === 'queued') return show('排队中', '等待可用的执行设备。')
  if (job.status === 'leased') return show('已领单', '尚未确认执行启动。')
  if (!['running', 'done'].includes(job.status)) return show('待核对', '暂时无法确认云端状态。')
  if (!row) {
    return job.status === 'running'
      ? show('执行中', '阶段详情等待原设备同步。')
      : show('等待同步', '云端已收到结果，尚未核对原工单。')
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
