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
