// SH-35. 一个私有状态目录对应一台机器。云端永远不能提供启动命令。
import {
  closeSync, constants, fstatSync, fsyncSync, lstatSync, mkdirSync, openSync,
  readFileSync, realpathSync, renameSync, writeFileSync
} from 'node:fs'
import {join, isAbsolute} from 'node:path'
import {DatabaseSync} from 'node:sqlite'
import {setTimeout as delay} from 'node:timers/promises'
import {pathToFileURL} from 'node:url'
import {createTransport} from './transport.mjs'
import {acceptsJob, inspectMachine, launch, readProgress, validateConfig} from './executor.mjs'

const interval = 15000
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const activeFile = config => join(config.stateDir, 'active.json')
const privateMode = {mode: 0o600, flush: true}

let processLock

function readConfig(path) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  try {
    const stat = fstatSync(fd)
    if (!stat.isFile() || stat.uid !== process.getuid() || (stat.mode & 0o077) || stat.size > 16384) {
      throw Error('unsafe_config')
    }
    return JSON.parse(readFileSync(fd, 'utf8'))
  } finally {
    closeSync(fd)
  }
}

function prepare(config) {
  validateConfig(config)
  const dir = config.stateDir
  mkdirSync(dir, {recursive: true, mode: 0o700})
  const stat = lstatSync(dir)
  if (!stat.isDirectory() || stat.uid !== process.getuid() || (stat.mode & 0o777) !== 0o700) {
    throw Error('unsafe_directory')
  }
}

function current(config) {
  try {
    const intent = JSON.parse(readFileSync(activeFile(config), 'utf8'))
    if (intent.device !== config.device || intent.origin !== config.origin
        || intent.externalDir !== config.externalDir || !uuid.test(intent.id) || !uuid.test(intent.attempt)
        || !['requesting', 'executing'].includes(intent.phase) || !['probe', 'develop'].includes(intent.kind)
        || !/^[a-f0-9]{40}$/.test(intent.base) || !Array.isArray(intent.sent)) throw Error('state_mismatch')
    return intent
  } catch (e) {
    if (e.code === 'ENOENT') return null
    throw e
  }
}

// 写入临时文件，刷盘，再同目录原子改名。进程被中断也只能看到完整版本。
function persist(config, intent, archive = false) {
  const dest = activeFile(config)
  const temp = dest + '.tmp'
  writeFileSync(temp, JSON.stringify(intent), privateMode)
  renameSync(temp, dest)
  if (archive) renameSync(dest, join(config.stateDir, intent.id + '.json'))
  const fd = openSync(config.stateDir, 'r')
  try { fsyncSync(fd) } finally { closeSync(fd) }
}

async function settle(config, post, intent) {
  const reply = await post({action: 'finish', id: intent.id, attempt: intent.attempt,
    runId: intent.id, status: intent.outcome.status, result: intent.outcome.result})
  // 申请许可期间从未启动 CLI。旧租约可能已被回收，明确拒绝即可结束本地等待。
  // 传输异常会抛出，仍保留原状态。已获许可的调用必须拿到明确结单确认。
  const retired = intent.phase === 'requesting' && reply.ok === false
  if (reply.ok !== true && !retired) throw Error('finish_unconfirmed')
  if (intent.outcome.status === 'reconcile') {
    intent.reconciling = true
    delete intent.outcome
    persist(config, intent)
    return
  }
  if (retired) intent.retired = Date.now()
  else intent.acknowledged = Date.now()
  persist(config, intent, true)
  console.log(new Date().toISOString(), intent.id, intent.outcome.result, 'receipts', intent.sent.length)
}

// 恢复路径只读本机证据、续租、补回执。即使拿不到结果也绝不能调用 launch。
async function recover(config, post, intent) {
  if (intent.phase === 'requesting') {
    // 程序只有持久化 executing 后才允许调 CLI，许可响应丢失可确定本机没启动。
    intent.outcome = {status: 'failed', result: 'not_started'}
  }
  if (intent.outcome) return settle(config, post, intent)

  const ref = {id: intent.id, attempt: intent.attempt}
  if (!intent.reconciling) {
    // 即使租约已失效，原机仍可回查和补传。续租被拒绝不能作为已结单的依据。
    await post({action: 'renew', ...ref})
  }
  let progress
  try {
    progress = await readProgress(config, intent)
    if (intent.unreadableSince) {
      delete intent.unreadableSince
      persist(config, intent)
    }
  } catch {
    // 以首次连续读取失败计时，不能用启动时间判断一次短暂超时。
    if (intent.reconciling) return
    if (!intent.unreadableSince) {
      intent.unreadableSince = Date.now()
      persist(config, intent)
      return
    }
    if (Date.now() - intent.unreadableSince < 90000) return
    progress = {receipts: [], status: 'reconcile', result: 'unknown'}
  }
  const pending = progress.receipts.filter(r => !intent.sent.includes(r.callId))
  for (const receipt of pending.slice(0, 4)) {
    const reply = await post({action: 'report', ...ref, receipt})
    if (!reply.ok) throw Error('receipt_unconfirmed')
    intent.sent.push(receipt.callId)
    persist(config, intent)
  }
  if (pending.length > 4 || !progress.status || (intent.reconciling && progress.status === 'reconcile')) return
  intent.outcome = {status: progress.status, result: progress.result}
  if (progress.patch) intent.patch = progress.patch
  persist(config, intent)
  await settle(config, post, intent)
}

export async function runOnce(config, post) {
  prepare(config)
  const prior = current(config)
  const base = prior?.base ?? await inspectMachine(config)
  const heartbeat = await post({action: 'heartbeat', base, capabilities: config.capabilities, busy: !!prior})
  if (!heartbeat.ok) throw Error('heartbeat_failed')
  if (prior) return recover(config, post, prior)
  if (!config.capabilities.length) return

  const result = await post({action: 'claim', base})
  if (!result.ok) throw Error('claim_failed')
  const job = result.job
  if (!job) return
  if (!acceptsJob(config, base, job)) throw Error('invalid_job')
  const intent = {device: config.device, origin: config.origin, externalDir: config.externalDir,
    id: job.id, attempt: job.attempt, kind: job.kind, base, created: Date.now(), phase: 'requesting', sent: []}
  persist(config, intent)
  const permission = await post({action: 'start', id: job.id, attempt: job.attempt})
  if (permission.ok !== true || permission.granted !== true) {
    return recover(config, post, intent)
  }
  intent.phase = 'executing'
  persist(config, intent)
  const resultCode = await launch(config, job)
  if (resultCode === 'not_started') {
    intent.outcome = {status: 'failed', result: 'not_started'}
    persist(config, intent)
    return settle(config, post, intent)
  }
  console.log(new Date().toISOString(), job.id, resultCode, job.kind)
}

async function main() {
  process.umask(0o077)
  if (process.argv[2] !== '--config' || process.argv.length !== 4) throw Error('invalid_options')
  const path = process.argv[3]
  if (typeof path !== 'string' || !isAbsolute(path)) throw Error('invalid_path')
  const config = readConfig(path)
  prepare(config)
  const dir = config.stateDir
  // 互斥依赖系统文件锁，进程崩溃后由系统释放。PID 文件只供操作者识别。
  processLock = new DatabaseSync(join(dir, 'process.sqlite'))
  processLock.exec('BEGIN EXCLUSIVE')
  writeFileSync(join(dir, 'worker.lock'), String(process.pid), privateMode)
  const post = createTransport(config)
  console.log(new Date().toISOString(), config.device, 'online')
  let interrupted = false
  while (processLock.isOpen) {
    const started = Date.now()
    let operation = 'local'
    try {
      await runOnce(config, data => {
        operation = data.action
        return post(data)
      })
      if (interrupted) console.log(new Date().toISOString(), 'connected')
      interrupted = false
    } catch (error) {
      const code = error.cause?.code
      const reason = ['ECONNRESET','EPIPE','UND_ERR_SOCKET','ETIMEDOUT','ECONNREFUSED'].includes(code) ? code : 'unconfirmed'
      if (!interrupted) console.error(new Date().toISOString(), operation, reason, '下轮核对原执行记录')
      interrupted = true
    }
    await delay(Math.max(1000, interval - (Date.now() - started)))
  }
}

if (process.argv[1] && isAbsolute(process.argv[1]) && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  main().catch(() => {
    console.error('Worker 未能启动，请检查本机配置、私有目录和进程互斥状态。')
    process.exitCode = 1
  })
}
