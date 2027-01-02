// SH-35. 只有本机受信配置可以选择 CLI、模型、目录和 Hub 地址。
import {createHash} from 'node:crypto'
import {execFile, spawn} from 'node:child_process'
import {access, readFile, realpath} from 'node:fs/promises'
import {isAbsolute, join} from 'node:path'
import {promisify} from 'node:util'

const exec = promisify(execFile)
const project = 'sayhi-ai-zero'
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const probePrompt = '只读断线接续核验。请用两句中文说明为何收到重复回执不能再计一次用量。禁止工具和文件访问。'

// 不把租约凭据写进工单或提示词。只有本次派单的清单才能作为恢复依据。
function bindingTag(job) {
  const digest = createHash('sha256').update([job.id, job.attempt, job.device, job.base].join('|')).digest('hex')
  return '云端调度标识 ' + digest.slice(0, 24) + '\n'
}

function manifestPath(config, id) {
  return join(config.externalDir, 'projects', project, 'runs', id, 'manifest.json')
}

async function localGet(config, path) {
  const url = 'http://127.0.0.1:' + config.hubPort + '/api/external/' + path
  const response = await fetch(url, {headers: {connection: 'close'}, redirect: 'error', signal: AbortSignal.timeout(8000)})
  if (!response.ok) throw Error('hub_unavailable')
  return response.json()
}

export function validateConfig(config) {
  if (!config || !['pro', 'air'].includes(config.device) || typeof config.origin !== 'string'
      || !/^https:\/\/(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(config.origin)
      || new URL(config.origin).origin !== config.origin
      || Object.hasOwn(config, 'client_id') || Object.hasOwn(config, 'client_secret')) {
    throw Error('invalid_identity')
  }
  const paths = [config.repo, config.cli, config.externalDir, config.stateDir, config.credentialsFile]
  if (!paths.every(p => typeof p === 'string' && isAbsolute(p))
      || (config.base !== undefined && (typeof config.base !== 'string' || !/^[a-f0-9]{40}$/.test(config.base)))
      || !Number.isInteger(config.hubPort) || config.hubPort < 1 || config.hubPort > 65535
      || !Array.isArray(config.capabilities) || config.capabilities.length > 2
      || !config.capabilities.every(c => ['develop', 'probe'].includes(c))) {
    throw Error('invalid_installation')
  }
  if (config.capabilities.includes('probe') && (typeof config.probeBin !== 'string' || !isAbsolute(config.probeBin)
      || typeof config.probeModel !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9./_-]*$/.test(config.probeModel))) {
    throw Error('invalid_probe')
  }
}

export async function inspectMachine(config) {
  validateConfig(config)
  if (config.capabilities.includes('probe')) await access(config.probeBin)
  const binding = JSON.parse(await readFile(join(config.externalDir, 'projects', project + '.json'), 'utf8'))
  if (binding.projectId !== project || binding.readOnly || binding.archived || binding.historical
      || await realpath(binding.root) !== await realpath(config.repo)) throw Error('unbound_project')
  await access(config.cli)
  const git = async (...args) => (await exec('/usr/bin/git', args, {cwd: config.repo, timeout: 5000})).stdout.trim()
  const base = await git('rev-parse', 'HEAD')
  if (!/^[0-9a-f]{40}$/.test(base) || (config.base && config.base !== base) || await git('status', '--porcelain')) {
    throw Error('unavailable_base')
  }
  const ready = await localGet(config, 'autonomy/readiness')
  if (!ready.hubEnabled || (config.capabilities.includes('develop') && !ready.dispatchable)) {
    throw Error('hub_unavailable')
  }
  return base
}

export function acceptsJob(config, base, job) {
  return typeof job?.id === 'string' && uuid.test(job.id) && typeof job.attempt === 'string' && uuid.test(job.attempt)
    && job.project === project && job.device === config.device && (!job.target || job.target === config.device)
    && job.base === base && config.capabilities.includes(job.kind) && ['all', 'web', 'core', 'docs'].includes(job.scope)
    && typeof job.title === 'string' && !!job.title.trim() && job.title.length <= 100 && !/^\s*-|[\x00-\x1f]/.test(job.title)
    && typeof job.brief === 'string' && !!job.brief.trim() && job.brief.length <= 6000 && !job.brief.includes('\0')
}

async function exists(path) {
  try {
    await access(path)
    return true
  } catch (error) {
    if (error.code === 'ENOENT') return false
    throw error
  }
}

// 短命令等待真实退出。只读模型进程独立运行，只等提示词写完，后续以清单为准。
function command(config, args, text, waitForExit) {
  const env = {...process.env, SAYHI_EXTERNAL_DIR: config.externalDir, SAYHI_PROJECT_ID: project,
    SAYHI_HUB_PORT: String(config.hubPort), SAYHI_HUB_BASE: 'http://127.0.0.1:' + config.hubPort}
  return new Promise(resolve => {
    let child
    try {
      child = spawn(process.execPath, [config.cli, ...args], {cwd: config.repo, env,
        detached: true, shell: false, stdio: ['pipe', 'ignore', 'ignore']})
    } catch {
      return resolve('not_started')
    }
    const timer = setTimeout(() => {
      child.stdin.destroy()
      if (waitForExit) child.kill('SIGKILL')
      finish('unknown')
    }, 12000)
    function finish(status) {
      clearTimeout(timer)
      child.unref()
      resolve(status)
    }
    child.once('error', () => finish(child.pid ? 'unknown' : 'not_started'))
    child.once('close', code => finish(code === 0 ? 'submitted' : 'rejected'))
    child.stdin.once('error', () => {
      if (!waitForExit) finish('unknown')
    })
    child.stdin.end(text, error => {
      if (!waitForExit) finish(error ? 'unknown' : 'submitted')
    })
  })
}

// 恢复路径不调用本函数。只有云端首次许可、且本机记录不存在时，才能发起一次。
export async function launch(config, job) {
  const request = join(config.externalDir, 'autonomy', 'requests', project, job.id + '.json')
  try {
    if (await inspectMachine(config) !== job.base || await exists(manifestPath(config, job.id))
        || await exists(request)) return 'not_started'
  } catch {
    return 'not_started'
  }
  const common = ['--project', project, '--run', job.id]
  const create = [...common, '--title', job.title, '--brief-file', '-']
  if (job.kind === 'develop') {
    const brief = '本单声明的改动范围为 ' + job.scope + '。不要跨范围改动，代码由本人审批。\n'
      + '只执行本工单。只读设计。开发仅在本单隔离工作区内，不读凭据，不调用外部命令、网络或子代理。'
      + '不新增或运行测试，不提交、推送、部署、审批。复核只核对实际补丁。用中文交接。\n' + job.brief
    // CLI 用给定 UUID 新建并投递，已有工单不接受覆盖简报。超时不能当作拒绝。
    const sent = await command(config, ['autonomy', 'submit', ...create], bindingTag(job) + brief, true)
    if (sent !== 'rejected') return sent
    // 退出码非零时仍要检查落盘的请求，避免把已投递但未能打印结果的调用当成未启动。
    return await exists(request) ? 'unknown' : 'not_started'
  }
  const created = await command(config, ['run', 'create', ...create], bindingTag(job) + probePrompt, true)
  if (created !== 'submitted') return 'not_started'
  const started = await command(config, ['run', 'start', ...common, '--stage', 'design', '--client', 'agy',
    '--model', config.probeModel, '--bin', config.probeBin, '--prompt-file', '-'], probePrompt, false)
  return started === 'rejected' ? 'unknown' : started
}

function toReceipt(entry) {
  // 同一复核尝试可能包含多次分片调用，分片须按真实原生会话区分。
  const callId = entry.recordKind === 'review_part' ? entry.sessionId || entry.eventId
    : entry.attemptId || entry.sessionId || entry.eventId
  if (typeof callId !== 'string' || !uuid.test(callId)) throw Error('unverified_call')
  const known = ['KNOWN', 'REPORTED_ZERO'].includes(entry.status)
  const number = v => known && Number.isSafeInteger(v) && v >= 0 ? v : -1
  return {callId, model: entry.model || 'unknown', total: number(entry.totalTokens),
    input: number(entry.nonCachedInputTokens), output: number(entry.outputTokens),
    cacheRead: number(entry.cacheReadTokens), cacheWrite: number(entry.cacheWriteTokens)}
}

export async function readProgress(config, intent) {
  const path = manifestPath(config, intent.id)
  const manifest = JSON.parse(await readFile(path, 'utf8'))
  if (manifest.projectId !== project || manifest.runId !== intent.id
      || !manifest.brief.startsWith(bindingTag(intent))) throw Error('unbound_manifest')
  const detail = await localGet(config, 'projects/' + project + '/runs/' + intent.id)
  if (detail.run.projectId !== project || detail.run.runId !== intent.id) throw Error('unbound_ledger')
  const calls = new Map()
  for (const entry of detail.usage.ledger.entries) {
    // 运行中的 stage_missing 是占位项，不能提前占用真实回执编号。
    if (entry.category !== 'execution' || entry.runId !== intent.id || entry.projectId !== project) continue
    if (!['terminal', 'review', 'review_part'].includes(entry.recordKind)) continue
    if (manifest.activeAttemptId && entry.attemptId === manifest.activeAttemptId) continue
    const receipt = toReceipt(entry)
    const previous = calls.get(receipt.callId)
    if (previous && JSON.stringify(previous) !== JSON.stringify(receipt)) throw Error('conflicting_call')
    calls.set(receipt.callId, receipt)
  }
  const progress = {receipts: [...calls.values()]}
  if (manifest.activeAttemptId) return progress

  if (intent.kind === 'probe') {
    const step = manifest.stages?.design
    if (step?.status === 'failed' || (step?.status === 'done' && Number.isInteger(step.exitCode) && step.exitCode !== 0)) {
      return {...progress, status: 'failed', result: 'failed'}
    }
    if (step?.status === 'done' && step.exitCode === 0 && calls.has(step.attemptId)) {
      return {...progress, status: 'done', result: 'completed'}
    }
  } else {
    const status = detail.autonomy?.status
    if (['running', 'queued', 'launching'].includes(status)) return progress
    if (['failed', 'cancelled', 'aborted'].includes(status)) {
      return {...progress, status: 'failed', result: 'failed'}
    }
    const patch = manifest.artifacts?.findLast(a => a.kind === 'patch')
    const gate = detail.gate
    const reviewed = gate?.ready && !gate.blocked && patch && gate.patchSha256 === patch.sha256 && gate.reviewSha256
    const decided = reviewed && detail.decisions?.some(d => d.valid && d.patchSha256 === patch.sha256
      && d.reviewSha256 === gate.reviewSha256)
    if (decided) return {...progress, patch: patch.sha256, status: 'done', result: 'completed'}
    if (reviewed && status === 'awaiting_user') {
      return {...progress, patch: patch.sha256, status: 'done', result: 'awaiting_user'}
    }
    if (status === 'paused') return {...progress, status: 'reconcile', result: 'interrupted'}
    if (manifest.state === 'failed') return {...progress, status: 'failed', result: 'failed'}
  }
  if (Date.now() - intent.created > 90000) return {...progress, status: 'reconcile', result: 'unknown'}
  return progress
}
