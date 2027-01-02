// SH-38. 这里只判断需要核对哪些组件，不能用文件名证明某个版本已经上线。
import {execFileSync} from 'node:child_process'
import {fileURLToPath} from 'node:url'

const cloudModules = new Set(['hub', 'devices', 'leases', 'receipts', 'panel', 'lifecycle'])
const workerModules = new Set(['worker', 'transport', 'executor'])
const javaModules = new Set([
  'sayhi-agent-api', 'sayhi-agent-spring-boot-starter', 'sayhi-agent-tools',
  'sayhi-agent-worker', 'sayhi-agent-bot', 'sayhi-agent-web',
  'sayhi-agent-hub', 'sayhi-agent-platform'
])

function component(path) {
  // 先检查原路径。规范化可能掩盖越界段，也可能把未知改动误判成文档。
  if (!path.trim() || /^[A-Za-z]:|[\\\x00-\x1f\x7f\uFEFF]/.test(path)
      || path.split('/').some(part => !part || part === '.' || part === '..')) return 'manual'

  if (path === 'deploy/fleet/schema.sql') return 'schema'
  const module = /^deploy\/fleet\/([^/]+)\.mjs$/.exec(path)?.[1]
  if (cloudModules.has(module)) return 'cloud'
  if (workerModules.has(module)) return 'worker'
  if (module === 'release-plan' || module === 'dispatch') return null

  if (path === 'pom.xml') return 'runtime'
  const [project, ...parts] = path.split('/')
  const relative = parts.join('/')
  // 先按 Maven 源集判断。主代码的包名和运行资源的文件名均不能当作测试目录。
  if (javaModules.has(project)) {
    if (relative === 'pom.xml' || relative.startsWith('src/main/resources/')) return 'runtime'
    if (relative.startsWith('src/main/java/') && relative.endsWith('.java')) return 'runtime'
  }
  if (path.startsWith('docs/') || /\.md$/i.test(path) || /(^|\/)(src\/test|tests?|__tests__)\//.test(path)
      || /\.(test|spec)\.[cm]?[jt]sx?$/.test(path)) return null
  if (project === 'sayhi-agent-cli' && relative) return 'worker'
  return 'manual'
}

export function planRelease(paths) {
  if (!Array.isArray(paths)) throw new TypeError('Expected an array of repository paths')
  const result = {cloud: false, worker: false, runtime: false, schema: false, manual: []}
  for (const path of new Set(paths)) {
    if (typeof path !== 'string') throw new TypeError('Expected a string path')
    const key = component(path)
    if (key === 'manual') result.manual.push(path)
    else if (key) result[key] = true
  }
  return result
}

if (import.meta.main) {
  const args = process.argv.slice(2)
  if (args.length !== 2 || !args.every(hash => /^[\da-f]{40}$/i.test(hash))) {
    console.error('请提供两个完整的 40 位 Git 提交号，依次为旧版本和新版本。')
    process.exitCode = 1
  } else {
    const [from, to] = args
    try {
      const data = execFileSync('git', ['diff', '--no-renames', '--name-only', '-z', from, to, '--'], {
        cwd: fileURLToPath(new URL('../../', import.meta.url)), stdio: ['ignore', 'pipe', 'pipe']
      })
      const paths = new TextDecoder('utf-8', {fatal: true, ignoreBOM: true}).decode(data).split('\0')
      if (paths.at(-1) === '') paths.pop()
      console.log(JSON.stringify({from, to, ...planRelease(paths), paths}))
    } catch {
      console.error('无法读取版本差异，请核对本地仓库、两个提交和文件名编码。')
      process.exitCode = 1
    }
  }
}
