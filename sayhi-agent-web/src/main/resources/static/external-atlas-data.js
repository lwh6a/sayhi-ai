/* 外部工作台动态运行图 · 纯数据规范化与真实性投影层（零 DOM/SVG、零网络、零持久存储）。 */
(function (global) {
  'use strict';

  var STAGE_LABEL = {
    design: '设计',
    develop: '开发',
    review: '复核',
    orchestrate: '调度'
  };

  var VERDICT_LABEL = {
    PASS: '通过',
    FAIL: '未通过',
    BLOCK: '阻断',
    CHANGES_REQUESTED: '需修改'
  };

  var AGENT_KEY_MAP = {
    codex: 'codex',
    hub: 'hub',
    'hub-autonomy': 'hub',
    claude: 'claude',
    'claude code': 'claude',
    'claude-code': 'claude',
    mcode: 'mcode',
    'minimax code': 'mcode',
    'minimax-code': 'mcode',
    agy: 'antigravity',
    antigravity: 'antigravity',
    kimi: 'kimi',
    glm: 'glm'
  };

  var AGENT_LABEL = {
    codex: 'Codex',
    hub: 'Hub 调度',
    claude: 'Claude Code',
    mcode: 'MiniMax Code',
    antigravity: 'Antigravity',
    kimi: 'Kimi',
    glm: 'GLM'
  };

  var STANDARD_LANES = [
    { id: 'workbench', label: '工作台', icon: 'user', tone: 'lilac' },
    { id: 'dispatch', label: '调度', icon: 'hub', tone: 'amber' },
    { id: 'design', label: '设计', icon: 'plan', tone: 'blue' },
    { id: 'develop', label: '开发', icon: 'dev', tone: 'aqua' },
    { id: 'tool', label: '工具', icon: 'tool', tone: 'purple' },
    { id: 'review', label: '复核', icon: 'review', tone: 'mint' }
  ];

  var DISCUSSION_ROLE_DEFS = [
    { id: 'role:product', label: '产品', icon: 'plan', tone: 'blue', re: /^(?:产品(?:经理)?|PM|Product)$/i },
    { id: 'role:backend', label: '后端', icon: 'dev', tone: 'aqua', re: /^(?:后端(?:开发|工程)?|Backend|服务端)$/i },
    { id: 'role:qa', label: 'QA', icon: 'review', tone: 'mint', re: /^(?:QA|质量保障)$/i },
    { id: 'role:frontend', label: '前端', icon: 'dev', tone: 'purple', re: /^(?:前端(?:开发|工程)?|Frontend)$/i }
  ];

  var MARK_REPORT = '@@' + 'REPORT';
  var MARK_EDIT = '@@' + 'EDIT ';
  var MARK_END = '@@' + 'END';

  function str(v) {
    return v === null || v === undefined ? '' : String(v);
  }

  function trimStr(v) {
    return str(v).trim();
  }

  function shortId(v, n) {
    var s = trimStr(v);
    return s ? s.slice(0, n || 12) : '';
  }

  function agentKeyOf(v) {
    var low = trimStr(v).toLowerCase();
    return low ? (AGENT_KEY_MAP[low] || low) : '';
  }

  function agentLabelOf(v) {
    var k = agentKeyOf(v);
    return k ? (AGENT_LABEL[k] || trimStr(v)) : '';
  }

  function stageLabelOf(s) {
    var k = trimStr(s).toLowerCase();
    return STAGE_LABEL[k] || trimStr(s) || '';
  }

  function isQuota5h(code) {
    var up = trimStr(code).toUpperCase();
    return up === 'QUOTA_5H' || up === 'QUOTA_EXHAUSTED';
  }

  function isDesignReadDenied(code) {
    return trimStr(code).toUpperCase() === 'DESIGN_READ_DENIED';
  }

  function isFailState(status) {
    var s = trimStr(status).toLowerCase();
    return s === 'failed' || s === 'error' || s === 'blocked' || s === 'rejected' ||
      s === 'interrupted' || s === 'aborted' || s === 'canceled' || s === 'cancelled';
  }

  function isRunningState(status) {
    var s = trimStr(status).toLowerCase();
    return s === 'running' || s === 'in_progress' || s === 'in-progress' ||
      s === 'active' || s === 'started' || s === 'reviewing' || s === 'created' || s === 'launching' || s === 'queued';
  }

  function isDoneState(status) {
    var s = trimStr(status).toLowerCase();
    return s === 'done' || s === 'completed' || s === 'discussion-complete' ||
      s === 'success' || s === 'succeeded' || s === 'finished' || s === 'approved';
  }

  function parseIsoTime(iso) {
    var s = trimStr(iso);
    if (!s) return null;
    var sub = 0;
    var norm = s;
    var m = s.match(/([T ]\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:?\d{2})?$/i);
    if (m) {
      var frac = (m[2] || '') + '000000000';
      norm = s.slice(0, m.index) + 'T' + m[1].slice(1) + '.' + frac.slice(0, 3) + (m[3] || '');
      sub = Number(frac.slice(3, 9)) || 0;
    }
    var ms = Date.parse(norm);
    if (isNaN(ms)) ms = Date.parse(s);
    if (isNaN(ms)) return null;
    return { ms: ms, sub: sub };
  }

  function compareParsedTime(a, b) {
    if (a && b) {
      if (a.ms !== b.ms) return a.ms < b.ms ? -1 : 1;
      if (a.sub !== b.sub) return a.sub < b.sub ? -1 : 1;
      return 0;
    }
    if (a && !b) return -1;
    if (!a && b) return 1;
    return 0;
  }

  /* 清洗公开文本：严格剔除可能残留的不可见思考标签块与原始变更块标记，不暴露隐藏推理。 */
  function stripHiddenReasoning(raw) {
    var s = trimStr(raw);
    if (!s) return '';
    s = s.replace(/<(?:thinking|think|reasoning|thought|internal_thought)>[\s\S]*?<\/(?:thinking|think|reasoning|thought|internal_thought)>/gi, '');
    return s.trim();
  }

  function extractPublicSummary(raw, isReview) {
    var cleaned = stripHiddenReasoning(raw);
    if (!cleaned) return '';
    var lines = cleaned.split(/\r?\n/);
    var hasMarker = false;
    for (var i = 0; i < lines.length; i += 1) {
      var tr = lines[i].trim();
      if (tr === MARK_REPORT || tr.indexOf(MARK_EDIT) === 0) {
        hasMarker = true;
        break;
      }
    }
    if (hasMarker) {
      var mode = 'none';
      var reportLines = [];
      var editCount = 0;
      for (var j = 0; j < lines.length; j += 1) {
        var t = lines[j].trim();
        if (t === MARK_REPORT) { mode = 'report'; continue; }
        if (t.indexOf(MARK_EDIT) === 0) { mode = 'edit'; editCount += 1; continue; }
        if (t === MARK_END) { mode = 'none'; continue; }
        if (mode === 'report') reportLines.push(lines[j]);
      }
      var rep = reportLines.join('\n').trim();
      if (rep) return rep;
      if (editCount > 0) return '提交了 ' + editCount + ' 处代码变更块。';
    }
    var kept = [];
    for (var k = 0; k < lines.length; k += 1) {
      var ln = lines[k];
      var tl = ln.trim();
      if (!tl && kept.length === 0) continue;
      if (/^[0-9a-f]{40,64}$/i.test(tl)) continue;
      if (/^(?:[a-z0-9_.-]*(?:sha256|hash)|(?:COVERED|FULL_PATCH))\s*[:=\s]/i.test(tl)) continue;
      if (isReview && /^(?:PASS|FAIL|BLOCK|CHANGES_REQUESTED)(?:\s+[0-9a-f]{32,64})?$/i.test(tl) && kept.length === 0 && lines.length > 1) continue;
      kept.push(ln);
    }
    var out = kept.join('\n').trim();
    return out || cleaned;
  }

  function clipText(text, maxLen) {
    var s = trimStr(text).replace(/\s+/g, ' ');
    if (!s) return '';
    return s.length > maxLen ? (s.slice(0, maxLen - 1) + '…') : s;
  }

  /* 严格白名单规范化单条事件，天然剔除 thinking/reasoning/internalThought 等不可见推理字段。 */
  function normalizeTokens(t) {
    if (!t || typeof t !== 'object') {
      return { known: false, total: null, input: null, output: null, cacheRead: 0, cacheCreation: 0, cacheIncluded: false };
    }
    var known = t.known === true && typeof t.total === 'number' && isFinite(t.total) && t.total >= 0;
    if (!known) {
      return { known: false, total: null, input: null, output: null, cacheRead: 0, cacheCreation: 0, cacheIncluded: false };
    }
    var total = Math.round(Number(t.total));
    var input = (typeof t.input === 'number' && isFinite(t.input) && t.input >= 0) ? Math.round(Number(t.input)) : 0;
    var output = (typeof t.output === 'number' && isFinite(t.output) && t.output >= 0) ? Math.round(Number(t.output)) : 0;
    var cacheRead = (typeof t.cacheRead === 'number' && isFinite(t.cacheRead) && t.cacheRead >= 0) ? Math.round(Number(t.cacheRead)) : 0;
    var cacheCreation = (typeof t.cacheCreation === 'number' && isFinite(t.cacheCreation) && t.cacheCreation >= 0) ? Math.round(Number(t.cacheCreation)) : 0;
    return {
      known: true,
      total: total,
      input: input,
      output: output,
      cacheRead: cacheRead,
      cacheCreation: cacheCreation,
      cacheIncluded: t.cacheIncluded === true || (cacheRead + cacheCreation > 0)
    };
  }

  function buildEventUniqueKey(ev, curRunId) {
    var rid = trimStr(ev._runId || ev.runId || curRunId);
    var eid = trimStr(ev.eventId);
    if (eid) return rid + '::id::' + eid;
    var dk = trimStr(ev.dedupKey);
    if (dk) return rid + '::dk::' + dk;
    var nid = trimStr(ev.nativeId);
    if (nid) return rid + '::nid::' + nid + '|' + trimStr(ev.type);
    return rid + '::legacy::' + [
      trimStr(ev.time),
      trimStr(ev.type),
      trimStr(ev.stage),
      agentKeyOf(ev.agent),
      trimStr(ev.sessionId),
      trimStr(ev.attemptId),
      trimStr(ev.source),
      trimStr(ev.title),
      trimStr(ev.body).slice(0, 64)
    ].join('|');
  }

  function sanitizeEvent(raw, seq, curRunId, runTitleMap) {
    if (!raw || typeof raw !== 'object') return null;
    var runId = trimStr(raw._runId || raw.runId || curRunId);
    var type = trimStr(raw.type).toLowerCase() || 'meta';
    var stage = trimStr(raw.stage).toLowerCase();
    var agentRaw = trimStr(raw.agent);
    var agentKey = agentKeyOf(agentRaw);
    var parsedTime = parseIsoTime(raw.time);
    return {
      key: buildEventUniqueKey(raw, curRunId),
      eventId: trimStr(raw.eventId),
      seq: seq,
      runId: runId,
      isChild: !!(runId && curRunId && runId !== curRunId),
      runTitle: trimStr(raw._runTitle || (runTitleMap && runTitleMap[runId]) || ''),
      time: trimStr(raw.time),
      parsedTime: parsedTime,
      ms: parsedTime ? parsedTime.ms : null,
      type: type,
      stage: stage,
      agentRaw: agentRaw,
      agentKey: agentKey,
      agentName: agentLabelOf(agentRaw),
      model: trimStr(raw.model),
      sessionId: trimStr(raw.sessionId),
      nativeSession: raw.nativeSession === true,
      attemptId: trimStr(raw.attemptId),
      provenance: trimStr(raw.provenance).toLowerCase(),
      source: trimStr(raw.source),
      status: trimStr(raw.status).toLowerCase(),
      ok: raw.ok === true ? true : (raw.ok === false ? false : null),
      exitCode: (raw.exitCode === null || raw.exitCode === undefined) ? null : Number(raw.exitCode),
      reasonCode: trimStr(raw.reasonCode),
      title: stripHiddenReasoning(raw.title),
      body: stripHiddenReasoning(raw.body),
      tokens: normalizeTokens(raw.tokens)
    };
  }

  function isReviewPartEvent(ev) {
    if (!ev) return false;
    if (ev.source === 'hub-autonomy' || ev.source === 'codex-dispatch') return false;
    if (ev.source.indexOf('review-part|') === 0) return true;
    return /^分片独立复核\s*\d+\s*\/\s*\d+/.test(ev.title) || /分片独立复核[\s\S]*非审批回执/.test(ev.title);
  }

  function isHubAutoResumeEvent(ev) {
    if (!ev || ev.stage !== 'design' || ev.provenance !== 'live') return false;
    if (ev.source !== 'hub-autonomy' || ev.type !== 'step') return false;
    if (!isDesignReadDenied(ev.reasonCode)) return false;
    if (ev.ok === false || ev.status === 'paused' || isFailState(ev.status)) return false;
    return !/暂停|停止|失败|等待人工|用尽|未开启|paused/i.test(ev.title) && /接续|续跑|恢复|resume/i.test(ev.title + ' ' + ev.body.slice(0, 120));
  }

  function isQuotaFailEvent(ev) {
    if (!ev || ev.provenance === 'import') return false;
    if (ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff') return false;
    if (ev.type !== 'terminal' && ev.type !== 'review') return false;
    if (ev.ok === true || isDoneState(ev.status) || ev.exitCode === 0) return false;
    if (isQuota5h(ev.reasonCode)) return true;
    var head = ev.body.split(/\r?\n/).slice(0, 3).join(' ');
    return /(?:exceeded\s+the\s+5[- ]?hour\s+(?:usage\s+)?quota|5[- ]?hour\s+(?:usage\s+)?quota|五小时限额)/i.test(head);
  }

  function isQuotaSwitchEvent(ev) {
    if (!ev || ev.provenance === 'import') return false;
    var isDisp = ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff';
    if (!isDisp) return false;
    if (ev.ok === false || ev.status === 'paused' || isFailState(ev.status) || /暂停|等待人工|停止|paused/i.test(ev.title)) return false;
    var quotaRe = /(?:五小时|5\s*小时|5h)\s*限额|QUOTA_5H/i;
    var switchRe = /(?:改由|改派|切换|切到|降级(?:为|至|到)|接续|fallback)/i;
    return (isQuota5h(ev.reasonCode) || quotaRe.test(ev.title)) && switchRe.test(ev.title + ' ' + ev.body.slice(0, 120));
  }

  function detectVerdict(ev) {
    if (!ev) return '';
    var lines = ev.body.split(/\r?\n/);
    for (var i = 0; i < lines.length; i += 1) {
      var tr = lines[i].trim();
      if (!tr) continue;
      if (/^[0-9a-f]{40,64}$/i.test(tr) || /^(?:COVERED|FULL_PATCH|[a-z0-9_.-]*(?:sha256|hash))\s*[:=\s]/i.test(tr)) continue;
      var m = /^(CHANGES_REQUESTED|BLOCK|FAIL|PASS)(?:\s+[0-9a-f]{32,64})?(?:$|\s*[:：\-—]|\s*$)/i.exec(tr);
      if (m) return m[1].toUpperCase();
      break;
    }
    var head = ev.title + '\n' + ev.body.slice(0, 200);
    if (/\bCHANGES_REQUESTED\b|需修改/i.test(head)) return 'CHANGES_REQUESTED';
    if (/\bBLOCK\b/i.test(head)) return 'BLOCK';
    if (/\bFAIL\b|未通过|不通过/i.test(head)) return 'FAIL';
    if (/\bPASS\b|复核通过/i.test(ev.title) && !/非审批回执/.test(ev.title)) return 'PASS';
    return '';
  }

  function hasBlockLines(text) {
    var lines = str(text).split(/\r?\n/);
    for (var i = 0; i < lines.length; i += 1) {
      if (/^\s*(?:[-*•]\s*|\d+[.)、]\s*)?BLOCK\s*[:：]\s*\S+/i.test(lines[i])) return true;
    }
    return false;
  }

  function isEventFail(ev) {
    if (!ev) return false;
    if (ev.ok === false) return true;
    if (ev.exitCode !== null && ev.exitCode !== 0) return true;
    if (ev.status && isFailState(ev.status)) return true;
    if (isQuota5h(ev.reasonCode)) return false;
    if (isDesignReadDenied(ev.reasonCode) && ev.type === 'terminal' && ev.source !== 'hub-autonomy' && ev.source !== 'codex-dispatch') return true;
    var code = ev.reasonCode.toLowerCase();
    if (code && /(fail|err|block|abort|timeout|reject|interrupt|cancel)/.test(code)) return true;
    if (ev.ok === true || ev.exitCode === 0 || isDoneState(ev.status)) return false;
    if (ev.type === 'review') {
      var v = detectVerdict(ev);
      if (v === 'FAIL' || v === 'BLOCK' || v === 'CHANGES_REQUESTED' || hasBlockLines(ev.body)) return true;
    }
    if (ev.type === 'terminal') {
      if (/^阶段(?:完成|结束)[：:\s]/.test(ev.title)) return false;
      if (/^阶段(?:未成功|失败|中断|中止|超时)[：:\s]/.test(ev.title)) return true;
      if (/^\s*API Error:/i.test(ev.body)) return true;
    }
    return false;
  }

  function parseRoleFromEvent(ev) {
    if (!ev || /^(?:tool|file|handoff|review)$/.test(ev.type) || /^(?:codex-dispatch|hub-autonomy)$/.test(ev.source)) return '';
    var text = ev.title + ' ' + ev.body.slice(0, 120);
    var m = /角色\s*[=：:]\s*([^\s·|,，;；\n]{1,16})/.exec(text);
    if (m) return trimStr(m[1]);
    if (ev.type !== 'message') return '';
    for (var i = 0; i < 1; i += 1) {
      var p = ev.title.split(/\s*[·|／/—–:：]\s*/)[0].trim().replace(/(?:发言|角色|视角)$/, '');
      for (var d = 0; d < DISCUSSION_ROLE_DEFS.length; d += 1) {
        if (DISCUSSION_ROLE_DEFS[d].re.test(p) && p.length <= 16) return p;
      }
    }
    return '';
  }

  function matchDiscussionRoleId(ev) {
    var roleText = parseRoleFromEvent(ev);
    for (var i = 0; i < DISCUSSION_ROLE_DEFS.length; i += 1) {
      if (DISCUSSION_ROLE_DEFS[i].re.test(roleText)) return DISCUSSION_ROLE_DEFS[i].id;
    }
    return '';
  }

  var PROTO_STEP_RE = /^(?:步骤\s+)?[a-z][a-z0-9_.:/-]*(?:\s*[#(（]\s*\d+\s*[)）]?)?$/i;

  function isThoughtStep(ev) {
    return !!(ev && ev.type === 'step' && /^(?:步骤\s+)?(?:agent_)?(?:thought|thinking|reasoning)(?:[._-][a-z0-9_.-]+)?$/i.test(trimStr(ev.title)));
  }

  function isProtocolStreamNoise(ev, sum, isSpec) {
    if (!ev || ev.type !== 'step' || isSpec || ev.reasonCode || (ev.tokens && ev.tokens.known)) return false;
    if (ev.source === 'hub-autonomy' || ev.source === 'codex-dispatch') return false;
    if (isThoughtStep(ev)) return true;
    if (sum) return false;
    var t = trimStr(ev.title);
    return !t || /^步骤\s+[a-z][a-z0-9_.:/-]*(?:\s*[#(（]\s*\d+\s*[)）]?)?$/i.test(t) ||
      /^(?:agent_[a-z0-9_.:/-]+|user_input|user_message|assistant(?:_[a-z0-9_.:/-]+)?|(?:content_block|message|text|output_text|response|turn|item|step|thread|stream)[._-][a-z0-9_.:/-]+|delta|chunk|ping|heartbeat)$/i.test(t);
  }

  function parseToolCategory(ev) {
    var t = trimStr(ev.title);
    if (!t) return ev.type === 'file' ? '文件变更' : '其他工具';
    var c = t.replace(/^(?:工具|调用|执行工具|tool(?:[_\s-]?(?:call|use|result))?|functions?)\s*[:：.·/\s-]*/i, '').trim() || t;
    var low = c.toLowerCase();
    if (/^(?:read|view|cat|glob|find|ls|list|search|grep|rg|读取|查看|检索|搜索)|\b(?:read_file|view_file|grep|glob)\b/i.test(low)) return '读取与检索';
    if (/^(?:edit|write|patch|apply_patch|replace|modify|create|multi_?edit|编辑|修改|写入|新建|补丁)|\b(?:edit_file|write_file|apply_patch)\b/i.test(low)) return '代码编辑';
    if (/^(?:bash|shell|exec|run|cmd|terminal|command|命令|终端)|\b(?:exec_command|run_command|bash)\b/i.test(low)) return '命令执行';
    if (/^(?:git|diff|status|commit|worktree)/i.test(low)) return '版本与差异';
    if (/^(?:web|fetch|search_web|browse|http|curl|联网|网页)|\b(?:web_search|web_fetch)\b/i.test(low)) return '联网检索';
    if (/^(?:todo|plan|task|agent|subagent|skill|计划|待办)|\b(?:todo_?write|update_plan)\b/i.test(low)) return '任务协同';
    if (ev.type === 'file') return '文件变更';
    var h = c.split(/[\s:：(（·|/]/)[0];
    return /^[a-z0-9_.-]+$/i.test(h) ? '其他工具' : (h.length > 10 ? h.slice(0, 9) + '…' : (h || '工具调用'));
  }

  function extractBriefGoal(brief, fallbackTitle) {
    var b = stripHiddenReasoning(brief);
    if (!b) return trimStr(fallbackTitle) || '未命名工单';
    var lines = b.split(/\r?\n/);
    var kept = [];
    for (var i = 0; i < lines.length; i += 1) {
      var ln = lines[i].trim().replace(/^#+\s*/, '');
      if (!ln) {
        if (kept.length) break;
        continue;
      }
      if (/^[-=*_]{3,}$/.test(ln)) continue;
      kept.push(ln);
      if (kept.join(' ').length >= 140 || kept.length >= 2) break;
    }
    return clipText(kept.join(' '), 160) || trimStr(fallbackTitle) || '未命名工单';
  }

  function parseDiffFiles(diffLines) {
    var files = [];
    var cur = null;
    var totalAdds = 0;
    var totalDels = 0;
    for (var i = 0; i < (diffLines || []).length; i += 1) {
      var l = diffLines[i];
      if (!l) continue;
      var txt = str(l.text);
      if (l.kind === 'meta' && txt.indexOf('diff --git ') === 0) {
        var m = /^diff --git a\/(.+?) b\/(.+)$/.exec(txt);
        cur = { path: m ? m[2] : txt, adds: 0, dels: 0 };
        files.push(cur);
        continue;
      }
      if (l.kind !== 'add' && l.kind !== 'del') continue;
      if (!cur) {
        cur = { path: '（补丁内容）', adds: 0, dels: 0 };
        files.push(cur);
      }
      if (l.kind === 'add') { cur.adds += 1; totalAdds += 1; }
      else if (l.kind === 'del') { cur.dels += 1; totalDels += 1; }
    }
    return {
      files: files,
      fileCount: files.length,
      totalAdds: totalAdds,
      totalDels: totalDels
    };
  }

  function reviewUsageKey(ev) {
    if (!ev || ev.stage !== 'review' || !ev.sessionId || !ev.agentKey) return '';
    return ev.runId + '|' + ev.agentKey + '|' + ev.sessionId;
  }
  /* 依服务端 isCodexMeter/codexMeters：仅 Codex orchestrate hook 或带 eventId 的 codex-meter 导入有效 */
  function isCodexMeterEvent(ev) {
    return !!(ev && ev.type === 'usage' && ev.agentKey === 'codex' && ev.stage === 'orchestrate' &&
      ((ev.provenance === 'hook' && ev.source === 'codex-hook:PostModelRequest') || (ev.provenance === 'import' && ev.source === 'codex-meter' && ev.eventId)));
  }
  function codexMeterKey(ev) {
    return ev.runId + '|' + (ev.eventId ? 'id:' + ev.eventId : 'k:' + ev.time + '|' + ev.attemptId + '|' + ev.sessionId);
  }

  function verbOfEvent(ev, verdict, isQuota, isAutoResume, isDenied, isFail) {
    if (isQuota) return isQuotaSwitchEvent(ev) ? '限额切换' : '5h 限额暂停';
    if (isAutoResume) return '自动接续 1/1';
    if (isDenied) return '只读被拒';
    if (ev.type === 'review' || isReviewPartEvent(ev)) {
      if (isReviewPartEvent(ev)) {
        var pm = /(\d+)\s*\/\s*(\d+)/.exec(ev.title + ' ' + ev.source);
        var pTag = pm ? ('分片 ' + pm[1] + '/' + pm[2]) : '分片复核';
        if (verdict === 'CHANGES_REQUESTED' || verdict === 'BLOCK') return pTag + '退回';
        if (verdict === 'PASS') return pTag + '通过';
        return pTag;
      }
      if (verdict === 'PASS') return '复核通过';
      if (verdict === 'CHANGES_REQUESTED') return '复核退回';
      if (verdict === 'BLOCK') return '复核阻断';
      if (verdict === 'FAIL') return '复核未通过';
      return '独立复核';
    }
    if (ev.type === 'tool') return parseToolCategory(ev);
    if (ev.type === 'file') return '文件变更';
    if (ev.type === 'handoff' || ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy') {
      if (isFail) return '调度异常';
      if (/暂停|paused/i.test(ev.title + ' ' + ev.status)) return '调度暂停';
      if (/退回|返工|修订|重做/i.test(ev.title)) return '派发修订';
      if (/审批|就绪|待人工/i.test(ev.title)) return '提请审批';
      if (/复核|review/i.test(ev.title)) return '派发复核';
      if (/开发|develop/i.test(ev.title)) return '派发开发';
      if (/设计|design/i.test(ev.title)) return '派发设计';
      if ((ev.type === 'handoff' || /派发|交接|启动|开始|dispatch|handoff/i.test(ev.title)) && /^(?:design|develop|review)$/.test(ev.stage)) return '派发' + stageLabelOf(ev.stage);
      return ev.type === 'handoff' ? '交接派发' : '调度推进';
    }
    if (ev.type === 'terminal') {
      if (isFail) return (stageLabelOf(ev.stage) || '执行') + '未成功';
      return (stageLabelOf(ev.stage) || '阶段') + '完成';
    }
    if (ev.type === 'meta') {
      if (/开始|启动|started|launch/i.test(ev.title)) return '启动' + (stageLabelOf(ev.stage) || '阶段');
      if (/创建|新建|created/i.test(ev.title)) return '创建工单';
      if (/完成|结束|completed|finished/i.test(ev.title)) return (stageLabelOf(ev.stage) || '阶段') + '结束';
      var mt = trimStr(ev.title);
      return (!mt || PROTO_STEP_RE.test(mt)) ? '状态记录' : clipText(mt, 10);
    }
    if (ev.type === 'message') {
      var role = parseRoleFromEvent(ev);
      if (role) return role + '发言';
      if (/指令|需求|任务|派发|prompt/i.test(ev.title)) return '下达指令';
      return (stageLabelOf(ev.stage) || '') + '公开回复';
    }
    if (ev.type === 'step') {
      if (isFail) return '步骤异常';
      if (/^(?:步骤\s+)?(?:agent_response|agent_message|assistant|response)/i.test(ev.title)) return (stageLabelOf(ev.stage) || '') + '过程回复';
      if (/^(?:步骤\s+)?(?:user_input|user_message|prompt)/i.test(ev.title)) return '下达指令';
      var stT = trimStr(ev.title).replace(/^步骤\s+/, '');
      return (!stT || PROTO_STEP_RE.test(stT)) ? ((stageLabelOf(ev.stage) || '阶段') + '进展') : clipText(stT, 10);
    }
    return clipText(ev.title, 10) || '事件';
  }

  function buildModel(input) {
    var d = (input && input.detail) || {};
    var aggregate = (input && input.aggregate) || null;
    var rawEvents = (input && input.events) || d.events || [];
    var sit = (input && input.situation) || {};
    var designResume = (input && input.designResume) || null;
    var targetInfo = (input && input.targetInfo) || {};

    var project = d.project || {};
    var run = d.run || {};
    var gate = d.gate || {};
    var review = d.review || {};
    var curRunId = trimStr(run.runId);
    var curProjectId = trimStr(project.projectId);
    var hasAgg = !!(aggregate && ((aggregate.runs && aggregate.runs.length > 1) || (aggregate.warnings && aggregate.warnings.length)));

    var runTitleMap = Object.create(null);
    if (curRunId) runTitleMap[curRunId] = trimStr(run.title) || '主工单';
    if (hasAgg) {
      for (var ri = 0; ri < (aggregate.runs || []).length; ri += 1) {
        var ar = aggregate.runs[ri];
        if (ar && ar.run && ar.run.runId) {
          runTitleMap[ar.run.runId] = trimStr(ar.run.title) || '关联工单';
        }
      }
    }

    /* 1. 幂等去重 + 稳定排序（保留无时间戳旧事件的原始顺序） */
    var seenKeys = Object.create(null);
    var dedupEvents = [];
    for (var i = 0; i < rawEvents.length; i += 1) {
      var clean = sanitizeEvent(rawEvents[i], i, curRunId, runTitleMap);
      if (!clean) continue;
      var prevI = seenKeys[clean.key];
      if (prevI !== undefined) { if (isCodexMeterEvent(clean) && !dedupEvents[prevI].tokens.known && clean.tokens.known) dedupEvents[prevI] = clean; continue; }
      seenKeys[clean.key] = dedupEvents.length;
      dedupEvents.push(clean);
    }

    var withTime = [];
    var withoutTime = [];
    for (var s = 0; s < dedupEvents.length; s += 1) {
      if (dedupEvents[s].parsedTime) withTime.push(dedupEvents[s]);
      else withoutTime.push(dedupEvents[s]);
    }
    withTime.sort(function (a, b) {
      var c = compareParsedTime(a.parsedTime, b.parsedTime);
      if (c !== 0) return c;
      if (a.seq !== b.seq) return a.seq - b.seq;
      return a.key < b.key ? -1 : (a.key > b.key ? 1 : 0);
    });
    var sortedEvents = withTime.concat(withoutTime);

    /* 建立复核用量覆盖索引（同源 terminal 不重复计未上报） */
    var reviewCoverage = Object.create(null);
    for (var rc = 0; rc < sortedEvents.length; rc += 1) {
      if (sortedEvents[rc].type === 'review') {
        var rKey = reviewUsageKey(sortedEvents[rc]);
        if (rKey) reviewCoverage[rKey] = true;
      }
    }

    /* 分离计量事件与执行事件 */
    var usageEvents = [];
    var execEvents = [];
    for (var e = 0; e < sortedEvents.length; e += 1) {
      var ev = sortedEvents[e];
      if (ev.type === 'usage') { if (isCodexMeterEvent(ev)) usageEvents.push(ev); }
      else execEvents.push(ev);
    }

    /* 2. 判断是否纯讨论单并构建动态列 */
    var patchArtifacts = [];
    var artifacts = d.artifacts || [];
    for (var ai = 0; ai < artifacts.length; ai += 1) {
      if (artifacts[ai] && artifacts[ai].kind === 'patch') patchArtifacts.push(artifacts[ai]);
    }
    var diffParsed = parseDiffFiles(d.diff || []);
    var hasRegisteredPatch = !!(trimStr(gate.patchSha256) || diffParsed.fileCount > 0 || patchArtifacts.length > 0);
    var engRe = /^(?:design|develop|review)$/i, msgRoles = Object.create(null), hasDevelopEv = engRe.test(trimStr(run.currentStage)) || (d.stages || []).some(function (s) { return engRe.test(trimStr(s && s.stage)); });
    var detectedDiscussionRoles = Object.create(null);
    var discussionRoleCount = 0;
    for (var de = 0; de < execEvents.length; de += 1) {
      ev = execEvents[de]; var drId = matchDiscussionRoleId(ev);
      if (engRe.test(ev.stage) || ev.type === 'review' || isReviewPartEvent(ev)) hasDevelopEv = true;
      if (drId) {
        detectedDiscussionRoles[drId] = true;
        if (ev.type === 'message' && !msgRoles[drId]) { msgRoles[drId] = 1; discussionRoleCount += 1; }
      }
    }
    var isDiscussion = trimStr(run.state).toLowerCase() === 'discussion-complete' ||
      (!hasRegisteredPatch && !hasDevelopEv && discussionRoleCount >= 2);

    var lanes = [];
    var laneIndexById = Object.create(null);
    if (isDiscussion) {
      var hasWb = false;
      var hasDisp = false;
      var hasTool = false;
      var hasOtherDiscuss = false;
      for (var dl = 0; dl < execEvents.length; dl += 1) {
        var evd = execEvents[dl];
        if (evd.type === 'tool' || evd.type === 'file') hasTool = true;
        else if (evd.source === 'codex-dispatch' || evd.source === 'hub-autonomy' || evd.type === 'handoff') hasDisp = true;
        else if (evd.type === 'meta' && !matchDiscussionRoleId(evd)) hasWb = true;
        else if (!matchDiscussionRoleId(evd) && !isProtocolStreamNoise(evd, extractPublicSummary(evd.body, false), isEventFail(evd))) hasOtherDiscuss = true;
      }
      if (hasWb || (d.decisions && d.decisions.length)) lanes.push({ id: 'workbench', label: '工作台', icon: 'user', tone: 'lilac' });
      if (hasDisp) lanes.push({ id: 'dispatch', label: '调度', icon: 'hub', tone: 'amber' });
      for (var dr = 0; dr < DISCUSSION_ROLE_DEFS.length; dr += 1) {
        if (detectedDiscussionRoles[DISCUSSION_ROLE_DEFS[dr].id]) {
          lanes.push({
            id: DISCUSSION_ROLE_DEFS[dr].id,
            label: DISCUSSION_ROLE_DEFS[dr].label,
            icon: DISCUSSION_ROLE_DEFS[dr].icon,
            tone: DISCUSSION_ROLE_DEFS[dr].tone
          });
        }
      }
      if (hasOtherDiscuss || lanes.length === 0) {
        lanes.push({ id: 'design', label: '讨论', icon: 'plan', tone: 'blue' });
      }
      if (hasTool) lanes.push({ id: 'tool', label: '工具', icon: 'tool', tone: 'purple' });
    } else {
      for (var sl = 0; sl < STANDARD_LANES.length; sl += 1) {
        lanes.push(Object.assign({}, STANDARD_LANES[sl]));
      }
    }
    for (var li = 0; li < lanes.length; li += 1) {
      laneIndexById[lanes[li].id] = li;
    }

    function resolveLaneId(ev) {
      if (isDiscussion) {
        if (ev.type === 'tool' || ev.type === 'file') return laneIndexById.tool !== undefined ? 'tool' : lanes[lanes.length - 1].id;
        if (ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff') {
          return laneIndexById.dispatch !== undefined ? 'dispatch' : lanes[0].id;
        }
        var roleId = matchDiscussionRoleId(ev);
        if (roleId && laneIndexById[roleId] !== undefined) return roleId;
        if (ev.type === 'meta' && laneIndexById.workbench !== undefined) return 'workbench';
        return laneIndexById.design !== undefined ? 'design' : lanes[lanes.length - 1].id;
      }
      if (ev.type === 'tool' || ev.type === 'file') return 'tool';
      if (ev.type === 'review' || isReviewPartEvent(ev) || ev.stage === 'review') {
        if (ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff') return 'dispatch';
        return 'review';
      }
      if (ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff' || ev.stage === 'orchestrate') {
        return 'dispatch';
      }
      if (ev.stage === 'design') return 'design';
      if (ev.stage === 'develop') return 'develop';
      if (ev.type === 'meta') return 'workbench';
      return 'develop';
    }

    /* 3. 生成只读时间线步骤节点（含真实审批决定与待人工里程碑） */
    var stageByAttempt = Object.create(null);
    var stages = d.stages || [];
    for (var stIdx = 0; stIdx < stages.length; stIdx += 1) {
      var stObj = stages[stIdx];
      if (stObj && stObj.attemptId) stageByAttempt[trimStr(stObj.attemptId)] = stObj;
    }

    var runStateMap = Object.create(null);
    if (curRunId) runStateMap[curRunId] = trimStr(run.state).toLowerCase();
    if (hasAgg) (aggregate.runs || []).forEach(function (r) { if (r && r.run && r.run.runId) runStateMap[trimStr(r.run.runId)] = trimStr(r.run.state).toLowerCase(); });

    var nFlags = [], closedAtt = Object.create(null), closeByLane = Object.create(null);
    for (var mx = 0; mx < execEvents.length; mx += 1) {
      var evm = execEvents[mx], mL = resolveLaneId(evm), mRP = isReviewPartEvent(evm);
      var mSt = (!evm.isChild && evm.attemptId) ? stageByAttempt[evm.attemptId] : null;
      var mAg = evm.agentKey || (mSt ? agentKeyOf(mSt.client) : '');
      var mSum = (evm.type === 'step' && !isThoughtStep(evm)) ? extractPublicSummary(evm.body, mRP) : '';
      var mSp = mRP || isEventFail(evm) || evm.status === 'paused';
      var mN = isProtocolStreamNoise(evm, mSum, mSp);
      nFlags.push({ laneId: mL, effAgent: mAg, isNoise: mN });
      if (!mN && (/^(?:terminal|review|message)$/.test(evm.type) || (evm.type === 'step' && (!!mSum || mSp)) ||
          (mL === 'dispatch' && (evm.type === 'handoff' || evm.source === 'codex-dispatch' || evm.source === 'hub-autonomy')))) {
        if (evm.attemptId && (evm.type === 'terminal' || (evm.type === 'review' && !mRP))) closedAtt[evm.runId + '|' + mL + '|' + evm.attemptId] = true;
        var ck = evm.runId + '|' + mL;
        (closeByLane[ck] = closeByLane[ck] || []).push({ idx: mx, stage: evm.stage, attemptId: evm.attemptId, sessionId: evm.sessionId, effAgent: mAg });
      }
    }
    var omittedStreamCount = 0, unclosed = Object.create(null), noiseKeep = Object.create(null);
    for (var nx = 0; nx < execEvents.length; nx += 1) {
      var nf = nFlags[nx], nev = execEvents[nx];
      if (!nf.isNoise) continue;
      var closed = !!(nev.attemptId && closedAtt[nev.runId + '|' + nf.laneId + '|' + nev.attemptId]);
      if (!closed) {
        var cl = closeByLane[nev.runId + '|' + nf.laneId] || [];
        for (var ci = 0; ci < cl.length; ci += 1) {
          var co = cl[ci], sameA = !!(nev.attemptId && co.attemptId === nev.attemptId);
          if (co.idx <= nx || (nev.attemptId && co.attemptId && !sameA)) continue;
          if (!nev.attemptId && nev.sessionId && co.sessionId && nev.sessionId !== co.sessionId) continue;
          if (!sameA && ((nev.stage && co.stage && nev.stage !== co.stage) || (nf.effAgent && co.effAgent && nf.effAgent !== co.effAgent))) continue;
          closed = true; break;
        }
      }
      if (closed) { omittedStreamCount += 1; continue; }
      var gk = nev.runId + '|' + nf.laneId + '|' + nev.stage + '|' + (nev.attemptId ? ('a:' + nev.attemptId) : ('s:' + nev.sessionId + '|' + nf.effAgent));
      var g0 = unclosed[gk] || (unclosed[gk] = { count: 0, lastIdx: nx });
      g0.count += 1; g0.lastIdx = nx;
    }
    Object.keys(unclosed).forEach(function (k) {
      noiseKeep[unclosed[k].lastIdx] = unclosed[k].count;
      omittedStreamCount += Math.max(0, unclosed[k].count - 1);
    });

    var steps = [];
    for (var x = 0; x < execEvents.length; x += 1) {
      var evx = execEvents[x];
      var mergedCount = nFlags[x].isNoise ? (noiseKeep[x] || 0) : 0;
      if (nFlags[x].isNoise && !mergedCount) continue;
      var laneId = nFlags[x].laneId;
      var laneIdx = laneIndexById[laneId] !== undefined ? laneIndexById[laneId] : 0;
      var verdict = (evx.type === 'review' || isReviewPartEvent(evx)) ? detectVerdict(evx) : '';
      var isReviewPart = isReviewPartEvent(evx);
      var isQuota = isQuotaFailEvent(evx) || isQuotaSwitchEvent(evx);
      var isAutoResume = isHubAutoResumeEvent(evx);
      var isDenied = isDesignReadDenied(evx.reasonCode) && evx.type === 'terminal' && !isAutoResume;
      var isFail = !isQuota && isEventFail(evx);
      var isReturn = !!(verdict === 'CHANGES_REQUESTED' || verdict === 'BLOCK' || (evx.type === 'review' && verdict === 'FAIL'));
      var isPaused = evx.status === 'paused' || (/暂停/.test(evx.title) && evx.source === 'hub-autonomy');
      var isSuccess = !isFail && !isQuota && !isReturn && !isDenied && !isPaused && (
        (evx.type === 'review' && verdict === 'PASS' && !isReviewPart) ||
        (evx.type === 'terminal' && (evx.ok === true || evx.exitCode === 0 || isDoneState(evx.status) || /^阶段(?:完成|结束)/.test(evx.title)))
      );

      var stMeta = (!evx.isChild && evx.attemptId) ? stageByAttempt[evx.attemptId] : null;
      var modelName = evx.model || (stMeta && trimStr(stMeta.model)) || '';
      var actorName = evx.agentName || (evx.source === 'hub-autonomy' ? 'Hub 调度' : (evx.source === 'codex-dispatch' ? 'Codex' : (stMeta && agentLabelOf(stMeta.client)) || '工作台'));
      var roleName = parseRoleFromEvent(evx) || (evx.stage ? stageLabelOf(evx.stage) : lanes[laneIdx].label);

      var isMetered = evx.type === 'terminal' || evx.type === 'review';
      var coveredByRev = evx.type === 'terminal' && !evx.tokens.known && !!reviewCoverage[reviewUsageKey(evx)];
      var usageStatus = evx.tokens.known ? 'reported' : (isMetered && !coveredByRev ? 'unreported' : 'not_applicable');

      var statusKind = 'normal';
      if (isReturn) statusKind = 'return';
      else if (isQuota) statusKind = 'quota';
      else if (isFail || isDenied) statusKind = 'fail';
      else if (isPaused) statusKind = 'paused';
      else if (isAutoResume) statusKind = 'resume';
      else if (isSuccess) statusKind = 'done';

      var summaryText = isThoughtStep(evx) ? '' : extractPublicSummary(evx.body, evx.type === 'review' || isReviewPart);
      var isMergedRunning = false, verbTxt, stepTitle;
      if (mergedCount > 0) {
        var stFin = !!(stMeta && (isDoneState(stMeta.status) || isFailState(stMeta.status)));
        var runAct = evx.isChild ? isRunningState(runStateMap[evx.runId]) : (sit.tone === 'run' || isRunningState(runStateMap[evx.runId]));
        isMergedRunning = !stFin && (!!(stMeta && isRunningState(stMeta.status)) ||
          (runAct && (!evx.stage || !trimStr(run.currentStage) || evx.stage === trimStr(run.currentStage).toLowerCase() || evx.isChild)));
        var sLbl = stageLabelOf(evx.stage) || (lanes[laneIdx] ? lanes[laneIdx].label : '阶段');
        verbTxt = sLbl + (isMergedRunning ? '执行中' : '过程记录');
        stepTitle = sLbl + (isMergedRunning ? '正在执行' : '流式记录') + '（已归并 ' + mergedCount + ' 条协议分片）';
        summaryText = (isMergedRunning ? '阶段正在输出' : '未记录终态正文') + '，已归并 ' + mergedCount + ' 条空协议分片，完整记录见原文本时间线。';
      } else {
        verbTxt = verbOfEvent(evx, verdict, isQuota, isAutoResume, isDenied, isFail);
        stepTitle = (evx.type === 'step' && PROTO_STEP_RE.test(evx.title)) ? verbTxt : (evx.title || verbTxt);
      }
      var isGroupableTool = (evx.type === 'tool' || evx.type === 'file') && !isFail && !isQuota && !isPaused;
      steps.push({
        index: steps.length,
        id: 'step:' + evx.key,
        eventKey: evx.key,
        kind: 'event',
        laneId: laneId,
        laneIndex: laneIdx,
        time: evx.time,
        parsedTime: evx.parsedTime,
        ms: evx.ms,
        runId: evx.runId,
        isChild: evx.isChild,
        runTitle: evx.runTitle,
        stage: evx.stage,
        type: evx.type,
        verb: verbTxt,
        actor: actorName,
        agentKey: evx.agentKey,
        role: roleName,
        model: modelName,
        title: stepTitle,
        summary: summaryText,
        shortSummary: clipText(summaryText || stepTitle, 110),
        toolCategory: (evx.type === 'tool' || evx.type === 'file') ? parseToolCategory(evx) : '',
        verdict: verdict,
        isReviewPart: isReviewPart,
        statusKind: statusKind,
        isAnomaly: isFail || isQuota || isReturn || isDenied || isPaused,
        isReturn: isReturn,
        isQuota: isQuota,
        isAutoResume: isAutoResume,
        isDenied: isDenied,
        isFail: isFail,
        isSuccess: isSuccess,
        isApproval: false,
        isLiveActive: false,
        isRunningStream: isMergedRunning,
        streamMergedCount: mergedCount,
        isGroupable: isGroupableTool,
        tokens: evx.tokens,
        usageStatus: usageStatus,
        coveredByReview: coveredByRev,
        tech: {
          eventId: evx.eventId || '-',
          stage: evx.stage || '-',
          type: evx.type || '-',
          attemptId: evx.attemptId || '-',
          sessionId: evx.sessionId || '',
          provenance: evx.provenance || '-',
          source: evx.source || '-',
          exitCode: evx.exitCode,
          reasonCode: evx.reasonCode || ''
        }
      });
    }

    /* 注入真实人工审批留痕节点（按真实时间落位，严格区分于独立复核） */
    var decisions = d.decisions || [];
    var wbLaneIdx = laneIndexById.workbench !== undefined ? laneIndexById.workbench : 0;
    var wbLaneId = lanes[wbLaneIdx] ? lanes[wbLaneIdx].id : 'workbench';
    for (var di = 0; di < decisions.length; di += 1) {
      var dec = decisions[di];
      if (!dec) continue;
      var dParsed = parseIsoTime(dec.createdAt);
      var isApprove = dec.decision === 'approve';
      var decStep = {
        index: 0,
        id: 'decision:' + trimStr(dec.decisionId || (dec.createdAt + '|' + dec.decision + '|' + di)),
        eventKey: 'decision:' + trimStr(dec.decisionId || di),
        kind: 'decision',
        laneId: wbLaneId,
        laneIndex: wbLaneIdx,
        time: trimStr(dec.createdAt),
        parsedTime: dParsed,
        ms: dParsed ? dParsed.ms : null,
        runId: curRunId,
        isChild: false,
        runTitle: trimStr(run.title),
        stage: 'approval',
        type: 'decision',
        verb: isApprove ? '人工同意' : '人工驳回',
        actor: '本人审批',
        agentKey: '',
        role: '人工审批',
        model: '',
        title: (isApprove ? '本人同意当前补丁' : '本人驳回当前补丁') + (dec.valid ? '' : '（已失效）'),
        summary: trimStr(dec.note) || (isApprove ? '已记录本人外部同意意见（不自动合并/推送）。' : '已记录本人外部驳回意见。'),
        shortSummary: clipText(trimStr(dec.note) || (isApprove ? '已记录本人同意意见' : '已记录本人驳回意见'), 100),
        toolCategory: '',
        verdict: '',
        isReviewPart: false,
        statusKind: isApprove ? 'done' : 'fail',
        isAnomaly: !isApprove,
        isReturn: false,
        isQuota: false,
        isAutoResume: false,
        isDenied: false,
        isFail: !isApprove,
        isSuccess: isApprove && dec.valid === true,
        isApproval: true,
        decisionValid: dec.valid === true,
        decisionType: dec.decision,
        isLiveActive: false,
        isGroupable: false,
        tokens: normalizeTokens(null),
        usageStatus: 'not_applicable',
        coveredByReview: false,
        tech: {
          eventId: trimStr(dec.decisionId) || '-',
          stage: 'approval',
          type: 'decision',
          attemptId: '-',
          sessionId: '',
          provenance: 'human',
          source: 'external-approval',
          exitCode: null,
          reasonCode: dec.valid ? 'VALID' : 'SUPERSEDED',
          patchSha256: trimStr(dec.patchSha256),
          reviewSha256: trimStr(dec.reviewSha256)
        }
      };
      /* 按真实时间插入，若无时间则追加末尾 */
      if (dParsed) {
        var insertAt = steps.length;
        for (var ins = 0; ins < steps.length; ins += 1) {
          if (steps[ins].parsedTime && compareParsedTime(dParsed, steps[ins].parsedTime) < 0) {
            insertAt = ins;
            break;
          }
        }
        steps.splice(insertAt, 0, decStep);
      } else {
        steps.push(decStep);
      }
    }

    /* 当前真实的待人工审批里程碑（不伪造时间戳，仅反映当前真实审批门控） */
    if (sit.gateReady && !sit.decided) {
      steps.push({
        index: 0,
        id: 'gate:awaiting:' + curRunId + ':' + shortId(gate.patchSha256, 8),
        eventKey: 'gate:awaiting',
        kind: 'awaiting_approval',
        laneId: wbLaneId,
        laneIndex: wbLaneIdx,
        time: '',
        parsedTime: null,
        ms: null,
        runId: curRunId,
        isChild: false,
        runTitle: trimStr(run.title),
        stage: 'approval',
        type: 'approval_gate',
        verb: '待人工审批',
        actor: '本人审批',
        agentKey: '',
        role: '人工审批',
        model: '',
        title: '补丁与独立复核已就绪，等待本人确认',
        summary: trimStr(gate.summary) || '请核对代码改动与独立复核结论后在下方审批区确认。',
        shortSummary: '补丁与独立复核已就绪，等待本人审批',
        toolCategory: '',
        verdict: '',
        isReviewPart: false,
        statusKind: 'approval',
        isAnomaly: false,
        isReturn: false,
        isQuota: false,
        isAutoResume: false,
        isDenied: false,
        isFail: false,
        isSuccess: false,
        isApproval: true,
        isLiveActive: false,
        isGroupable: false,
        tokens: normalizeTokens(null),
        usageStatus: 'not_applicable',
        coveredByReview: false,
        tech: {
          eventId: '-',
          stage: 'approval',
          type: 'gate_ready',
          attemptId: '-',
          sessionId: '',
          provenance: 'gate',
          source: 'external-gate',
          exitCode: null,
          reasonCode: 'AWAITING_USER',
          patchSha256: trimStr(gate.patchSha256),
          reviewSha256: trimStr(gate.reviewSha256)
        }
      });
    }

    /* 重编索引并标注运行中活跃步骤 */
    var isLive = sit.tone === 'run';
    for (var idx = 0; idx < steps.length; idx += 1) {
      steps[idx].index = idx;
      steps[idx].isLiveActive = !!steps[idx].isRunningStream;
    }
    if (isLive && steps.length > 0) {
      steps[steps.length - 1].isLiveActive = true;
    }

    /* 4. 检测真实回路（复核退回、限额切换、只读被拒接续、同阶段重试） */
    var loops = [];
    for (var l = 0; l < steps.length; l += 1) {
      var stL = steps[l];
      var isRej = stL.kind === 'decision' && stL.isFail, isQ = stL.isQuota && stL.verb === '5h 限额暂停';
      if (!stL.isReturn && !isRej && !isQ && !stL.isDenied) continue;
      for (var nxt = l + 1; nxt < steps.length; nxt += 1) {
        var c = steps[nxt];
        if (c.runId !== stL.runId || c.statusKind === 'paused') continue;
        if ((stL.isReturn || isRej) && (c.laneId === 'develop' || (c.laneId === 'dispatch' && !c.isFail && /派发开发|修订|重做|develop/i.test(c.verb + c.title)))) {
          loops.push({ fromIndex: l, toIndex: nxt, label: isRej ? '人工驳回' : '复核退回', kind: isRej ? 'reject' : 'return' });
          break;
        }
        if (isQ && ((c.isQuota && c.verb === '限额切换') || (!c.isQuota && c.laneId !== 'dispatch' && c.stage && c.stage === stL.stage && c.agentKey && stL.agentKey && c.agentKey !== stL.agentKey))) {
          loops.push({ fromIndex: l, toIndex: nxt, label: '限额切换', kind: 'quota' });
          break;
        }
        if (stL.isDenied && c.isAutoResume) {
          loops.push({ fromIndex: l, toIndex: nxt, label: '接续 1/1', kind: 'resume' });
          break;
        }
      }
    }

    /* 5. 补丁登记时间锚点（防历史回放剧透） */
    var gs = trimStr(gate.patchSha256), pool = gs ? patchArtifacts.filter(function (a) { return trimStr(a.sha256) === gs; }) : [];
    var latestPatchArtifact = (pool.length ? pool : patchArtifacts).reduce(function (best, a) {
      if (!best) return a;
      var pt = parseIsoTime(a.createdAt), bt = parseIsoTime(best.createdAt);
      return (pt ? (!bt || compareParsedTime(pt, bt) >= 0) : !bt) ? a : best;
    }, null);
    var patchCreatedAt = latestPatchArtifact ? trimStr(latestPatchArtifact.createdAt) : '';
    var patchParsedTime = parseIsoTime(patchCreatedAt);
    var patchIntroducedAtStep = -1;
    var patchTimingMode = 'unregistered';
    if (hasRegisteredPatch) {
      if (steps.length === 0) {
        patchIntroducedAtStep = 0;
        patchTimingMode = 'whole_ticket';
      } else if (patchParsedTime) {
        patchTimingMode = 'artifact_time';
        var firstAtOrAfter = -1;
        var lastDevBefore = -1;
        for (var pi = 0; pi < steps.length; pi += 1) {
          var stp = steps[pi];
          if (stp.parsedTime) {
            if (!stp.isChild && compareParsedTime(stp.parsedTime, patchParsedTime) <= 0 &&
                stp.stage === 'develop' && (stp.type === 'terminal' || stp.type === 'file')) {
              lastDevBefore = pi;
            }
            if (firstAtOrAfter < 0 && compareParsedTime(stp.parsedTime, patchParsedTime) >= 0) {
              firstAtOrAfter = pi;
            }
          }
        }
        if (firstAtOrAfter >= 0) patchIntroducedAtStep = firstAtOrAfter;
        else if (lastDevBefore >= 0) patchIntroducedAtStep = lastDevBefore;
        else patchIntroducedAtStep = steps.length - 1;
      } else {
        patchTimingMode = 'whole_ticket';
        var lastDevTerm = -1;
        for (var pd = steps.length - 1; pd >= 0; pd -= 1) {
          if (!steps[pd].isChild && steps[pd].stage === 'develop' && (steps[pd].type === 'terminal' || steps[pd].type === 'file')) {
            lastDevTerm = pd;
            break;
          }
        }
        patchIntroducedAtStep = lastDevTerm >= 0 ? lastDevTerm : (steps.length - 1);
      }
    }

    var patchInfo = {
      registered: hasRegisteredPatch,
      patchSha256: trimStr(gate.patchSha256 || (latestPatchArtifact && latestPatchArtifact.sha256)),
      shortPatch: shortId(gate.patchSha256 || (latestPatchArtifact && latestPatchArtifact.sha256), 12),
      label: trimStr(latestPatchArtifact && latestPatchArtifact.label) || (hasRegisteredPatch ? '开发补丁' : ''),
      createdAt: patchCreatedAt,
      introducedAtStep: patchIntroducedAtStep,
      timingMode: patchTimingMode,
      files: diffParsed.files,
      fileCount: diffParsed.fileCount,
      totalAdds: diffParsed.totalAdds,
      totalDels: diffParsed.totalDels,
      summary: trimStr(targetInfo.patchSummary) || (hasRegisteredPatch ? (diffParsed.fileCount + ' 个文件') : '补丁未登记')
    };

    /* 6. 关联子单与回执独立核对（子单无回执绝不冒充主单通过） */
    var relatedRuns = [];
    if (hasAgg) {
      for (var rr = 0; rr < (aggregate.runs || []).length; rr += 1) {
        var rItem = aggregate.runs[rr];
        if (!rItem || !rItem.run) continue;
        var rRun = rItem.run;
        var rGate = rItem.gate || {};
        var isMain = trimStr(rRun.runId) === curRunId;
        var rState = trimStr(rRun.state).toLowerCase();
        var hasValidReceipt = !!(rGate.reviewSha256 || rGate.ready || rState === 'approved' || rState === 'rejected');
        var receiptStatus = isMain
          ? (review && review.present ? ('复核' + (VERDICT_LABEL[trimStr(review.verdict).toUpperCase()] || review.verdict)) : (hasRegisteredPatch ? '待有效复核回执' : '无补丁'))
          : (hasValidReceipt ? (rState === 'approved' ? '原单已同意' : (rState === 'rejected' ? '原单已驳回' : (rGate.ready ? '有回执 · 待原单审批' : '有复核回执'))) : '无回执 · 不冒充主单通过');
        relatedRuns.push({
          runId: trimStr(rRun.runId),
          shortRunId: shortId(rRun.runId, 10),
          title: trimStr(rRun.title) || '未命名任务',
          state: rState,
          currentStage: trimStr(rRun.currentStage),
          isMain: isMain,
          hasValidReceipt: hasValidReceipt,
          receiptStatus: receiptStatus,
          gateReady: !!(rGate.ready && rState !== 'approved' && rState !== 'rejected'),
          url: trimStr(rItem.url)
        });
      }
    }

    /* 7. 整单用量汇总（区分已知与未上报，缓存计入总量不重复累加，区分 Codex 调度与执行小计） */
    var wholeUsage = computeWholeUsage(d, aggregate, sortedEvents, reviewCoverage);

    /* 8. 异常步索引与审批步索引 */
    var anomalyIndices = [];
    var approvalIndices = [];
    for (var ai2 = 0; ai2 < steps.length; ai2 += 1) {
      if (steps[ai2].isAnomaly) anomalyIndices.push(ai2);
      if (steps[ai2].isApproval) approvalIndices.push(ai2);
    }

    /* 9. 阶段耗时原始数据（严格来自真实时间戳，不编造时长） */
    var stageTimings = computeStageTimings(d, steps, isDiscussion, lanes);

    /* 10. 复核过程与审批留痕元数据 */
    var reviewSummary = {
      present: !!(review && review.present),
      verdict: trimStr(review && review.verdict).toUpperCase(),
      verdictLabel: review && review.present ? (VERDICT_LABEL[trimStr(review.verdict).toUpperCase()] || trimStr(review.verdict)) : '',
      model: trimStr(review && review.model),
      source: trimStr(review && review.source),
      blocking: Number((review && review.blocking) || 0),
      receivedAt: trimStr(review && review.receivedAt),
      patchSha256: trimStr(review && review.patchSha256),
      unconfirmedChildren: relatedRuns.filter(function (x) { return !x.isMain && !x.hasValidReceipt; }).length
    };

    var approvalSummary = {
      gateReady: !!(sit.gateReady && !sit.decided),
      decided: sit.decided ? {
        decision: sit.decided.decision,
        note: trimStr(sit.decided.note),
        createdAt: trimStr(sit.decided.createdAt),
        patchSha256: trimStr(sit.decided.patchSha256),
        reviewSha256: trimStr(sit.decided.reviewSha256)
      } : null,
      isDiscussion: isDiscussion,
      problems: (gate.problems || []).map(function (p) { return trimStr(p); }).filter(Boolean),
      decisions: decisions.map(function (dec) {
        return {
          decisionId: trimStr(dec.decisionId),
          decision: trimStr(dec.decision),
          valid: dec.valid === true,
          note: trimStr(dec.note),
          patchSha256: trimStr(dec.patchSha256),
          reviewSha256: trimStr(dec.reviewSha256),
          createdAt: trimStr(dec.createdAt)
        };
      })
    };

    /* 结构化签名用于增量轮询防抖，避免无变化重绘 */
    var sigParts = [
      trimStr(input && input.scopeKey), curProjectId, curRunId, trimStr(run.state), !!(d.archive && d.archive.archived), trimStr(sit.stateLabel), trimStr(sit.tone), trimStr(sit.statusDesc),
      steps.length,
      omittedStreamCount,
      steps.length ? steps[steps.length - 1].id : '',
      steps.length ? steps[steps.length - 1].statusKind : '',
      usageEvents.length,
      wholeUsage.executionTotal, wholeUsage.schedulingTotal, wholeUsage.unreportedCount,
      patchInfo.shortPatch, patchInfo.fileCount, patchInfo.totalAdds, patchInfo.totalDels,
      loops.length, wholeUsage.byAgent.length, wholeUsage.scope, reviewSummary.verdict, reviewSummary.blocking, reviewSummary.unconfirmedChildren,
      approvalSummary.gateReady, approvalSummary.decisions.length, sit.decided ? sit.decided.decision : '',
      relatedRuns.map(function (r) { return [r.runId, r.state, r.hasValidReceipt, r.gateReady, r.receiptStatus]; }),
      designResume ? designResume.dispatchBadge : '', trimStr(run.title), wholeUsage.executionCache, wholeUsage.schedulingCache, wholeUsage.latestReceiptAt || '', reviewSummary.present
    ];

    return {
      scopeKey: trimStr(input && input.scopeKey) || (curProjectId + '::' + curRunId),
      signature: JSON.stringify(sigParts),
      projectId: curProjectId,
      projectLabel: trimStr(targetInfo.projectLabel) || trimStr(project.name || project.projectId) || '未命名项目',
      runId: curRunId,
      shortRunId: shortId(curRunId, 12),
      parentRunId: trimStr(run.parentRunId),
      title: trimStr(run.title) || '未命名工单',
      goal: extractBriefGoal(d.brief, run.title),
      brief: stripHiddenReasoning(d.brief),
      isLive: isLive,
      isDiscussion: isDiscussion,
      isArchived: trimStr(run.state).toLowerCase() === 'archived' || !!(d.archive && d.archive.archived),
      statusLabel: trimStr(sit.stateLabel) || trimStr(run.state) || '未知',
      statusTone: trimStr(sit.tone) || 'handoff',
      statusDesc: trimStr(sit.statusDesc) || '',
      hasAggregate: hasAgg,
      relatedRuns: relatedRuns,
      lanes: lanes,
      steps: steps,
      usageEvents: usageEvents,
      loops: loops,
      anomalyIndices: anomalyIndices,
      approvalIndices: approvalIndices,
      patch: patchInfo,
      wholeUsage: wholeUsage,
      stageTimings: stageTimings,
      reviewSummary: reviewSummary,
      approvalSummary: approvalSummary,
      designResume: designResume,
      dispatcherLabel: detectDispatcherLabel(d, steps, hasAgg)
    };
  }

  function detectDispatcherLabel(d, steps, hasAgg) {
    if (d && d.autonomy && d.autonomy.present) return 'Hub 自动调度';
    for (var i = 0; i < steps.length; i += 1) {
      if (steps[i].tech && steps[i].tech.source === 'hub-autonomy') return 'Hub 自动调度';
      if (steps[i].tech && steps[i].tech.source === 'codex-dispatch') return 'Codex 调度';
    }
    return hasAgg ? '主/子单协调调度' : '工作台调度';
  }

  function computeWholeUsage(d, aggregate, sortedEvents, reviewCoverage) {
    var hasAggUsage = !!(aggregate && aggregate.usage && ((aggregate.runs && aggregate.runs.length > 1) || (aggregate.warnings && aggregate.warnings.length)));
    var ledger = hasAggUsage
      ? (aggregate && aggregate.usage && aggregate.usage.ledger)
      : (d && d.usage && d.usage.ledger);
    if (ledger && ledger.execution && ledger.scheduling) {
      var lExec = ledger.execution;
      var lSched = ledger.scheduling;
      var lExecKnown = lExec.status === 'KNOWN' || lExec.status === 'REPORTED_ZERO';
      var lSchedKnown = lSched.status === 'KNOWN' || lSched.status === 'REPORTED_ZERO';
      var lExecTotal = lExecKnown ? Math.round(Number(lExec.totalTokens || 0)) : 0;
      var lSchedTotal = lSchedKnown ? Math.round(Number(lSched.totalTokens || 0)) : 0;
      var lExecRows = Number(lExec.knownCount || 0) + Number(lExec.reportedZeroCount || 0);
      var lSchedRows = Number(lSched.knownCount || 0) + Number(lSched.reportedZeroCount || 0);
      var lExecMissing = Number(lExec.unknownCount || 0);
      var lSchedMissing = Number(lSched.unknownCount || 0);
      var lExecCache = 0;
      var lSchedCache = 0;
      var lByMap = Object.create(null);
      var lByList = [];
      var lEntries = ledger.entries || [];
      for (var le = 0; le < lEntries.length; le += 1) {
        var ent = lEntries[le];
        if (!ent) continue;
        var isSc = ent.category === 'scheduling';
        var ak = agentKeyOf(ent.actor) || 'unknown';
        var an = ent.actor || (isSc ? 'Codex' : '未知执行器');
        var mn = trimStr(ent.model);
        var mk = (isSc ? 'sched:' : 'exec:') + ak + ':' + (mn || '未上报模型');
        if (!lByMap[mk]) {
          lByMap[mk] = {
            key: mk,
            agentKey: ak,
            agentName: an,
            model: mn,
            isScheduling: isSc,
            knownRows: 0,
            unreportedRows: 0,
            total: 0,
            input: 0,
            output: 0,
            cacheRead: 0,
            cacheCreation: 0,
            cacheTotal: 0
          };
          lByList.push(lByMap[mk]);
        }
        var ar = lByMap[mk];
        if (ent.status === 'KNOWN' || ent.status === 'REPORTED_ZERO') {
          var tot = Math.round(Number(ent.totalTokens || 0));
          var cr = ent.breakdownTrusted ? Math.round(Number(ent.cacheReadTokens || 0)) : 0;
          var cw = ent.breakdownTrusted ? Math.round(Number(ent.cacheWriteTokens || 0)) : 0;
          var cSum = Math.min(tot, cr + cw);
          ar.knownRows += 1;
          ar.total += tot;
          ar.cacheRead += cr;
          ar.cacheCreation += cw;
          ar.cacheTotal += cSum;
          if (isSc) lSchedCache += cSum;
          else lExecCache += cSum;
        } else {
          ar.unreportedRows += 1;
        }
      }
      lByList.sort(function (a, b) {
        if (a.isScheduling !== b.isScheduling) return a.isScheduling ? 1 : -1;
        return b.total - a.total;
      });
      return {
        executionKnown: lExecKnown,
        executionStatus: lExec.status,
        executionTotal: lExecTotal,
        executionCache: Math.min(lExecTotal, lExecCache),
        executionRows: lExecRows,
        executionMissing: lExecMissing,
        schedulingKnown: lSchedKnown,
        schedulingStatus: lSched.status,
        schedulingTotal: lSchedTotal,
        schedulingCache: Math.min(lSchedTotal, lSchedCache),
        schedulingRows: lSchedRows,
        schedulingMissing: lSchedMissing,
        unreportedCount: Number(ledger.unknownCount || (lExecMissing + lSchedMissing)),
        hasAnyKnown: lExecKnown || lSchedKnown,
        grandTotal: lExecTotal + lSchedTotal,
        byAgent: lByList,
        scope: 'ledger',
        scopeLabel: hasAggUsage ? ('整组 ' + Number(ledger.runCount || 1) + ' 单') : '整单',
        latestReceiptAt: trimStr(ledger.latestReceiptAt)
      };
    }
    var execKnown = false;
    var execTotal = 0;
    var execCache = 0;
    var execRows = 0;
    var execMissing = 0;
    var schedKnown = false;
    var schedTotal = 0;
    var schedCache = 0;
    var schedRows = 0;
    var schedMissing = 0;
    var byAgentMap = Object.create(null);
    var byAgentList = [];

    function ensureAgent(agentKey, agentName, modelName, isScheduling) {
      var k = (isScheduling ? 'sched:' : 'exec:') + (agentKey || 'unknown') + ':' + (modelName || '未上报模型');
      if (!byAgentMap[k]) {
        byAgentMap[k] = {
          key: k,
          agentKey: agentKey || 'unknown',
          agentName: agentName || '未知 Agent',
          model: modelName || '',
          isScheduling: !!isScheduling,
          knownRows: 0,
          unreportedRows: 0,
          total: 0,
          input: 0,
          output: 0,
          cacheRead: 0,
          cacheCreation: 0,
          cacheTotal: 0
        };
        byAgentList.push(byAgentMap[k]);
      }
      return byAgentMap[k];
    }

    if (hasAggUsage) {
      var au = aggregate.usage;
      var exBuckets = au.execution || [];
      for (var eb = 0; eb < exBuckets.length; eb += 1) {
        var b = exBuckets[eb];
        if (!b || !b.tokens || b.tokens.known !== true || !(b.rows > 0)) continue;
        execKnown = true;
        execTotal += Math.round(Number(b.tokens.total || 0));
        execCache += Math.round(Number(b.tokens.cacheRead || 0) + Number(b.tokens.cacheCreation || 0));
        execRows += Number(b.rows || 0);
      }
      execMissing = Number(au.executionMissing || 0);

      var scBuckets = au.scheduling || [];
      for (var sb = 0; sb < scBuckets.length; sb += 1) {
        var sc = scBuckets[sb];
        if (!sc || !sc.tokens || sc.tokens.known !== true || !(sc.rows > 0)) continue;
        schedKnown = true;
        schedTotal += Math.round(Number(sc.tokens.total || 0));
        schedCache += Math.round(Number(sc.tokens.cacheRead || 0) + Number(sc.tokens.cacheCreation || 0));
        schedRows += Number(sc.rows || 0);
      }
      schedMissing = Number(au.schedulingMissing || 0);
    }

    /* 按可用回执构建各 Agent / 模型明细（去重：同会话同阶段不重复计） */
    var rowsSource = (!hasAggUsage && d && d.usage && d.usage.rows && d.usage.rows.length) ? d.usage.rows : null;
    if (rowsSource) {
      for (var r = 0; r < rowsSource.length; r += 1) {
        var row = rowsSource[r];
        if (!row) continue;
        var ak = agentKeyOf(row.agent);
        var isSched = ak === 'codex' && trimStr(row.stage).toLowerCase() === 'orchestrate';
        var tk = normalizeTokens(row.tokens);
        var rec = ensureAgent(ak, agentLabelOf(row.agent) || trimStr(row.agent) || '未知 Agent', trimStr(row.model), isSched);
        if (tk.known) {
          rec.knownRows += 1;
          rec.total += tk.total;
          rec.input += tk.input;
          rec.output += tk.output;
          rec.cacheRead += tk.cacheRead;
          rec.cacheCreation += tk.cacheCreation;
          rec.cacheTotal += Math.min(tk.total, tk.cacheRead + tk.cacheCreation);
          if (!hasAggUsage) {
            if (isSched) { schedKnown = true; schedTotal += tk.total; schedCache += Math.min(tk.total, tk.cacheRead + tk.cacheCreation); schedRows += 1; }
            else { execKnown = true; execTotal += tk.total; execCache += Math.min(tk.total, tk.cacheRead + tk.cacheCreation); execRows += 1; }
          }
        } else {
          rec.unreportedRows += 1;
          if (!hasAggUsage) {
            if (isSched) schedMissing += 1;
            else execMissing += 1;
          }
        }
      }
    } else {
      var seenMeter = Object.create(null);
      for (var e = 0; e < sortedEvents.length; e += 1) {
        var ev = sortedEvents[e];
        if (!/^(?:terminal|review|usage)$/.test(ev.type)) continue;
        if (ev.type === 'terminal' && !ev.tokens.known && reviewCoverage[reviewUsageKey(ev)]) continue;
        /* 依服务端 isCodexMeter 过滤并按 codexMeterKey 去重 */
        var su = isCodexMeterEvent(ev);
        if (ev.type === 'usage' && !su) continue;
        var mKey = su ? ('u:' + codexMeterKey(ev))
          : ('m:' + ev.runId + '|' + ev.stage + '|' + ev.agentKey + '|' + (ev.sessionId || ev.attemptId || ev.key));
        if (seenMeter[mKey]) {
          if (ev.tokens.known && !seenMeter[mKey].known) {
            /* 用已知回执替换同会话同阶段的未上报占位，避免重复计未上报 */
            var prevRec = seenMeter[mKey].rec;
            if (prevRec && prevRec.unreportedRows && !--prevRec.unreportedRows && !prevRec.knownRows) { delete byAgentMap[prevRec.key]; byAgentList.splice(byAgentList.indexOf(prevRec), 1); }
            if (!hasAggUsage) {
              if (seenMeter[mKey].isSched && schedMissing > 0) schedMissing -= 1;
              else if (!seenMeter[mKey].isSched && execMissing > 0) execMissing -= 1;
            }
          } else {
            continue;
          }
        }
        var isSchedEv = su;
        var aRec = ensureAgent(ev.agentKey, ev.agentName || '未知 Agent', ev.model, isSchedEv);
        seenMeter[mKey] = { known: ev.tokens.known, rec: aRec, isSched: isSchedEv };
        if (ev.tokens.known) {
          aRec.knownRows += 1;
          aRec.total += ev.tokens.total;
          aRec.input += ev.tokens.input;
          aRec.output += ev.tokens.output;
          aRec.cacheRead += ev.tokens.cacheRead;
          aRec.cacheCreation += ev.tokens.cacheCreation;
          aRec.cacheTotal += Math.min(ev.tokens.total, ev.tokens.cacheRead + ev.tokens.cacheCreation);
          if (!hasAggUsage) {
            if (isSchedEv) { schedKnown = true; schedTotal += ev.tokens.total; schedCache += Math.min(ev.tokens.total, ev.tokens.cacheRead + ev.tokens.cacheCreation); schedRows += 1; }
            else { execKnown = true; execTotal += ev.tokens.total; execCache += Math.min(ev.tokens.total, ev.tokens.cacheRead + ev.tokens.cacheCreation); execRows += 1; }
          }
        } else {
          aRec.unreportedRows += 1;
          if (!hasAggUsage) {
            if (isSchedEv) schedMissing += 1;
            else execMissing += 1;
          }
        }
      }
    }

    if (!hasAggUsage && !byAgentList.length && d && d.usage && d.usage.agents && d.usage.agents.length) {
      for (var ag = 0; ag < d.usage.agents.length; ag += 1) {
        var aItem = d.usage.agents[ag];
        if (!aItem || !(Number(aItem.rows || 0) > 0)) continue;
        var agk = agentKeyOf(aItem.agent);
        var agSched = agk === 'codex' && d.usage.codexCaptured !== false;
        var agTk = normalizeTokens(aItem.tokens);
        var agRec = ensureAgent(agk, agentLabelOf(aItem.agent) || trimStr(aItem.agent) || '未知 Agent', '', agSched);
        if (aItem.known === true && agTk.known) {
          var agCache = Math.min(agTk.total, agTk.cacheRead + agTk.cacheCreation);
          agRec.knownRows += Number(aItem.rows || 0);
          agRec.total += agTk.total;
          agRec.cacheTotal += agCache;
          if (!hasAggUsage) {
            if (agSched) { schedKnown = true; schedTotal += agTk.total; schedCache += agCache; schedRows += Number(aItem.rows || 0); }
            else { execKnown = true; execTotal += agTk.total; execCache += agCache; execRows += Number(aItem.rows || 0); }
          }
        } else {
          agRec.unreportedRows += Number(aItem.rows || 0);
          if (!hasAggUsage) {
            if (agSched) schedMissing += Number(aItem.rows || 0);
            else execMissing += Number(aItem.rows || 0);
          }
        }
      }
    }

    var had = byAgentList.length > 0, gap = 0;
    if (hasAggUsage) {
      [[false, execTotal, execCache, execRows, execMissing], [true, schedTotal, schedCache, schedRows, schedMissing]].forEach(function (g) {
        var t = g[1], c = Math.min(t, g[2]), w = g[3], m = g[4], hg = 0;
        byAgentList.forEach(function (r) { if (r.isScheduling === g[0]) { hg = 1; t -= r.total; c -= r.cacheTotal; w -= r.knownRows; m -= r.unreportedRows; } });
        if (!(t > 0 || w > 0 || m > 0)) return;
        gap = 1; t = t > 0 ? t : 0; c = c > 0 ? Math.min(t, c) : 0;
        Object.assign(ensureAgent('agg', (hg ? '聚合其余' : '聚合') + (g[0] ? '调度' : '执行') + '（总量分桶，无按人明细）', '未按人拆分', g[0]), { knownRows: w > 0 ? w : 0, unreportedRows: m > 0 ? m : 0, total: t, cacheTotal: c });
      });
    }
    var scope = hasAggUsage ? (had ? (gap ? 'partial' : 'full') : 'bucket') : (rowsSource ? 'rows' : 'events');
    byAgentList.sort(function (a, b) {
      if (a.isScheduling !== b.isScheduling) return a.isScheduling ? 1 : -1;
      return b.total - a.total;
    });

    return {
      executionKnown: execKnown,
      executionTotal: execTotal,
      executionCache: Math.min(execTotal, execCache),
      executionRows: execRows,
      executionMissing: execMissing,
      schedulingKnown: schedKnown,
      schedulingTotal: schedTotal,
      schedulingCache: Math.min(schedTotal, schedCache),
      schedulingRows: schedRows,
      schedulingMissing: schedMissing,
      unreportedCount: execMissing + schedMissing,
      hasAnyKnown: execKnown || schedKnown,
      grandTotal: (execKnown ? execTotal : 0) + (schedKnown ? schedTotal : 0),
      byAgent: byAgentList,
      scope: scope
    };
  }

  function computeStageTimings(d, steps, isDiscussion, lanes) {
    var groups = isDiscussion
      ? lanes.filter(function (l) { return l.id !== 'workbench' && l.id !== 'tool'; }).map(function (l) {
        return { key: l.id, label: l.label, tone: l.tone, byLane: true };
      })
      : [
        { key: 'design', label: '设计', tone: 'blue', byLane: false },
        { key: 'develop', label: '开发', tone: 'aqua', byLane: false },
        { key: 'review', label: '复核', tone: 'mint', byLane: false }
      ];

    var minMs = Infinity;
    var maxMs = -Infinity;
    var items = [];
    var stageMap = Object.create(null);
    var dStages = (d && d.stages) || [];
    for (var s = 0; s < dStages.length; s += 1) {
      if (dStages[s] && dStages[s].stage) stageMap[dStages[s].stage] = dStages[s];
    }

    for (var g = 0; g < groups.length; g += 1) {
      var grp = groups[g];
      var sMin = Infinity;
      var sMax = -Infinity;
      var firstStepIdx = -1;
      var lastStepIdx = -1;
      var count = 0;
      for (var i = 0; i < steps.length; i += 1) {
        var st = steps[i];
        var match = grp.byLane ? (st.laneId === grp.key) : (st.stage === grp.key);
        if (!match) continue;
        count += 1;
        if (firstStepIdx < 0) firstStepIdx = i;
        lastStepIdx = i;
        if (st.ms !== null) {
          if (st.ms < sMin) sMin = st.ms;
          if (st.ms > sMax) sMax = st.ms;
        }
      }
      var stMeta = !grp.byLane ? stageMap[grp.key] : null;
      if (stMeta) {
        var ps = parseIsoTime(stMeta.startedAt);
        var pe = parseIsoTime(stMeta.endedAt);
        if (ps && ps.ms < sMin) sMin = ps.ms;
        if (pe && pe.ms > sMax) sMax = pe.ms;
      }
      var hasTime = isFinite(sMin) && isFinite(sMax);
      if (hasTime) {
        if (sMin < minMs) minMs = sMin;
        if (sMax > maxMs) maxMs = sMax;
      }
      items.push({
        key: grp.key,
        label: grp.label,
        tone: grp.tone,
        count: count,
        firstStepIdx: firstStepIdx,
        lastStepIdx: lastStepIdx,
        startMs: hasTime ? sMin : null,
        endMs: hasTime ? sMax : null,
        durationSec: hasTime ? Math.max(0, Math.round((sMax - sMin) / 1000)) : null,
        running: !!(stMeta && isRunningState(stMeta.status) &&
          (!d.run || (d.run.state === 'running' && d.run.currentStage === stMeta.stage)))
      });
    }

    return {
      hasTimestamps: isFinite(minMs) && isFinite(maxMs),
      minMs: isFinite(minMs) ? minMs : null,
      maxMs: isFinite(maxMs) ? maxMs : null,
      spanSec: (isFinite(minMs) && isFinite(maxMs)) ? Math.max(0, Math.round((maxMs - minMs) / 1000)) : 0,
      items: items
    };
  }

  /* 游标切片：严格区分「截至当前第 k 步进度」与「整单统计」，防历史剧透。 */
  function sliceAtCursor(model, cursorIndex) {
    var totalSteps = model.steps.length;
    var cursor = totalSteps > 0 ? Math.max(0, Math.min(totalSteps - 1, cursorIndex)) : -1;
    var isAtEnd = totalSteps === 0 || cursor >= totalSteps - 1;
    var currentStep = cursor >= 0 ? model.steps[cursor] : null;
    var cursorMs = null;
    for (var cm = cursor; cm >= 0; cm -= 1) {
      if (model.steps[cm].ms !== null) {
        cursorMs = model.steps[cm].ms;
        break;
      }
    }

    /* 1. 截至当前步的用量统计 */
    var curUsage;
    if (isAtEnd) {
      curUsage = model.wholeUsage;
    } else {
      var seenM = Object.create(null);
      var execKnown = false, execTotal = 0, execCache = 0, execRows = 0, execMissing = 0;
      var schedKnown = false, schedTotal = 0, schedCache = 0, schedRows = 0, schedMissing = 0;
      var byMap = Object.create(null);
      var byList = [];

      function addCurUsage(agentKey, agentName, modelName, tk, isSched, isCovered) {
        var k = (isSched ? 'sched:' : 'exec:') + (agentKey || 'unknown') + ':' + (modelName || '未上报模型');
        if (!(tk && tk.known) && isCovered) return null;
        if (!byMap[k]) {
          byMap[k] = {
            key: k, agentKey: agentKey || 'unknown', agentName: agentName || '未知 Agent',
            model: modelName || '', isScheduling: !!isSched,
            knownRows: 0, unreportedRows: 0, total: 0, cacheTotal: 0
          };
          byList.push(byMap[k]);
        }
        var rec = byMap[k];
        if (tk && tk.known) {
          var cTot = Math.min(tk.total, tk.cacheRead + tk.cacheCreation);
          rec.knownRows += 1;
          rec.total += tk.total;
          rec.cacheTotal += cTot;
          if (isSched) { schedKnown = true; schedTotal += tk.total; schedCache += cTot; schedRows += 1; }
          else { execKnown = true; execTotal += tk.total; execCache += cTot; execRows += 1; }
        } else if (!isCovered) {
          rec.unreportedRows += 1;
          if (isSched) schedMissing += 1;
          else execMissing += 1;
        }
        return rec;
      }

      for (var i = 0; i <= cursor; i += 1) {
        var st = model.steps[i];
        if (!/^(?:terminal|review)$/.test(st.type) || st.coveredByReview) continue;
        var t = st.tech, mk = st.runId + '|' + st.stage + '|' + st.agentKey + '|' + (t.sessionId || (t.attemptId !== '-' ? t.attemptId : st.id));
        var p = seenM[mk], kn = st.tokens.known, isS = false;
        if (p) {
          if (!kn || p.kn) continue;
          var r = p.rec;
          if (r && r.unreportedRows && !--r.unreportedRows && !r.knownRows) { delete byMap[r.key]; byList.splice(byList.indexOf(r), 1); }
          if (p.isS && schedMissing) schedMissing -= 1; else if (!p.isS && execMissing) execMissing -= 1;
        }
        seenM[mk] = { kn: kn, rec: addCurUsage(st.agentKey, st.actor, st.model, st.tokens, isS), isS: isS };
      }
      if (cursorMs !== null) {
        for (var u = 0; u < model.usageEvents.length; u += 1) {
          var ue = model.usageEvents[u];
          /* 依服务端 isCodexMeter/codexMeters 与整单统一去重 */
          if (!isCodexMeterEvent(ue) || ue.ms === null || ue.ms > cursorMs) continue;
          var uk = 'u:' + codexMeterKey(ue), up = seenM[uk], ukn = ue.tokens.known;
          if (up) {
            if (!ukn || up.kn) continue;
            var ur = up.rec;
            if (ur && ur.unreportedRows && !--ur.unreportedRows && !ur.knownRows) { delete byMap[ur.key]; byList.splice(byList.indexOf(ur), 1); }
            if (schedMissing) schedMissing -= 1;
          }
          seenM[uk] = { kn: ukn, rec: addCurUsage(ue.agentKey, ue.agentName || 'Codex', ue.model, ue.tokens, true, false), isS: true };
        }
      }
      byList.sort(function (a, b) {
        if (a.isScheduling !== b.isScheduling) return a.isScheduling ? 1 : -1;
        return b.total - a.total;
      });
      curUsage = {
        executionKnown: execKnown,
        executionTotal: execTotal,
        executionCache: Math.min(execTotal, execCache),
        executionRows: execRows,
        executionMissing: execMissing,
        schedulingKnown: schedKnown,
        schedulingTotal: schedTotal,
        schedulingCache: Math.min(schedTotal, schedCache),
        schedulingRows: schedRows,
        schedulingMissing: schedMissing,
        unreportedCount: execMissing + schedMissing,
        hasAnyKnown: execKnown || schedKnown,
        grandTotal: (execKnown ? execTotal : 0) + (schedKnown ? schedTotal : 0),
        byAgent: byList
      };
    }

    /* 2. 工具调用分布（整单 vs 截至当前步） */
    var toolMap = Object.create(null);
    var toolList = [];
    var totalTools = 0;
    var reachedTools = 0;
    for (var ti = 0; ti < model.steps.length; ti += 1) {
      var ts = model.steps[ti];
      if (!ts.toolCategory) continue;
      totalTools += 1;
      var reached = ti <= cursor;
      if (reached) reachedTools += 1;
      if (!toolMap[ts.toolCategory]) {
        toolMap[ts.toolCategory] = {
          name: ts.toolCategory,
          total: 0,
          reached: 0,
          failed: 0,
          firstStepIdx: ti,
          latestReachedIdx: -1
        };
        toolList.push(toolMap[ts.toolCategory]);
      }
      var tr = toolMap[ts.toolCategory];
      tr.total += 1;
      if (reached) {
        tr.reached += 1;
        tr.latestReachedIdx = ti;
      }
      if (ts.isFail) tr.failed += 1;
    }
    toolList.sort(function (a, b) { return b.total - a.total; });

    /* 3. 截至当前步可见的会话列表 */
    var sessionSeen = Object.create(null);
    var sessions = [];
    for (var si = 0; si <= cursor; si += 1) {
      var sStep = model.steps[si];
      var sid = sStep.tech && sStep.tech.sessionId;
      if (!sid || sessionSeen[sid]) continue;
      sessionSeen[sid] = true;
      sessions.push({
        sessionId: sid,
        shortId: shortId(sid, 10),
        actor: sStep.actor,
        model: sStep.model,
        stepIndex: si
      });
    }

    /* 4. 补丁可见性（防剧透） */
    var patchVisible = !!(model.patch.registered && (isAtEnd || (cursor >= 0 && cursor >= model.patch.introducedAtStep)));

    /* 5. 截至当前步发生的回路、复核、异常、审批 */
    var reachedLoops = model.loops.filter(function (lp) { return lp.toIndex <= cursor; });
    var reachedReviews = [];
    var reachedAnomalies = [];
    var reachedApprovals = [];
    for (var k = 0; k <= cursor; k += 1) {
      var sk = model.steps[k];
      if (sk.type === 'review' || sk.isReviewPart) reachedReviews.push(sk);
      if (sk.isAnomaly) reachedAnomalies.push(sk);
      if (sk.isApproval) reachedApprovals.push(sk);
    }

    return {
      cursor: cursor,
      totalSteps: totalSteps,
      isAtEnd: isAtEnd,
      currentStep: currentStep,
      cursorMs: cursorMs,
      usage: curUsage,
      tools: {
        total: totalTools,
        reached: reachedTools,
        items: toolList
      },
      sessions: sessions,
      patchVisible: patchVisible,
      reachedLoops: reachedLoops,
      reachedReviews: reachedReviews,
      reachedAnomalies: reachedAnomalies,
      reachedApprovals: reachedApprovals
    };
  }

  /* 长单同类连续事件聚合（同列 >= 3 条可聚合步骤自动折叠，游标落入或手动展开时展开） */
  function buildSwimlaneRows(steps, cursorIndex, expandedGroups) {
    var rows = [];
    var i = 0;
    while (i < steps.length) {
      var st = steps[i];
      if (!st.isGroupable) {
        rows.push({ kind: 'step', step: st, stepIndex: i, laneIndex: st.laneIndex, laneId: st.laneId });
        i += 1;
        continue;
      }
      var j = i + 1;
      while (j < steps.length && steps[j].isGroupable && steps[j].laneId === st.laneId && steps[j].runId === st.runId &&
          steps[j].stage === st.stage && (!steps[j].agentKey || !st.agentKey || steps[j].agentKey === st.agentKey)) {
        j += 1;
      }
      var count = j - i;
      var groupId = 'grp:' + st.id;
      var cursorInside = cursorIndex >= i && cursorIndex < j;
      var isExpanded = !!(expandedGroups && expandedGroups[groupId]) || cursorInside;
      if (count >= 3 && !isExpanded) {
        var subSteps = steps.slice(i, j);
        var cats = Object.create(null);
        var catOrder = [];
        for (var c = 0; c < subSteps.length; c += 1) {
          var cname = subSteps[c].toolCategory || subSteps[c].verb;
          if (!cats[cname]) { cats[cname] = 0; catOrder.push(cname); }
          cats[cname] += 1;
        }
        rows.push({
          kind: 'group',
          groupId: groupId,
          laneId: st.laneId,
          laneIndex: st.laneIndex,
          startIndex: i,
          endIndex: j - 1,
          stepIndex: i,
          count: count,
          steps: subSteps,
          actor: st.actor,
          model: st.model,
          label: (catOrder.length === 1 ? catOrder[0] : '连续工具调用') + ' ×' + count,
          subLabel: catOrder.slice(0, 2).map(function (n) { return n + ' ' + cats[n]; }).join(' · '),
          time: st.time,
          endTime: subSteps[subSteps.length - 1].time,
          isAfterCursor: i > cursorIndex
        });
      } else {
        for (var k = i; k < j; k += 1) {
          rows.push({
            kind: 'step',
            step: steps[k],
            stepIndex: k,
            laneIndex: steps[k].laneIndex,
            laneId: steps[k].laneId,
            fromGroupId: count >= 3 ? groupId : '',
            isGroupStart: count >= 3 && k === i,
            groupCount: count >= 3 ? count : 0
          });
        }
      }
      i = j;
    }
    return rows;
  }

  global.SayHiExternalAtlasData = {
    buildModel: buildModel,
    sliceAtCursor: sliceAtCursor,
    buildSwimlaneRows: buildSwimlaneRows,
    shortId: shortId,
    stageLabelOf: stageLabelOf,
    agentLabelOf: agentLabelOf
  };
})(window);
