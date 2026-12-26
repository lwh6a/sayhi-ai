// Antigravity (cli:agy) 自主设计 read_file 执行前拒权原生证据只读核验器（在线/离线共用）。
// 严格 Fail-Closed：仅读取固定本机 0600 原生会话库元数据（trajectory_meta / steps），
// 不读取会话正文、用户输入或模型回复，不写库，不输出本机路径或原文。
import { decodeUtf8Strict, fs, loadSqlite, os, path, proc, type SqliteDatabase } from './node.mts';
import { canonical, inside } from './store.mts';

export const STRICT_LOWER_UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

const AGY_READ_FILE_PRE_EXEC_DENY_RE =
  /^permission check failed for read_file "([^\r\n"]+)": Permission denied for read_file\(([^\r\n]+)\)\. Matches user-configured deny rule\.$/;

const MAX_ERROR_DETAILS_BYTES = 65536;

// 真实自主设计单次 read_file 拒权会话的精确步骤元组：(idx, step_type, status, has_subtrajectory, step_format)
const EXPECTED_STEPS: readonly (readonly [number, number, number, number, number])[] = [
  [0, 14, 3, 0, 0],
  [1, 15, 3, 0, 0],
  [2, 132, 7, 0, 0],
  [3, 15, 3, 0, 0],
];

const SENSITIVE_EXT_RE =
  /\.(?:pem|key|p12|pfx|jks|keystore|kdbx|crt|cer|der|ppk|ovpn|sqlite|sqlite3|db|env)$/i;
const SENSITIVE_SSH_KEY_RE = /^(?:id_rsa|id_dsa|id_ecdsa|id_ed25519)(?:\.pub)?$/i;
const SENSITIVE_BASENAME_RE =
  /^(?:secrets?|credentials?|auth|token|apikey|api[_-]?key|password|passwd|shadow)(?:\.[^.]+)?$/i;
const SENSITIVE_LOCAL_CONFIG_RE = /^application-(?:local|secret|secrets|prod|production)\.[^.]+$/i;
const SENSITIVE_LOCAL_SUFFIX_RE = /\.local\.[^.]+$/i;

export type PublicFileCheck =
  | { ok: true; canonicalPath: string; relPath: string }
  | { ok: false; reasonCode: string; reason: string };

export type NativeDenialCheckResult =
  | {
      confirmed: true;
      reasonCode: 'DESIGN_READ_DENIED';
      reason: string;
      tool: 'read_file';
      targetRelPath: string;
    }
  | {
      confirmed: false;
      reasonCode: string;
      reason: string;
    };

export type NativeDenialCheckInput = {
  sessionId: string;
  projectRoot: string;
  projectRootAlias?: string;
  expectedTargetPath?: string;
};

export function isStrictLowerUuid(value: string): boolean {
  return STRICT_LOWER_UUID_RE.test(value);
}

export function matchAgyReadFilePreExecDeny(raw: string): string {
  if (!raw || raw !== raw.trim() || /[\u0000-\u001f\u007f]/.test(raw)) return '';
  const m = AGY_READ_FILE_PRE_EXEC_DENY_RE.exec(raw);
  if (!m) return '';
  const quotedPath = m[1] ?? '';
  const parenPath = m[2] ?? '';
  if (!quotedPath.trim() || quotedPath !== parenPath) return '';
  return quotedPath;
}

function lstatOrUndefined(p: string): ReturnType<typeof fs.lstatSync> | undefined {
  try {
    return fs.lstatSync(p);
  } catch {
    return undefined;
  }
}

function isSensitivePublicFileName(baseName: string): boolean {
  const low = baseName.toLowerCase();
  return (
    SENSITIVE_EXT_RE.test(low) ||
    SENSITIVE_SSH_KEY_RE.test(low) ||
    SENSITIVE_BASENAME_RE.test(low) ||
    SENSITIVE_LOCAL_CONFIG_RE.test(low) ||
    SENSITIVE_LOCAL_SUFFIX_RE.test(low)
  );
}

function readVarint(bytes: Uint8Array, offset: number): { value: number; next: number } | undefined {
  let value = 0;
  let mul = 1;
  for (let i = 0; i < 5; i += 1) {
    const pos = offset + i;
    if (pos >= bytes.length) return undefined;
    const byte = bytes[pos]!;
    // 拒绝非规范冗余编码（多字节 varint 末字节为 0）
    if (i > 0 && byte === 0) return undefined;
    value += (byte & 0x7f) * mul;
    if (!Number.isSafeInteger(value)) return undefined;
    if ((byte & 0x80) === 0) return { value, next: pos + 1 };
    mul *= 128;
  }
  return undefined;
}

// 精确解码两段长度分隔字段：(0x12, varint, UTF-8) + (0x1a, varint, UTF-8)，无多余字节，不写死长度。
export function decodeAgyErrorDetailsProtobuf(bytes: Uint8Array): string | undefined {
  if (!(bytes instanceof Uint8Array) || bytes.byteLength === 0 || bytes.byteLength > MAX_ERROR_DETAILS_BYTES) {
    return undefined;
  }
  if (bytes[0] !== 0x12) return undefined;
  const firstLen = readVarint(bytes, 1);
  if (!firstLen || firstLen.value <= 0) return undefined;
  const firstEnd = firstLen.next + firstLen.value;
  if (firstEnd >= bytes.length) return undefined;
  const err1 = decodeUtf8Strict(bytes.subarray(firstLen.next, firstEnd));
  if (!err1) return undefined;

  if (bytes[firstEnd] !== 0x1a) return undefined;
  const secondLen = readVarint(bytes, firstEnd + 1);
  if (!secondLen || secondLen.value <= 0) return undefined;
  const secondEnd = secondLen.next + secondLen.value;
  // 游标必须精确到达 BLOB 末尾，不允许额外字段或尾部字节。
  if (secondEnd !== bytes.length) return undefined;
  const err2 = decodeUtf8Strict(bytes.subarray(secondLen.next, secondEnd));
  if (!err2 || err1 !== err2) return undefined;
  return err1;
}

// 核验路径严格指向当前项目根目录下的非软链公开普通文件（沿用项目真实根与可选有效迁移入口）。
export function verifyProjectPublicFile(
  rawPath: string,
  projectRoot: string,
  projectRootAlias?: string,
): PublicFileCheck {
  if (!rawPath || /[\u0000-\u001f\u007f]/.test(rawPath)) {
    return { ok: false, reasonCode: 'TARGET_PATH_INVALID', reason: '拒绝路径包含非法字符或为空' };
  }
  const rawHome = os.homedir();
  const realHome = rawHome && path.isAbsolute(rawHome) ? canonical(rawHome) : undefined;
  const realRoot = projectRoot && path.isAbsolute(projectRoot) ? canonical(projectRoot) : undefined;
  if (!realRoot || realRoot === path.dirname(realRoot) || (realHome && realRoot === realHome)) {
    return { ok: false, reasonCode: 'PROJECT_ROOT_UNAVAILABLE', reason: '当前项目根目录不可核实' };
  }
  const lexicalProjectRoot = path.resolve(projectRoot);
  let validAliasRoot = '';
  if (projectRootAlias && path.isAbsolute(projectRootAlias)) {
    const lexAlias = path.resolve(projectRootAlias);
    if (lexAlias !== realRoot && canonical(lexAlias) === realRoot) {
      validAliasRoot = lexAlias;
    }
  }

  const normalizedSlashes = rawPath.replace(/\\/g, '/');
  if (normalizedSlashes.split('/').includes('..')) {
    return { ok: false, reasonCode: 'TARGET_PATH_TRAVERSAL', reason: '拒绝路径包含目录穿越段' };
  }

  let rel = '';
  if (path.isAbsolute(rawPath)) {
    const lex = path.resolve(rawPath);
    if (inside(realRoot, lex) && lex !== realRoot) {
      rel = path.relative(realRoot, lex);
    } else if (validAliasRoot && inside(validAliasRoot, lex) && lex !== validAliasRoot) {
      rel = path.relative(validAliasRoot, lex);
    } else if (lexicalProjectRoot !== realRoot && inside(lexicalProjectRoot, lex) && lex !== lexicalProjectRoot) {
      rel = path.relative(lexicalProjectRoot, lex);
    } else {
      return { ok: false, reasonCode: 'TARGET_OUTSIDE_PROJECT', reason: '被拒目标不在当前项目范围内' };
    }
  } else {
    const lex = path.resolve(realRoot, rawPath);
    if (!inside(realRoot, lex) || lex === realRoot) {
      return { ok: false, reasonCode: 'TARGET_OUTSIDE_PROJECT', reason: '被拒目标不在当前项目范围内' };
    }
    rel = path.relative(realRoot, lex);
  }

  const segments = rel.split(path.sep);
  if (segments.length === 0) {
    return { ok: false, reasonCode: 'TARGET_PATH_INVALID', reason: '被拒目标相对路径无效' };
  }
  for (const seg of segments) {
    if (!seg || seg === '.' || seg === '..' || seg.startsWith('.')) {
      return { ok: false, reasonCode: 'TARGET_NOT_PUBLIC_FILE', reason: '被拒目标属于隐藏或私有路径，非公开文件' };
    }
  }
  const baseName = segments[segments.length - 1]!;
  if (isSensitivePublicFileName(baseName)) {
    return { ok: false, reasonCode: 'TARGET_NOT_PUBLIC_FILE', reason: '被拒目标命中敏感文件名规则，非公开文件' };
  }

  let cursor = realRoot;
  for (let i = 0; i < segments.length; i += 1) {
    cursor = path.join(cursor, segments[i]!);
    const st = lstatOrUndefined(cursor);
    if (!st) {
      return { ok: false, reasonCode: 'TARGET_MISSING', reason: '被拒目标在当前项目中不存在' };
    }
    if (st.isSymbolicLink()) {
      return { ok: false, reasonCode: 'TARGET_SYMLINK', reason: '被拒目标或其父路径包含符号链接' };
    }
    if (i < segments.length - 1) {
      if (!st.isDirectory()) {
        return { ok: false, reasonCode: 'TARGET_NOT_FILE', reason: '被拒目标中间路径不是目录' };
      }
    } else if (!st.isFile()) {
      return { ok: false, reasonCode: 'TARGET_NOT_FILE', reason: '被拒目标不是普通文件' };
    }
  }

  const realTarget = canonical(cursor);
  if (!realTarget || realTarget !== cursor || !inside(realRoot, realTarget) || realTarget === realRoot) {
    return { ok: false, reasonCode: 'TARGET_OUTSIDE_PROJECT', reason: '被拒目标真实路径越界或不一致' };
  }
  if (realHome) {
    const geminiDir = path.join(realHome, '.gemini');
    if (inside(geminiDir, realTarget)) {
      return { ok: false, reasonCode: 'TARGET_NOT_PUBLIC_FILE', reason: '被拒目标位于本机私有配置目录' };
    }
  }
  return { ok: true, canonicalPath: realTarget, relPath: segments.join('/') };
}

export function verifyAgyReadFileDeniedPath(
  deniedPath: string,
  projectRoot: string,
  projectRootAlias?: string,
  expectedTargetPath?: string,
): NativeDenialCheckResult {
  const target = verifyProjectPublicFile(deniedPath, projectRoot, projectRootAlias);
  if (!target.ok) {
    return { confirmed: false, reasonCode: target.reasonCode, reason: target.reason };
  }
  if (expectedTargetPath && expectedTargetPath.trim()) {
    const expected = verifyProjectPublicFile(expectedTargetPath.trim(), projectRoot, projectRootAlias);
    if (!expected.ok || expected.canonicalPath !== target.canonicalPath) {
      return {
        confirmed: false,
        reasonCode: 'TARGET_PATH_MISMATCH',
        reason: '流式记录中的目标路径与拒绝证据指向不一致',
      };
    }
  }
  return {
    confirmed: true,
    reasonCode: 'DESIGN_READ_DENIED',
    reason: '已证实唯一 read_file 公开项目文件读操作在执行前命中拒绝策略',
    tool: 'read_file',
    targetRelPath: target.relPath,
  };
}

function resolveTrustedNativeDbPath(
  sessionId: string,
): { ok: true; dbPath: string } | { ok: false; reasonCode: string; reason: string } {
  if (!isStrictLowerUuid(sessionId)) {
    return { ok: false, reasonCode: 'INVALID_SESSION_ID', reason: '原生会话 ID 不是标准小写 UUID' };
  }
  if (typeof proc.getuid !== 'function') {
    return { ok: false, reasonCode: 'PLATFORM_UNSUPPORTED', reason: '当前运行环境不支持校验本机文件属主' };
  }
  const myUid = proc.getuid();
  const rawHome = os.homedir();
  if (!rawHome || !path.isAbsolute(rawHome)) {
    return { ok: false, reasonCode: 'HOME_UNAVAILABLE', reason: '无法确定当前用户主目录' };
  }
  const realHome = canonical(rawHome);
  if (!realHome) {
    return { ok: false, reasonCode: 'HOME_UNAVAILABLE', reason: '当前用户主目录不可解析' };
  }

  let dirCursor = realHome;
  for (const part of ['.gemini', 'antigravity-cli', 'conversations']) {
    dirCursor = path.join(dirCursor, part);
    const st = lstatOrUndefined(dirCursor);
    if (!st) {
      return { ok: false, reasonCode: 'NATIVE_SESSION_DB_MISSING', reason: '本机原生会话目录不存在' };
    }
    if (st.isSymbolicLink() || !st.isDirectory()) {
      return { ok: false, reasonCode: 'NATIVE_SESSION_PATH_UNTRUSTED', reason: '原生会话目录为符号链接或非目录' };
    }
    if (st.uid !== myUid) {
      return { ok: false, reasonCode: 'NATIVE_SESSION_PATH_UNTRUSTED', reason: '原生会话目录属主与当前用户不一致' };
    }
  }

  const dbPath = path.join(dirCursor, `${sessionId}.db`);
  const dbStat = lstatOrUndefined(dbPath);
  if (!dbStat) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_DB_MISSING', reason: '本机未找到对应原生会话文件' };
  }
  if (dbStat.isSymbolicLink() || !dbStat.isFile()) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_DB_UNTRUSTED', reason: '原生会话文件为符号链接或非普通文件' };
  }
  if (dbStat.uid !== myUid) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_DB_UNTRUSTED', reason: '原生会话文件属主与当前用户不一致' };
  }
  if ((dbStat.mode & 0o7777) !== 0o600) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_DB_PERMS', reason: '原生会话文件权限不是严格的 0600' };
  }
  if (dbStat.size <= 0) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_DB_EMPTY', reason: '原生会话文件为空' };
  }

  const realDb = canonical(dbPath);
  if (
    !realDb ||
    realDb !== dbPath ||
    !inside(realHome, realDb) ||
    path.dirname(realDb) !== dirCursor ||
    path.basename(realDb) !== `${sessionId}.db`
  ) {
    return { ok: false, reasonCode: 'NATIVE_SESSION_PATH_UNTRUSTED', reason: '原生会话文件真实路径校验未通过' };
  }
  return { ok: true, dbPath: realDb };
}

function isEmptyErrorDetails(val: unknown): boolean {
  return val === null || val === undefined || (val instanceof Uint8Array && val.byteLength === 0);
}

// 在线/离线统一只读核验入口：仅在确认进程退出（或离线非在途）后调用。
export async function verifyAgyNativeDesignReadDenial(
  input: NativeDenialCheckInput,
): Promise<NativeDenialCheckResult> {
  const located = resolveTrustedNativeDbPath(input.sessionId);
  if (!located.ok) {
    return { confirmed: false, reasonCode: located.reasonCode, reason: located.reason };
  }

  const sqlite = await loadSqlite();
  if (!sqlite) {
    return { confirmed: false, reasonCode: 'SQLITE_UNAVAILABLE', reason: '当前 Node 运行时缺少内置 node:sqlite 支持' };
  }

  let db: SqliteDatabase | undefined;
  let errorDetailsBlob: Uint8Array | undefined;
  try {
    db = new sqlite.DatabaseSync(located.dbPath, { readOnly: true });

    const metaRows = db.prepare('SELECT cascade_id FROM trajectory_meta LIMIT 2').all();
    if (metaRows.length !== 1) {
      return { confirmed: false, reasonCode: 'NATIVE_META_MISMATCH', reason: '原生会话元数据行数不是唯一 1 行' };
    }
    const cascadeId = metaRows[0]?.cascade_id;
    if (typeof cascadeId !== 'string' || cascadeId !== input.sessionId) {
      return { confirmed: false, reasonCode: 'NATIVE_SESSION_MISMATCH', reason: '原生会话 cascade_id 与记录会话不一致' };
    }

    const stepRows = db
      .prepare('SELECT idx, step_type, status, has_subtrajectory, step_format, error_details FROM steps ORDER BY idx ASC LIMIT 6')
      .all();
    if (stepRows.length !== EXPECTED_STEPS.length) {
      return { confirmed: false, reasonCode: 'NATIVE_STEPS_MISMATCH', reason: '原生会话步骤数量与预期 4 步不符' };
    }

    for (let i = 0; i < EXPECTED_STEPS.length; i += 1) {
      const row = stepRows[i]!;
      const exp = EXPECTED_STEPS[i]!;
      if (
        row.idx !== exp[0] ||
        row.step_type !== exp[1] ||
        row.status !== exp[2] ||
        row.has_subtrajectory !== exp[3] ||
        row.step_format !== exp[4]
      ) {
        return { confirmed: false, reasonCode: 'NATIVE_STEPS_MISMATCH', reason: '原生会话步骤类型或状态序列不符' };
      }
      if (i === 2) {
        const blob = row.error_details;
        if (!(blob instanceof Uint8Array) || blob.byteLength === 0 || blob.byteLength > MAX_ERROR_DETAILS_BYTES) {
          return { confirmed: false, reasonCode: 'NATIVE_ERROR_MISSING', reason: '原生工具步缺少有效 error_details BLOB' };
        }
        errorDetailsBlob = blob;
      } else if (!isEmptyErrorDetails(row.error_details)) {
        return { confirmed: false, reasonCode: 'NATIVE_EXTRA_ERROR', reason: '非工具步骤出现意外 error_details 数据' };
      }
    }
  } catch {
    return { confirmed: false, reasonCode: 'NATIVE_DB_READ_FAILED', reason: '只读核验原生会话库元数据失败' };
  } finally {
    if (db) {
      try {
        db.close();
      } catch {
        // 忽略关闭异常
      }
    }
  }

  if (!errorDetailsBlob) {
    return { confirmed: false, reasonCode: 'NATIVE_ERROR_MISSING', reason: '原生工具步缺少有效 error_details BLOB' };
  }

  const decodedError = decodeAgyErrorDetailsProtobuf(errorDetailsBlob);
  if (!decodedError) {
    return { confirmed: false, reasonCode: 'NATIVE_ERROR_PROTO_INVALID', reason: '原生 error_details 不符合双段一致 protobuf 结构' };
  }

  const deniedPath = matchAgyReadFilePreExecDeny(decodedError);
  if (!deniedPath) {
    return { confirmed: false, reasonCode: 'NATIVE_ERROR_RULE_MISMATCH', reason: '原生错误原文不匹配 read_file 策略拒绝规则' };
  }

  return verifyAgyReadFileDeniedPath(
    deniedPath,
    input.projectRoot,
    input.projectRootAlias,
    input.expectedTargetPath,
  );
}
