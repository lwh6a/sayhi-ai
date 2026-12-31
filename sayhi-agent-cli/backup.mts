#!/usr/bin/env node
// SH-11 外部工作台备份子工具：按单项目或精确工单导出、离线校验、离线试恢复。
// 独立入口，不改动公共 CLI；只读源目录，不联网、不启动子进程、不写活跃数据目录。
import { errOut, out, path, proc } from './node.mts';
import { setHomeOverride } from './store.mts';
import { exportBackup } from './backup-export.mts';
import { verifyPackage, type Finding } from './backup-verify.mts';
import { restorePackage, type RestoreReport } from './backup-restore.mts';

const HELP = `sayhi-agent 备份子工具（SH-11）

用法：
  node sayhi-agent-cli/backup.mts export  --project P [--run R] --out <绝对路径> [--data-dir <绝对路径>]
  node sayhi-agent-cli/backup.mts verify  --package <绝对路径> [--json]
  node sayhi-agent-cli/backup.mts restore --package <绝对路径> --target <绝对路径> [--data-dir <绝对路径>] [--json]
  node sayhi-agent-cli/backup.mts help

说明：
  export   按白名单导出范围内的工单、关系、公开会话事件、已关联产物与复核回执、
           人工决定、归档原因、尝试与用量来源；不打包工作树、凭据配置、原生私有会话与无关项目。
  verify   校验目录边界、单据身份、重复编号、缺失损坏与引用摘要一致性；不完整时以非零码退出。
  restore  只恢复到全新的空白离线目录，先全量校验再落盘，不覆盖、不重放、不写调度或可执行配置。
  备份包含私有资料，只保留本机，不得外发。`;

type CommandName = 'export' | 'verify' | 'restore' | 'help';
type CommandSpec = { valueOpts: readonly string[]; flags: readonly string[] };
type ParsedArgs = { opts: Map<string, string>; flags: Set<string> };

const COMMAND_SPECS: Record<CommandName, CommandSpec> = {
  export: { valueOpts: ['project', 'run', 'out', 'data-dir'], flags: ['help'] },
  verify: { valueOpts: ['package'], flags: ['json', 'help'] },
  restore: { valueOpts: ['package', 'target', 'data-dir'], flags: ['json', 'help'] },
  help: { valueOpts: [], flags: ['help'] },
};

class UsageError extends Error {}

function parseCommandArgs(spec: CommandSpec, argv: string[]): ParsedArgs {
  const valueSet = new Set(spec.valueOpts);
  const flagSet = new Set(spec.flags);
  const opts = new Map<string, string>();
  const flags = new Set<string>();
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (!a.startsWith('--')) throw new UsageError(`多余或不支持的参数：${a}`);
    const eq = a.indexOf('=');
    if (eq > 0) {
      const key = a.slice(2, eq);
      const val = a.slice(eq + 1);
      if (flagSet.has(key)) throw new UsageError(`开关 --${key} 不接受值`);
      if (!valueSet.has(key)) throw new UsageError(`未知选项：--${key}`);
      if (val === '') throw new UsageError(`--${key} 缺少值`);
      if (opts.has(key)) throw new UsageError(`重复的选项：--${key}`);
      opts.set(key, val);
      continue;
    }
    const key = a.slice(2);
    if (!key) throw new UsageError('未知选项：--');
    if (flagSet.has(key)) {
      flags.add(key);
      continue;
    }
    if (valueSet.has(key)) {
      const next = argv[i + 1];
      if (next === undefined || next === '' || next.startsWith('--')) {
        throw new UsageError(`--${key} 缺少值`);
      }
      if (opts.has(key)) throw new UsageError(`重复的选项：--${key}`);
      opts.set(key, next);
      i += 1;
      continue;
    }
    throw new UsageError(`未知选项：--${key}`);
  }
  return { opts, flags };
}

function need(args: ParsedArgs, name: string): string {
  const v = args.opts.get(name);
  if (v === undefined || v === '') throw new UsageError(`缺少 --${name}`);
  if (!path.isAbsolute(v)) throw new UsageError(`--${name} 必须是绝对路径`);
  return v;
}

function optionalAbs(args: ParsedArgs, name: string): string | undefined {
  const v = args.opts.get(name);
  if (v === undefined) return undefined;
  if (v === '' || !path.isAbsolute(v)) throw new UsageError(`--${name} 必须是绝对路径`);
  return v;
}

function printFindings(findings: Finding[]): void {
  errOut(`不完整：共 ${findings.length} 项`);
  for (const finding of findings.slice(0, 200)) errOut(`  [${finding.code}] ${finding.detail}`);
  if (findings.length > 200) errOut(`  ……另有 ${findings.length - 200} 项未列出`);
}

function printReport(report: RestoreReport): void {
  out(`恢复报告（离线试恢复）`);
  out(`  备份包：${report.packageDir}`);
  out(`  目标目录：${report.targetDir}`);
  out(`  写入数据文件：${report.filesWritten}`);
  out(`  总工单数：清单 ${report.declaredTickets}，恢复后 ${report.restoredTickets}`);
  for (const run of report.runs) {
    out(
      `  工单 ${run.projectId}/${run.runId}：事件 ${run.declaredEvents}→${run.restoredEvents}` +
        `，上报用量 ${run.declaredUsageEvents}→${run.restoredUsageEvents}` +
        `，已知用量 ${run.declaredKnown}→${run.restoredKnown}` +
        `，未知计量 ${run.declaredUnknown}→${run.restoredUnknown}`,
    );
    out(`    阶段已知用量：${run.declaredStageKnown.join(',') || '无'} → ${run.restoredStageKnown.join(',') || '无'}`);
    out(`    阶段未知计量：${run.declaredStageUnknown.join(',') || '无'} → ${run.restoredStageUnknown.join(',') || '无'}`);
  }
  out(`  审批摘要：清单 ${report.declaredApprovals.length} 条，恢复后 ${report.restoredApprovals.length} 条`);
  for (const approval of report.restoredApprovals) {
    out(`    ${approval.decisionId} ${approval.decision} 补丁 ${approval.patchSha256 || '无'} 复核 ${approval.reviewSha256 || '无'}`);
  }
  out(
    `  历史关联：包内关系 ${report.declaredRelations}→${report.restoredRelations}` +
      `，范围外引用 ${report.declaredExternalRefs}→${report.restoredExternalRefs}`,
  );
  out(`  可执行文件：${report.executableFiles}`);
  if (report.differences.length === 0) out('  差异：无');
  else {
    out(`  差异：${report.differences.length} 项`);
    for (const line of report.differences) out(`    ${line}`);
  }
}

function emitJsonError(cmd: 'verify' | 'restore', code: string, detail: string): void {
  const findings: Finding[] = [{ code, detail }];
  if (cmd === 'verify') {
    out(JSON.stringify({ ok: false, packageDir: '', findings, digest: '' }, null, 2));
  } else {
    out(JSON.stringify({ ok: false, findings, report: null }, null, 2));
  }
}

function main(rawArgv: string[]): void {
  if (rawArgv.length === 0) {
    out(HELP);
    return;
  }
  const firstArg = rawArgv[0];
  if (firstArg === '--help') {
    parseCommandArgs(COMMAND_SPECS.help, rawArgv);
    out(HELP);
    return;
  }
  if (firstArg !== 'export' && firstArg !== 'verify' && firstArg !== 'restore' && firstArg !== 'help') {
    throw new UsageError(`未知命令：${firstArg}`);
  }
  const cmd: CommandName = firstArg;
  const args = parseCommandArgs(COMMAND_SPECS[cmd], rawArgv.slice(1));
  if (cmd === 'help' || args.flags.has('help')) {
    out(HELP);
    return;
  }

  const dataDir = optionalAbs(args, 'data-dir');
  if (dataDir) setHomeOverride(dataDir);

  if (cmd === 'export') {
    const projectId = args.opts.get('project');
    if (!projectId) throw new UsageError('缺少 --project');
    const outDir = need(args, 'out');
    const runId = args.opts.get('run');
    const result = exportBackup({ projectId, runId, outDir });
    const manifest = result.manifest;
    out(`已导出备份包：${result.outDir}`);
    out(`  范围：项目 ${manifest.scope.projectId}，工单 ${manifest.scope.runIds.length} 条`);
    for (const key of Object.keys(manifest.counts).sort()) out(`  ${key}：${manifest.counts[key]}`);
    for (const group of manifest.skipped) out(`  已拒绝 ${group.reason}：${group.count}`);
    out(`  清单摘要：${manifest.digest}`);
    out('  备份含私有资料，只保留本机，不得外发。');
    return;
  }

  if (cmd === 'verify') {
    const packageDir = need(args, 'package');
    const result = verifyPackage(packageDir);
    if (args.flags.has('json')) {
      out(
        JSON.stringify(
          { ok: result.ok, packageDir: result.packageDir, findings: result.findings, digest: result.manifest?.digest ?? '' },
          null,
          2,
        ),
      );
    } else if (result.ok && result.manifest) {
      out(`完整：${result.packageDir}`);
      out(`  范围：项目 ${result.manifest.scope.projectId}，工单 ${result.manifest.scope.runIds.length} 条`);
      out(`  条目：${result.manifest.entries.length}`);
      out(`  清单摘要：${result.manifest.digest}`);
    } else {
      printFindings(result.findings);
    }
    if (!result.ok) proc.exitCode = 1;
    return;
  }

  const packageDir = need(args, 'package');
  const targetDir = need(args, 'target');
  const result = restorePackage({ packageDir, targetDir });
  if (args.flags.has('json')) {
    out(JSON.stringify({ ok: result.ok, findings: result.findings, report: result.report ?? null }, null, 2));
  } else {
    if (result.report) printReport(result.report);
    if (!result.ok) {
      if (result.findings.length > 0) printFindings(result.findings);
      else errOut('不完整：恢复结果与清单存在差异');
    }
  }
  if (!result.ok) proc.exitCode = 1;
}

const rawArgv = proc.argv.slice(2);
const cmdArg = rawArgv[0];
const jsonModeCmd =
  (cmdArg === 'verify' || cmdArg === 'restore') && rawArgv.slice(1).includes('--json') ? cmdArg : undefined;

try {
  main(rawArgv);
} catch (e) {
  const detail = e instanceof Error ? e.message : String(e);
  if (e instanceof UsageError) {
    if (jsonModeCmd) emitJsonError(jsonModeCmd, 'usage', detail);
    else {
      errOut(detail);
      errOut(HELP);
    }
    proc.exitCode = 2;
  } else {
    if (jsonModeCmd) emitJsonError(jsonModeCmd, 'error', detail);
    else errOut(`失败：${detail}`);
    proc.exitCode = 1;
  }
}
