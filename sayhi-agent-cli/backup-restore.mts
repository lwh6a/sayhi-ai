// SH-11 离线试恢复：只写入全新的空白目录，先全量校验再落盘，绝不覆盖、绝不重放。
import { fs, path } from './node.mts';
import { homeRoot } from './store.mts';
import {
  MAX_ENTRY_BYTES,
  assertFreshIsolatedDir,
  canonicalJson,
  deriveRelations,
  hasSymlinkSegment,
  readFileBytes,
  resolveInside,
  sha256Hex,
  summarizeRuns,
  writeNewFile,
  type ApprovalSummary,
  type BackupManifest,
  type RunSummary,
} from './backup-format.mts';
import { readEntriesAt, verifyPackage, type Finding } from './backup-verify.mts';

export type RestoreOptions = { packageDir: string; targetDir: string };

export type RunComparison = {
  projectId: string;
  runId: string;
  declaredEvents: number;
  restoredEvents: number;
  declaredUsageEvents: number;
  restoredUsageEvents: number;
  declaredKnown: number;
  restoredKnown: number;
  declaredUnknown: number;
  restoredUnknown: number;
  declaredStageKnown: string[];
  restoredStageKnown: string[];
  declaredStageUnknown: string[];
  restoredStageUnknown: string[];
};

export type RestoreReport = {
  packageDir: string;
  targetDir: string;
  filesWritten: number;
  declaredTickets: number;
  restoredTickets: number;
  runs: RunComparison[];
  declaredApprovals: ApprovalSummary[];
  restoredApprovals: ApprovalSummary[];
  declaredRelations: number;
  restoredRelations: number;
  declaredExternalRefs: number;
  restoredExternalRefs: number;
  executableFiles: number;
  differences: string[];
};

export type RestoreResult = { ok: boolean; findings: Finding[]; report?: RestoreReport };

// 目标必须是全新空白目录，且与来源包、活跃数据目录互相隔离。
export function assertRestoreTarget(target: string, packageDir: string, home: string): void {
  assertFreshIsolatedDir('--target', target, [
    { label: '备份包目录', dir: packageDir },
    { label: '活跃数据目录', dir: home },
  ]);
}

function countExecutableFiles(root: string): number {
  let count = 0;
  const walk = (dir: string): void => {
    let names: string[];
    try {
      names = fs.readdirSync(dir);
    } catch {
      return;
    }
    for (const name of names) {
      const abs = path.join(dir, name);
      try {
        const st = fs.lstatSync(abs);
        if (st.isDirectory()) walk(abs);
        else if (st.isFile() && (st.mode & 0o111) !== 0) count += 1;
      } catch {
        // 读不到即按不可执行计
      }
    }
  };
  walk(root);
  return count;
}

function approvalsOf(runs: RunSummary[]): ApprovalSummary[] {
  const all: ApprovalSummary[] = [];
  for (const run of runs) for (const approval of run.approvals) all.push(approval);
  all.sort((a, b) => (a.decisionId < b.decisionId ? -1 : a.decisionId > b.decisionId ? 1 : 0));
  return all;
}

function compareRuns(declared: RunSummary[], restored: RunSummary[]): { runs: RunComparison[]; differences: string[] } {
  const differences: string[] = [];
  const byKey = new Map<string, RunSummary>(restored.map((r) => [`${r.projectId}/${r.runId}`, r] as const));
  const declaredKeys = new Set<string>();
  const runs: RunComparison[] = [];
  for (const d of declared) {
    const key = `${d.projectId}/${d.runId}`;
    declaredKeys.add(key);
    const r = byKey.get(key);
    if (!r) {
      differences.push(`工单 ${key} 未恢复`);
      continue;
    }
    runs.push({
      projectId: d.projectId,
      runId: d.runId,
      declaredEvents: d.events,
      restoredEvents: r.events,
      declaredUsageEvents: d.usageEvents,
      restoredUsageEvents: r.usageEvents,
      declaredKnown: d.knownUsageEvents,
      restoredKnown: r.knownUsageEvents,
      declaredUnknown: d.unknownUsageEvents,
      restoredUnknown: r.unknownUsageEvents,
      declaredStageKnown: d.stageKnown,
      restoredStageKnown: r.stageKnown,
      declaredStageUnknown: d.stageUnknown,
      restoredStageUnknown: r.stageUnknown,
    });
    if (d.events !== r.events) differences.push(`工单 ${key} 事件数不一致：清单 ${d.events}，恢复后 ${r.events}`);
    if (d.usageEvents !== r.usageEvents) {
      differences.push(`工单 ${key} 上报用量事件数不一致：清单 ${d.usageEvents}，恢复后 ${r.usageEvents}`);
    }
    if (d.knownUsageEvents !== r.knownUsageEvents) {
      differences.push(`工单 ${key} 已知用量事件数不一致：清单 ${d.knownUsageEvents}，恢复后 ${r.knownUsageEvents}`);
    }
    if (d.unknownUsageEvents !== r.unknownUsageEvents) {
      differences.push(`工单 ${key} 未知计量事件数不一致：清单 ${d.unknownUsageEvents}，恢复后 ${r.unknownUsageEvents}`);
    }
    if (canonicalJson(d.stageKnown) !== canonicalJson(r.stageKnown)) {
      differences.push(`工单 ${key} 阶段已知用量不一致：清单 ${d.stageKnown.join(',')}，恢复后 ${r.stageKnown.join(',')}`);
    }
    if (canonicalJson(d.stageUnknown) !== canonicalJson(r.stageUnknown)) {
      differences.push(`工单 ${key} 阶段未知计量不一致：清单 ${d.stageUnknown.join(',')}，恢复后 ${r.stageUnknown.join(',')}`);
    }
  }
  for (const r of restored) {
    const key = `${r.projectId}/${r.runId}`;
    if (!declaredKeys.has(key)) differences.push(`恢复出清单之外的工单 ${key}`);
  }
  runs.sort((a, b) => (`${a.projectId}/${a.runId}` < `${b.projectId}/${b.runId}` ? -1 : 1));
  return { runs, differences };
}

export function restorePackage(options: RestoreOptions): RestoreResult {
  const verified = verifyPackage(options.packageDir);
  if (!verified.ok || !verified.manifest) {
    return { ok: false, findings: verified.findings.length > 0 ? verified.findings : [{ code: 'verify', detail: '备份包不完整' }] };
  }
  const manifest: BackupManifest = verified.manifest;

  const packageDir = path.resolve(options.packageDir);
  try {
    assertRestoreTarget(options.targetDir, packageDir, homeRoot());
  } catch (e) {
    return { ok: false, findings: [{ code: 'target-rejected', detail: e instanceof Error ? e.message : '目标目录不可用' }] };
  }
  const targetDir = path.resolve(options.targetDir);

  // 落盘前逐条重读并复核摘要：包在校验后被改动或出现软链接也不会被写入目标。
  const pending: { rel: string; bytes: Uint8Array }[] = [];
  for (const entry of manifest.entries) {
    const source = resolveInside(packageDir, entry.path);
    const target = resolveInside(targetDir, entry.path);
    if (!source || !target) {
      return { ok: false, findings: [{ code: 'path-escape', detail: `条目路径越界：${entry.path}` }] };
    }
    if (hasSymlinkSegment(packageDir, entry.path)) {
      return { ok: false, findings: [{ code: 'entry-changed', detail: `${entry.id} 路径出现软链接` }] };
    }
    const read = readFileBytes(source, MAX_ENTRY_BYTES);
    if (!read.ok || read.bytes.length !== entry.bytes || sha256Hex(read.bytes) !== entry.sha256) {
      return { ok: false, findings: [{ code: 'entry-changed', detail: `${entry.id} 在校验后发生变化或不可读` }] };
    }
    pending.push({ rel: entry.path, bytes: read.bytes });
  }

  let filesWritten = 0;
  try {
    for (const item of pending) {
      const target = resolveInside(targetDir, item.rel);
      if (!target) return { ok: false, findings: [{ code: 'path-escape', detail: `目标路径越界：${item.rel}` }] };
      writeNewFile(target, item.bytes);
      filesWritten += 1;
    }
  } catch (e) {
    return {
      ok: false,
      findings: [
        {
          code: 'write-failed',
          detail: `${e instanceof Error ? e.message : '写入失败'}；目标目录可能不完整，请删除后重试`,
        },
      ],
    };
  }

  // 恢复后从目标目录重新读取，与清单逐项比较。
  const recheck: Finding[] = [];
  const restored = readEntriesAt(targetDir, manifest, recheck);
  const restoredRuns = summarizeRuns(restored);
  const restoredRelations = deriveRelations(restored);
  const { runs, differences } = compareRuns(manifest.runs, restoredRuns);
  const declaredTickets = manifest.counts.ticket ?? 0;
  const restoredTickets = restored.tickets.length;
  if (declaredTickets !== restoredTickets) {
    differences.push(`总工单数不一致：清单 ${declaredTickets}，恢复后 ${restoredTickets}`);
  }
  const declaredApprovals = approvalsOf(manifest.runs);
  const restoredApprovals = approvalsOf(restoredRuns);
  if (canonicalJson(declaredApprovals) !== canonicalJson(restoredApprovals)) {
    differences.push('审批摘要与清单不一致');
  }
  if (canonicalJson(manifest.relations) !== canonicalJson(restoredRelations.relations)) {
    differences.push('历史关联与清单不一致');
  }
  if (canonicalJson(manifest.externalRefs) !== canonicalJson(restoredRelations.externalRefs)) {
    differences.push('范围外引用与清单不一致');
  }
  const executableFiles = countExecutableFiles(targetDir);
  if (executableFiles > 0) differences.push(`恢复目录出现可执行文件 ${executableFiles} 个`);

  const report: RestoreReport = {
    packageDir,
    targetDir,
    filesWritten,
    declaredTickets,
    restoredTickets,
    runs,
    declaredApprovals,
    restoredApprovals,
    declaredRelations: manifest.relations.length,
    restoredRelations: restoredRelations.relations.length,
    declaredExternalRefs: manifest.externalRefs.length,
    restoredExternalRefs: restoredRelations.externalRefs.length,
    executableFiles,
    differences,
  };
  return { ok: recheck.length === 0 && differences.length === 0, findings: recheck, report };
}
