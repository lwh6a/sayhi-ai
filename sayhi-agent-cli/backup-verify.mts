// SH-11 备份校验：目录边界、单据身份、重复 ID、缺失损坏与引用摘要一致性。
// 只读；任何一项不通过都返回“不完整”，绝不当作成功。
import { decodeUtf8Strict, fs, path } from './node.mts';
import {
  ARTIFACT_FILE_RE,
  BACKUP_FORMAT,
  BACKUP_FORMAT_VERSION,
  ID_RE,
  MANIFEST_FILE,
  MAX_ENTRY_BYTES,
  MAX_MANIFEST_BYTES,
  archiveEntryId,
  archivePath,
  artifactEntryId,
  artifactEntryPath,
  autonomyEntryId,
  autonomyPath,
  canonicalJson,
  countEntries,
  decisionEntryId,
  decisionPath,
  deriveRelations,
  eventEntryId,
  eventPath,
  hasSymlinkSegment,
  isObj,
  isSafeRelativePath,
  manifestDigest,
  projectArtifactRef,
  readFileBytes,
  readJsonObject,
  resolveInside,
  revisionEntryId,
  revisionPath,
  sha256Hex,
  str,
  summarizeRuns,
  ticketId,
  ticketPath,
  type BackupEntry,
  type BackupManifest,
  type Bundle,
  type BundleRecord,
} from './backup-format.mts';

export type Finding = { code: string; detail: string };
export type VerifyResult = {
  ok: boolean;
  packageDir: string;
  findings: Finding[];
  manifest?: BackupManifest;
  bundle?: Bundle;
};

const MAX_PACKAGE_FILES = 200000;

function add(findings: Finding[], code: string, detail: string): void {
  findings.push({ code, detail });
}

// 条目身份与包内路径必须由 kind + 项目 + 工单 + 文件名唯一确定。
function shapeProblem(entry: BackupEntry): string | undefined {
  const { kind, id, projectId, runId } = entry;
  const p = entry.path;
  const base = p.split('/').pop() ?? '';
  const expect = (wantId: string, wantPath: string): string | undefined =>
    id === wantId && p === wantPath ? undefined : `身份或路径不符合约定（${id} / ${p}）`;
  switch (kind) {
    case 'ticket':
      return expect(ticketId(projectId, runId), ticketPath(projectId, runId));
    case 'event': {
      const name = base.endsWith('.json') ? base.slice(0, -5) : '';
      return expect(eventEntryId(projectId, runId, name), eventPath(projectId, runId, name));
    }
    case 'artifact':
      return expect(artifactEntryId(projectId, runId, base), artifactEntryPath(projectId, runId, base));
    case 'decision': {
      const name = base.endsWith('.json') ? base.slice(0, -5) : '';
      return expect(decisionEntryId(projectId, runId, name), decisionPath(projectId, runId, name));
    }
    case 'archive':
      return expect(archiveEntryId(projectId, runId), archivePath(projectId, runId));
    case 'autonomy': {
      const which = base === 'autonomy-request.json' ? 'request' : base === 'autonomy-state.json' ? 'state' : '';
      if (!which) return `自主记录文件名不合法（${p}）`;
      return expect(autonomyEntryId(projectId, runId, which), autonomyPath(projectId, runId, which));
    }
    case 'revision':
      return expect(revisionEntryId(projectId, runId), revisionPath(projectId, runId));
    default:
      return `未登记的条目类型（${String(kind)}）`;
  }
}

function identityProblem(entry: BackupEntry, data: Record<string, unknown>): string | undefined {
  if (data.projectId !== entry.projectId || data.runId !== entry.runId) return '记录身份与条目不一致';
  if (entry.kind === 'ticket') {
    if (!isObj(data.stages) || !Array.isArray(data.artifacts)) return '工单缺少阶段或产物登记';
  }
  if (entry.kind === 'event') {
    const base = entry.path.split('/').pop() ?? '';
    if (data.eventId !== base.slice(0, -5)) return '事件编号与文件名不一致';
  }
  if (entry.kind === 'decision') {
    const base = entry.path.split('/').pop() ?? '';
    if (data.decisionId !== base.slice(0, -5)) return '决定编号与文件名不一致';
  }
  return undefined;
}

// 逐条目读取：路径边界、大小、摘要、JSON 与单据身份。
export function readEntriesAt(root: string, manifest: BackupManifest, findings: Finding[]): Bundle {
  const bundle: Bundle = {
    tickets: [],
    events: [],
    artifacts: [],
    decisions: [],
    archives: [],
    autonomy: [],
    revisions: [],
  };
  for (const entry of manifest.entries) {
    if (!isSafeRelativePath(entry.path)) {
      add(findings, 'path-escape', `条目路径越界或非法：${entry.path}`);
      continue;
    }
    const abs = resolveInside(root, entry.path);
    if (!abs) {
      add(findings, 'path-escape', `条目路径越界：${entry.path}`);
      continue;
    }
    const shape = shapeProblem(entry);
    if (shape) add(findings, 'entry-identity', `${entry.id}：${shape}`);
    if (hasSymlinkSegment(root, entry.path)) {
      add(findings, 'package-symlink', `条目路径包含软链接：${entry.path}`);
      continue;
    }
    const read = readFileBytes(abs, MAX_ENTRY_BYTES);
    if (!read.ok) {
      add(findings, read.reason === 'missing' ? 'entry-missing' : 'entry-unreadable', `${entry.id}（${entry.path}）`);
      continue;
    }
    if (read.bytes.length !== entry.bytes) {
      add(findings, 'entry-size', `${entry.id}：登记 ${entry.bytes} 字节，实际 ${read.bytes.length} 字节`);
    }
    const sha = sha256Hex(read.bytes);
    if (sha !== entry.sha256) add(findings, 'entry-digest', `${entry.id}：内容摘要与登记不一致`);

    if (entry.kind === 'artifact') {
      const base = entry.path.split('/').pop() ?? '';
      if (!ARTIFACT_FILE_RE.test(base) || base.slice(0, 64) !== entry.sha256) {
        add(findings, 'artifact-name', `${entry.id}：产物文件名与摘要不一致`);
      }
      bundle.artifacts.push({ id: entry.id, projectId: entry.projectId, runId: entry.runId, file: base, sha256: sha });
      continue;
    }

    const text = decodeUtf8Strict(read.bytes);
    let data: Record<string, unknown> | undefined;
    if (text !== undefined) {
      try {
        const parsed: unknown = JSON.parse(text);
        if (isObj(parsed)) data = parsed;
      } catch {
        data = undefined;
      }
    }
    if (!data) {
      add(findings, 'entry-corrupt', `${entry.id}：不是可解析的 JSON 对象`);
      continue;
    }
    const identity = identityProblem(entry, data);
    if (identity) add(findings, 'entry-identity', `${entry.id}：${identity}`);
    const record: BundleRecord = { id: entry.id, projectId: entry.projectId, runId: entry.runId, data };
    if (entry.kind === 'ticket') bundle.tickets.push(record);
    else if (entry.kind === 'event') bundle.events.push(record);
    else if (entry.kind === 'decision') bundle.decisions.push(record);
    else if (entry.kind === 'archive') bundle.archives.push(record);
    else if (entry.kind === 'autonomy') bundle.autonomy.push(record);
    else if (entry.kind === 'revision') bundle.revisions.push(record);
  }
  return bundle;
}

// 递归列出包内文件（相对路径）；软链接单独记为异常，绝不跟随。
function walkPackage(root: string, findings: Finding[]): string[] {
  const files: string[] = [];
  let visited = 0;
  let truncated = false;
  const walk = (dir: string, prefix: string): void => {
    let names: string[];
    try {
      names = fs.readdirSync(dir);
    } catch {
      add(findings, 'package-unreadable', `目录不可读：${prefix || '.'}`);
      return;
    }
    for (const name of names.sort()) {
      if (truncated || visited >= MAX_PACKAGE_FILES) {
        // 超过上限必须显式报不完整，不能静默截断后当成检查通过。
        if (!truncated) {
          truncated = true;
          add(findings, 'package-too-many-files', `包内文件数超过上限 ${MAX_PACKAGE_FILES}，未完整检查`);
        }
        return;
      }
      visited += 1;
      const abs = path.join(dir, name);
      const rel = prefix ? `${prefix}/${name}` : name;
      let st: { isSymbolicLink(): boolean; isDirectory(): boolean; isFile(): boolean };
      try {
        st = fs.lstatSync(abs);
      } catch {
        add(findings, 'package-unreadable', `无法读取：${rel}`);
        continue;
      }
      if (st.isSymbolicLink()) {
        add(findings, 'package-symlink', `包内出现软链接：${rel}`);
        continue;
      }
      if (st.isDirectory()) {
        walk(abs, rel);
        if (truncated) return;
      } else if (st.isFile()) files.push(rel);
      else add(findings, 'package-unexpected', `包内出现非普通文件：${rel}`);
    }
  };
  walk(root, '');
  return files;
}

function parseManifest(raw: Record<string, unknown>): BackupManifest | undefined {
  if (raw.format !== BACKUP_FORMAT || raw.formatVersion !== BACKUP_FORMAT_VERSION) return undefined;
  if (!isObj(raw.scope) || !ID_RE.test(str(raw.scope.projectId))) return undefined;
  if (
    !Array.isArray(raw.scope.runIds) ||
    raw.scope.runIds.length === 0 ||
    !raw.scope.runIds.every((id) => typeof id === 'string' && ID_RE.test(id)) ||
    new Set(raw.scope.runIds).size !== raw.scope.runIds.length
  ) {
    return undefined;
  }
  if (!Array.isArray(raw.entries) || !Array.isArray(raw.relations) || !Array.isArray(raw.externalRefs)) return undefined;
  if (!Array.isArray(raw.runs) || !Array.isArray(raw.skipped) || !isObj(raw.counts)) return undefined;
  if (typeof raw.digest !== 'string') return undefined;
  // 元素必须是结构完整的对象：畸形清单按不完整处理，不让后续读取抛出未捕获异常。
  const entriesOk =
    Array.isArray(raw.entries) &&
    raw.entries.every(
      (e: unknown) =>
        isObj(e) &&
        typeof e.id === 'string' &&
        typeof e.kind === 'string' &&
        typeof e.path === 'string' &&
        typeof e.projectId === 'string' &&
        typeof e.runId === 'string' &&
        typeof e.sha256 === 'string' &&
        typeof e.bytes === 'number' &&
        Number.isSafeInteger(e.bytes) &&
        e.bytes >= 0,
    );
  if (!entriesOk) return undefined;
  const runsOk = Array.isArray(raw.runs) && raw.runs.every((r: unknown) => isObj(r) && Array.isArray(r.approvals));
  if (!runsOk) return undefined;
  return raw as unknown as BackupManifest;
}

export function verifyPackage(packageDir: string): VerifyResult {
  const findings: Finding[] = [];
  if (!path.isAbsolute(packageDir)) {
    add(findings, 'package-path', '--package 必须是绝对路径');
    return { ok: false, packageDir, findings };
  }
  // 去掉尾部斜杠后再 lstat，避免 POSIX 对带斜杠的软链接目录自动解引用。
  const absPackageDir = path.resolve(packageDir);
  let pkgStat: { isSymbolicLink(): boolean; isDirectory(): boolean };
  try {
    pkgStat = fs.lstatSync(absPackageDir);
  } catch {
    add(findings, 'package-path', '备份包目录不存在或不可读');
    return { ok: false, packageDir: absPackageDir, findings };
  }
  if (pkgStat.isSymbolicLink() || !pkgStat.isDirectory()) {
    add(findings, 'package-path', '备份包目录必须是普通目录，不能是软链接');
    return { ok: false, packageDir: absPackageDir, findings };
  }
  const manifestRead = readJsonObject(path.join(absPackageDir, MANIFEST_FILE), MAX_MANIFEST_BYTES);
  if (!manifestRead.ok) {
    add(findings, manifestRead.reason === 'missing' ? 'manifest-missing' : 'manifest-corrupt', '备份清单缺失或损坏');
    return { ok: false, packageDir: absPackageDir, findings };
  }
  const manifest = parseManifest(manifestRead.value);
  if (!manifest) {
    add(findings, 'manifest-invalid', '备份清单格式、版本或范围字段不合法');
    return { ok: false, packageDir: absPackageDir, findings };
  }
  if (manifestDigest(manifest) !== manifest.digest) add(findings, 'manifest-digest', '清单摘要与内容不一致');

  const seenIds = new Set<string>();
  const seenPaths = new Set<string>();
  for (const entry of manifest.entries) {
    if (seenIds.has(entry.id)) add(findings, 'duplicate-id', `重复的条目编号：${entry.id}`);
    seenIds.add(entry.id);
    if (seenPaths.has(entry.path)) add(findings, 'duplicate-path', `重复的条目路径：${entry.path}`);
    seenPaths.add(entry.path);
    if (entry.projectId !== manifest.scope.projectId) add(findings, 'scope-project', `${entry.id} 不属于范围内项目`);
    if (!manifest.scope.runIds.includes(entry.runId)) add(findings, 'scope-run', `${entry.id} 不属于范围内工单`);
  }

  const bundle = readEntriesAt(absPackageDir, manifest, findings);

  // 包内不得出现未登记文件。
  const declared = new Set(manifest.entries.map((e) => e.path));
  declared.add(MANIFEST_FILE);
  for (const file of walkPackage(absPackageDir, findings)) {
    if (!declared.has(file)) add(findings, 'unexpected-file', `包内存在未登记文件：${file}`);
  }

  // 计数必须与实际条目一致。
  const actualCounts: Record<string, number> = { ...countEntries(bundle), entries: manifest.entries.length };
  for (const key of Object.keys(actualCounts)) {
    if (manifest.counts[key] !== actualCounts[key]) {
      add(findings, 'count-mismatch', `${key}：清单登记 ${String(manifest.counts[key])}，实际 ${actualCounts[key]}`);
    }
  }

  // 每条记录都必须挂在范围内的工单上，且范围内每条工单都必须存在工单记录。
  const ticketIds = new Set(bundle.tickets.map((t) => `${t.projectId}/${t.runId}`));
  for (const runId of manifest.scope.runIds) {
    if (!ticketIds.has(`${manifest.scope.projectId}/${runId}`)) {
      add(findings, 'scope-missing-ticket', `范围内工单 ${manifest.scope.projectId}/${runId} 缺少工单记录`);
    }
  }
  const orphan = (records: BundleRecord[]): void => {
    for (const record of records) {
      if (!ticketIds.has(`${record.projectId}/${record.runId}`)) {
        add(findings, 'orphan-entry', `${record.id} 找不到所属工单`);
      }
    }
  };
  orphan(bundle.events);
  orphan(bundle.decisions);
  orphan(bundle.archives);
  orphan(bundle.autonomy);
  orphan(bundle.revisions);
  for (const artifact of bundle.artifacts) {
    if (!ticketIds.has(`${artifact.projectId}/${artifact.runId}`)) {
      add(findings, 'orphan-entry', `${artifact.id} 找不到所属工单`);
    }
  }

  // 工单登记的产物与复核回执必须在包内，且摘要、字节数一致。
  const artifactById = new Map(bundle.artifacts.map((a) => [a.id, a] as const));
  const referenced = new Set<string>();
  for (const ticket of bundle.tickets) {
    const refs = Array.isArray(ticket.data.artifacts) ? ticket.data.artifacts : [];
    for (const ref of refs) {
      const parsedRef = projectArtifactRef(ref);
      if (!parsedRef) {
        add(findings, 'reference-invalid', `${ticket.id} 包含不合法的产物登记`);
        continue;
      }
      const file = str(parsedRef.file);
      const id = artifactEntryId(ticket.projectId, ticket.runId, file);
      referenced.add(id);
      const artifact = artifactById.get(id);
      if (!artifact) {
        add(findings, 'reference-missing', `${ticket.id} 登记的产物 ${file} 不在包内`);
        continue;
      }
      if (artifact.sha256 !== str(parsedRef.sha256)) {
        add(findings, 'reference-digest', `${ticket.id} 登记的产物 ${file} 摘要与包内不一致`);
      }
      if (typeof parsedRef.bytes === 'number' && parsedRef.bytes !== manifest.entries.find((e) => e.id === id)?.bytes) {
        add(findings, 'reference-bytes', `${ticket.id} 登记的产物 ${file} 字节数与包内不一致`);
      }
    }
  }
  for (const artifact of bundle.artifacts) {
    if (!referenced.has(artifact.id)) add(findings, 'artifact-unreferenced', `${artifact.id} 未被任何工单登记`);
  }

  // 派生摘要与关系必须能由包内记录重新算出。
  const runs = summarizeRuns(bundle);
  if (canonicalJson(runs) !== canonicalJson(manifest.runs)) add(findings, 'runs-mismatch', '逐单摘要与包内记录不一致');
  const derived = deriveRelations(bundle);
  if (canonicalJson(derived.relations) !== canonicalJson(manifest.relations)) {
    add(findings, 'relations-mismatch', '关系条目与包内记录不一致');
  }
  if (canonicalJson(derived.externalRefs) !== canonicalJson(manifest.externalRefs)) {
    add(findings, 'external-refs-mismatch', '范围外引用与包内记录不一致');
  }

  return { ok: findings.length === 0, packageDir: absPackageDir, findings, manifest, bundle };
}
