// 身份由宿主验证并注入，心跳只允许描述能力、基线和忙闲状态。
const labels = {pro: 'Pro', air: '备用执行端'}
const roles = {pro: 'primary', air: 'standby'}
const legacyLabels = {pro: ['macbook pro'], air: ['macbook air', 'air']}
const fields = ['action', 'base', 'capabilities', 'busy']

export async function heartbeat(db, device, body) {
  if (typeof device !== 'string' || !Object.hasOwn(labels, device)) return {ok: false, error: 'invalid_device'}
  if (body?.action !== 'heartbeat' || Object.keys(body).some(k => !fields.includes(k))) {
    return {ok: false, error: 'invalid_heartbeat'}
  }
  const {base, capabilities, busy} = body
  if (typeof base !== 'string' || !/^[a-f0-9]{40}$/.test(base) || typeof busy !== 'boolean') {
    return {ok: false, error: 'invalid_state'}
  }
  if (!Array.isArray(capabilities) || capabilities.length > 2
      || capabilities.some(c => c !== 'develop' && c !== 'probe')) {
    return {ok: false, error: 'invalid_capabilities'}
  }
  const row = await db.prepare(`INSERT INTO fleet_devices(device, label, capabilities, base, busy, seen)
    VALUES (?, ?, ?, ?, ?, unixepoch())
    ON CONFLICT(device) DO UPDATE SET label = excluded.label, capabilities = excluded.capabilities,
      base = excluded.base, busy = excluded.busy, seen = excluded.seen
    RETURNING seen`).bind(device, labels[device], JSON.stringify([...new Set(capabilities)]), base, Number(busy)).first()
  return {ok: true, now: row.seen}
}

// SH-48. 角色与默认称呼由服务端按槽位推导，不信任外部上报角色，兼顾历史上报标签。
export function deviceRole(device) {
  return typeof device === 'string' && Object.hasOwn(roles, device) ? roles[device] : ''
}

export function deviceLabel(device, label) {
  const fallback = typeof device === 'string' && Object.hasOwn(labels, device) ? labels[device] : ''
  const text = typeof label === 'string' ? label.trim() : ''
  if (!text) return fallback
  const normalized = text.toLowerCase().replace(/\s+/g, ' ')
  if (Object.hasOwn(legacyLabels, device) && legacyLabels[device].includes(normalized)) return fallback
  return text
}
