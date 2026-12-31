// SH-11 备份导出：按单项目或精确工单做白名单导出，只读源目录，绝不写源。
import { path, utf8Bytes } from './node.mts';
import { homeRoot } from './store.mts';
import {
  ARTIFACT_FILE_RE,
  BACKUP_FORMAT,
  BACKUP_FORMAT_VERSION,
  DECISION_FILE_RE,
  EVENT_FILE_RE,
  ID_RE,
  MANIFEST_FILE,
  MAX_ENTRY_BYTES,
  MAX_MANIFEST_BYTES,
  TOOL_NAME,
  archiveEntryId,
  archivePath,
  artifactEntryId,
  artifactEntryPath,
  assertFreshIsolatedDir,
  autonomyEntryId,
  autonomyPath,
  countEntries,
  decisionEntryId,
  decisionPath,
  deriveRelations,
  eventEntryId,
  eventPath,
  isRegularFile,
  listDirNames,
  listSourceDir,
  listSourceDirUnder,
  manifestDigest,
  projectArchive,
  projectArtifactRef,
  projectAutonomy,
  projectDecision,
  projectEvent,
  projectRevision,
  projectTicket,
  readFileBytes,
  readJsonObject,
  resolveInside,
  revisionEntryId,
  revisionPath,
  sha256Hex,
  sourceFilePresent,
  sourceFilePresentUnder,
  stableText,
  str,
  summarizeRuns,
  ticketId,
  ticketPath,
  writeNewFile,
  type BackupEntry,
  type BackupManifest,
  type Bundle,
  type BundleRecord,
  type SkippedGroup,
} from './backup-format.mts';

export type ExportOptions = { projectId: string; runId?: string; outDir: string };
export type ExportResult = { outDir: string; manifest: BackupManifest };

function requireId(kind: string, value: string): string {
  if (!ID_RE.test(value)) throw new Error(`${kind} 编号不合法：${value}`);
  return value;
}

// 目标必须是全新空白目录，且与源数据目录互相隔离。
export function assertFreshOutDir(outDir: string, home: string): void {
  assertFreshIsolatedDir('--out', outDir, [{ label: '源数据目录', dir: home }]);
}

// 丢弃字段按“原始键不在投影结果内”计数：投影补的默认键不抵消真实丢弃。
function droppedKeyCount(raw: Record<string, unknown>, projected: Record<string, unknown>): number {
  return Object.keys(raw).filter((key) => !Object.prototype.hasOwnProperty.call(projected, key)).length;
}

export function exportBackup(options: ExportOptions): ExportResult {
  const projectId = requireId('项目', options.projectId);
  const scopeRun = options.runId !== undefined ? requireId('工单', options.runId) : '';
  const home = homeRoot();
  assertFreshOutDir(options.outDir, home);
  const outDir = path.resolve(options.outDir);

  const skipped = new Map<string, number>();
  const bump = (reason: string, count = 1): void => {
    if (count > 0) skipped.set(reason, (skipped.get(reason) ?? 0) + count);
  };
  let droppedFields = 0;

  const runsDir = path.join(home, 'projects', projectId, 'runs');
  const runDirNames = listSourceDirUnder(home, ['projects', projectId, 'runs']);
  if (!runDirNames) throw new Error(`项目 ${projectId} 下没有可导出的工单记录`);
  // 命名不是工单编号的目录只按名字计入拒绝，不读取内容，也不抹掉有效工单。
  const allRunNames = runDirNames.filter((name) => ID_RE.test(name)).sort();
  bump('unknown-run-dir', runDirNames.length - allRunNames.length);
  if (allRunNames.length === 0) throw new Error(`项目 ${projectId} 下没有可导出的工单记录`);
  const runIds = scopeRun ? allRunNames.filter((name) => name === scopeRun) : allRunNames;
  if (runIds.length === 0) throw new Error(`项目 ${projectId} 下没有工单 ${scopeRun}`);
  if (scopeRun) bump('out-of-scope-run', allRunNames.length - runIds.length);

  // 只按名字统计被拒绝的来源，绝不读取其内容。
  if (isRegularFile(path.join(home, 'projects', `${projectId}.json`))) bump('registration-config');
  bump('worktree', listDirNames(path.join(home, 'worktrees', projectId)).length);
  bump('session-binding', listDirNames(path.join(home, 'bindings')).filter((n) => n.startsWith('session-')).length);
  bump('project-binding', listDirNames(path.join(home, 'bindings')).filter((n) => n === `project-${projectId}.json`).length);
  bump('lock', listDirNames(path.join(home, 'locks')).length);
  bump('diagnostic', listDirNames(path.join(home, 'diagnostics')).length);
  bump('budget', listDirNames(path.join(home, 'budgets', projectId)).filter((n) => n.endsWith('.json')).length);
  bump('queue', listDirNames(path.join(home, 'queue', 'items', projectId)).filter((n) => n.endsWith('.json')).length);

  const bundle: Bundle = {
    tickets: [],
    events: [],
    artifacts: [],
    decisions: [],
    archives: [],
    autonomy: [],
    revisions: [],
  };
  const entries: BackupEntry[] = [];
  const pendingWrites: { relPath: string; data: string | Uint8Array }[] = [];
  const seenEntryIds = new Set<string>();
  const seenEntryPaths = new Set<string>([MANIFEST_FILE]);
  const queueEntry = (entry: BackupEntry, data: string | Uint8Array): void => {
    if (seenEntryIds.has(entry.id)) throw new Error(`导出条目编号冲突：${entry.id}`);
    if (seenEntryPaths.has(entry.path)) throw new Error(`导出条目路径冲突：${entry.path}`);
    seenEntryIds.add(entry.id);
    seenEntryPaths.add(entry.path);
    entries.push(entry);
    pendingWrites.push({ relPath: entry.path, data });
  };
  const addRecord = (
    kind: BackupEntry['kind'],
    id: string,
    relPath: string,
    projectId2: string,
    runId: string,
    data: Record<string, unknown>,
  ): void => {
    const text = stableText(data);
    const bytes = utf8Bytes(text);
    queueEntry({ kind, id, path: relPath, bytes, sha256: sha256Hex(text), projectId: projectId2, runId }, text);
  };

  for (const runId of runIds) {
    const runDir = path.join(runsDir, runId);
    const runEntries = listSourceDir(runDir);
    if (!runEntries) throw new Error(`工单 ${projectId}/${runId} 目录缺失`);

    const manifestRead = readJsonObject(path.join(runDir, 'manifest.json'), MAX_ENTRY_BYTES);
    if (!manifestRead.ok) throw new Error(`工单 ${projectId}/${runId} 的清单缺失或损坏（${manifestRead.reason}）`);
    const rawTicket = manifestRead.value;
    if (rawTicket.projectId !== projectId || rawTicket.runId !== runId) {
      throw new Error(`工单 ${projectId}/${runId} 的清单身份与目录不一致`);
    }
    const ticket = projectTicket(rawTicket);
    droppedFields += droppedKeyCount(rawTicket, ticket);
    const ticketRecord: BundleRecord = { id: ticketId(projectId, runId), projectId, runId, data: ticket };
    bundle.tickets.push(ticketRecord);
    addRecord('ticket', ticketRecord.id, ticketPath(projectId, runId), projectId, runId, ticket);

    // 事件：只接受稳定文件名，身份与文件名必须一致。
    const eventsDir = path.join(runDir, 'events');
    for (const name of (listSourceDir(eventsDir) ?? []).sort()) {
      if (!EVENT_FILE_RE.test(name)) {
        bump('unknown-run-file');
        continue;
      }
      const read = readJsonObject(path.join(eventsDir, name), MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`事件 ${projectId}/${runId}/${name} 缺失或损坏（${read.reason}）`);
      const eventId = name.slice(0, -5);
      if (read.value.projectId !== projectId || read.value.runId !== runId || read.value.eventId !== eventId) {
        throw new Error(`事件 ${projectId}/${runId}/${name} 身份与文件名不一致`);
      }
      const event = projectEvent(read.value);
      droppedFields += droppedKeyCount(read.value, event);
      const record: BundleRecord = { id: eventEntryId(projectId, runId, eventId), projectId, runId, data: event };
      bundle.events.push(record);
      addRecord('event', record.id, eventPath(projectId, runId, eventId), projectId, runId, event);
    }

    // 产物与复核回执：先校验产物目录边界，再只导出工单已关联的条目。
    // 同一物理产物被多个阶段合法引用时，ticket.json 保留全部引用关系，物理文件只入包写一次。
    const artifactsDir = path.join(runDir, 'artifacts');
    const artifactDirNames = listSourceDir(artifactsDir);
    const referenced = new Map<string, { sha256: string; bytes: number }>();
    const refs = Array.isArray(rawTicket.artifacts) ? rawTicket.artifacts : [];
    for (const rawRef of refs) {
      const ref = projectArtifactRef(rawRef);
      if (!ref) throw new Error(`工单 ${projectId}/${runId} 的产物登记不合法`);
      const file = str(ref.file);
      const existing = referenced.get(file);
      if (existing) {
        if (existing.sha256 !== str(ref.sha256)) {
          throw new Error(`产物 ${projectId}/${runId}/${file} 内容与登记摘要不一致`);
        }
        if (typeof ref.bytes === 'number' && ref.bytes !== existing.bytes) {
          throw new Error(`产物 ${projectId}/${runId}/${file} 字节数与登记不一致`);
        }
        continue;
      }
      const read = readFileBytes(path.join(artifactsDir, file), MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`产物 ${projectId}/${runId}/${file} 缺失或不可读（${read.reason}）`);
      const sha = sha256Hex(read.bytes);
      if (sha !== str(ref.sha256)) throw new Error(`产物 ${projectId}/${runId}/${file} 内容与登记摘要不一致`);
      if (typeof ref.bytes === 'number' && ref.bytes !== read.bytes.length) {
        throw new Error(`产物 ${projectId}/${runId}/${file} 字节数与登记不一致`);
      }
      referenced.set(file, { sha256: sha, bytes: read.bytes.length });
      const id = artifactEntryId(projectId, runId, file);
      bundle.artifacts.push({ id, projectId, runId, file, sha256: sha });
      queueEntry(
        {
          kind: 'artifact',
          id,
          path: artifactEntryPath(projectId, runId, file),
          bytes: read.bytes.length,
          sha256: sha,
          projectId,
          runId,
        },
        read.bytes,
      );
    }
    bump(
      'unreferenced-artifact',
      (artifactDirNames ?? []).filter((name) => ARTIFACT_FILE_RE.test(name) && !referenced.has(name)).length,
    );

    // 人工决定
    const decisionsDir = path.join(home, 'decisions', projectId, runId);
    for (const name of (listSourceDirUnder(home, ['decisions', projectId, runId]) ?? []).sort()) {
      if (!DECISION_FILE_RE.test(name)) {
        bump('unknown-run-file');
        continue;
      }
      const read = readJsonObject(path.join(decisionsDir, name), MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`决定 ${projectId}/${runId}/${name} 缺失或损坏（${read.reason}）`);
      const decisionId = name.slice(0, -5);
      if (read.value.projectId !== projectId || read.value.runId !== runId || read.value.decisionId !== decisionId) {
        throw new Error(`决定 ${projectId}/${runId}/${name} 身份与文件名不一致`);
      }
      const decision = projectDecision(read.value);
      droppedFields += droppedKeyCount(read.value, decision);
      const record: BundleRecord = { id: decisionEntryId(projectId, runId, decisionId), projectId, runId, data: decision };
      bundle.decisions.push(record);
      addRecord('decision', record.id, decisionPath(projectId, runId, decisionId), projectId, runId, decision);
    }

    // 归档原因
    const archiveFile = path.join(home, 'inbox-archives', projectId, `${runId}.json`);
    if (sourceFilePresentUnder(home, ['inbox-archives', projectId, `${runId}.json`])) {
      const read = readJsonObject(archiveFile, MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`归档标记 ${projectId}/${runId} 损坏（${read.reason}）`);
      if (read.value.projectId !== projectId || read.value.runId !== runId) {
        throw new Error(`归档标记 ${projectId}/${runId} 身份与路径不一致`);
      }
      const archive = projectArchive(read.value);
      droppedFields += droppedKeyCount(read.value, archive);
      const record: BundleRecord = { id: archiveEntryId(projectId, runId), projectId, runId, data: archive };
      bundle.archives.push(record);
      addRecord('archive', record.id, archivePath(projectId, runId), projectId, runId, archive);
    }

    // 自主记录：尝试与调度来源，只留标量白名单
    for (const which of ['request', 'state'] as const) {
      const folder = which === 'request' ? 'requests' : 'state';
      const file = path.join(home, 'autonomy', folder, projectId, `${runId}.json`);
      if (!sourceFilePresentUnder(home, ['autonomy', folder, projectId, `${runId}.json`])) continue;
      const read = readJsonObject(file, MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`自主记录 ${projectId}/${runId}/${which} 损坏（${read.reason}）`);
      if (read.value.projectId !== projectId || read.value.runId !== runId) {
        throw new Error(`自主记录 ${projectId}/${runId}/${which} 身份与路径不一致`);
      }
      const autonomy = projectAutonomy(read.value, which);
      droppedFields += droppedKeyCount(read.value, autonomy);
      const record: BundleRecord = { id: autonomyEntryId(projectId, runId, which), projectId, runId, data: autonomy };
      bundle.autonomy.push(record);
      addRecord('autonomy', record.id, autonomyPath(projectId, runId, which), projectId, runId, autonomy);
    }

    // 修订交接：历史关联来源
    const revisionFile = path.join(runDir, 'autonomy-revision-handoff.json');
    if (sourceFilePresent(revisionFile)) {
      const read = readJsonObject(revisionFile, MAX_ENTRY_BYTES);
      if (!read.ok) throw new Error(`修订交接 ${projectId}/${runId} 损坏（${read.reason}）`);
      if (read.value.projectId !== projectId || read.value.runId !== runId) {
        throw new Error(`修订交接 ${projectId}/${runId} 身份与路径不一致`);
      }
      const revision = projectRevision(read.value);
      droppedFields += droppedKeyCount(read.value, revision);
      const record: BundleRecord = { id: revisionEntryId(projectId, runId), projectId, runId, data: revision };
      bundle.revisions.push(record);
      addRecord('revision', record.id, revisionPath(projectId, runId), projectId, runId, revision);
    }

    // 运行目录内未登记的文件一律拒绝并计数。
    const knownRunNames = new Set(['manifest.json', 'events', 'artifacts', 'autonomy-revision-handoff.json']);
    for (const name of runEntries) {
      if (knownRunNames.has(name)) continue;
      if (name === 'autonomy-worktree.json') bump('worktree-record');
      else if (name.startsWith('autonomy-index-')) bump('temp-index');
      else bump('unknown-run-file');
    }
  }

  entries.sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  const { relations, externalRefs } = deriveRelations(bundle);
  const counts: Record<string, number> = { ...countEntries(bundle), entries: entries.length, droppedFields };
  const skippedGroups: SkippedGroup[] = [...skipped.entries()]
    .map(([reason, count]) => ({ reason, count }))
    .sort((a, b) => (a.reason < b.reason ? -1 : 1));

  const manifest: BackupManifest = {
    format: BACKUP_FORMAT,
    formatVersion: BACKUP_FORMAT_VERSION,
    createdAt: new Date().toISOString(),
    tool: { name: TOOL_NAME, version: BACKUP_FORMAT_VERSION },
    scope: { projectId, runIds: [...runIds].sort() },
    counts,
    entries,
    relations,
    externalRefs,
    runs: summarizeRuns(bundle),
    skipped: skippedGroups,
    digest: '',
  };
  manifest.digest = manifestDigest(manifest);

  // 全部来源核对通过后才落盘：任何缺失或损坏都不会产生半成品包。
  for (const write of pendingWrites) {
    const abs = resolveInside(outDir, write.relPath);
    if (!abs) throw new Error(`包内路径越界：${write.relPath}`);
    writeNewFile(abs, write.data);
  }
  const manifestAbs = resolveInside(outDir, MANIFEST_FILE);
  if (!manifestAbs) throw new Error('清单路径越界');
  writeNewFile(manifestAbs, stableText(manifest));

  // 落盘后复核：清单摘要必须与实际写入一致。
  const written = readJsonObject(manifestAbs, MAX_MANIFEST_BYTES);
  if (!written.ok || str(written.value.digest) !== manifest.digest) throw new Error('清单写入后复核失败');

  return { outDir, manifest };
}
