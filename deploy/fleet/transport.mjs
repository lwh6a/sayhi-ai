// SH-33. 每台 Mac 持有自己的服务身份。这里不读取环境变量中的令牌。
import {closeSync, constants, fstatSync, openSync, readFileSync, realpathSync} from 'node:fs'
import {isAbsolute} from 'node:path'
import {pathToFileURL} from 'node:url'

const actions = ['heartbeat', 'claim', 'start', 'renew', 'report', 'finish']
const canonicalOrigin = /^https:\/\/(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/

function readPrivateJson(path) {
  let fd
  try {
    if (!isAbsolute(path)) throw Error()
    fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
    const stat = fstatSync(fd)
    if (!stat.isFile() || stat.uid !== process.getuid() || (stat.mode & 0o077) || stat.size > 16384) throw Error()
    const value = JSON.parse(readFileSync(fd, 'utf8'))
    if (!value || typeof value !== 'object' || Array.isArray(value)) throw Error()
    return value
  } catch {
    throw Error('需要使用本人持有的私有 JSON 常规文件，请核对绝对路径与权限 0600')
  } finally {
    if (fd !== undefined) closeSync(fd)
  }
}

export function readConfig(path) {
  const config = readPrivateJson(path)
  if (Object.hasOwn(config, 'client_id') || Object.hasOwn(config, 'client_secret')) {
    throw Error('设备配置和凭据必须分开保存')
  }
  return config
}

async function readReply(response) {
  if (!response.headers.get('content-type')?.startsWith('application/json')) throw Error()
  const decoder = new TextDecoder('utf-8', {fatal: true})
  let bytes = 0, text = ''
  for await (const chunk of response.body) {
    bytes += chunk.byteLength
    if (bytes > 256 * 1024) throw Error()
    text += decoder.decode(chunk, {stream: true})
  }
  const value = JSON.parse(text + decoder.decode())
  if (response.ok && value?.ok === true) return value
  if (value?.ok === false && typeof value.error === 'string' && /^[a-z][a-z0-9_]{0,63}$/.test(value.error)) {
    return {ok: false, error: value.error}
  }
  throw Error()
}

export function createTransport(config) {
  if (!config || Object.hasOwn(config, 'client_id') || Object.hasOwn(config, 'client_secret')) {
    throw Error('设备配置不得内联凭据')
  }
  const {origin, device, credentialsFile} = config
  if (typeof origin !== 'string' || !canonicalOrigin.test(origin) || new URL(origin).origin !== origin
      || !['pro', 'air'].includes(device)) throw Error('请核对本机固定的 HTTPS 域名和设备标识')
  const auth = readPrivateJson(credentialsFile)
  if (![auth.client_id, auth.client_secret].every(v => typeof v === 'string' && /^[\x21-\x7e]{1,512}$/.test(v))) {
    throw Error('本机 Access 服务身份不完整')
  }
  const endpoint = origin + '/fleet-sync/' + device
  const headers = {
    'content-type': 'application/json',
    'CF-Access-Client-Id': auth.client_id,
    'CF-Access-Client-Secret': auth.client_secret
  }
  return async function post(body) {
    if (!actions.includes(body?.action)) throw Error('未知设备动作')
    const payload = JSON.stringify(body)
    if (Buffer.byteLength(payload) > 65536) throw Error('设备请求过大')
    // 每个动作只发一次。特别是 start，网络超时不能当作拒绝并重新请求。
    try {
      const response = await fetch(endpoint, {method: 'POST', headers, body: payload,
        redirect: 'error', signal: AbortSignal.timeout(12000)})
      return await readReply(response)
    } catch (error) {
      const code = error.cause?.code
      const reason = ['ECONNRESET','EPIPE','UND_ERR_SOCKET','ETIMEDOUT','ECONNREFUSED'].includes(code) ? code : 'unconfirmed'
      throw Error('云端响应未确认，请核对设备授权和连通性', {cause: {code: reason}})
    }
  }
}

export function sendHeartbeat(config, base, busy = false) {
  return createTransport(config)({action: 'heartbeat', base, capabilities: config.capabilities, busy})
}

if (process.argv[1] && isAbsolute(process.argv[1]) && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  try {
    const [, , option, path, flag, base] = process.argv
    if (process.argv.length !== 6 || option !== '--config' || flag !== '--base' || !/^[a-f0-9]{40}$/.test(base)) throw Error()
    const config = readConfig(path)
    const response = await sendHeartbeat(config, base)
    if (!response.ok) throw Error()
    console.log(config.device, '心跳已确认', response.now)
  } catch {
    console.error('心跳未确认，请核对 --config、--base 与设备授权。')
    process.exitCode = 1
  }
}
