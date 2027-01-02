/* 外部执行工作台：可读执行经过 + 本人审批。全部同源请求，不使用 innerHTML / inline JS。 */
(function () {
  'use strict';

  var state = {
    viewMode: 'inbox',
    activeViewKey: '',
    enabledReady: false,
    bound: false,
    projectId: '',
    runId: '',
    runKey: '',
    cursor: '',
    eventMap: Object.create(null),
    eventCursor: '',
    beforeCursor: '',
    hasOlder: false,
    omittedBeforeCount: 0,
    eventWindow: null,
    historyLoading: false,
    incrementalError: null,
    detailAbort: null,
    historyAbort: null,
    maxEventTime: '',
    pendingNewCount: 0,
    pendingNewCalls: 0,
    baseInvocations: null,
    newInvocationsDelta: 0,
    timelineCategory: 'all',
    selectedReviewVersion: 'current',
    summaryDeferred: false,
    expanded: {},
    openSections: {},
    sigs: {},
    nodes: {},
    rawList: [],
    rawLimit: 100,
    rawSig: '',
    known: 0,
    detail: null,
    detailSeq: 0,
    aggregate: null,
    aggKey: '',
    aggVersion: '',
    aggChildCursor: '',
    aggChildEvents: Object.create(null),
    frozen: null,
    recoveryFrozen: null,
    recoveryBusy: false,
    recoveryFeedback: null,
    budgetFormOpen: false,
    budgetDraft: null,
    budgetBusy: false,
    budgetFeedback: null,
    budgetHistoryOpen: false,
    preflight: null,
    preflightBusy: false,
    preflightReportOpen: true,
    release: null,
    releaseBusy: false,
    releaseReportOpen: false,
    releaseAutoLoadedKey: '',
    sortOrder: 'asc',
    pendingHash: '',
    typeFilter: 'all',
    stageFilter: 'all',
    agentFilter: 'all',
    timer: null,
    pollTick: 0,
    loading: false,
    queued: false,
    queuedForceFullLegacy: false,
    inbox: null,
    inboxData: null,
    queue: null,
    queueData: null,
    inboxLoading: false,
    inboxQueued: false,
    inboxProjectFilter: '',
    inboxBucket: 'all',
    inboxQuery: '',
    inboxViewMode: 'grouped',
    inboxArchiveScope: 'active',
    lastViewedRunKey: '',
    usageScope: 'task',
    usageTraceOpen: false,
    usageStageModelOpen: true,
    usageStageModelStale: false,
    usageFilterRun: 'all',
    usageFilterCategory: 'all',
    usageFilterActor: 'all',
    usageFilterStage: 'all',
    usageFilterStatus: 'all',
    gen: 0
  };

  var TYPE_LABEL = {
    meta: '元信息',
    message: '对话',
    tool: '工具',
    step: '步骤',
    terminal: '终态',
    review: '复核',
    usage: '计量',
    handoff: '交接',
    file: '变更'
  };

  var GROUP = {
    meta: 'talk',
    message: 'talk',
    handoff: 'talk',
    tool: 'tool',
    step: 'tool',
    file: 'change',
    review: 'audit',
    terminal: 'audit',
    usage: 'audit'
  };

  var STAGE_LABEL = { design: '设计', develop: '开发', review: '复核', orchestrate: '调度' };

  var STATUS_LABEL = {
    pending: '未开始',
    waiting: '等待后续安排',
    running: '进行中',
    in_progress: '进行中',
    'in-progress': '进行中',
    active: '进行中',
    started: '已开始',
    queued: '排队中',
    reviewing: '复核中',
    needs_review: '待复核',
    'needs-review': '待复核',
    awaiting_review: '待复核',
    done: '已完成',
    completed: '已完成',
    'discussion-complete': '纯讨论已完成',
    'patch-unready': '补丁待复核',
    review_recorded: '复核已记录',
    awaiting_user: '待本人审批',
    success: '已完成',
    succeeded: '已完成',
    finished: '已收尾',
    approved: '已同意',
    failed: '失败',
    error: '失败',
    interrupted: '已中断',
    aborted: '已中止',
    canceled: '已取消',
    cancelled: '已取消',
    blocked: '阻断',
    rejected: '已驳回',
    changes_requested: '需修改',
    'changes-requested': '需修改',
    needs_changes: '需修改',
    'awaiting-approval': '待本人审批',
    awaiting_approval: '待本人审批',
    paused: '已暂停',
    created: '已创建'
  };

  var VERDICT_LABEL = {
    PASS: '通过',
    FAIL: '未通过',
    BLOCK: '阻断',
    CHANGES_REQUESTED: '需修改'
  };

  var AGENT_KEY = {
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

  var AGENT_BADGE = {
    codex: 'CX',
    hub: 'HB',
    claude: 'CC',
    mcode: 'MC',
    antigravity: 'AG',
    kimi: 'KM',
    glm: 'GL'
  };

  var AGENT_ORDER = ['codex', 'claude', 'mcode', 'antigravity', 'hub', 'kimi', 'glm'];

  var MARK_REPORT = '@@' + 'REPORT';
  var MARK_EDIT = '@@' + 'EDIT ';
  var MARK_END = '@@' + 'END';

  function qs(id) {
    return document.getElementById(id);
  }

  function el(tag, cls, text) {
    var node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function setStatus(text, isError) {
    var s = qs('status');
    s.textContent = text;
    s.className = isError ? 'status error' : 'status';
  }

  /** 前端兜底脱敏：剥离私有推理标签并对密钥/令牌占位，不误伤正常 SHA-256 摘要。 */
  function sanitizePublicText(raw) {
    if (raw === null || raw === undefined) return '';
    var s = String(raw);
    if (!s) return '';
    if (s.indexOf('<') >= 0) {
      var out = '', i = 0, len = s.length, lineStart = true, onlyIndent = true;
      var openRe = /^<(think|thinking|thought|reasoning|internal_reasoning|redacted_reasoning)\b[^>]*>/i;
      while (i < len) {
        var ch = s.charAt(i);
        if (lineStart) {
          var j = i;
          while (j < len && (s.charAt(j) === ' ' || s.charAt(j) === '\t')) j++;
          var fc = s.charAt(j);
          if (fc === '`' || fc === '~') {
            var k = j;
            while (k < len && s.charAt(k) === fc) k++;
            var flen = k - j;
            if (flen >= 3) {
              var nl = s.indexOf('\n', k);
              var lineEnd = nl < 0 ? len : nl;
              if (fc !== '`' || s.slice(k, lineEnd).indexOf('`') < 0) {
                var scan = nl < 0 ? len : nl + 1;
                while (scan < len) {
                  var nextNl = s.indexOf('\n', scan);
                  var le = nextNl < 0 ? len : nextNl;
                  var p = scan;
                  while (p < le && (s.charAt(p) === ' ' || s.charAt(p) === '\t')) p++;
                  var q = p;
                  while (q < le && s.charAt(q) === fc) q++;
                  var r = q;
                  while (r < le && (s.charAt(r) === ' ' || s.charAt(r) === '\t' || s.charAt(r) === '\r')) r++;
                  scan = nextNl < 0 ? len : nextNl + 1;
                  if (q - p >= flen && r === le) break;
                }
                out += s.slice(i, scan);
                i = scan;
                lineStart = true;
                onlyIndent = true;
                continue;
              }
            }
          }
        }
        if (ch === '`') {
          var tk = i;
          while (tk < len && s.charAt(tk) === '`') tk++;
          var ticks = tk - i, close = -1, pos = tk;
          while (pos < len) {
            var c2 = s.charAt(pos);
            if (c2 === '`') {
              var end = pos;
              while (end < len && s.charAt(end) === '`') end++;
              if (end - pos === ticks) { close = end; break; }
              pos = end;
            } else if (c2 === '\n') {
              var p2 = pos + 1;
              while (p2 < len && (s.charAt(p2) === ' ' || s.charAt(p2) === '\t' || s.charAt(p2) === '\r')) p2++;
              if (p2 < len && s.charAt(p2) === '\n') break;
              pos++;
            } else {
              pos++;
            }
          }
          if (close >= 0) {
            out += s.slice(i, close);
            i = close;
            lineStart = s.charAt(close - 1) === '\n';
            onlyIndent = lineStart;
          } else {
            out += s.slice(i, tk);
            i = tk;
            lineStart = false;
            onlyIndent = false;
          }
          continue;
        }
        if (ch === '<') {
          var nx = s.charAt(i + 1).toLowerCase();
          if (nx === 't' || nx === 'r' || nx === 'i') {
            var m = openRe.exec(s.slice(i, Math.min(len, i + 512)));
            if (m) {
              var closeRe = new RegExp('</' + m[1] + '\\s*>', 'i');
              var cm = closeRe.exec(s.slice(i + m[0].length));
              if (cm) {
                i = i + m[0].length + cm.index + cm[0].length;
                continue;
              }
              if (onlyIndent) break;
            }
          }
        }
        out += ch;
        if (ch === '\n') { lineStart = true; onlyIndent = true; }
        else { lineStart = false; if (ch !== ' ' && ch !== '\t' && ch !== '\r') onlyIndent = false; }
        i++;
      }
      s = out;
    }
    s = s.replace(/-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/gi, '[已隐藏私钥内容]');
    s = s.replace(/(Authorization\s*[:=]\s*Bearer\s+|Bearer\s+)([A-Za-z0-9._~+/=-]{12,})/gi, '$1[已脱敏凭据]');
    s = s.replace(/\b(sk-(?:ant-|proj-|live-|test-)?[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|glpat-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{10,})\b/g, '[已脱敏密钥]');
    s = s.replace(/\b((?:api|access|refresh|auth|client|session|private|secret)[_-]?(?:key|token|secret)|password|passwd|x-api-key|set-cookie|cookie)(\s*[:=]\s*)(["']?)([^\s,'";\r\n]{8,})\3/gi, '$1$2[已脱敏凭据]');
    return s;
  }

  /** 仅保留白名单公开事件字段，忽略任何私有推理属性。 */
  function sanitizeEventView(ev) {
    if (!ev || typeof ev !== 'object') return ev;
    return {
      eventId: ev.eventId || '',
      time: ev.time || '',
      agent: ev.agent || '',
      stage: ev.stage || '',
      attemptId: ev.attemptId || '',
      type: ev.type || '',
      title: sanitizePublicText(ev.title || ''),
      body: sanitizePublicText(ev.body || ''),
      model: ev.model || '',
      tokens: ev.tokens || null,
      sessionId: ev.sessionId || '',
      nativeSession: !!ev.nativeSession,
      provenance: ev.provenance || '',
      source: ev.source || '',
      nativeId: ev.nativeId || '',
      reasonCode: ev.reasonCode || '',
      seq: Number(ev.seq || 0),
      _runId: ev._runId || '',
      _runTitle: ev._runTitle || '',
      _lateArrival: !!ev._lateArrival,
      _recentDelta: !!ev._recentDelta
    };
  }

  var STATUS_ICON = {
    fail: '✕',
    resume: '↪',
    quota: '⏱',
    approval: '●',
    done: '✓',
    run: '▸'
  };

  function statusTagNode(kind, text) {
    var k = STATUS_ICON[kind] ? kind : 'resume';
    var span = el('span', 'st-tag kind-' + k);
    var icon = el('span', 'st-tag-icon', STATUS_ICON[k]);
    icon.setAttribute('aria-hidden', 'true');
    span.appendChild(icon);
    span.appendChild(el('span', null, text));
    return span;
  }

  var CATEGORY_META = {
    dispatch: { label: '派发', cls: 'cat-dispatch' },
    reply: { label: '代理公开答复', cls: 'cat-reply' },
    artifact: { label: '产物', cls: 'cat-artifact' },
    review: { label: '复核', cls: 'cat-review' },
    decision: { label: '人工决定', cls: 'cat-decision' }
  };

  function categoryTagNode(cat) {
    var m = CATEGORY_META[cat];
    if (!m) return null;
    return el('span', 'cat-tag ' + m.cls, m.label);
  }

  function uiStorageKey(runKey) {
    return runKey ? ('sayhi.ext.ui.v1:' + runKey) : '';
  }

  function persistRunUiState() {
    var sk = uiStorageKey(state.runKey);
    if (!sk) return;
    try {
      var expKeys = Object.keys(state.expanded || {});
      var keptExpanded = {};
      var keptCount = 0;
      for (var i = 0; i < expKeys.length && keptCount < 200; i += 1) {
        var k = expKeys[i];
        if (state.expanded[k]) {
          keptExpanded[k] = state.expanded[k];
          keptCount += 1;
        }
      }
      sessionStorage.setItem(sk, JSON.stringify({
        expanded: keptExpanded,
        openSections: state.openSections || {},
        sortOrder: state.sortOrder || 'asc',
        timelineCategory: state.timelineCategory || 'all',
        selectedReviewVersion: state.selectedReviewVersion || 'current'
      }));
    } catch (e) {
      /* 隐私模式或存储受限时静默忽略 */
    }
  }

  function restoreRunUiState(runKey) {
    var sk = uiStorageKey(runKey);
    if (!sk) return;
    try {
      var raw = sessionStorage.getItem(sk);
      if (!raw) return;
      var parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object') return;
      if (parsed.expanded && typeof parsed.expanded === 'object') state.expanded = parsed.expanded;
      if (parsed.openSections && typeof parsed.openSections === 'object') state.openSections = parsed.openSections;
      if (parsed.sortOrder === 'asc' || parsed.sortOrder === 'desc') state.sortOrder = parsed.sortOrder;
      if (typeof parsed.timelineCategory === 'string') state.timelineCategory = parsed.timelineCategory;
      if (parsed.selectedReviewVersion !== undefined && parsed.selectedReviewVersion !== null) {
        state.selectedReviewVersion = parsed.selectedReviewVersion;
      }
    } catch (e) {
      /* 忽略损坏缓存 */
    }
  }

  function isBudgetFormFocused() {
    if (!state.budgetFormOpen) return false;
    var active = document.activeElement;
    var panel = qs('budgetPanel');
    if (!active || !panel || !panel.contains(active)) return false;
    var tag = String(active.tagName || '').toUpperCase();
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';
  }

  function isUserReadingHistory() {
    if ((window.scrollY || window.pageYOffset || 0) > 180) return true;
    var active = document.activeElement;
    if (!active || active === document.body) return false;
    var areas = ['timeline', 'review', 'diff', 'budgetPanel'];
    for (var i = 0; i < areas.length; i += 1) {
      var node = qs(areas[i]);
      if (node && node.contains(active)) return true;
    }
    return false;
  }

  function clock() {
    var d = new Date();
    return d.toTimeString().slice(0, 8);
  }

  function short(value) {
    return value ? String(value).slice(0, 12) : '';
  }

  function timeOf(iso) {
    if (!iso) return '';
    var d = new Date(iso);
    return isNaN(d.getTime()) ? iso : d.toLocaleString('zh-CN', { hour12: false });
  }

  function shortTime(iso) {
    if (!iso) return '';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return String(iso);
    var mm = String(d.getMonth() + 1).padStart(2, '0');
    var dd = String(d.getDate()).padStart(2, '0');
    return mm + '-' + dd + ' ' + d.toTimeString().slice(0, 8);
  }

  function label(map, value) {
    if (value === null || value === undefined || value === '') return '未知';
    var key = String(value);
    return map[key] || map[key.toLowerCase()] || key;
  }

  function statusText(v) {
    if (v === null || v === undefined || v === '') return '未知';
    var key = String(v);
    return STATUS_LABEL[key] || STATUS_LABEL[key.toLowerCase()] || key;
  }

  function num(v) {
    if (v === null || v === undefined || v === '') return '—';
    var n = Number(v);
    if (!isFinite(n)) return String(v);
    return String(Math.round(n)).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  }

  function agentKeyOf(v) {
    if (v === null || v === undefined || v === '') return '';
    var low = String(v).trim().toLowerCase();
    return AGENT_KEY[low] || low;
  }

  function agentName(v) {
    var k = agentKeyOf(v);
    if (!k) return '';
    return AGENT_LABEL[k] || String(v);
  }

  function agentBadge(v) {
    var k = agentKeyOf(v);
    if (!k) return 'AI';
    if (AGENT_BADGE[k]) return AGENT_BADGE[k];
    return String(v).trim().slice(0, 2).toUpperCase();
  }

  function isCodex(v) {
    return agentKeyOf(v) === 'codex';
  }

  function isFailState(status) {
    var s = String(status === null || status === undefined ? '' : status).toLowerCase();
    return s === 'failed' || s === 'error' || s === 'blocked' || s === 'rejected' ||
      s === 'interrupted' || s === 'aborted' || s === 'canceled' || s === 'cancelled';
  }

  function isRunningState(status) {
    var s = String(status === null || status === undefined ? '' : status).toLowerCase();
    return s === 'running' || s === 'in_progress' || s === 'in-progress' ||
      s === 'active' || s === 'started' || s === 'reviewing' || s === 'created';
  }

  function isDoneState(status) {
    var s = String(status === null || status === undefined ? '' : status).toLowerCase();
    return s === 'done' || s === 'completed' || s === 'discussion-complete' ||
      s === 'success' || s === 'succeeded' || s === 'finished' || s === 'approved';
  }

  function dotClass(status) {
    var s = String(status === null || status === undefined ? '' : status).toLowerCase();
    if (s === 'awaiting_user' || s === 'awaiting-approval' || s === 'awaiting_approval') return 'dot approval';
    if (isDoneState(s)) return 'dot ok';
    if (isFailState(s)) return 'dot bad';
    if (s === 'waiting' || s === 'pending' || s === 'queued' || s === 'patch-unready' ||
      s === 'needs_review' || s === 'needs-review' || s === 'awaiting_review' ||
      s === 'needs_changes' || s === 'changes_requested' || s === 'changes-requested') return 'dot warn';
    if (isRunningState(s)) return 'dot run';
    return 'dot';
  }

  var PREVIEW_LIMIT = 220;

  function previewOf(text, limit) {
    var max = limit || PREVIEW_LIMIT;
    var s = String(text === null || text === undefined ? '' : text).trim();
    if (!s) return { short: true, text: '' };
    var lines = s.split(/\r?\n/);
    if (s.length <= max && lines.length <= 5) return { short: true, text: s };
    var clipped = lines.slice(0, 5).join('\n');
    if (clipped.length > max) {
      clipped = clipped.slice(0, max);
      var nl = clipped.lastIndexOf('\n');
      if (nl > 70) clipped = clipped.slice(0, nl);
    }
    return { short: false, text: clipped.trim() + ' …' };
  }

  function provenanceText(ev) {
    if (ev.type === 'usage' && ev.provenance === 'import' && ev.source === 'codex-meter') {
      return '导入 · 本机 codex-meter 计量区间';
    }
    if (ev.type === 'usage' && ev.provenance === 'hook' && ev.source === 'codex-hook:PostModelRequest') {
      return 'Hook 实时 · codex-hook:PostModelRequest';
    }
    if (ev.type === 'usage') return ev.provenance === 'import' ? '导入' : '计量来源未知';
    if (ev.type === 'review' && ev.source === 'native-review') return '本机原生复核';
    if (ev.type === 'review' && ev.source === 'scheduler-review') return '调度导入复核';
    if (String(ev.source || '').indexOf('review-part|') === 0) return '分片独立复核';
    if (ev.source === 'codex-dispatch') return 'Codex 调度';
    if (ev.source === 'hub-autonomy') return 'Hub 自动调度';
    if (ev.provenance === 'hook') return 'Hook 实时';
    if (ev.provenance === 'import') return '导入';
    return '实时';
  }

  function invocationText(ev) {
    var src = String((ev && ev.source) || '');
    if (src === 'cli:agy') return '通过 Antigravity CLI 调用';
    if (src === 'cli:claude') return '通过 Claude Code CLI 调用';
    if (src === 'cli:mcode') return '通过 MiniMax Code CLI 调用';
    if (src === 'native-review') return '本机原生只读复核';
    if (src === 'scheduler-review') return '调度导入复核结果';
    if (src.indexOf('review-part|') === 0) return '分片独立复核';
    if (src === 'codex-dispatch') return 'Codex 调度指令';
    if (src === 'hub-autonomy') return '本机 Hub 自动调度';
    if (src.indexOf('cli:') === 0) return '通过 ' + src.slice(4) + ' CLI 调用';
    return src ? src : provenanceText(ev);
  }

  function copyLink(url) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(url).then(
        function () { setStatus('链接已复制', false); },
        function () { setStatus('复制失败，请展开详情后手动复制链接', true); }
      );
    } else {
      setStatus(url, false);
    }
  }

  function detailFresh(d) {
    return state.viewMode === 'detail' &&
      !!d && d === state.detail &&
      !!d.project && d.project.projectId === state.projectId &&
      !!d.run && d.run.runId === state.runId &&
      state.runKey === state.projectId + '/' + state.runId &&
      state.activeViewKey === 'detail:' + state.projectId + '/' + state.runId;
  }

  function isFinal(ev) {
    return ev.type === 'terminal' || ev.type === 'review';
  }

  function isMetered(ev) {
    return isFinal(ev) || ev.type === 'usage';
  }

  function tokensText(t, agent) {
    if (!t || !t.known) return '未上报（非 0）';
    var parts = [(isCodex(agent) ? '入（含缓存）' : '入') + ' ' + num(t.input), '出 ' + num(t.output)];
    if (t.cacheRead || t.cacheCreation) {
      parts.push('缓存读 ' + num(t.cacheRead) + ' / 缓存写 ' + num(t.cacheCreation));
    }
    return '合计 ' + num(t.total) + (t.cacheIncluded ? '（含缓存）' : '') + ' · ' + parts.join(' · ');
  }

  function tokensShort(t) {
    if (!t || !t.known) return '用量未上报';
    return num(t.total) + ' Token';
  }

  function kindOf(ev) {
    if (ev.type === 'usage') return 'usage';
    return GROUP[ev.type] || 'talk';
  }

  function chipClass(ev) {
    return 'chip t-' + kindOf(ev);
  }

  function eventClass(ev) {
    return 'event k-' + kindOf(ev);
  }

  var RAW_PAGE_SIZE = 100;
  var INNER_PAGE_SIZE = 30;

  function isQuota5h(code) {
    var up = String(code || '').toUpperCase();
    return up === 'QUOTA_5H' || up === 'QUOTA_EXHAUSTED';
  }

  function isBudgetPausedCode(code) {
    return String(code || '').toUpperCase() === 'BUDGET_PAUSED';
  }

  var BASE_INBOX_TITLE = '统一收件箱 · 外部执行';

  function isInboxItemPendingApproval(item) {
    if (!item || item.archived) return false;
    if (!item.canApprove) return false;
    var autoSt = String(item.autonomyStatus || '').toLowerCase();
    if (autoSt === 'paused' || autoSt === 'running' || autoSt === 'launching' || autoSt === 'queued') return false;
    if (item.approvalState === 'approved' || item.approvalState === 'rejected' || item.approvalState === 'changes_requested') return false;
    return true;
  }

  function updateInboxTabTitle(data) {
    if (state.viewMode !== 'inbox') return;
    var items = (data && Array.isArray(data.items)) ? data.items : [];
    var pendingCount = 0;
    for (var i = 0; i < items.length; i += 1) {
      if (isInboxItemPendingApproval(items[i])) pendingCount += 1;
    }
    document.title = pendingCount > 0
      ? ('(' + num(pendingCount) + ' 待审批) ' + BASE_INBOX_TITLE)
      : BASE_INBOX_TITLE;
  }

  function isDetailBudgetPaused(d) {
    if (!d) return false;
    if (d.budget && d.budget.pauseInfo && d.budget.pauseInfo.paused === true) return true;
    var auto = d.autonomy && d.autonomy.present ? d.autonomy : null;
    if (auto && String(auto.status || '').toLowerCase() === 'paused' && isBudgetPausedCode(auto.reasonCode)) {
      return true;
    }
    return false;
  }

  function isDetailArchived(d) {
    var entries = d && d.usage && d.usage.ledger && d.usage.ledger.entries;
    if (!Array.isArray(entries)) return false;
    for (var i = 0; i < entries.length; i += 1) {
      if (entries[i] && entries[i].archived === true) return true;
    }
    return false;
  }

  /**
   * 8206 详情页唯一状态派生纯函数（预算暂停 / 执行中 / 待本人审批 / 其他）。
   * 严格防误标：只有当前版本有效、本人未决定、非只读/非归档、非退回/失败/暂停/执行中时才标记待本人审批与蓝点。
   */
  function deriveTicketStatusBadge(d, aggregate, evList, sitOpt) {
    if (!d || !d.run) {
      return { kind: 'other', label: '', tabPrefix: '', blueDot: false, showApprovalJump: false };
    }
    var sit = sitOpt || computeSituation(d, aggregate, evList || []);
    var auto = d.autonomy && d.autonomy.present ? d.autonomy : null;
    var autoLow = auto ? String(auto.status || '').toLowerCase() : '';
    var decided = sit.decided || currentDecision(d);
    var runLow = String((d.run && d.run.state) || '').toLowerCase();

    if (!decided && isDetailBudgetPaused(d)) {
      return {
        kind: 'budget_paused',
        label: '预算暂停',
        tabPrefix: '[预算暂停] ',
        blueDot: false,
        showApprovalJump: false
      };
    }

    var isRunning = !decided && sit.tone === 'run';
    if (isRunning) {
      return {
        kind: 'running',
        label: '执行中',
        tabPrefix: '[执行中] ',
        blueDot: false,
        showApprovalJump: false
      };
    }

    var gate = d.gate || null;
    var rev = d.review || null;
    var currentVersionValid = !!(
      gate &&
      gate.ready === true &&
      gate.blocked !== true &&
      (!gate.problems || gate.problems.length === 0) &&
      gate.patchSha256 &&
      gate.reviewSha256 &&
      rev &&
      rev.present === true &&
      String(rev.verdict || '').toUpperCase() === 'PASS' &&
      Number(rev.blocking || 0) === 0 &&
      rev.patchSha256 === gate.patchSha256 &&
      rev.sha256 === gate.reviewSha256
    );
    var isReadOnlyOrNonActionable =
      d.readOnlyProject === true ||
      isDetailArchived(d) ||
      runLow === 'approved' ||
      runLow === 'rejected' ||
      runLow === 'changes-requested' ||
      runLow === 'changes_requested' ||
      isFailState(runLow) ||
      autoLow === 'paused' ||
      autoLow === 'running' ||
      autoLow === 'launching' ||
      autoLow === 'queued';

    if (currentVersionValid && !decided && !isReadOnlyOrNonActionable) {
      return {
        kind: 'pending_approval',
        label: '待本人审批',
        tabPrefix: '[待审批] ',
        blueDot: true,
        showApprovalJump: true
      };
    }

    return {
      kind: 'other',
      label: sit.stateLabel || '',
      tabPrefix: '',
      blueDot: false,
      showApprovalJump: false
    };
  }

  function syncApprovalNavReminder(badge) {
    var nav = qs('detailNav');
    if (!nav) return;
    var link = nav.querySelector('a[href="#approval"]');
    if (!link) return;
    var showBlue = !!(badge && badge.blueDot === true && state.viewMode === 'detail');
    clear(link);
    if (showBlue) {
      var dot = el('span', 'approval-blue-dot');
      dot.setAttribute('aria-hidden', 'true');
      link.appendChild(dot);
      link.appendChild(document.createTextNode('待本人审批'));
      link.classList.add('is-approval-pending');
    } else {
      link.textContent = '人工审批';
      link.classList.remove('is-approval-pending');
    }
  }

  function updateDetailTabTitle(d, badge) {
    if (state.viewMode !== 'detail' || !d || !d.run) return;
    var baseTitle = (d.run.title || ('工单 ' + short(d.run.runId))) + ' · 外部执行';
    var prefix = badge && badge.tabPrefix ? badge.tabPrefix : '';
    document.title = prefix + baseTitle;
    syncApprovalNavReminder(badge);
  }

  function focusApprovalSection(smooth) {
    if (!revealSection('#approval', smooth)) return false;
    requestAnimationFrame(function () {
      var card = qs('approval');
      if (!card) return;
      var btn = card.querySelector('.actions button.btn-primary, .actions button');
      if (btn && !btn.disabled) {
        try { btn.focus({ preventScroll: true }); } catch (e) { try { btn.focus(); } catch (e2) { /* 忽略 */ } }
        return;
      }
      var sum = card.querySelector('summary');
      if (sum) {
        try { sum.focus({ preventScroll: true }); } catch (e) { /* 忽略 */ }
      }
    });
    return true;
  }

  function isDesignReadDenied(code) {
    return String(code || '').toUpperCase() === 'DESIGN_READ_DENIED';
  }

  function parseIsoTime(iso) {
    if (iso === null || iso === undefined) return null;
    var s = String(iso).trim();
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

  function compareIsoTime(a, b) {
    var sa = String(a || '').trim();
    var sb = String(b || '').trim();
    if (sa === sb) return 0;
    if (!sa) return -1;
    if (!sb) return 1;
    var pa = parseIsoTime(sa);
    var pb = parseIsoTime(sb);
    if (pa && pb) {
      if (pa.ms !== pb.ms) return pa.ms < pb.ms ? -1 : 1;
      if (pa.sub !== pb.sub) return pa.sub < pb.sub ? -1 : 1;
      return 0;
    }
    return sa < sb ? -1 : 1;
  }

  function isLiveDesignCliEvent(ev) {
    if (!ev || ev.stage !== 'design' || ev.provenance !== 'live') return false;
    var src = String(ev.source || '');
    return src.indexOf('cli:') === 0 && !!String(ev.attemptId || '').trim();
  }

  function isHubDesignAutoResumeEvent(ev) {
    if (!ev || ev.stage !== 'design' || ev.provenance !== 'live') return false;
    if (ev.source !== 'hub-autonomy' || ev.type !== 'step') return false;
    if (!isDesignReadDenied(ev.reasonCode)) return false;
    if (ev.ok === false) return false;
    if (ev.status) {
      var st = String(ev.status).toLowerCase();
      if (st === 'paused' || isFailState(ev.status)) return false;
    }
    return true;
  }

  function tokenRecordInfo(ev, missingText) {
    var fallback = missingText || '未上报（非 0）';
    if (!ev || !ev.tokens || ev.tokens.known !== true) {
      return { known: false, shortText: fallback, detailText: fallback };
    }
    var t = ev.tokens;
    if (typeof t.total !== 'number' || !isFinite(t.total)) {
      return { known: false, shortText: fallback, detailText: fallback };
    }
    return {
      known: true,
      shortText: num(t.total) + ' Token',
      detailText: tokensText(t, ev.agent)
    };
  }

  function deriveDesignReadDeniedSummary(d, sit) {
    if (!d) return null;
    var curRunId = String((d.run && (d.run.runId || d.run.id)) || d.runId || '').trim();
    var stages = d.stages || [];
    var designStage = null;
    for (var si = 0; si < stages.length; si += 1) {
      if (stages[si] && stages[si].stage === 'design') {
        designStage = stages[si];
        break;
      }
    }
    var stageAttemptId = designStage && designStage.attemptId ? String(designStage.attemptId).trim() : '';

    var rawEvents = d.events || [];
    var seen = Object.create(null);
    var designEvs = [];
    for (var ei = 0; ei < rawEvents.length; ei += 1) {
      var ev = rawEvents[ei];
      if (!ev || ev.stage !== 'design' || ev.type === 'usage') continue;
      var evRunId = String(ev.runId || ev._runId || '').trim();
      if (curRunId && evRunId && evRunId !== curRunId) continue;
      var k = eventKey(ev);
      if (seen[k]) continue;
      seen[k] = true;
      designEvs.push({ ev: ev, seq: ei });
    }
    designEvs.sort(function (a, b) {
      var cmp = compareIsoTime(a.ev.time, b.ev.time);
      if (cmp !== 0) return cmp;
      return a.seq - b.seq;
    });

    var autoResumeSteps = [];
    for (var hi = 0; hi < designEvs.length; hi += 1) {
      if (isHubDesignAutoResumeEvent(designEvs[hi].ev)) {
        autoResumeSteps.push({ ev: designEvs[hi].ev, idx: hi });
      }
    }

    var explicitFirst = null;
    var explicitFirstIdx = -1;
    for (var fi = 0; fi < designEvs.length; fi += 1) {
      var fev = designEvs[fi].ev;
      if (isLiveDesignCliEvent(fev) && fev.type === 'terminal' && isDesignReadDenied(fev.reasonCode)) {
        explicitFirst = fev;
        explicitFirstIdx = fi;
        break;
      }
    }

    var recheckFirst = null;
    var recheckFirstIdx = -1;
    if (autoResumeSteps.length === 1) {
      var onlyStep = autoResumeSteps[0];
      var preCliTerminals = [];
      for (var pi = 0; pi < onlyStep.idx; pi += 1) {
        var pev = designEvs[pi].ev;
        if (!isLiveDesignCliEvent(pev) || pev.type !== 'terminal') continue;
        if (pev.time && onlyStep.ev.time && compareIsoTime(pev.time, onlyStep.ev.time) > 0) continue;
        preCliTerminals.push({ ev: pev, idx: pi });
      }
      if (preCliTerminals.length === 1) {
        var candTerm = preCliTerminals[0];
        if (String(candTerm.ev.source || '').toLowerCase() === 'cli:agy' &&
            !String(candTerm.ev.reasonCode || '').trim()) {
          recheckFirst = candTerm.ev;
          recheckFirstIdx = candTerm.idx;
        }
      }
    }

    var firstDenied = null;
    var firstDeniedIdx = -1;
    var firstDeniedByNativeRecheck = false;
    var autoResumeEv = null;
    var autoResumeIdx = -1;
    var autoResumeCount = 0;
    if (recheckFirst && (!explicitFirst || recheckFirstIdx < explicitFirstIdx)) {
      firstDenied = recheckFirst;
      firstDeniedIdx = recheckFirstIdx;
      firstDeniedByNativeRecheck = true;
      autoResumeEv = autoResumeSteps[0].ev;
      autoResumeIdx = autoResumeSteps[0].idx;
      autoResumeCount = 1;
    } else if (explicitFirst) {
      firstDenied = explicitFirst;
      firstDeniedIdx = explicitFirstIdx;
      for (var psi = 0; psi < autoResumeSteps.length; psi += 1) {
        var ps = autoResumeSteps[psi];
        if (ps.idx < firstDeniedIdx) continue;
        if (ps.ev.time && firstDenied.time && compareIsoTime(ps.ev.time, firstDenied.time) < 0) continue;
        if (!autoResumeEv) {
          autoResumeEv = ps.ev;
          autoResumeIdx = ps.idx;
        }
        autoResumeCount += 1;
      }
    }
    if (!firstDenied) return null;

    var firstDeniedAttemptId = String(firstDenied.attemptId || '').trim();
    var hasAutoResume = autoResumeCount > 0;

    var attemptOrder = [];
    var attemptMap = Object.create(null);
    for (var ai = 0; ai < designEvs.length; ai += 1) {
      var aev = designEvs[ai].ev;
      if (!isLiveDesignCliEvent(aev)) continue;
      var aid = String(aev.attemptId || '').trim();
      if (!aid || aid === firstDeniedAttemptId) continue;
      var rec = attemptMap[aid];
      if (!rec) {
        rec = {
          attemptId: aid,
          firstIdx: ai,
          lastIdx: ai,
          firstTime: aev.time || '',
          lastTime: aev.time || '',
          agent: '',
          model: '',
          sessionId: '',
          terminalEv: null
        };
        attemptMap[aid] = rec;
        attemptOrder.push(rec);
      }
      if (ai < rec.firstIdx) rec.firstIdx = ai;
      if (ai > rec.lastIdx) rec.lastIdx = ai;
      if (aev.time && (!rec.firstTime || compareIsoTime(aev.time, rec.firstTime) < 0)) rec.firstTime = aev.time;
      if (aev.time && (!rec.lastTime || compareIsoTime(aev.time, rec.lastTime) > 0)) rec.lastTime = aev.time;
      if (aev.agent) rec.agent = aev.agent;
      if (aev.model) rec.model = aev.model;
      if (aev.sessionId) rec.sessionId = aev.sessionId;
      if (aev.type === 'terminal') rec.terminalEv = aev;
    }
    if (stageAttemptId && attemptMap[stageAttemptId]) {
      var stageRec = attemptMap[stageAttemptId];
      if (!stageRec.agent && designStage.client) stageRec.agent = designStage.client;
      if (!stageRec.model && designStage.model) stageRec.model = designStage.model;
      if (!stageRec.sessionId && designStage.sessionId) stageRec.sessionId = designStage.sessionId;
    }

    var laterAttempts = [];
    for (var li = 0; li < attemptOrder.length; li += 1) {
      var item = attemptOrder[li];
      var cmpDen = (item.firstTime && firstDenied.time) ? compareIsoTime(item.firstTime, firstDenied.time) : 0;
      if (cmpDen < 0 || (cmpDen === 0 && item.lastIdx < firstDeniedIdx)) continue;
      laterAttempts.push(item);
    }
    if (designStage && designStage.source !== 'import' && stageAttemptId && stageAttemptId !== firstDeniedAttemptId && !attemptMap[stageAttemptId]) {
      var cmpStageDen = (designStage.startedAt && firstDenied.time) ? compareIsoTime(designStage.startedAt, firstDenied.time) : 0;
      if (cmpStageDen >= 0) {
        laterAttempts.push({
          attemptId: stageAttemptId,
          firstIdx: designEvs.length,
          lastIdx: designEvs.length,
          firstTime: designStage.startedAt || '',
          lastTime: designStage.endedAt || designStage.startedAt || '',
          agent: designStage.client || '',
          model: designStage.model || '',
          sessionId: designStage.sessionId || '',
          terminalEv: null
        });
      }
    }
    laterAttempts.sort(function (a, b) {
      var cmp = compareIsoTime(a.firstTime, b.firstTime);
      if (cmp !== 0) return cmp;
      return a.firstIdx - b.firstIdx;
    });

    var resumeAttempt = null;
    var extraAttempts = [];
    if (hasAutoResume) {
      var resumeIdx = -1;
      for (var ri = 0; ri < laterAttempts.length; ri += 1) {
        var cand = laterAttempts[ri];
        var cmpAuto = (cand.firstTime && autoResumeEv.time) ? compareIsoTime(cand.firstTime, autoResumeEv.time) : 0;
        if (cmpAuto > 0 || (cmpAuto === 0 && cand.lastIdx >= autoResumeIdx)) {
          resumeIdx = ri;
          break;
        }
      }
      if (resumeIdx < 0 && laterAttempts.length > 0) resumeIdx = 0;
      if (resumeIdx >= 0) {
        resumeAttempt = laterAttempts[resumeIdx];
        for (var xi = 0; xi < laterAttempts.length; xi += 1) {
          if (xi !== resumeIdx) extraAttempts.push(laterAttempts[xi]);
        }
      }
    } else {
      extraAttempts = laterAttempts.slice();
    }

    var totalAttempts = 1 + (resumeAttempt ? 1 : 0) + extraAttempts.length;
    var dispatchBadge = '';
    var dispatchSummary = '';
    if (hasAutoResume) {
      if (autoResumeCount > 1) {
        if (extraAttempts.length === 0) {
          dispatchBadge = '异常：自动接续 ' + num(autoResumeCount) + '/1';
          dispatchSummary = '检测到 Hub 记录了 ' + num(autoResumeCount) + ' 次自动接续事件（上限 1 次，共 ' + num(totalAttempts) + ' 次设计尝试），请核查是否重复发起。';
        } else {
          dispatchBadge = '异常：自动接续 ' + num(autoResumeCount) + '/1 · 另有 ' + num(extraAttempts.length) + ' 次后续尝试';
          dispatchSummary = '检测到 Hub 记录了 ' + num(autoResumeCount) + ' 次自动接续事件（上限 1 次），另有 ' + num(extraAttempts.length) + ' 次后续设计尝试（共 ' + num(totalAttempts) + ' 次），请核查是否重复发起。';
        }
      } else if (extraAttempts.length === 0) {
        dispatchBadge = '未重复发起 · 自动接续 1/1';
        dispatchSummary = resumeAttempt
          ? (firstDeniedByNativeRecheck
            ? '未重复发起：首轮终态无原因码，经原生补核确认只读被拒后仅由 Hub 自动启用新会话接续 1 次（共 2 次设计尝试）。'
            : '未重复发起：首轮被拒后仅由 Hub 自动启用新会话接续 1 次（共 2 次设计尝试）。')
          : (firstDeniedByNativeRecheck
            ? '未重复发起：首轮终态无原因码，经原生补核确认只读被拒后仅由 Hub 触发自动接续 1 次（最多一次）。'
            : '未重复发起：首轮被拒后仅由 Hub 触发自动接续 1 次（最多一次）。');
      } else {
        dispatchBadge = '自动接续 1/1 · 另有 ' + num(extraAttempts.length) + ' 次后续尝试';
        dispatchSummary = 'Hub 仅自动接续 1 次；此后记录到 ' + num(extraAttempts.length) + ' 次后续设计尝试（共 ' + num(totalAttempts) + ' 次）。';
      }
    } else if (extraAttempts.length === 0) {
      dispatchBadge = '未重复发起 · 无自动接续';
      dispatchSummary = '未重复发起：仅存在首轮只读被拒记录（1 次设计尝试），未触发自动接续。';
    } else {
      dispatchBadge = '无自动接续 · 另有 ' + num(extraAttempts.length) + ' 次后续尝试';
      dispatchSummary = '未记录 Hub 自动接续事件；首轮被拒后另有 ' + num(extraAttempts.length) + ' 次设计尝试（共 ' + num(totalAttempts) + ' 次）。';
    }

    var auto = d.autonomy && d.autonomy.present ? d.autonomy : null;
    var latestAttempt = laterAttempts.length > 0 ? laterAttempts[laterAttempts.length - 1] : null;
    var resumeSessionId = resumeAttempt ? ((resumeAttempt.terminalEv && resumeAttempt.terminalEv.sessionId) || resumeAttempt.sessionId || '') : '';
    var resumeReusedSession = !!(resumeSessionId && firstDenied.sessionId && resumeSessionId === firstDenied.sessionId);

    var resumeStepLabel = '';
    var resumeStepTone = 'muted';
    var resumeStepSub = '';
    var overAutoResumeLimit = autoResumeCount > 1;
    var resumeRatioText = num(autoResumeCount) + '/1';
    if (hasAutoResume) {
      if (resumeReusedSession) {
        resumeStepLabel = '复用原会话（未采信）';
        resumeStepTone = 'fail';
        resumeStepSub = '检测到与首轮相同会话，按规则不采信' + (overAutoResumeLimit ? ' · 且记录到 ' + num(autoResumeCount) + ' 次自动接续事件' : '');
      } else if (resumeAttempt) {
        resumeStepLabel = overAutoResumeLimit ? ('自动接续超限（' + resumeRatioText + '）') : '已自动接续（新会话 1/1）';
        resumeStepTone = overAutoResumeLimit ? 'fail' : 'handoff';
        resumeStepSub = overAutoResumeLimit
          ? ('检测到 ' + num(autoResumeCount) + ' 次自动接续事件（上限 1 次）' + (resumeSessionId ? ' · 会话 ' + short(resumeSessionId) : ''))
          : (resumeSessionId
            ? ('新会话 ' + short(resumeSessionId) + (resumeAttempt.model ? ' · ' + resumeAttempt.model : ''))
            : '已启动新会话（最多一次）');
      } else {
        resumeStepLabel = overAutoResumeLimit ? ('自动接续超限（' + resumeRatioText + '）') : '已触发自动接续（1/1）';
        resumeStepTone = overAutoResumeLimit ? 'fail' : 'handoff';
        resumeStepSub = overAutoResumeLimit
          ? ('检测到 ' + num(autoResumeCount) + ' 次 Hub 自动接续事件（上限 1 次）')
          : 'Hub 已发起唯一一次纯文本新会话接续';
      }
    } else if (extraAttempts.length > 0) {
      resumeStepLabel = '未触发自动接续';
      resumeStepTone = 'muted';
      resumeStepSub = '无自动接续事件，另有 ' + num(extraAttempts.length) + ' 次后续尝试';
    } else {
      resumeStepLabel = '未触发自动接续';
      resumeStepTone = 'muted';
      resumeStepSub = '最多允许 1 次，当前未自动重发';
    }

    var resultLabel = '';
    var resultTone = 'handoff';
    var resultNote = '';
    if (latestAttempt) {
      var lTerm = latestAttempt.terminalEv;
      var stageMatches = !!(designStage && stageAttemptId && stageAttemptId === latestAttempt.attemptId);
      var stageStatus = stageMatches ? String(designStage.status || '').toLowerCase() : '';
      var stageDone = !!(stageMatches && isDoneState(stageStatus));
      var stageRunning = !!(stageMatches && isRunningState(stageStatus));
      var stagePaused = !!(stageMatches && stageStatus === 'paused');
      var stageNonDone = !!(stageMatches && stageStatus && !stageDone);
      var stageReasonCode = (stageMatches && !stageDone) ? String(designStage.reasonCode || '').trim() : '';
      var stageDenied = isDesignReadDenied(stageReasonCode);
      var stageQuota = isQuota5h(stageReasonCode);
      var stageFail = !!(stageMatches && !stageDone && (
        isFailState(stageStatus) ||
        (designStage.exitCode !== null && designStage.exitCode !== undefined && Number(designStage.exitCode) !== 0) ||
        (!stagePaused && stageReasonCode !== '' && !stageDenied && !stageQuota)
      ));
      var autoDesignPaused = !!(stageMatches && !stageDone && !stageRunning &&
        auto && auto.currentStage === 'design' && String(auto.status || '').toLowerCase() === 'paused');
      var stageOrAutoReason = (stageMatches && designStage.reason) ||
        (autoDesignPaused ? humanizeAutoReason(auto) : '');
      var latestSessionId = (lTerm && lTerm.sessionId) || latestAttempt.sessionId || '';
      var lReused = !!(latestSessionId && firstDenied.sessionId && latestSessionId === firstDenied.sessionId);
      var lTermFail = !!(lTerm && (
        isExplicitFailTerminal(lTerm) ||
        lTerm.ok === false ||
        (lTerm.exitCode !== null && lTerm.exitCode !== undefined && Number(lTerm.exitCode) !== 0) ||
        (lTerm.status && isFailState(lTerm.status)) ||
        String(lTerm.title || '').trim() === '阶段未成功：design' ||
        (lTerm.reasonCode && String(lTerm.reasonCode).trim() !== '')
      ));
      var lTermDone = !!(lTerm && !lTermFail && !stageFail && !stageDenied && !stageQuota &&
        !stagePaused && !stageNonDone && !autoDesignPaused && (
        stageDone ||
        lTerm.ok === true ||
        (lTerm.status && isDoneState(lTerm.status)) ||
        String(lTerm.title || '').trim() === '阶段完成：design'
      ));
      if (lReused) {
        resultLabel = hasAutoResume ? '接续未采信（复用原会话）' : '后续尝试未采信（复用原会话）';
        resultTone = 'fail';
        resultNote = '新尝试复用了首轮失败会话，Hub 已暂停等待核查';
      } else if (lTerm) {
        if (isDesignReadDenied(lTerm.reasonCode) || stageDenied) {
          resultLabel = hasAutoResume ? '接续仍只读被拒' : '后续尝试仍只读被拒';
          resultTone = 'fail';
          resultNote = stageOrAutoReason || '设计仍因只读权限被拒（DESIGN_READ_DENIED），已达自动接续上限，暂停待核查';
        } else if (isQuota5h(lTerm.reasonCode) || stageQuota) {
          resultLabel = hasAutoResume ? '接续遇 5h 限额' : '后续尝试遇 5h 限额';
          resultTone = 'quota';
          resultNote = stageOrAutoReason || (hasAutoResume ? '接续因五小时限额未完成' : '后续尝试因五小时限额未完成');
        } else if (stageFail || lTermFail) {
          resultLabel = hasAutoResume ? '接续未成功' : '后续尝试未成功';
          resultTone = 'fail';
          resultNote = stageOrAutoReason || '设计最新尝试未成功，已保留全部记录等待核查';
        } else if (stagePaused || autoDesignPaused) {
          resultLabel = hasAutoResume ? '接续已暂停' : '后续尝试已暂停';
          resultTone = 'fail';
          resultNote = stageOrAutoReason || '设计最新尝试已暂停，等待人工核查';
        } else if (lTermDone) {
          resultLabel = '设计已完成';
          resultTone = 'done';
          resultNote = hasAutoResume
            ? '首轮失败已保留为历史终态，当前设计阶段已通过自动接续完成'
            : '首轮失败已保留为历史终态，当前设计阶段已通过后续尝试完成';
        } else {
          resultLabel = stageMatches ? ('设计' + statusText(designStage.status)) : (hasAutoResume ? '已记录接续终态' : '已记录后续终态');
          resultTone = stageRunning ? 'run' : 'handoff';
          resultNote = stageOrAutoReason || '已记录新会话终态，请结合阶段状态核对';
        }
      } else if (stageDenied) {
        resultLabel = hasAutoResume ? '接续仍只读被拒' : '后续尝试仍只读被拒';
        resultTone = 'fail';
        resultNote = stageOrAutoReason || '设计仍因只读权限被拒（DESIGN_READ_DENIED），已达自动接续上限，暂停待核查';
      } else if (stageQuota) {
        resultLabel = hasAutoResume ? '接续遇 5h 限额' : '后续尝试遇 5h 限额';
        resultTone = 'quota';
        resultNote = stageOrAutoReason || (hasAutoResume ? '接续因五小时限额未完成' : '后续尝试因五小时限额未完成');
      } else if (stageRunning ||
          (!stageDone && !stagePaused && !stageFail && auto && auto.currentStage === 'design' && (auto.status === 'launching' || auto.status === 'running'))) {
        resultLabel = hasAutoResume ? '自动接续进行中' : '后续尝试进行中';
        resultTone = 'run';
        resultNote = '首轮失败为历史终态，当前正在新会话中执行设计';
      } else if (stageDone) {
        resultLabel = '设计已完成';
        resultTone = 'done';
        resultNote = '首轮失败已保留为历史终态，当前设计阶段已完成';
      } else if (stagePaused || autoDesignPaused) {
        resultLabel = hasAutoResume ? '接续已暂停' : '后续尝试已暂停';
        resultTone = 'fail';
        resultNote = stageOrAutoReason || '设计最新尝试已暂停，等待人工核查';
      } else if (stageFail) {
        resultLabel = '设计' + statusText(designStage.status);
        resultTone = 'fail';
        resultNote = stageOrAutoReason || '设计阶段最新尝试未完成';
      } else {
        resultLabel = hasAutoResume ? '等待接续结果' : '等待后续结果';
        resultTone = 'handoff';
        resultNote = '尚未收到新会话终态回报';
      }
    } else if (hasAutoResume) {
      if (auto && auto.currentStage === 'design' && (auto.status === 'launching' || auto.status === 'running')) {
        resultLabel = '自动接续启动中';
        resultTone = 'run';
        resultNote = '首轮失败为历史终态，Hub 正在启动新会话';
      } else if (auto && auto.currentStage === 'design' && auto.status === 'paused') {
        resultLabel = '自动接续已暂停';
        resultTone = 'fail';
        resultNote = humanizeAutoReason(auto) || '自动接续未能完成，已暂停等待核查';
      } else {
        resultLabel = '等待接续结果';
        resultTone = 'handoff';
        resultNote = '已记录自动接续交接，尚无新会话终态';
      }
    } else if (auto && auto.currentStage === 'design' && auto.status === 'paused') {
      resultLabel = '首轮失败 · 已暂停';
      resultTone = 'fail';
      resultNote = humanizeAutoReason(auto) || '未触发自动接续，等待人工核查';
    } else {
      resultLabel = '首轮' + (designStage ? statusText(designStage.status) : '失败');
      resultTone = 'fail';
      resultNote = (designStage && designStage.reason) || '仅存在首轮只读被拒终态，无自动接续';
    }

    var runProgressText = '';
    if (sit && sit.stateLabel && (resultTone === 'done' || (d.run && d.run.currentStage && d.run.currentStage !== 'design'))) {
      runProgressText = '工单当前进度：' + sit.stateLabel + (sit.statusDesc ? '（' + sit.statusDesc + '）' : '');
    }

    var tokenRows = [
      {
        label: firstDeniedByNativeRecheck ? '第 1 次 · 原生补核确认只读被拒' : '第 1 次 · 初次只读被拒（DESIGN_READ_DENIED）',
        sessionId: firstDenied.sessionId || '',
        model: firstDenied.model || '',
        time: firstDenied.time || '',
        token: tokenRecordInfo(firstDenied, '未上报（非 0）')
      }
    ];
    if (hasAutoResume) {
      var rToken;
      if (resumeAttempt && resumeAttempt.terminalEv) {
        rToken = tokenRecordInfo(resumeAttempt.terminalEv, '未上报（非 0）');
      } else if (resultTone === 'run' && resumeAttempt === latestAttempt) {
        rToken = { known: false, shortText: '进行中，尚未回报（非 0）', detailText: '接续进行中，尚未回报（非 0）' };
      } else {
        rToken = { known: false, shortText: '未记录（非 0）', detailText: '尚无终态用量记录（非 0）' };
      }
      tokenRows.push({
        label: '第 2 次 · 自动接续（新会话 ' + num(autoResumeCount) + '/1）',
        sessionId: resumeSessionId,
        model: (resumeAttempt && resumeAttempt.model) || '',
        time: (resumeAttempt && resumeAttempt.terminalEv && resumeAttempt.terminalEv.time) ||
          (resumeAttempt && resumeAttempt.firstTime) || (autoResumeEv && autoResumeEv.time) || '',
        token: rToken
      });
    } else if (extraAttempts.length === 0) {
      tokenRows.push({
        label: '自动接续（最多一次）',
        sessionId: '',
        model: '',
        time: '',
        token: { known: false, notInvoked: true, shortText: '未发起（无调用）', detailText: '未触发自动接续，无二次模型调用' }
      });
    }
    for (var exi = 0; exi < extraAttempts.length; exi += 1) {
      var exAtt = extraAttempts[exi];
      var exNo = (hasAutoResume ? 3 : 2) + exi;
      var exRunning = !exAtt.terminalEv && stageAttemptId && stageAttemptId === exAtt.attemptId && isRunningState(designStage.status);
      tokenRows.push({
        label: '第 ' + num(exNo) + ' 次 · 后续设计尝试（非自动接续）',
        sessionId: (exAtt.terminalEv && exAtt.terminalEv.sessionId) || exAtt.sessionId || '',
        model: exAtt.model || '',
        time: (exAtt.terminalEv && exAtt.terminalEv.time) || exAtt.firstTime || '',
        token: exAtt.terminalEv
          ? tokenRecordInfo(exAtt.terminalEv, '未上报（非 0）')
          : { known: false, shortText: exRunning ? '进行中，尚未回报（非 0）' : '未记录（非 0）', detailText: exRunning ? '进行中，尚未回报（非 0）' : '尚无终态用量记录（非 0）' }
      });
    }

    return {
      firstDenied: {
        attemptId: firstDeniedAttemptId,
        sessionId: firstDenied.sessionId || '',
        model: firstDenied.model || '',
        time: firstDenied.time || '',
        confirmedByRecheck: firstDeniedByNativeRecheck
      },
      hasAutoResume: hasAutoResume,
      autoResumeCount: autoResumeCount,
      resume: resumeAttempt ? {
        attemptId: resumeAttempt.attemptId,
        sessionId: resumeSessionId,
        model: resumeAttempt.model || ''
      } : null,
      dispatchBadge: dispatchBadge,
      dispatchSummary: dispatchSummary,
      steps: [
        {
          kicker: '历史首轮 · 已保留',
          title: firstDeniedByNativeRecheck ? '原生补核确认只读被拒' : '初次只读被拒',
          status: firstDeniedByNativeRecheck ? '补核确认' : 'DESIGN_READ_DENIED',
          sub: (firstDeniedByNativeRecheck ? '原终态无原因码 · ' : '') +
            (firstDenied.sessionId ? '会话 ' + short(firstDenied.sessionId) : '原终态已保留') +
            (firstDenied.time ? ' · ' + shortTime(firstDenied.time) : ''),
          tone: 'fail',
          historical: true
        },
        {
          kicker: '自动接续 · 最多一次',
          title: resumeStepLabel,
          status: hasAutoResume ? (num(autoResumeCount) + '/1') : '0/1',
          sub: resumeStepSub,
          tone: resumeStepTone,
          historical: false
        },
        {
          kicker: resultTone === 'run' ? '当前进度' : '最新结果',
          title: resultLabel,
          status: resultTone === 'done' ? '已通过' : (resultTone === 'run' ? '进行中' : '需关注'),
          sub: resultNote,
          tone: resultTone,
          historical: false,
          current: true
        }
      ],
      runProgressText: runProgressText,
      tokenRows: tokenRows
    };
  }

  function renderDesignReadDeniedCard(info) {
    if (!info) return null;
    var box = el('div', 'design-resume-card');
    var head = el('div', 'design-resume-head');
    head.appendChild(el('strong', 'design-resume-title',
      info.firstDenied && info.firstDenied.confirmedByRecheck
        ? '设计阶段：原生补核确认只读被拒 → 自动接续 → 最新结果'
        : '设计阶段：初次只读被拒 → 自动接续 → 最新结果'));
    head.appendChild(el('span', 'pill ' + (info.autoResumeCount > 1 ? 'tone-fail' : (info.hasAutoResume ? 'tone-handoff' : 'is-mono')), info.dispatchBadge));
    box.appendChild(head);
    box.appendChild(el('p', 'design-resume-sub', info.dispatchSummary));

    var chain = el('div', 'design-resume-chain');
    for (var i = 0; i < info.steps.length; i += 1) {
      if (i > 0) chain.appendChild(el('span', 'design-resume-arrow', '→'));
      var st = info.steps[i];
      var cls = 'design-resume-step tone-' + st.tone;
      if (st.historical) cls += ' is-historical';
      if (st.current) cls += ' is-current';
      var item = el('div', cls);
      var top = el('div', 'design-resume-step-top');
      top.appendChild(el('span', 'design-resume-kicker', st.kicker));
      top.appendChild(el('span', 'design-resume-code', st.status));
      item.appendChild(top);
      item.appendChild(el('div', 'design-resume-step-title', st.title));
      if (st.sub) item.appendChild(el('div', 'design-resume-step-sub', st.sub));
      chain.appendChild(item);
    }
    box.appendChild(chain);

    if (info.runProgressText) {
      box.appendChild(el('div', 'design-resume-progress', info.runProgressText));
    }

    var tokenList = el('div', 'design-resume-tokens');
    for (var j = 0; j < info.tokenRows.length; j += 1) {
      var row = info.tokenRows[j];
      var tr = el('div', 'design-resume-token-row');
      var metaParts = [];
      if (row.sessionId) metaParts.push('会话 ' + short(row.sessionId));
      if (row.model) metaParts.push(row.model);
      if (row.time) metaParts.push(shortTime(row.time));
      var left = el('div', 'design-resume-token-label');
      left.appendChild(el('span', 'design-resume-token-name', row.label));
      if (metaParts.length) left.appendChild(el('span', 'design-resume-token-meta', metaParts.join(' · ')));
      tr.appendChild(left);
      var val = el('div', 'design-resume-token-val' + (row.token.known ? '' : ' is-missing'), row.token.detailText);
      tr.appendChild(val);
      tokenList.appendChild(tr);
    }
    box.appendChild(tokenList);
    box.appendChild(el('div', 'design-resume-note', '分次列出各轮真实终态已记录 Token，不重复累计，缺失或未上报均不按 0 计；仅供参考，不代表实际账单。'));
    return box;
  }

  function normalizeCompare(text) {
    return String(text === null || text === undefined ? '' : text).replace(/\s+/g, ' ').trim();
  }

  function hasNegativeSuccess(text) {
    return /(未成功|不成功|没成功|没有成功|unsuccessful|not\s+succeed)/i.test(String(text || ''));
  }

  function hasBlockingFlag(text) {
    var s = String(text || '');
    if (!s) return false;
    if (/\bBLOCK\b/i.test(s)) return true;
    var cleaned = s.replace(/(?:无阻断|没有阻断|非阻断|不阻断|零阻断|0\s*[个项条]?\s*阻断|阻断\s*[:：=]?\s*0\b|no\s+block(?:er|ing)s?|block(?:er|ing)s?\s*[:=]\s*0\b)/gi, '');
    return /(阻断|blocker|blocking)/i.test(cleaned);
  }

  function isReviewPartEvent(ev) {
    if (!ev) return false;
    if (ev.source === 'hub-autonomy' || ev.source === 'codex-dispatch') return false;
    if (String(ev.source || '').indexOf('review-part|') === 0) return true;
    var t = String(ev.title || '').trim();
    return /^分片独立复核\s*\d+\s*\/\s*\d+/.test(t) || /分片独立复核[\s\S]*非审批回执/.test(t);
  }

  function isExplicitHandoffTitle(title) {
    return /^(?:调度交接|交给|交由|派给|指派|交接[：:\s])/.test(String(title || '').trim());
  }

  function extractBlockLines(text) {
    var out = [];
    var lines = String(text || '').split(/\r?\n/);
    for (var i = 0; i < lines.length; i += 1) {
      var m = /^\s*(?:[-*•]\s*|\d+[.)、]\s*)?BLOCK\s*[:：]\s*(.+)$/i.exec(lines[i]);
      if (m) {
        var msg = m[1].trim();
        if (msg) out.push(msg);
      }
    }
    return out;
  }

  function leadingVerdictOf(text) {
    var lines = String(text || '').split(/\r?\n/);
    for (var i = 0; i < lines.length; i += 1) {
      var tr = lines[i].trim();
      if (!tr) continue;
      if (/^[0-9a-f]{40,64}$/i.test(tr) || /^(?:[a-z0-9_.-]*(?:sha256|hash)\s*[:=]|(?:COVERED|FULL_PATCH)\s*[:=\s]\s*[0-9a-f]{32,64})/i.test(tr)) continue;
      var m = /^(CHANGES_REQUESTED|BLOCK|FAIL|PASS)(?:\s+[0-9a-f]{32,64})?(?:$|\s*[:：\-—]|\s*$)/i.exec(tr);
      return m ? m[1].toUpperCase() : '';
    }
    return '';
  }

  function parseReviewPart(ev) {
    var title = String((ev && ev.title) || '').trim();
    var source = String((ev && ev.source) || '').trim();
    var body = String((ev && ev.body) || '');
    var pm = /(\d+)\s*\/\s*(\d+)/.exec(title) || /(\d+)\s*\/\s*(\d+)/.exec(source);
    var idx = pm ? Number(pm[1]) : 0;
    var total = pm ? Number(pm[2]) : 0;
    var partLabel = (idx > 0 && total > 0) ? (idx + '/' + total) : '';
    var lead = leadingVerdictOf(body);
    var blocks = extractBlockLines(body);
    var verdict = lead;
    if (!verdict && blocks.length) verdict = 'CHANGES_REQUESTED';
    if (!verdict) {
      if (/\bCHANGES_REQUESTED\b|需修改/i.test(title)) verdict = 'CHANGES_REQUESTED';
      else if (/\bFAIL\b|未通过|不通过/i.test(title)) verdict = 'FAIL';
      else if (/\bPASS\b/i.test(title)) verdict = 'PASS';
    }
    if (verdict === 'PASS' && blocks.length) verdict = 'CHANGES_REQUESTED';
    var reply = extractReadableReply(body, true);
    var needChanges = verdict === 'CHANGES_REQUESTED' || verdict === 'BLOCK' || blocks.length > 0;
    var failed = needChanges || verdict === 'FAIL' || (!verdict && isEventFailLike(ev));
    return {
      ev: ev,
      index: idx,
      total: total,
      label: partLabel,
      verdict: verdict,
      blocks: blocks,
      reply: reply,
      needChanges: needChanges,
      failed: failed,
      noConclusion: !failed && !verdict && !blocks.length && (!body.trim() || !reply.text),
      passed: !failed && verdict === 'PASS'
    };
  }

  function sumReviewPartTokens(parts) {
    var seen = Object.create(null);
    var out = { known: false, total: 0, input: 0, output: 0, cacheRead: 0, cacheCreation: 0, cacheIncluded: false };
    for (var i = 0; i < parts.length; i += 1) {
      var p = parts[i];
      if (!p || !p.tokens || !p.tokens.known) continue;
      var dk = p.sessionId || p.source || p.title || String(i);
      if (seen[dk]) continue;
      seen[dk] = true;
      out.known = true;
      out.total += Number(p.tokens.total || 0);
      out.input += Number(p.tokens.input || 0);
      out.output += Number(p.tokens.output || 0);
      out.cacheRead += Number(p.tokens.cacheRead || 0);
      out.cacheCreation += Number(p.tokens.cacheCreation || 0);
      if (p.tokens.cacheIncluded) out.cacheIncluded = true;
    }
    return out.known ? out : null;
  }

  function isQuotaErrorText(text) {
    var s = String(text || '').trim();
    if (!s) return false;
    var head = s.split(/\r?\n/).slice(0, 3).join(' ');
    return /(?:exceeded\s+the\s+5[- ]?hour\s+(?:usage\s+)?quota|(?:API\s+Error\s*:|Request\s+rejected\s*\(429\))[\s\S]{0,160}(?:5[- ]?hour\s+(?:usage\s+)?quota|五小时限额))/i.test(head);
  }

  function extractQuotaResetTime(text) {
    var s = String(text || '');
    if (!s) return '';
    var m = /(?:will\s+reset\s+at|reset\s+at|重置时间[：:]?)\s*([0-9]{4}-[0-9]{2}-[0-9]{2}[ T][0-9]{2}:[0-9]{2}(?::[0-9]{2})?(?:\s*[+-][0-9]{2}:?[0-9]{2}(?:\s+[A-Z]{2,5})?)?)/i.exec(s);
    if (!m) return '';
    var raw = m[1].trim();
    var p = /^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}(?::\d{2})?)/.exec(raw);
    return p ? (p[1] + ' ' + p[2]) : raw;
  }

  function humanizeInvocation(raw) {
    var s = String(raw || '').trim();
    if (!s) return '';
    if (s === 'cli:agy') return '通过 Antigravity CLI 调用';
    if (s === 'cli:claude') return '通过 Claude Code CLI 调用';
    if (s === 'cli:mcode') return '通过 MiniMax Code CLI 调用';
    if (s.indexOf('cli:') === 0) return '通过 ' + s.slice(4) + ' CLI 调用';
    return s;
  }

  function parseHubDispatch(text) {
    var s = String(text || '').trim();
    if (!s) return null;
    if (!/(?:^|[\s·|;；])(?:Agent|调用方式|模型|任务)\s*[=：:]/i.test(s)) return null;
    var out = { agent: '', role: '', invocation: '', model: '', task: '', reason: '', extra: [] };
    var norm = s.replace(/\s*[·|]\s*(?=(?:Agent|角色|调用方式|模型|任务|阶段|原因|说明)\s*[=：:])/gi, '\n');
    var lines = norm.split(/\r?\n/);
    var curKey = '';
    for (var i = 0; i < lines.length; i += 1) {
      var line = lines[i].trim();
      if (!line) continue;
      var m = /^(Agent|角色|调用方式|模型|任务|阶段|原因|说明)\s*[=：:]\s*(.*)$/i.exec(line);
      if (m) {
        var k = m[1].toLowerCase();
        var v = m[2].trim();
        curKey = k;
        if (k === 'agent') out.agent = v;
        else if (k === '角色') out.role = v;
        else if (k === '调用方式') out.invocation = humanizeInvocation(v);
        else if (k === '模型') out.model = v;
        else if (k === '任务') out.task = v;
        else if (k === '原因' || k === '说明') out.reason = out.reason ? (out.reason + '\n' + v) : v;
      } else if (curKey === '任务') {
        out.task = out.task ? (out.task + '\n' + line) : line;
      } else if (curKey === '原因' || curKey === '说明') {
        out.reason = out.reason ? (out.reason + '\n' + line) : line;
      } else {
        out.extra.push(line);
      }
    }
    if (!out.agent && !out.invocation && !out.task && !out.model) return null;
    return out;
  }

  function inferAgentKeyFromText(text) {
    var s = String(text || '').toLowerCase();
    if (!s) return '';
    if (/antigravity|\bagy\b|\bneon\b/.test(s)) return 'antigravity';
    if (/claude/.test(s)) return 'claude';
    if (/minimax|\bmcode\b/.test(s)) return 'mcode';
    if (/\bcodex\b/.test(s)) return 'codex';
    if (/\bkimi\b/.test(s)) return 'kimi';
    if (/\bglm\b/.test(s)) return 'glm';
    return '';
  }

  function inferClientKeyFromText(text) {
    var s = String(text || '').toLowerCase();
    if (!s) return '';
    if (/claude\s*code|\bcli:claude\b/.test(s)) return 'claude';
    if (/antigravity|\bagy\b|\bcli:agy\b/.test(s)) return 'antigravity';
    if (/minimax\s*code|\bmcode\b|\bcli:mcode\b/.test(s)) return 'mcode';
    if (/\bcodex\b/.test(s)) return 'codex';
    return '';
  }

  function extractModelFromLead(lead, title, targetAgent) {
    var s = String(lead || '').trim();
    if (s) {
      var segs = s.split(/[，,；;·|]+/);
      for (var i = 0; i < segs.length; i += 1) {
        var seg = segs[i].trim();
        if (!seg || /^(?:通过|使用|调用|隔离副本|只读)/.test(seg)) continue;
        if (/\b(?:kimi|glm|opus|sonnet|haiku|neon|gemini|minimax|deepseek|qwen|gpt)\b/i.test(seg)) {
          return seg.replace(/^模型\s*[=：:]?\s*/, '').trim();
        }
      }
    }
    var t = String(title || '');
    if (!targetAgent || targetAgent === 'claude' || targetAgent === 'antigravity') {
      var km = /\b(kimi(?:\s+k[\d.]+(?:\s+pro)?)?|glm[- ]?[\d.]+\w*|opus(?:\s*[\d.]+)?|sonnet(?:\s*[\d.]+)?|gemini[- ]?[\d.]+\S*|neon)\b/i.exec(t);
      if (km) return km[1].trim();
    }
    return '';
  }

  function extractRoleFromTitle(title) {
    var t = String(title || '').trim();
    if (!t) return '';
    var parts = t.split(/\s*[·|／/—–]\s*/);
    if (parts.length >= 2) {
      for (var i = parts.length - 1; i >= 0; i -= 1) {
        var seg = parts[i].trim();
        if (!seg || seg.length > 24) continue;
        if (/^(?:交给|交由|派给|指派|调用|切换|改由|阶段开始|阶段未成功|阶段完成|接续|继续|实现|修复|开发|编写|排查|优化|重构|新增|修改|更新|完善|补齐|清理|合入|提交|处理|解决|支持|改造|升级|集成|(?:只|仅|重新|二次)?复核.+|(?:只|仅)?(?:审查|检查|核对|验证).+)/.test(seg)) continue;
        if (/^(?:antigravity|agy|claude(?:\s*code)?|minimax(?:\s*code)?|mcode|codex|hub|kimi|glm|neon|design|develop|review|orchestrate)$/i.test(seg)) continue;
        return seg;
      }
    }
    return '';
  }

  function parseHandoffMeta(ev) {
    var title = String((ev && ev.title) || '').trim();
    var body = String((ev && ev.body) || '').trim();
    var hub = parseHubDispatch(body) || parseHubDispatch(title);
    var dispatcher = ev.source === 'hub-autonomy' ? 'Hub 调度' :
      (agentName(ev.agent) || (ev.source === 'codex-dispatch' ? 'Codex' : '调度者'));
    var role = (hub && hub.role) || extractRoleFromTitle(title);
    var invocation = (hub && hub.invocation) || '';
    var task = '';
    if (hub) {
      task = [hub.task, hub.reason, hub.extra.join('\n')].filter(Boolean).join('\n').trim();
    } else if (body) {
      var m = /^((?:通过|使用)[^。\n]{2,120}?(?:调用|CLI|Claude\s*Code|Antigravity|MiniMax\s*Code)[^。\n]{0,120})[。]\s*([\s\S]*)$/.exec(body);
      if (m) {
        invocation = m[1].trim();
        task = m[2].trim() || body;
      } else {
        task = body;
      }
    }
    var targetAgent = inferClientKeyFromText(invocation) ||
      (hub && hub.agent ? (agentKeyOf(hub.agent) || inferAgentKeyFromText(hub.agent)) : '') ||
      inferClientKeyFromText(title) ||
      inferClientKeyFromText(body.slice(0, 160)) ||
      inferAgentKeyFromText(title) ||
      inferAgentKeyFromText(body.slice(0, 120));
    var model = (hub && hub.model) || (ev && ev.model) || extractModelFromLead(invocation, title, targetAgent);
    if (!model && hub && hub.agent && agentKeyOf(hub.agent) !== targetAgent) {
      model = hub.agent;
    }
    if (!task && title) {
      if (!/^交给\s*/.test(title)) {
        task = title;
      } else {
        var tp = title.split(/\s*[·|／/—–]\s*/);
        if (tp.length >= 2 && tp[tp.length - 1].trim() !== role) {
          task = tp.slice(1).join(' · ').trim();
        }
      }
    }
    return {
      dispatcher: dispatcher,
      role: role,
      targetAgent: targetAgent,
      invocation: invocation,
      model: model,
      task: task,
      title: title,
      time: ev.time || '',
      isHub: !!hub
    };
  }

  function hasReviewablePatch(d) {
    if (!d) return false;
    if (d.diff && d.diff.length) return true;
    if (d.gate && (d.gate.ready || d.gate.patchSha256)) return true;
    if (d.review && d.review.present) return true;
    return false;
  }

  function extractBriefGoal(brief) {
    if (!brief) return '';
    var lines = String(brief).split(/\r?\n/);
    var kept = [];
    for (var i = 0; i < lines.length; i += 1) {
      var line = lines[i].trim().replace(/^#+\s*/, '');
      if (!line) {
        if (kept.length) break;
        continue;
      }
      if (/^[-=*_]{3,}$/.test(line)) continue;
      kept.push(line);
      if (kept.join(' ').length >= 160 || kept.length >= 2) break;
    }
    var out = kept.join(' ').trim();
    return out.length > 180 ? out.slice(0, 178) + ' …' : out;
  }

  function mkReply(text, raw, kind) {
    return { text: text || '', hasRawExtra: !!raw, rawExtra: raw || '', rawKind: kind || '', editFiles: [], editCount: 0, hashes: [] };
  }

  function extractReadableReply(raw, isReview) {
    var text = String(raw === null || raw === undefined ? '' : raw).trim();
    if (!text) return mkReply();
    var lines = text.split(/\r?\n/);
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
      var editFiles = [];
      var seenFiles = Object.create(null);
      var editCount = 0;
      for (var j = 0; j < lines.length; j += 1) {
        var line = lines[j];
        var trimmed = line.trim();
        if (trimmed === MARK_REPORT) {
          mode = 'report';
          continue;
        }
        if (trimmed.indexOf(MARK_EDIT) === 0) {
          mode = 'edit';
          editCount += 1;
          var fname = trimmed.slice(MARK_EDIT.length).trim().split(/\s+/)[0] || '';
          if (fname && !seenFiles[fname]) {
            seenFiles[fname] = true;
            editFiles.push(fname);
          }
          continue;
        }
        if (trimmed === MARK_END) {
          mode = 'none';
          continue;
        }
        if (mode === 'report') reportLines.push(line);
      }
      var reportText = reportLines.join('\n').trim();
      if (!reportText && editCount > 0) {
        reportText = '提交了 ' + num(editCount) + ' 处代码变更块' +
          (editFiles.length ? '（' + editFiles.join('、') + '）' : '') + '，具体代码已收入下方原始文稿。';
      }
      return {
        text: reportText || text,
        hasRawExtra: editCount > 0,
        rawExtra: text,
        editFiles: editFiles,
        editCount: editCount,
        hashes: []
      };
    }

    var hashes = [];
    var cleaned = [];
    var strippedAny = false;
    for (var k = 0; k < lines.length; k += 1) {
      var ln = lines[k];
      var tln = ln.trim();
      if (!tln && cleaned.length === 0) continue;
      if (/^[0-9a-f]{40,64}$/i.test(tln)) {
        hashes.push(tln);
        strippedAny = true;
        continue;
      }
      var labeledHash = /^(?:[a-z0-9_.-]*(?:sha256|hash)|patch[_\s-]?sha256|review[_\s-]?sha256)\s*[:=]\s*([0-9a-f]{32,64})$/i.exec(tln) ||
        (isReview && /^(?:COVERED|FULL_PATCH)\s*[:=\s]\s*(?:sha256[:=])?([0-9a-f]{32,64})(?:[\s,]+[0-9a-f]{32,64})*$/i.exec(tln));
      if (labeledHash) {
        hashes.push(labeledHash[1]);
        strippedAny = true;
        continue;
      }
      var verdictHash = /^(PASS|FAIL|BLOCK|CHANGES_REQUESTED)\s+([0-9a-f]{32,64})(.*)$/i.exec(tln);
      if (verdictHash) {
        hashes.push(verdictHash[2]);
        strippedAny = true;
        var rest = verdictHash[3].trim();
        if (rest) cleaned.push(rest);
        else if (!isReview) cleaned.push(verdictHash[1]);
        continue;
      }
      if (isReview && /^(PASS|FAIL|BLOCK|CHANGES_REQUESTED)$/i.test(tln) && cleaned.length === 0 && lines.length > 1) {
        strippedAny = true;
        continue;
      }
      cleaned.push(ln);
    }
    var outText = cleaned.join('\n').trim();
    if (!outText && !(isReview && strippedAny)) outText = text;
    return {
      text: outText,
      hasRawExtra: strippedAny && outText !== text,
      rawExtra: text,
      editFiles: [],
      editCount: 0,
      hashes: hashes
    };
  }
  async function api(path, options) {
    var opts = options || {};
    opts.headers = Object.assign({ Accept: 'application/json' }, opts.headers || {});
    var res = await fetch(path, opts);
    if (!res.ok) {
      var detail = '';
      try {
        var text = await res.text();
        if (text) {
          try {
            var parsed = JSON.parse(text);
            detail = (parsed && (parsed.detail || parsed.message || parsed.error))
              ? String(parsed.detail || parsed.message || parsed.error)
              : text.slice(0, 200);
          } catch (jsonErr) {
            detail = text.slice(0, 200);
          }
        }
      } catch (e) {
        /* 忽略 */
      }
      var err = new Error('HTTP ' + res.status + (detail ? '：' + detail : ''));
      err.status = res.status;
      err.detail = detail;
      throw err;
    }
    return res.json();
  }

  // ---------- 视图模式、统一收件箱与严格路由 ----------

  function isPlainClick(e) {
    return e && e.button === 0 && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey;
  }

  function setViewMode(mode) {
    if (mode !== 'detail') closeEventStream();
    state.viewMode = mode;
    var isInbox = mode === 'inbox';
    var isDetail = mode === 'detail';
    var isResolving = mode === 'resolving';
    var isError = mode === 'error';
    if (qs('inboxView')) qs('inboxView').hidden = !isInbox;
    if (!isInbox && qs('queueView')) qs('queueView').hidden = true;
    if (state.queue && state.queue.setVisible) {
      state.queue.setVisible(isInbox);
    }
    if (qs('detailView')) qs('detailView').hidden = !(isDetail || isResolving);
    if (qs('detailError')) qs('detailError').hidden = !isError;
    if (qs('detailNav')) qs('detailNav').hidden = !isDetail;
    if (qs('detailToolbar')) qs('detailToolbar').hidden = !isDetail;
    if (qs('backToInbox')) qs('backToInbox').hidden = isInbox;
    if (!isInbox && state.inbox && state.inbox.closeDialog) {
      state.inbox.closeDialog();
    }
  }

  function buildInboxUrl(project, bucket, query, viewMode, archiveScope) {
    var p = new URLSearchParams();
    if (project) p.set('project', project);
    if (bucket && bucket !== 'all') p.set('bucket', bucket);
    if (query && String(query).trim()) p.set('q', String(query).trim());
    if (viewMode === 'flat') p.set('view', 'flat');
    if (archiveScope === 'archived') p.set('archive', 'archived');
    var qsText = p.toString();
    return qsText ? ('/external.html?' + qsText) : '/external.html';
  }

  function syncInboxUrl(replace) {
    var url = buildInboxUrl(
      state.inboxProjectFilter,
      state.inboxBucket,
      state.inboxQuery,
      state.inboxViewMode,
      state.inboxArchiveScope
    );
    try {
      if (replace) history.replaceState(null, '', url);
      else history.pushState(null, '', url);
    } catch (e) {
      /* 忽略 */
    }
  }

  function ensureQueueController() {
    if (state.queue || !window.SayHiExternalQueue || !qs('queueView')) return state.queue;
    state.queue = window.SayHiExternalQueue.create({
      container: qs('queueView'),
      helpers: {
        num: num,
        short: short,
        shortTime: shortTime
      },
      onOpenRun: function (item, hash) {
        if (!item || !item.projectId || !item.runId) return;
        navigateToDetail(item.projectId, item.runId, hash || '', false);
      }
    });
    return state.queue;
  }

  function ensureInboxController() {
    if (state.inbox || !window.SayHiExternalInbox) return state.inbox;
    state.inbox = window.SayHiExternalInbox.create({
      container: qs('inboxView'),
      helpers: {
        num: num,
        short: short,
        shortTime: shortTime,
        timeOf: timeOf,
        statusText: statusText,
        dotClass: dotClass,
        agentName: agentName,
        stageLabel: function (s) { return label(STAGE_LABEL, s); },
        verdictLabel: function (v) { return label(VERDICT_LABEL, v); }
      },
      onOpenRun: function (item, hash) {
        if (!item || !item.projectId || !item.runId) return;
        navigateToDetail(item.projectId, item.runId, hash || '', false);
      },
      onRefresh: function () {
        loadInbox(true);
      },
      onProjectFilterChange: function (pid, filters) {
        state.inboxProjectFilter = pid || '';
        if (filters) {
          if (typeof filters.bucket === 'string') state.inboxBucket = filters.bucket || 'all';
          if (typeof filters.query === 'string') state.inboxQuery = filters.query;
          if (typeof filters.viewMode === 'string') state.inboxViewMode = filters.viewMode === 'flat' ? 'flat' : 'grouped';
          if (typeof filters.archiveScope === 'string') state.inboxArchiveScope = filters.archiveScope === 'archived' ? 'archived' : 'active';
        }
        syncInboxUrl(true);
        loadInbox(true);
      },
      onFilterStateChange: function (filters) {
        state.inboxBucket = (filters && filters.bucket) || 'all';
        state.inboxQuery = (filters && filters.query) || '';
        state.inboxViewMode = (filters && filters.viewMode === 'flat') ? 'flat' : 'grouped';
        state.inboxArchiveScope = (filters && filters.archiveScope === 'archived') ? 'archived' : 'active';
        syncInboxUrl(true);
      },
      onArchiveAction: async function (mode, payload) {
        var endpoint = '/api/external/projects/' + encodeURIComponent(payload.projectId) +
          '/runs/' + encodeURIComponent(payload.runId) +
          (mode === 'archive' ? '/archive' : '/unarchive');
        var body = mode === 'archive'
          ? { reason: payload.reason, stateVersion: payload.stateVersion }
          : { stateVersion: payload.stateVersion };
        return api(endpoint, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(body)
        });
      },
      onStatus: function (text, isError) {
        if (state.viewMode === 'inbox') setStatus(text, isError);
      }
    });
    return state.inbox;
  }

  function enterInboxMode(projectFilter, bucket, query, viewMode, archiveScope) {
    state.gen += 1;
    state.activeViewKey = 'inbox';
    state.projectId = '';
    state.runId = '';
    state.runKey = '';
    state.detail = null;
    state.aggregate = null;
    state.frozen = null;
    if (state.detailAbort) { try { state.detailAbort.abort(); } catch (e) { /* 忽略 */ } state.detailAbort = null; }
    if (state.historyAbort) { try { state.historyAbort.abort(); } catch (e) { /* 忽略 */ } state.historyAbort = null; }
    state.loading = false;
    state.historyLoading = false;
    state.queued = false;
    state.queuedForceFullLegacy = false;
    state.pendingHash = '';
    closeConfirm();
    if (window.SayHiExternalAtlas) window.SayHiExternalAtlas.destroy();
    setViewMode('inbox');
    var validBuckets = { all: true, pending_approval: true, running: true, attention: true, history: true };
    state.inboxProjectFilter = projectFilter || '';
    state.inboxBucket = validBuckets[bucket] ? bucket : 'all';
    state.inboxQuery = query || '';
    if (viewMode === 'flat' || viewMode === 'grouped') state.inboxViewMode = viewMode;
    if (archiveScope === 'archived' || archiveScope === 'active') state.inboxArchiveScope = archiveScope;
    syncApprovalNavReminder(null);
    document.title = BASE_INBOX_TITLE;
    var ctrl = ensureInboxController();
    if (ctrl) {
      ctrl.setState({
        bucket: state.inboxBucket,
        project: state.inboxProjectFilter,
        query: state.inboxQuery,
        viewMode: state.inboxViewMode,
        archiveScope: state.inboxArchiveScope,
        focusRunKey: state.lastViewedRunKey,
        loading: true,
        error: ''
      });
    }
    setStatus('正在加载跨项目统一收件箱…', false);
    loadInbox(true);
  }

  function navigateToInbox(projectFilter, bucket, query, replace) {
    var url = buildInboxUrl(
      projectFilter || '',
      bucket || 'all',
      query || '',
      state.inboxViewMode,
      state.inboxArchiveScope
    );
    try {
      if (replace) history.replaceState(null, '', url);
      else history.pushState(null, '', url);
    } catch (e) {
      /* 忽略 */
    }
    enterInboxMode(
      projectFilter || '',
      bucket || 'all',
      query || '',
      state.inboxViewMode,
      state.inboxArchiveScope
    );
  }

  async function loadInbox(manual) {
    if (state.viewMode !== 'inbox' || state.activeViewKey !== 'inbox') return;
    if (state.inboxLoading) {
      if (manual) state.inboxQueued = true;
      return;
    }
    state.inboxLoading = true;
    var gen = state.gen;
    var viewKey = state.activeViewKey;
    var filterProj = state.inboxProjectFilter;
    try {
      var endpoint = filterProj
        ? ('/api/external/inbox?project=' + encodeURIComponent(filterProj))
        : '/api/external/inbox';
      var queueEndpoint = filterProj
        ? ('/api/external/queue?project=' + encodeURIComponent(filterProj))
        : '/api/external/queue';
      var queuePromise = api(queueEndpoint).catch(function () { return null; });
      var data = await api(endpoint);
      var queueData = await queuePromise;
      if (gen !== state.gen || viewKey !== state.activeViewKey || state.viewMode !== 'inbox') {
        return;
      }
      if (filterProj !== state.inboxProjectFilter) {
        state.inboxQueued = true;
        return;
      }
      state.inboxData = data;
      state.queueData = queueData;
      var qCtrl = ensureQueueController();
      if (qCtrl) {
        qCtrl.setData(queueData, true);
      }
      var ctrl = ensureInboxController();
      if (ctrl) {
        ctrl.setState({
          data: data,
          loading: false,
          error: '',
          project: state.inboxProjectFilter,
          bucket: state.inboxBucket,
          query: state.inboxQuery,
          viewMode: state.inboxViewMode,
          archiveScope: state.inboxArchiveScope
        });
      }
      var c = (data && data.counts) || {};
      updateInboxTabTitle(data);
      var pendingNote = c.pendingApproval > 0 ? (' · 待我审批 ' + num(c.pendingApproval)) : '';
      var archivedNote = c.archivedCount > 0 ? (' · 已归档 ' + num(c.archivedCount)) : '';
      setStatus('统一收件箱' + pendingNote + archivedNote + ' · 更新于 ' + clock(), false);
    } catch (e) {
      if (gen !== state.gen || viewKey !== state.activeViewKey || state.viewMode !== 'inbox') {
        return;
      }
      var errMsg = (e.status === 403 || e.status === 400) && filterProj
        ? ('项目「' + filterProj + '」不可访问：' + (e.detail || e.message))
        : ('读取统一收件箱失败：' + (e.detail || e.message));
      var ctrlErr = ensureInboxController();
      if (ctrlErr) {
        ctrlErr.setState({
          data: (e.status === 403 || e.status === 400) ? null : state.inboxData,
          loading: false,
          error: errMsg,
          project: state.inboxProjectFilter
        });
      }
      if (e.status === 403 || e.status === 400) {
        state.queueData = null;
        var qCtrlErr = ensureQueueController();
        if (qCtrlErr) qCtrlErr.setData(null, false);
      }
      setStatus(errMsg, true);
    } finally {
      state.inboxLoading = false;
      if (state.inboxQueued) {
        state.inboxQueued = false;
        if (state.viewMode === 'inbox' && state.activeViewKey === 'inbox') {
          loadInbox(false);
        }
      }
    }
  }

  function showTargetError(info) {
    state.gen += 1;
    state.activeViewKey = 'error';
    state.projectId = '';
    state.runId = '';
    state.runKey = '';
    state.detail = null;
    state.aggregate = null;
    state.frozen = null;
    if (state.detailAbort) { try { state.detailAbort.abort(); } catch (e) { /* 忽略 */ } state.detailAbort = null; }
    if (state.historyAbort) { try { state.historyAbort.abort(); } catch (e) { /* 忽略 */ } state.historyAbort = null; }
    state.loading = false;
    state.historyLoading = false;
    state.queued = false;
    state.queuedForceFullLegacy = false;
    state.pendingHash = '';
    closeConfirm();
    syncApprovalNavReminder(null);
    if (window.SayHiExternalAtlas) window.SayHiExternalAtlas.destroy();
    setViewMode('error');
    document.title = (info.title || '目标不可用') + ' · 外部执行';

    var box = qs('detailError');
    clear(box);
    box.appendChild(el('h2', null, info.title || '无法打开目标工单'));
    box.appendChild(el('p', 'summary', info.reason || '请求的工单不存在、已过期或不在当前授权范围内。'));

    var rows = [];
    if (info.projectId) rows.push(['请求项目', info.projectId]);
    if (info.runId) rows.push(['请求工单号', info.runId]);
    if (info.status) rows.push(['服务端状态', 'HTTP ' + info.status]);
    if (rows.length) box.appendChild(dl(rows));

    if (info.candidates && info.candidates.length) {
      var list = el('div', 'target-error-candidates');
      for (var i = 0; i < info.candidates.length; i += 1) {
        var it = info.candidates[i];
        var itemBox = el('div', 'inbox-item is-' + (it.bucket || 'history'));
        var top = el('div', 'inbox-item-top');
        var a = el('a', 'inbox-item-title', (it.title || '未命名任务') + ' · 项目 ' + (it.projectName || it.projectId));
        var targetHash = info.hash || '';
        a.href = '/external.html?project=' + encodeURIComponent(it.projectId) +
          '&run=' + encodeURIComponent(it.runId) + targetHash;
        (function (cand, h) {
          a.addEventListener('click', function (e) {
            if (!isPlainClick(e)) return;
            e.preventDefault();
            navigateToDetail(cand.projectId, cand.runId, h, false);
          });
        })(it, targetHash);
        top.appendChild(a);
        top.appendChild(el('span', 'pill is-mono', '工单 ' + (it.shortRunId || short(it.runId))));
        itemBox.appendChild(top);
        var meta = [
          '项目 ID：' + it.projectId,
          '状态：' + statusText(it.state),
          it.patchSummary ? ('补丁：' + it.patchSummary) : '',
          it.changeStat || ''
        ].filter(Boolean).join(' · ');
        itemBox.appendChild(el('div', 'inbox-item-note', meta));
        list.appendChild(itemBox);
      }
      box.appendChild(list);
    }

    var actions = el('div', 'actions');
    if (info.hideBack !== true) {
      var backLink = el('a', 'btn-primary inbox-action-link', '← 返回统一收件箱');
      backLink.href = '/external.html';
      backLink.addEventListener('click', function (e) {
        if (!isPlainClick(e)) return;
        e.preventDefault();
        if (state.enabledReady) navigateToInbox('', 'all', '', false);
        else connectAndStart();
      });
      actions.appendChild(backLink);
    }
    if (info.retryFn) {
      var retryBtn = el('button', 'btn-ghost', '重试加载');
      retryBtn.type = 'button';
      retryBtn.addEventListener('click', info.retryFn);
      actions.appendChild(retryBtn);
    }
    if (actions.childNodes.length) box.appendChild(actions);
    if (info.hideBack === true && qs('backToInbox')) qs('backToInbox').hidden = true;
    setStatus(info.statusText || info.title || '目标工单不可用', true);
  }

  function fillSelectExact(select, items, valueKey, labelFn, current, fallbackLabel) {
    clear(select);
    var matched = false;
    for (var i = 0; i < items.length; i += 1) {
      var opt = el('option', null, labelFn(items[i]));
      opt.value = items[i][valueKey];
      select.appendChild(opt);
      if (items[i][valueKey] === current) matched = true;
    }
    if (current && !matched) {
      var curOpt = el('option', null, fallbackLabel || current);
      curOpt.value = current;
      select.insertBefore(curOpt, select.firstChild);
    }
    if (current) select.value = current;
  }

  /** 仅用于详情页顶部快捷选择器展示，绝不改写当前选中的 projectId/runId 或自动跳单。 */
  async function loadDetailSwitchers(projectId, runId, gen, viewKey) {
    try {
      var results = await Promise.all([
        api('/api/external/projects').catch(function () { return null; }),
        api('/api/external/projects/' + encodeURIComponent(projectId) + '/runs').catch(function () { return null; })
      ]);
      if (gen !== state.gen || viewKey !== state.activeViewKey || state.viewMode !== 'detail') return;
      if (results[0]) {
        fillSelectExact(qs('project'), results[0], 'projectId', function (p) {
          return p.projectId + (p.name && p.name !== p.projectId ? ' · ' + p.name : '');
        }, projectId, projectId);
      }
      if (results[1]) {
        fillSelectExact(qs('run'), results[1], 'runId', function (r) {
          return (r.title || '未命名') + ' · ' + label(STATUS_LABEL, r.state) + ' · ' + short(r.runId);
        }, runId, short(runId));
      }
    } catch (e) {
      /* 顶部快捷选择器加载失败不影响当前工单详情 */
    }
  }

  function enterDetailMode(projectId, runId, hash) {
    var key = projectId + '/' + runId;
    var viewKey = 'detail:' + key;
    resetRun(key);
    state.projectId = projectId;
    state.runId = runId;
    state.lastViewedRunKey = projectId + '::' + runId;
    state.activeViewKey = viewKey;
    state.pendingHash = hash || '';
    setViewMode('detail');
    showLoading();
    document.title = '工单 ' + short(runId) + ' · 外部执行';
    setStatus('正在读取工单 ' + short(runId) + '…', false);
    fillSelectExact(qs('project'), [], 'projectId', function (x) { return x.projectId; }, projectId, projectId);
    fillSelectExact(qs('run'), [], 'runId', function (x) { return x.runId; }, runId, short(runId));
    loadDetailSwitchers(projectId, runId, state.gen, viewKey);
    loadDetail(true);
  }

  function navigateToDetail(projectId, runId, hash, replace) {
    var h = hash || '';
    var url = '/external.html?project=' + encodeURIComponent(projectId) +
      '&run=' + encodeURIComponent(runId) + h;
    if (state.viewMode === 'detail' && state.projectId === projectId && state.runId === runId &&
        state.activeViewKey === 'detail:' + projectId + '/' + runId) {
      try {
        if (location.pathname + location.search + location.hash !== url) {
          history.replaceState(null, '', url);
        }
      } catch (e) {
        /* 忽略 */
      }
      state.pendingHash = h;
      if (h && !(qs('confirm') && qs('confirm').open)) {
        if (h === '#approval') focusApprovalSection(true);
        else revealSection(h, true);
      }
      return;
    }
    try {
      if (replace) history.replaceState(null, '', url);
      else history.pushState(null, '', url);
    } catch (e) {
      /* 忽略 */
    }
    enterDetailMode(projectId, runId, h);
  }

  async function resolveLegacyRunLink(runId, hash) {
    resetRun('');
    state.projectId = '';
    state.runId = '';
    state.pendingHash = '';
    var gen = state.gen;
    var viewKey = 'resolve:' + runId;
    state.activeViewKey = viewKey;
    setViewMode('resolving');
    showLoading();
    document.title = '核对工单 ' + short(runId) + ' · 外部执行';
    setStatus('正在核对历史工单链接…', false);
    try {
      var data = await api('/api/external/inbox');
      if (gen !== state.gen || viewKey !== state.activeViewKey || state.viewMode !== 'resolving') return;
      var items = (data && data.items) || [];
      var matches = [];
      for (var i = 0; i < items.length; i += 1) {
        if (items[i] && items[i].runId === runId) matches.push(items[i]);
      }
      if (matches.length === 1) {
        navigateToDetail(matches[0].projectId, runId, hash || '', true);
      } else if (matches.length === 0) {
        showTargetError({
          title: '未找到指定工单',
          runId: runId,
          reason: '该历史链接未携带项目标识，且在当前已授权项目中未找到此工单（可能无效、已过期，或所属项目未在外部白名单中授权）。为防止误审，系统不会自动跳转到其他工单。'
        });
      } else {
        showTargetError({
          title: '工单号命中多个项目，请明确选择',
          runId: runId,
          hash: hash || '',
          reason: '该历史链接未携带项目标识，且多个已授权项目中均存在该工单号。为防止打开错项目或误批，请从下方明确点选目标工单：',
          candidates: matches
        });
      }
    } catch (e) {
      if (gen !== state.gen || viewKey !== state.activeViewKey || state.viewMode !== 'resolving') return;
      showTargetError({
        title: '无法核对历史工单链接',
        runId: runId,
        status: e.status || '',
        reason: e.detail || e.message,
        retryFn: function () { resolveLegacyRunLink(runId, hash); }
      });
    }
  }

  function routeFromLocation() {
    var params = new URLSearchParams(location.search);
    var p = (params.get('project') || '').trim();
    var r = (params.get('run') || '').trim();
    var h = location.hash || '';
    if (!r) {
      var v = (params.get('view') || '').trim();
      var a = (params.get('archive') || '').trim();
      var focus = (params.get('focus') || '').trim();
      if (focus && p) state.lastViewedRunKey = p + '::' + focus;
      enterInboxMode(
        p,
        (params.get('bucket') || '').trim(),
        (params.get('q') || '').trim(),
        v === 'flat' ? 'flat' : 'grouped',
        a === 'archived' ? 'archived' : 'active'
      );
      return;
    }
    if (!p) {
      resolveLegacyRunLink(r, h);
      return;
    }
    if (state.viewMode === 'detail' && state.projectId === p && state.runId === r &&
        state.activeViewKey === 'detail:' + p + '/' + r) {
      state.pendingHash = h;
      if (h && !(qs('confirm') && qs('confirm').open)) {
        if (h === '#approval') focusApprovalSection(true);
        else revealSection(h, true);
      }
      return;
    }
    enterDetailMode(p, r, h);
  }

  // ---------- 详情与锚点 ----------

  var eventStream = null;
  var streamRefresh = null;
  var needsSnapshot = false;
  var lastStreamCheck = 0;
  var streamRetryAt = 0;

  function streamNotice(text) {
    var label = qs('eventStreamStatus');
    if (!label) {
      label = el('span', 'sub');
      label.id = 'eventStreamStatus';
      var mode = qs('timelineMode');
      if (!mode) return;
      mode.after(label);
    }
    label.textContent = ' · ' + text;
  }

  function closeEventStream() {
    if (eventStream) eventStream.close();
    eventStream = null;
    clearTimeout(streamRefresh);
    streamRefresh = null;
    needsSnapshot = false;
    lastStreamCheck = 0;
    streamRetryAt = 0;
  }

  function openEventStream() {
    if (eventStream || document.hidden || Date.now() < streamRetryAt ||
        state.viewMode !== 'detail' || !state.runId) return;
    if (!window.EventSource) {
      streamNotice('定时刷新');
      return;
    }
    var key = state.runKey;
    var stream;
    try {
      var suffix = state.eventCursor ? '?after=' + encodeURIComponent(state.eventCursor) : '';
      stream = new EventSource(detailUrl('') + '/events/stream' + suffix);
    } catch (_) {
      streamNotice('定时刷新');
      return;
    }
    eventStream = stream;
    streamNotice('正在连接');
    stream.onopen = function () {
      if (eventStream === stream) streamNotice('实时更新');
    };
    stream.onerror = function () {
      if (eventStream !== stream) return;
      streamNotice('断线 · 定时补拉');
      // 短暂断线交给 EventSource 携带 Last-Event-ID 重连。永久关闭后以最后读到的详情游标重建。
      if (stream.readyState === 2) {
        closeEventStream();
        streamRetryAt = Date.now() + 30000;
      }
    };
    stream.addEventListener('progress', function (event) {
      if (eventStream !== stream || state.runKey !== key) return;
      var frame;
      try { frame = JSON.parse(event.data); } catch (_) { return; }
      if (!frame || frame.projectId !== state.projectId || frame.runId !== state.runId) return;
      needsSnapshot = needsSnapshot || frame.reset === true;
      if (streamRefresh !== null) return;
      streamRefresh = setTimeout(function () {
        streamRefresh = null;
        if (eventStream !== stream || key !== state.runKey || document.hidden) return;
        // 仅确认成功载入的详情游标。SSE 预览不写入事件表，避免重复计量和覆盖审批。
        var reset = needsSnapshot;
        needsSnapshot = false;
        lastStreamCheck = Date.now();
        if (state.loading) {
          // 沿用 loadDetail 的 finally 排队机制；同一批只补一次，强制重读不能被后来的普通帧取消。
          state.queued = true;
          if (reset) state.queuedForceFullLegacy = true;
          return;
        }
        loadDetail(false, { forceFullLegacy: reset });
      }, 120);
    });
  }

  function detailUrl(after) {
    var base = '/api/external/projects/' + encodeURIComponent(state.projectId) + '/runs/' + encodeURIComponent(state.runId);
    return after ? base + '?after=' + encodeURIComponent(after) : base;
  }

  function revealSection(hash, smooth) {
    if (!hash || hash.charAt(0) !== '#') return false;
    var id = hash.slice(1);
    if (!id) return false;
    var target = qs(id);
    if (!target || target.hidden) return false;
    var details = null;
    if (target.tagName === 'DETAILS') {
      details = target;
    } else if (target.firstElementChild && target.firstElementChild.tagName === 'DETAILS') {
      details = target.firstElementChild;
    } else if (target.closest) {
      details = target.closest('details');
    }
    if (details && !details.open) {
      details.open = true;
      var sec = details.getAttribute('data-section');
      if (sec) state.openSections[sec] = true;
      if (details.id === 'rawEventsDrawer') {
        state.expanded.__rawDrawer = true;
        state.rawSig = '';
        paintEvents();
      }
    }
    requestAnimationFrame(function () {
      try {
        target.scrollIntoView({ behavior: smooth ? 'smooth' : 'auto', block: 'start' });
      } catch (e) {
        target.scrollIntoView();
      }
    });
    return true;
  }

  function resetSectionDrawers() {
    environmentVersion = '';
    if (qs('environment')) {
      qs('environment').querySelector('.body').textContent = '';
      qs('environmentMeta').textContent = '展开检查环境与本单绑定';
    }
    var list = document.querySelectorAll('details.section-details');
    for (var i = 0; i < list.length; i += 1) {
      var sec = list[i].getAttribute('data-section');
      list[i].open = !!(sec && state.openSections[sec]);
    }
    var raw = qs('rawEventsDrawer');
    if (raw) raw.open = !!state.expanded.__rawDrawer;
  }

  function resetRun(key) {
    closeEventStream();
    state.gen += 1; // 任何切换都作废在途响应与已发起的确认
    if (state.detailAbort) {
      try { state.detailAbort.abort(); } catch (e) { /* 忽略 */ }
      state.detailAbort = null;
    }
    if (state.historyAbort) {
      try { state.historyAbort.abort(); } catch (e) { /* 忽略 */ }
      state.historyAbort = null;
    }
    state.runKey = key;
    state.cursor = '';
    state.eventMap = Object.create(null);
    state.eventCursor = '';
    state.beforeCursor = '';
    state.hasOlder = false;
    state.omittedBeforeCount = 0;
    state.eventWindow = null;
    state.historyLoading = false;
    state.incrementalError = null;
    state.maxEventTime = '';
    state.pendingNewCount = 0;
    state.pendingNewCalls = 0;
    state.baseInvocations = null;
    state.newInvocationsDelta = 0;
    state.timelineCategory = 'all';
    state.selectedReviewVersion = 'current';
    state.summaryDeferred = false;
    state.expanded = {};
    state.openSections = {};
    state.sigs = {};
    state.nodes = {};
    state.rawList = [];
    state.rawLimit = RAW_PAGE_SIZE;
    state.rawSig = '';
    state.known = 0;
    state.detail = null;
    state.detailSeq = 0;
    state.aggregate = null;
    state.aggKey = '';
    state.aggVersion = '';
    state.aggChildCursor = '';
    state.aggChildEvents = Object.create(null);
    state.frozen = null;
    state.recoveryFrozen = null;
    state.recoveryBusy = false;
    state.recoveryFeedback = null;
    state.budgetFormOpen = false;
    state.budgetDraft = null;
    state.budgetBusy = false;
    state.budgetFeedback = null;
    state.budgetHistoryOpen = false;
    state.preflight = null;
    state.preflightBusy = false;
    state.preflightReportOpen = true;
    state.release = null;
    state.releaseBusy = false;
    state.releaseReportOpen = false;
    state.releaseAutoLoadedKey = '';
    state.loading = false;
    state.queued = false;
    state.queuedForceFullLegacy = false;
    syncApprovalNavReminder(null);
    state.usageScope = 'task';
    state.usageTraceOpen = false;
    state.usageStageModelOpen = true;
    state.usageStageModelStale = false;
    state.usageFilterRun = 'all';
    state.usageFilterCategory = 'all';
    state.usageFilterActor = 'all';
    state.usageFilterStage = 'all';
    state.usageFilterStatus = 'all';
    if (key) restoreRunUiState(key);
    closeConfirm();
    closeRecoveryConfirm();
    clear(qs('events'));
    clear(qs('flowSteps'));
    if (qs('timelineErrorBar')) { clear(qs('timelineErrorBar')); qs('timelineErrorBar').hidden = true; }
    if (qs('timelineMetaBar')) { clear(qs('timelineMetaBar')); qs('timelineMetaBar').hidden = true; }
    if (qs('timelineFilterBar')) { clear(qs('timelineFilterBar')); qs('timelineFilterBar').hidden = true; }
    if (qs('timelineNewNotice')) { clear(qs('timelineNewNotice')); qs('timelineNewNotice').hidden = true; }
    qs('aggregate').hidden = true;
    qs('aggregateJump').hidden = true;
    qs('approval').classList.remove('needs-attention');
    if (qs('toolAccess')) qs('toolAccess').hidden = true;
    clearTimeout(toolExpiryTimer);
    toolAccessVersion = '';
    if (window.SayHiExternalAtlas) {
      if (key) window.SayHiExternalAtlas.resetScope('detail:' + key);
      else window.SayHiExternalAtlas.destroy();
    }
    resetSectionDrawers();
  }

  function showLoading() {
    var ids = ['summary', 'stages', 'approval', 'preflight', 'release', 'review', 'files'];
    for (var i = 0; i < ids.length; i += 1) {
      var sec = qs(ids[i]);
      if (!sec) continue;
      var body = sec.querySelector('.body');
      if (!body) continue;
      clear(body);
      body.appendChild(el('p', 'empty', '读取中…'));
    }
    var diff = qs('diffBody');
    clear(diff);
    diff.appendChild(el('p', 'empty', '读取中…'));
    var flow = qs('flowSteps');
    clear(flow);
    flow.appendChild(el('li', 'empty', '正在整理执行经过…'));
    qs('eventCount').textContent = '';
    var metas = ['approvalMeta', 'preflightMeta', 'releaseMeta', 'diffMeta', 'reviewMeta', 'stagesMeta', 'filesMeta'];
    for (var m = 0; m < metas.length; m += 1) {
      var mn = qs(metas[m]);
      if (mn) {
        mn.textContent = '';
        mn.className = 'drawer-meta';
      }
    }
  }

  function mergeRunEvents(incoming, ew, isForwardDelta) {
    var map = state.eventMap || (state.eventMap = Object.create(null));
    var prevMaxTime = state.maxEventTime || '';
    var added = 0;
    var lateCount = 0;
    if (ew && ew.cursorReset === true) {
      // 服务端重启后保留已加载事件并幂等合并新窗口，不丢不重
    }
    var list = Array.isArray(incoming) ? incoming : [];
    for (var i = 0; i < list.length; i += 1) {
      var clean = sanitizeEventView(list[i]);
      if (!clean) continue;
      var k = eventKey(clean);
      var existed = map[k];
      if (!existed) {
        added += 1;
        if (isForwardDelta) {
          clean._recentDelta = true;
          if (clean.time && prevMaxTime && compareIsoTime(clean.time, prevMaxTime) < 0) {
            clean._lateArrival = true;
            lateCount += 1;
          }
        }
        map[k] = clean;
      } else {
        // 保留既有迟到/新到弱标，用最新公开字段幂等更新
        clean._lateArrival = !!existed._lateArrival;
        clean._recentDelta = !!existed._recentDelta;
        map[k] = clean;
      }
    }
    var keys = Object.keys(map);
    var merged = new Array(keys.length);
    var nextMaxTime = prevMaxTime;
    for (var j = 0; j < keys.length; j += 1) {
      var item = map[keys[j]];
      merged[j] = item;
      if (item.time && (!nextMaxTime || compareIsoTime(item.time, nextMaxTime) > 0)) {
        nextMaxTime = item.time;
      }
    }
    merged.sort(function (a, b) {
      var cmp = compareIsoTime(a.time, b.time);
      if (cmp !== 0) return cmp;
      var sa = Number(a.seq || 0);
      var sb = Number(b.seq || 0);
      if (sa !== sb) return sa - sb;
      return String(a.eventId || '') < String(b.eventId || '') ? -1 : (String(a.eventId || '') > String(b.eventId || '') ? 1 : 0);
    });
    state.maxEventTime = nextMaxTime;
    return { events: merged, added: added, lateCount: lateCount };
  }

  function renderTimelineErrorBar() {
    var bar = qs('timelineErrorBar');
    if (!bar) return;
    var err = state.incrementalError;
    if (!err) {
      clear(bar);
      bar.hidden = true;
      return;
    }
    clear(bar);
    bar.hidden = false;
    bar.appendChild(el('span', null,
      (err.mode === 'history' ? '加载更早历史异常' : '增量刷新异常') +
      '（已保留当前结论，' + (err.at || clock()) + '）：' + (err.message || '网络或服务异常')));
    var acts = el('div', 'timeline-error-actions');
    var retryBtn = el('button', 'btn-ghost', err.mode === 'history' ? '重新加载更早历史' : '重新读取增量');
    retryBtn.type = 'button';
    retryBtn.addEventListener('click', function () {
      state.incrementalError = null;
      renderTimelineErrorBar();
      if (err.mode === 'history') loadOlderHistory();
      else loadDetail(false);
    });
    var fullBtn = el('button', 'btn-primary', '重新读取完整详情（原接口）');
    fullBtn.type = 'button';
    fullBtn.addEventListener('click', function () {
      state.incrementalError = null;
      renderTimelineErrorBar();
      loadDetail(true, { forceFullLegacy: true });
    });
    acts.appendChild(retryBtn);
    acts.appendChild(fullBtn);
    bar.appendChild(acts);
  }

  function renderTimelineNewNotice() {
    var box = qs('timelineNewNotice');
    if (!box) return;
    if (state.pendingNewCount <= 0 && state.pendingNewCalls <= 0) {
      clear(box);
      box.hidden = true;
      return;
    }
    clear(box);
    box.hidden = false;
    var parts = [];
    if (state.pendingNewCount > 0) parts.push('收到 +' + num(state.pendingNewCount) + ' 条新事件');
    if (state.pendingNewCalls > 0) parts.push('+' + num(state.pendingNewCalls) + ' 次新调用');
    box.appendChild(el('span', null, parts.join(' · ') + '（当前保持回看位置，未抢占焦点）'));
    var acts = el('div', 'timeline-meta-actions');
    var goBtn = el('button', 'btn-primary', '查看最新进展');
    goBtn.type = 'button';
    goBtn.addEventListener('click', function () {
      state.pendingNewCount = 0;
      state.pendingNewCalls = 0;
      renderTimelineNewNotice();
      var list = qs('flowSteps');
      var target = list ? (state.sortOrder === 'asc' ? list.lastElementChild : list.firstElementChild) : null;
      if (target) {
        try { target.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (e) { target.scrollIntoView(); }
        target.classList.add('is-flash');
        setTimeout(function () { target.classList.remove('is-flash'); }, 1200);
      }
    });
    var dismissBtn = el('button', 'btn-ghost', '知道了');
    dismissBtn.type = 'button';
    dismissBtn.addEventListener('click', function () {
      state.pendingNewCount = 0;
      state.pendingNewCalls = 0;
      renderTimelineNewNotice();
    });
    acts.appendChild(goBtn);
    acts.appendChild(dismissBtn);
    box.appendChild(acts);
  }

  async function loadOlderHistory() {
    if (state.viewMode !== 'detail' || !state.projectId || !state.runId) return;
    if (!state.beforeCursor || state.historyLoading) return;
    var key = state.projectId + '/' + state.runId;
    var viewKey = 'detail:' + key;
    var gen = state.gen;
    var reqDetailSeq = state.detailSeq;
    state.historyLoading = true;
    state.incrementalError = null;
    renderTimelineErrorBar();
    if (state.detail) renderTimelineMetaBar(state.detail, state.aggregate);
    if (state.historyAbort) {
      try { state.historyAbort.abort(); } catch (e) { /* 忽略 */ }
    }
    var ctrl = (typeof AbortController === 'function') ? new AbortController() : null;
    state.historyAbort = ctrl;
    try {
      var d = await api(detailUrl(state.beforeCursor), ctrl ? { signal: ctrl.signal } : undefined);
      if (gen !== state.gen || key !== state.runKey || viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
        return;
      }
      if (!d || !d.project || !d.run || d.project.projectId !== state.projectId || d.run.runId !== state.runId) {
        return;
      }
      var ew = d.eventWindow || null;
      var merged = mergeRunEvents(d.events || [], ew, false);
      if (ew && ew.mode === 'before' && !ew.cursorReset && state.detail) {
        var totalAvail = Math.max(Number((state.eventWindow && state.eventWindow.totalAvailable) || 0), Number(ew.totalAvailable || 0), merged.events.length);
        var histUnloaded = Math.max(0, totalAvail - merged.events.length);
        state.beforeCursor = histUnloaded > 0 ? (ew.beforeCursor || '') : '';
        state.hasOlder = histUnloaded > 0 && !!ew.hasOlder && !!state.beforeCursor;
        state.omittedBeforeCount = histUnloaded;
        state.eventWindow = state.eventWindow
          ? Object.assign({}, state.eventWindow, { beforeCursor: state.beforeCursor, hasOlder: state.hasOlder, omittedBeforeCount: histUnloaded, totalAvailable: totalAvail })
          : ew;
        state.detail.events = merged.events;
      } else if (state.detail && state.detailSeq !== reqDetailSeq) {
        state.detail.events = merged.events;
        if (state.hasOlder && state.eventWindow) {
          var rem = Math.max(0, Number(state.eventWindow.totalAvailable || merged.events.length) - merged.events.length);
          state.omittedBeforeCount = rem;
          if (rem === 0) { state.beforeCursor = ''; state.hasOlder = false; }
        }
      } else {
        d.events = merged.events;
        if (ew) {
          state.eventWindow = ew;
          if ((ew.cursorReset === true || !state.eventCursor) && ew.nextCursor) state.eventCursor = ew.nextCursor;
          var resetUnloaded = Math.max(0, Number(ew.totalAvailable || merged.events.length) - merged.events.length);
          state.beforeCursor = resetUnloaded > 0 ? (ew.beforeCursor || '') : '';
          state.hasOlder = resetUnloaded > 0 && !!ew.hasOlder && !!state.beforeCursor;
          state.omittedBeforeCount = resetUnloaded;
        }
        if (d.cursor) state.cursor = d.cursor;
        state.detail = d;
        state.detailSeq += 1;
      }
      var nextAgg = null;
      if (state.aggregate && state.aggKey === key &&
          state.aggregate.run && state.aggregate.run.runId === state.runId) {
        nextAgg = Object.assign({}, state.aggregate);
        syncAggregateDetail(state.detail, nextAgg);
      }
      render(state.detail, nextAgg);
      setStatus('已按游标补载更早历史（当前共 ' + num(merged.events.length) + ' 条）· ' + clock(), false);
    } catch (e) {
      if (e && e.name === 'AbortError') return;
      if (gen !== state.gen || key !== state.runKey || viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
        return;
      }
      state.incrementalError = {
        mode: 'history',
        message: e.detail || e.message || '加载失败',
        at: clock()
      };
      renderTimelineErrorBar();
      setStatus('加载更早历史失败：' + (e.detail || e.message), true);
    } finally {
      var isCurrent = gen === state.gen && (!ctrl || state.historyAbort === ctrl);
      if (state.historyAbort === ctrl) state.historyAbort = null;
      if (isCurrent) {
        state.historyLoading = false;
        if (state.detail) renderTimelineMetaBar(state.detail, state.aggregate);
      }
    }
  }

  async function loadDetail(full, opts) {
    if (state.viewMode !== 'detail' || !state.projectId || !state.runId) return;
    var options = opts || {};
    var forceFullLegacy = options.forceFullLegacy === true;
    var key = state.projectId + '/' + state.runId;
    var viewKey = 'detail:' + key;
    if (key !== state.runKey) {
      resetRun(key);
      state.activeViewKey = viewKey;
      showLoading();
      full = true;
    }
    if (state.loading) {
      state.queued = true; // 在途请求结束后按最新选择重取
      if (forceFullLegacy) state.queuedForceFullLegacy = true;
      return;
    }
    state.loading = true;
    var gen = state.gen;
    var isForwardDelta = !forceFullLegacy && !!state.eventCursor && !!state.detail;
    var afterParam = forceFullLegacy
      ? ''
      : (isForwardDelta ? state.eventCursor : 'v2:init:limit=160');
    if (state.detailAbort) {
      try { state.detailAbort.abort(); } catch (e) { /* 忽略 */ }
    }
    var ctrl = (typeof AbortController === 'function') ? new AbortController() : null;
    state.detailAbort = ctrl;
    var reqOpts = ctrl ? { signal: ctrl.signal } : undefined;
    try {
      // 独立增量重取聚合：无变化不重传事件，主单单独时不重复传事件；失败时降级单任务视图。
      if (forceFullLegacy) clearAggregateCache();
      var responses = await Promise.all([
        api(detailUrl(afterParam), reqOpts),
        api(aggregateUrl(forceFullLegacy), reqOpts).catch(function () { return null; })
      ]);
      var d = responses[0];
      var rawAggregate = responses[1];
      if (gen !== state.gen || key !== state.runKey || viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
        return;
      }
      if (!d || !d.project || !d.run || d.project.projectId !== state.projectId || d.run.runId !== state.runId) {
        showTargetError({
          title: '返回工单身份与请求不匹配',
          projectId: state.projectId,
          runId: state.runId,
          reason: '服务端返回的工单归属与当前请求不一致，已阻止渲染以防串单误批。'
        });
        return;
      }
      var ew = d.eventWindow || null;
      var effectiveForward = isForwardDelta && (!ew || (ew.mode === 'after' && !ew.cursorReset));
      var merged = mergeRunEvents(d.events || [], ew, effectiveForward);
      d.events = merged.events;

      // 追踪新增调用感知（权威计数来自服务端 overview）
      var prevInv = state.detail && state.detail.overview ? Number(state.detail.overview.totalInvocations || 0) : null;
      var curInv = d.overview ? Number(d.overview.totalInvocations || 0) : null;
      var addedCalls = 0;
      if (curInv !== null) {
        if (state.baseInvocations === null) {
          state.baseInvocations = curInv;
          state.newInvocationsDelta = 0;
        } else {
          state.newInvocationsDelta = Math.max(0, curInv - state.baseInvocations);
          if (prevInv !== null && curInv > prevInv) {
            addedCalls = curInv - prevInv;
          }
        }
      }

      if (ew) {
        state.eventWindow = ew;
        if (ew.nextCursor) state.eventCursor = ew.nextCursor;
        var availTotal = Number(ew.totalAvailable || merged.events.length);
        var actualUnloaded = Math.max(0, availTotal - merged.events.length);
        if (ew.mode !== 'after' || ew.cursorReset === true) {
          if (actualUnloaded === 0) {
            state.beforeCursor = '';
            state.hasOlder = false;
            state.omittedBeforeCount = 0;
          } else {
            state.beforeCursor = ew.beforeCursor || '';
            state.hasOlder = !!ew.hasOlder && !!state.beforeCursor;
            state.omittedBeforeCount = actualUnloaded;
          }
        } else if (state.hasOlder) {
          state.omittedBeforeCount = actualUnloaded;
          if (actualUnloaded === 0) {
            state.beforeCursor = '';
            state.hasOlder = false;
          }
        }
      } else if (forceFullLegacy) {
        state.beforeCursor = '';
        state.hasOlder = false;
        state.omittedBeforeCount = 0;
      }

      if (effectiveForward && (merged.added > 0 || addedCalls > 0) && isUserReadingHistory()) {
        state.pendingNewCount += merged.added;
        state.pendingNewCalls += addedCalls;
      }

      state.incrementalError = null;
      state.usageStageModelStale = false;
      state.detail = d;
      state.detailSeq += 1;
      if (d.cursor) state.cursor = d.cursor;
      var aggregate = applyAggregateResponse(d, rawAggregate, key);
      render(d, aggregate);
      openEventStream();
      checkFrozen(d);
      checkRecoveryFrozen(d);
      if (state.releaseAutoLoadedKey !== key && !state.releaseBusy) {
        state.releaseAutoLoadedKey = key;
        loadReleaseRecord(false);
      }
      if (state.pendingHash) {
        var h = state.pendingHash;
        state.pendingHash = '';
        if (h === '#approval') focusApprovalSection(false);
        else revealSection(h, false);
      }
      var deltaNote = effectiveForward && merged.added > 0
        ? (' · 新增 ' + num(merged.added) + ' 条' + (merged.lateCount > 0 ? '（含 ' + num(merged.lateCount) + ' 条补录）' : ''))
        : '';
      setStatus('已连接' + deltaNote + ' · 更新于 ' + clock(), false);
    } catch (e) {
      if (e && e.name === 'AbortError') return;
      if (gen !== state.gen || key !== state.runKey || viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
        return;
      }
      if (e.status === 400 || e.status === 403 || e.status === 404) {
        var errTitle = e.status === 403
          ? '无权访问该外部项目或工单'
          : (e.status === 404 ? '工单不存在、已过期或不属于该项目' : '工单链接参数无效');
        var errReason = e.detail || (
          e.status === 403
            ? '该项目未在当前 Hub 外部白名单授权范围内，或目标清单不属于该项目。'
            : (e.status === 404
              ? '未在所选项目下找到该工单；请确认项目与工单号是否正确。系统不会自动跳转到其他工单。'
              : '项目或工单标识格式不合法。')
        );
        showTargetError({
          title: errTitle,
          projectId: state.projectId,
          runId: state.runId,
          status: e.status,
          reason: errReason
        });
      } else if (!state.detail) {
        var retryPid = state.projectId;
        var retryRid = state.runId;
        var retryHash = state.pendingHash || location.hash || '';
        showTargetError({
          title: '读取工单详情失败',
          projectId: retryPid,
          runId: retryRid,
          status: e.status || '',
          reason: (e.detail || e.message) + '（可重试增量初始化，或直接通过原详情接口重新读取）',
          retryFn: function () {
            enterDetailMode(retryPid, retryRid, retryHash);
          }
        });
        var errBox = qs('detailError');
        if (errBox) {
          var errActs = errBox.querySelector('.actions');
          if (errActs) {
            var legacyBtn = el('button', 'btn-ghost', '用原详情接口重新读取');
            legacyBtn.type = 'button';
            legacyBtn.addEventListener('click', function () {
              state.projectId = retryPid;
              state.runId = retryRid;
              state.activeViewKey = 'detail:' + retryPid + '/' + retryRid;
              setViewMode('detail');
              showLoading();
              loadDetail(true, { forceFullLegacy: true });
            });
            errActs.appendChild(legacyBtn);
          }
        }
      } else {
        state.incrementalError = {
          mode: isForwardDelta ? 'incremental' : 'full',
          message: e.detail || e.message || '连接中断',
          at: clock()
        };
        state.usageStageModelStale = true;
        state.sigs.summary = '';
        var drawer = qs('stageModelDrawer');
        if (drawer) drawer.replaceWith(renderStageModelDrawer(null));
        renderTimelineErrorBar();
        setStatus('增量刷新失败，已保留当前结论，可点时间线重读或等待重试：' + e.message, true);
      }
    } finally {
      var isCurrent = gen === state.gen && (!ctrl || state.detailAbort === ctrl);
      if (state.detailAbort === ctrl) state.detailAbort = null;
      if (isCurrent) {
        state.loading = false;
        if (state.queued) {
          var nextForceFull = state.queuedForceFullLegacy;
          state.queued = false;
          state.queuedForceFullLegacy = false;
          if (state.viewMode === 'detail' && state.projectId && state.runId &&
              state.activeViewKey === 'detail:' + state.projectId + '/' + state.runId) {
            loadDetail(nextForceFull, nextForceFull ? { forceFullLegacy: true } : undefined);
          }
        }
      }
    }
  }

  function renderIfChanged(key, sig, node, build) {
    if (state.sigs[key] === sig) return;
    state.sigs[key] = sig;
    var focusInfo = null;
    var active = document.activeElement;
    if (active && node && node.contains(active) && active.getAttribute) {
      var bField = active.getAttribute('data-budget-field');
      if (bField) {
        focusInfo = { field: bField, start: null, end: null, dir: null };
        try {
          if (typeof active.selectionStart === 'number') {
            focusInfo.start = active.selectionStart;
            focusInfo.end = active.selectionEnd;
            focusInfo.dir = active.selectionDirection || 'none';
          }
        } catch (_e) {}
      }
    }
    var top = node.scrollTop;
    var left = node.scrollLeft;
    clear(node);
    build(node);
    node.scrollTop = top;
    node.scrollLeft = left;
    if (focusInfo && node) {
      var target = node.querySelector('[data-budget-field="' + focusInfo.field + '"]');
      if (target && !target.disabled && typeof target.focus === 'function') {
        try { target.focus({ preventScroll: true }); } catch (_e1) { target.focus(); }
        if (focusInfo.start !== null && typeof target.setSelectionRange === 'function') {
          try { target.setSelectionRange(focusInfo.start, focusInfo.end, focusInfo.dir || 'none'); } catch (_e2) {}
        }
      }
    }
  }

  function syncRunOption(d, aggregate, evList) {
    var select = qs('run');
    if (!select) return;
    var run = d.run || {};
    var sit = computeSituation(d, aggregate, evList || []);
    var aggById = Object.create(null);
    if (aggregate && aggregate.runs) {
      for (var i = 0; i < aggregate.runs.length; i += 1) {
        var ar = aggregate.runs[i];
        if (ar && ar.run && ar.run.runId) aggById[ar.run.runId] = ar;
      }
    }
    for (var j = 0; j < select.options.length; j += 1) {
      var opt = select.options[j];
      if (!opt) continue;
      if (opt.value === run.runId) {
        opt.textContent = (run.title || '未命名') + ' · ' + sit.stateLabel + ' · ' + short(run.runId);
      } else if (aggById[opt.value]) {
        var sub = aggById[opt.value];
        var subState = (sub.gate && sub.gate.ready && sub.run.state !== 'approved' && sub.run.state !== 'rejected')
          ? '待本人审批' : statusText(sub.run.state);
        opt.textContent = (sub.run.title || '未命名') + ' · ' + subState + ' · ' + short(sub.run.runId);
      }
    }
  }

  function clearAggregateCache() {
    state.aggKey = '';
    state.aggVersion = '';
    state.aggChildCursor = '';
    state.aggChildEvents = Object.create(null);
  }

  function aggregateUrl(forceFullLegacy) {
    var q = ['mode=delta'];
    if (!forceFullLegacy && state.aggKey === state.runKey && state.aggregate && state.aggVersion) {
      q.push('version=' + encodeURIComponent(state.aggVersion));
      if (state.aggChildCursor) q.push('after=' + encodeURIComponent(state.aggChildCursor));
    }
    return detailUrl('') + '/aggregate?' + q.join('&');
  }

  function applyAggregateResponse(d, rawAgg, key) {
    if (!rawAgg || !rawAgg.run || rawAgg.run.runId !== state.runId) {
      clearAggregateCache();
      return null;
    }
    var win = rawAgg.window || null;
    var mainId = d.run.runId;
    if (win && win.unchanged === true) {
      if (state.aggregate && state.aggKey === key && state.aggVersion && state.aggVersion === win.version) {
        if (typeof win.childCursor === 'string') state.aggChildCursor = win.childCursor;
        var reused = Object.assign({}, state.aggregate);
        syncAggregateDetail(d, reused);
        return reused;
      }
      clearAggregateCache();
      state.queued = true;
      return null;
    }
    var active = Object.create(null);
    var runList = Array.isArray(rawAgg.runs) ? rawAgg.runs : [];
    for (var i = 0; i < runList.length; i += 1) {
      if (runList[i] && runList[i].run && runList[i].run.runId) active[runList[i].run.runId] = true;
    }
    var reset = !win || win.cursorReset === true || win.mode === 'children_full' || win.mode === 'full' || win.mode === 'none' || state.aggKey !== key;
    var childMap = reset ? Object.create(null) : (state.aggChildEvents || Object.create(null));
    if (!reset) {
      var oldKeys = Object.keys(childMap);
      for (var ok = 0; ok < oldKeys.length; ok += 1) {
        var prev = childMap[oldKeys[ok]];
        if (!prev || prev.runId === mainId || !active[prev.runId]) delete childMap[oldKeys[ok]];
      }
    }
    var inc = Array.isArray(rawAgg.events) ? rawAgg.events : [];
    for (var j = 0; j < inc.length; j += 1) {
      var it = inc[j];
      if (!it || !it.runId || it.runId === mainId || !active[it.runId]) continue;
      var clean = sanitizeEventView(it.event || {});
      if (clean) childMap[it.runId + '|' + eventKey(clean)] = { runId: it.runId, event: clean };
    }
    state.aggKey = key;
    state.aggChildEvents = childMap;
    state.aggVersion = (win && win.version) ? win.version : '';
    state.aggChildCursor = (win && win.childCursor) ? win.childCursor : '';
    var combined = Object.keys(childMap).map(function (k) { return childMap[k]; });
    var nextAgg = Object.assign({}, rawAgg, { events: combined });
    syncAggregateDetail(d, nextAgg);
    return nextAgg;
  }

  function hasAggregate(a) {
    return !!(a && ((a.runs && a.runs.length > 1) || (a.warnings && a.warnings.length)));
  }

  function aggregateEventList(d, a) {
    if (!hasAggregate(a) || !a.runs || a.runs.length <= 1) return d.events || [];
    var runs = Object.create(null);
    for (var i = 0; i < (a.runs || []).length; i += 1) {
      var run = a.runs[i].run || {};
      if (run.runId) runs[run.runId] = run;
    }
    return (a.events || []).map(function (item) {
      var ev = sanitizeEventView(item.event || {});
      var run = runs[item.runId] || {};
      ev._runId = item.runId || '';
      ev._runTitle = run.title || '未命名任务';
      return ev;
    });
  }

  function compareAggEvent(a, b) {
    var ea = a.item.event || {}, eb = b.item.event || {};
    var cmp = compareIsoTime(ea.time, eb.time);
    if (cmp !== 0) return cmp;
    var sa = (Number(ea.seq) || 0) - (Number(eb.seq) || 0);
    if (sa !== 0) return sa;
    var ida = String(ea.eventId || ''), idb = String(eb.eventId || '');
    if (ida !== idb) return ida < idb ? -1 : 1;
    var ra = String(a.item.runId || ''), rb = String(b.item.runId || '');
    return ra !== rb ? (ra < rb ? -1 : 1) : a.idx - b.idx;
  }

  function syncAggregateDetail(d, a) {
    if (!hasAggregate(a) || !d || !d.run || !d.run.runId) return;
    var runId = d.run.runId;
    if (a.run && a.run.runId === runId) a.run = Object.assign({}, a.run, d.run);
    if (Array.isArray(a.runs)) {
      a.runs = a.runs.map(function (item) {
        if (!item || !item.run || item.run.runId !== runId) return item;
        return Object.assign({}, item, { run: Object.assign({}, item.run, d.run), gate: d.gate, eventsTotal: d.eventsTotal });
      });
    }
    var list = [], seen = Object.create(null);
    function pushAgg(rid, ev) {
      if (!rid || !ev) return;
      var k = rid + '|' + eventKey(ev);
      if (seen[k]) return;
      seen[k] = true;
      list.push({ item: { runId: rid, event: ev }, idx: list.length });
    }
    for (var j = 0; j < (a.events || []).length; j += 1) {
      var prev = a.events[j];
      if (prev && prev.runId && prev.runId !== runId) pushAgg(prev.runId, prev.event);
    }
    for (var k = 0; k < (d.events || []).length; k += 1) pushAgg(runId, d.events[k]);
    list.sort(compareAggEvent);
    a.events = list.map(function (w) { return w.item; });
  }

  function renderAtlas(d, aggregate, evList) {
    if (!window.SayHiExternalAtlas || !detailFresh(d)) return;
    var pid = (d.project && d.project.projectId) || '';
    var rid = (d.run && d.run.runId) || '';
    var extId = (d.project && d.project.externalId) || '';
    var parentId = (d.run && d.run.parentRunId) || '';
    var scopeKey = [pid, rid, extId, parentId, state.activeViewKey].join('::');
    var sit = computeSituation(d, aggregate, evList);
    window.SayHiExternalAtlas.update({
      scopeKey: scopeKey,
      detail: d,
      aggregate: aggregate,
      events: evList,
      situation: sit,
      designResume: deriveDesignReadDeniedSummary(d, sit),
      targetInfo: describeTargetIdentity(d),
      bridges: {
        openDiff: function () { revealSection('#diff', true); },
        openApproval: function () { revealSection('#approval', true); },
        openReview: function () { revealSection('#review', true); },
        openStages: function () { revealSection('#stages', true); },
        openTimeline: function () { revealSection('#timeline', true); },
        openAggregate: function () { revealSection('#aggregate', true); },
        openRun: function (targetProjectId, targetRunId, hash) {
          if (targetProjectId && targetRunId) {
            navigateToDetail(targetProjectId, targetRunId, hash || '', false);
          }
        }
      }
    });
  }

  function render(d, aggregate) {
    if (arguments.length < 2) {
      aggregate = state.aggregate; // 审批后的局部刷新不改变当前汇总模式
      syncAggregateDetail(d, aggregate);
    }
    state.aggregate = aggregate;
    var evList = aggregateEventList(d, aggregate);
    var sit = computeSituation(d, aggregate, evList);
    var statusBadge = deriveTicketStatusBadge(d, aggregate, evList, sit);
    updateDetailTabTitle(d, statusBadge);
    syncRunOption(d, aggregate, evList);
    renderSummary(d, aggregate, evList);
    renderTimelineErrorBar();
    renderTimelineMetaBar(d, aggregate);
    renderTimelineNewNotice();
    renderFlow(d, aggregate, evList);
    renderAggregate(aggregate);
    renderStages(d);
    renderToolAccess(d);
    renderApproval(d);
    renderPreflight(d);
    renderRelease(d);
    appendEvents(evList);
    qs('timelineMode').textContent = (hasAggregate(aggregate) ? '主/子工单合并 · ' : '') +
      (state.sortOrder === 'asc' ? '从早到晚' : '最新在前');
    qs('sortToggle').textContent = state.sortOrder === 'asc' ? '切换为最新在前' : '切换为从早到晚';
    renderDiff(d);
    renderReview(d);
    renderFiles(d);
    renderAtlas(d, aggregate, evList);
  }

  function dl(pairs) {
    var box = el('dl', 'kv');
    for (var i = 0; i < pairs.length; i += 1) {
      box.appendChild(el('dt', null, pairs[i][0]));
      box.appendChild(el('dd', null, pairs[i][1]));
    }
    return box;
  }

  function agentTotals(d, withAll) {
    var usage = d.usage || null;
    var rows = (usage && usage.agents) || [];
    var usedMap = {};
    var stages = d.stages || [];
    for (var s = 0; s < stages.length; s += 1) {
      var st = stages[s];
      var sk = st && st.client && st.status !== 'pending' ? agentKeyOf(st.client) : '';
      if (sk) usedMap[sk] = true;
    }
    var evs = d.events || [];
    for (var e = 0; e < evs.length; e += 1) {
      var ek = evs[e] && evs[e].agent ? agentKeyOf(evs[e].agent) : '';
      if (ek) usedMap[ek] = true;
    }
    var map = {};
    var order = [];
    function cell(key, name) {
      if (!map[key]) {
        map[key] = {
          key: key, name: name, known: true, rows: 0, used: !!usedMap[key], captured: null,
          total: 0, input: 0, output: 0, cacheRead: 0, cacheCreation: 0, cacheIncluded: false
        };
        order.push(key);
      }
      return map[key];
    }
    for (var i = 0; i < rows.length; i += 1) {
      var a = rows[i];
      var rowCount = Number(a.rows || 0);
      if (!(rowCount > 0)) continue;
      var key = agentKeyOf(a.agent) || String(a.agent || '未知');
      var c = cell(key, agentName(a.agent) || String(a.agent || '未知'));
      c.rows += rowCount;
      c.used = true;
      var t = a.tokens;
      if (a.known !== true || !t || t.known !== true) {
        c.known = false;
        continue;
      }
      c.total += Number(t.total || 0);
      c.input += Number(t.input || 0);
      c.output += Number(t.output || 0);
      c.cacheRead += Number(t.cacheRead || 0);
      c.cacheCreation += Number(t.cacheCreation || 0);
      if (t.cacheIncluded) c.cacheIncluded = true;
    }
    if (withAll) {
      var baseOrder = ['codex', 'claude', 'mcode', 'antigravity'];
      for (var j = 0; j < baseOrder.length; j += 1) {
        var k = baseOrder[j];
        cell(k, AGENT_LABEL[k]);
      }
    }
    if (usage && usage.codexCaptured === false && map.codex) map.codex.captured = false;
    order.sort(function (x, y) {
      var ix = AGENT_ORDER.indexOf(x);
      var iy = AGENT_ORDER.indexOf(y);
      if (ix < 0) ix = AGENT_ORDER.length;
      if (iy < 0) iy = AGENT_ORDER.length;
      if (ix !== iy) return ix - iy;
      return x < y ? -1 : (x > y ? 1 : 0);
    });
    return order.map(function (k) { return map[k]; });
  }

  function sumCells(list) {
    var total = 0;
    var measured = false;
    var used = false;
    for (var i = 0; i < list.length; i += 1) {
      if (list[i].used) used = true;
      if (!(list[i].rows > 0)) continue;
      measured = true;
      if (!list[i].known) return '未上报（非 0）';
      total += list[i].total;
    }
    return measured ? num(total) + ' Token' : (used ? '未上报（非 0）' : '未调用');
  }

  function bucketTotalText(buckets, missing) {
    var total = 0;
    var rows = 0;
    for (var i = 0; i < (buckets || []).length; i += 1) {
      var b = buckets[i];
      if (!b || !b.tokens || b.tokens.known !== true || !(b.rows > 0)) continue;
      total += Number(b.tokens.total || 0);
      rows += Number(b.rows || 0);
    }
    if (rows > 0) {
      return num(total) + ' Token' + (missing > 0 ? '（另有 ' + num(missing) + ' 条未知）' : '');
    }
    if (missing > 0) return '未上报（' + num(missing) + ' 条未知，非 0）';
    return '暂无记录';
  }

  function usageCell(c) {
    var box = el('div', 'usage-cell');
    box.appendChild(el('div', 'who', c.name));
    var val;
    var note;
    if (!c.rows) {
      if (!c.used) {
        val = '未调用';
        note = '本轮未使用（非 0）';
      } else {
        val = '未上报';
        note = '暂无用量数据（非 0）';
      }
    } else if (c.known) {
      val = num(c.total);
      note = (c.cacheIncluded ? 'Token · 含缓存' : 'Token') + ' · ' + num(c.rows) + ' 条';
    } else {
      val = '未上报';
      note = '客户端未上报（非 0）· ' + num(c.rows) + ' 条';
    }
    box.appendChild(el('div', 'num', val));
    box.appendChild(el('div', 'note', note));
    return box;
  }

  function currentDecision(d) {
    var gate = d && d.gate;
    if (!gate || !d.decisions) return null;
    var found = null;
    for (var i = 0; i < d.decisions.length; i += 1) {
      var x = d.decisions[i];
      if (!x.valid) continue;
      if (x.patchSha256 !== gate.patchSha256 || x.reviewSha256 !== gate.reviewSha256) continue;
      if (x.decision !== 'approve' && x.decision !== 'reject') continue;
      found = x;
    }
    return found;
  }

  function decisionText(x) {
    return x && x.decision === 'approve' ? '已同意' : '已驳回';
  }

  function mapWaitingLabel(raw) {
    if (!raw) return '';
    var s = String(raw).trim();
    var low = s.toLowerCase();
    var map = {
      user: '等你人工审批',
      human: '等你人工审批',
      approval: '等你人工审批',
      awaiting_user: '等你人工审批',
      awaiting_approval: '等你人工审批',
      'awaiting-approval': '等你人工审批',
      none: '无需等待（当前已结束）',
      done: '无需等待（当前已结束）',
      completed: '无需等待（当前已结束）',
      finished: '无需等待（当前已结束）',
      codex: 'Codex 调度者',
      hub: '本机 Hub 自动调度',
      claude: 'Claude Code',
      'claude-code': 'Claude Code',
      antigravity: 'Antigravity',
      agy: 'Antigravity',
      mcode: 'MiniMax Code',
      kimi: 'Kimi',
      glm: 'GLM 独立复核',
      review: '独立复核',
      develop: '开发执行',
      design: '设计阶段'
    };
    return map[low] || s;
  }

  function findActiveChildRun(d, aggregate, evList) {
    if (!hasAggregate(aggregate)) return null;
    var curRunId = (d && d.run && d.run.runId) || '';
    var running = [];
    for (var i = 0; i < (aggregate.runs || []).length; i += 1) {
      var ar = aggregate.runs[i];
      if (!ar || !ar.run || !ar.run.runId || ar.run.runId === curRunId) continue;
      if (isRunningState(ar.run.state)) running.push(ar);
    }
    if (!running.length) return null;
    running.sort(function (a, b) {
      var ta = String((a.run && (a.run.updatedAt || a.run.createdAt)) || '');
      var tb = String((b.run && (b.run.updatedAt || b.run.createdAt)) || '');
      return ta === tb ? 0 : (ta < tb ? 1 : -1);
    });
    var chosen = running[0];
    var cid = chosen.run.runId;
    var childStage = chosen.run.currentStage || '';
    var childAgent = '';
    var childModel = '';
    var childRole = '';

    var cStages = chosen.stages || [];
    for (var s = 0; s < cStages.length; s += 1) {
      var st = cStages[s];
      if (st && isRunningState(st.status)) {
        if (st.client) childAgent = st.client;
        if (st.model) childModel = st.model;
        if (st.stage) childStage = st.stage;
        break;
      }
    }

    var childEvs = [];
    for (var e = 0; e < (evList || []).length; e += 1) {
      if (evList[e] && evList[e]._runId === cid && evList[e].type !== 'usage') {
        childEvs.push(evList[e]);
      }
    }
    if (childEvs.length) {
      childEvs.sort(function (a, b) {
        var ta = String(a.time || '');
        var tb = String(b.time || '');
        return ta === tb ? 0 : (ta < tb ? -1 : 1);
      });
      var finishedAtt = Object.create(null);
      for (var f = 0; f < childEvs.length; f += 1) {
        if (childEvs[f].attemptId && !isReviewPartEvent(childEvs[f]) && (childEvs[f].type === 'terminal' || childEvs[f].type === 'review')) {
          finishedAtt[childEvs[f].attemptId] = true;
        }
      }
      var activeAttId = '';
      for (var k = childEvs.length - 1; k >= 0; k -= 1) {
        var ev = childEvs[k];
        if (ev.attemptId && !finishedAtt[ev.attemptId]) {
          activeAttId = ev.attemptId;
          if (!childAgent && ev.agent) childAgent = ev.agent;
          if (!childModel && ev.model) childModel = ev.model;
          if (ev.stage) childStage = ev.stage;
          break;
        }
      }
      if (!childAgent) {
        for (var m = childEvs.length - 1; m >= 0; m -= 1) {
          var mev = childEvs[m];
          if (mev.type === 'handoff' || mev.source === 'codex-dispatch' || mev.source === 'hub-autonomy') {
            var hm = parseHandoffMeta(mev);
            if (hm.targetAgent) childAgent = hm.targetAgent;
            if (!childModel && hm.model) childModel = hm.model;
            if (!childRole && hm.role) childRole = hm.role;
            if (!childStage && mev.stage && mev.stage !== 'orchestrate') childStage = mev.stage;
            if (childAgent) break;
          } else if (mev.agent) {
            childAgent = mev.agent;
            if (!childModel && mev.model) childModel = mev.model;
            if (!childStage && mev.stage) childStage = mev.stage;
            break;
          }
        }
      } else if (activeAttId && !childRole) {
        for (var h = childEvs.length - 1; h >= 0; h -= 1) {
          var hev = childEvs[h];
          if (hev.type === 'handoff' || hev.source === 'codex-dispatch' || hev.source === 'hub-autonomy') {
            var meta = parseHandoffMeta(hev);
            if (!meta.targetAgent || meta.targetAgent === agentKeyOf(childAgent)) {
              if (meta.role) childRole = meta.role;
              if (!childModel && meta.model) childModel = meta.model;
              break;
            }
          }
        }
      }
    }

    return {
      runId: cid,
      title: chosen.run.title || '未命名任务',
      url: chosen.url || '',
      stage: childStage,
      agent: childAgent,
      model: childModel,
      role: childRole,
      count: running.length
    };
  }

  function findActiveLocalAttempt(d, evList) {
    var curId = (d && d.run && d.run.runId) || '';
    var list = evList || [];
    var finished = Object.create(null);
    var lastPauseIdx = -1;
    for (var i = 0; i < list.length; i += 1) {
      var e = list[i];
      if (!e || (e._runId && curId && e._runId !== curId)) continue;
      if (e.attemptId && (e.type === 'terminal' || e.type === 'review')) {
        finished[e.attemptId] = true;
      }
      if (e.source === 'hub-autonomy' && (isEventFailLike(e) || String(e.status || '').toLowerCase() === 'paused' || /暂停|paused|CHANGES_REQUESTED/i.test(String(e.title || '')))) {
        lastPauseIdx = i;
      }
    }
    var runRunning = isRunningState(d && d.run && d.run.state);
    var autoPauseAt = (d && d.autonomy && d.autonomy.present && String(d.autonomy.status || '').toLowerCase() === 'paused')
      ? String(d.autonomy.updatedAt || d.autonomy.pausedAt || '') : '';
    for (var j = list.length - 1; j >= 0; j -= 1) {
      var ev = list[j];
      if (!ev || (ev._runId && curId && ev._runId !== curId)) continue;
      if (!ev.attemptId || finished[ev.attemptId]) continue;
      if (ev.source === 'hub-autonomy' || ev.source === 'codex-dispatch') continue;
      if (!runRunning) {
        if (String(ev.source || '').indexOf('cli:') !== 0) continue;
        if (lastPauseIdx >= 0) {
          if (j <= lastPauseIdx) continue;
        } else if (autoPauseAt) {
          if (!ev.time || String(ev.time) <= autoPauseAt) continue;
        } else {
          continue;
        }
      }
      return {
        attemptId: ev.attemptId,
        agent: ev.agent || '',
        model: ev.model || '',
        stage: ev.stage || ''
      };
    }
    return null;
  }

  function humanizeAutoReason(auto) {
    if (!auto) return '';
    var code = String(auto.reasonCode || '').toUpperCase();
    var raw = String(auto.pauseReason || auto.detail || '').trim();
    if (code === 'HUMAN_REJECTED') {
      return raw || '该工单已被人工明确拒绝并终结，尊重拒绝决定，禁止擅自重启';
    }
    if (code === 'CHUNK_MISSING') {
      return raw || '分片复核存在缺片或覆盖不完整（CHUNK_MISSING），已停止推进，请人工核对';
    }
    if (code === 'DIGEST_MISMATCH') {
      return raw || '补丁或复核回执摘要不符（DIGEST_MISMATCH），已停止推进，请人工核对';
    }
    if (code === 'HANDOFF_MISMATCH') {
      return raw || '交接上下文、轮次或会话归属错配（HANDOFF_MISMATCH），已停止推进，请人工核对';
    }
    if (code === 'NO_NEW_DIFF') {
      return raw || '自动修订未产生新差异或与历史补丁重复（NO_NEW_DIFF），已停止重派';
    }
    if (code === 'REPEATED_BLOCKER') {
      return raw || '复核阻断项重复未收敛（REPEATED_BLOCKER），已停止自动修订';
    }
    if (code === 'MAX_REVISIONS_REACHED') {
      return raw || '已达到自动修订轮数上限（MAX_REVISIONS_REACHED），已停止自动重派';
    }
    if (code === 'REVIEW_ALREADY_DISPATCHED') {
      return raw || '当前补丁本轮已发起过独立复核请求（REVIEW_ALREADY_DISPATCHED），每轮仅允许发起一次';
    }
    if (code === 'BUDGET_EXHAUSTED') {
      return raw || '本单自动修订累计用量已达上限（BUDGET_EXHAUSTED），已停止自动重派';
    }
    if (code === 'AUTH_ERROR') {
      return '客户端登录或鉴权异常，已暂停；请重新登录后再确认重试';
    }
    if (isBudgetPausedCode(code)) {
      return raw || '本单预算余额不足，已暂停下一次模型调用';
    }
    if (code === 'NOT_SENT_CONFIRMED') {
      return '已确认请求在发包前被阻断（未发起模型调用），排查后可确认重试';
    }
    if (code === 'STAGE_RECONCILED') {
      return '已完成只读补读收口（未重新调用模型），可核查后继续下一阶段';
    }
    if (isQuota5h(auto.reasonCode) || /(?:QUOTA_5H|QUOTA_EXHAUSTED|五小时限额|额度受限|5[- ]?hour\s+quota)/i.test(raw)) {
      return raw && /全\s*Neon/i.test(raw) ? raw : '遇到额度受限，已暂停自动推进，请查看下方恢复条件或等待提示';
    }
    if (/\bCHANGES_REQUESTED\b|需修改/i.test(raw)) {
      return '独立复核提出需修改意见，请查看下方复核详情并修改后重审';
    }
    if (/\bBLOCK\b|阻断/i.test(raw) && !/无阻断|没有阻断|非阻断/.test(raw)) {
      return '独立复核发现阻断意见，需处理后再继续';
    }
    if (!raw) return '';
    var cleaned = raw.replace(/路线\s*[：:]\s*[^；;\n]+[；;]?\s*/g, '')
      .replace(/动作\s*[：:]\s*[a-zA-Z0-9_.:-]+\s*[·；;]?\s*/g, '')
      .replace(/\bCHANGES_REQUESTED\b/g, '需修改')
      .replace(/\bQUOTA_5H\b/g, '五小时限额')
      .trim();
    return cleaned.length > 120 ? cleaned.slice(0, 118) + ' …' : cleaned;
  }

  function computeSituation(d, aggregate, evList) {
    var run = d.run || {};
    var auto = d.autonomy && d.autonomy.present ? d.autonomy : null;
    var decided = currentDecision(d);
    var budgetPaused = !decided && isDetailBudgetPaused(d);
    var gateReady = !!(d.gate && d.gate.ready && !decided && !budgetPaused && d.readOnlyProject !== true && !isDetailArchived(d));
    var runState = decided ? (decided.decision === 'approve' ? 'approved' : 'rejected') : (run.state || '');
    var runLow = String(runState || '').toLowerCase();
    var autoLow = auto ? String(auto.status || '').toLowerCase() : '';
    var hasQuota5h = !!(auto && isQuota5h(auto.reasonCode));
    var stages = d.stages || [];
    var activeStage = null, latestFailReason = '', reviewPending = false, stageFail = false;
    for (var i = 0; i < stages.length; i += 1) {
      var st = stages[i];
      if (isQuota5h(st.reasonCode)) hasQuota5h = true;
      if (isRunningState(st.status)) activeStage = st;
      if (st.stage === 'review' && String(st.status || '').toLowerCase() === 'pending') reviewPending = true;
      if (isFailState(st.status)) {
        stageFail = true;
        if (st.reason) latestFailReason = label(STAGE_LABEL, st.stage) + '：' + st.reason;
      }
    }
    for (var j = 0; j < evList.length; j += 1) {
      if (isQuotaFailEvent(evList[j]) || isQuotaSwitchEvent(evList[j])) {
        hasQuota5h = true;
        break;
      }
    }

    var activeLocal = (!decided && !gateReady && !activeStage) ? findActiveLocalAttempt(d, evList) : null;
    var activeChild = (!decided && !gateReady && !activeStage && !activeLocal)
      ? findActiveChildRun(d, aggregate, evList) : null;
    var mainRunning = isRunningState(runState) || (auto && isRunningState(auto.status)) || !!activeStage || !!activeLocal;
    var pauseRaw = auto ? String(auto.pauseReason || auto.detail || '') : '';
    var staleChanges = !stageFail && runLow === 'patch-unready' && reviewPending &&
      !(d.review && d.review.present) && autoLow === 'paused' && !isQuota5h(auto.reasonCode) &&
      !/QUOTA_5H|五小时限额|5[- ]?hour\s+quota/i.test(pauseRaw) && /\bCHANGES_REQUESTED\b|需修改/i.test(pauseRaw);
    var isPaused = !mainRunning && !activeChild && !staleChanges && (runLow === 'paused' || autoLow === 'paused');
    var mainFailed = !mainRunning && !activeChild && (isFailState(runState) || !!(auto && isFailState(auto.status)));
    var mainAwaitingUser = gateReady || runLow === 'awaiting_user' || runLow === 'awaiting_approval' || runLow === 'awaiting-approval';

    var stateLabel = statusText(runState);
    var tone = 'handoff';
    if (decided) {
      tone = decided.decision === 'approve' ? 'done' : 'fail';
    } else if (budgetPaused) {
      tone = 'quota';
      stateLabel = '预算暂停';
    } else if (gateReady) {
      tone = 'approval';
      stateLabel = '待本人审批';
    } else if (mainRunning) {
      tone = 'run';
      if (activeStage) stateLabel = label(STAGE_LABEL, activeStage.stage) + '进行中';
      else if (activeLocal && activeLocal.stage) stateLabel = label(STAGE_LABEL, activeLocal.stage) + '进行中';
      else if (!isRunningState(runState)) stateLabel = '进行中';
    } else if (activeChild) {
      tone = 'run';
      stateLabel = '进行中';
    } else if (mainAwaitingUser) {
      tone = 'approval';
      stateLabel = '待本人审批';
    } else if (mainFailed) {
      tone = 'fail';
      if (auto && isFailState(auto.status) && !isFailState(runState)) stateLabel = statusText(auto.status);
    } else if (isPaused) {
      if (/\bCHANGES_REQUESTED\b|需修改/i.test(pauseRaw)) {
        tone = 'quota';
        stateLabel = '复核需修改';
      } else if (auto && isQuota5h(auto.reasonCode)) {
        tone = 'quota';
        stateLabel = '因限额暂停';
      } else {
        tone = 'handoff';
        stateLabel = '已暂停';
      }
    } else if (isDoneState(runState)) {
      tone = 'done';
    } else if (runLow === 'patch-unready' || runLow === 'changes_requested' || runLow === 'changes-requested' || runLow === 'needs_changes') {
      tone = 'quota';
      if (staleChanges) stateLabel = '等待独立复核';
    } else if (runLow === 'waiting') {
      stateLabel = '待后续安排';
    }

    var waitingRaw = d.waitingOn || (auto && auto.waitingOn) || '';
    var statusLead = '';
    var statusDesc = '';
    if (decided) {
      statusDesc = decided.decision === 'approve' ? '已同意当前补丁，记录已保存' : '已驳回当前补丁，需修改后重审';
    } else if (budgetPaused) {
      statusLead = '';
      statusDesc = '本单余额不足，已暂停下一次模型调用（差额与待完成步骤见下方预算卡片）';
    } else if (gateReady) {
      statusDesc = '补丁与独立复核已就绪，请核对后决定';
    } else if (activeStage) {
      statusLead = '正在执行：';
      var actActor = activeStage.client ? agentName(activeStage.client) : label(STAGE_LABEL, activeStage.stage);
      statusDesc = actActor + (activeStage.model ? '（' + activeStage.model + '）' : '') +
        (activeStage.stage ? ' · ' + label(STAGE_LABEL, activeStage.stage) + '阶段' : '');
    } else if (activeLocal) {
      statusLead = '正在执行：';
      var locActor = activeLocal.agent ? agentName(activeLocal.agent) : '外部 CLI';
      statusDesc = locActor + (activeLocal.model ? '（' + activeLocal.model + '）' : '') +
        (activeLocal.stage ? ' · ' + label(STAGE_LABEL, activeLocal.stage) + '阶段' : '');
    } else if (mainRunning) {
      statusLead = '正在执行：';
      statusDesc = label(STAGE_LABEL, run.currentStage) + '阶段';
    } else if (activeChild) {
      statusLead = '正在执行：';
      var cParts = [];
      var cWho = activeChild.agent ? agentName(activeChild.agent) : '';
      if (activeChild.role && cWho) cParts.push(activeChild.role + ' · ' + cWho);
      else if (cWho) cParts.push(cWho);
      else if (activeChild.role) cParts.push(activeChild.role);
      if (activeChild.stage) cParts.push(label(STAGE_LABEL, activeChild.stage) + '阶段');
      if (activeChild.title) cParts.push(activeChild.title);
      if (activeChild.model) cParts.push(activeChild.model);
      statusDesc = cParts.join(' · ') + (activeChild.count > 1 ? '（共 ' + num(activeChild.count) + ' 个运行中）' : '');
    } else if (mainFailed) {
      statusDesc = '执行已停下，需排查或重新发起';
    } else if (isPaused) {
      statusLead = '下一步：';
      statusDesc = humanizeAutoReason(auto) || '自动调度已暂停，等待后续安排';
    } else if (runLow === 'discussion-complete') {
      statusDesc = '纯讨论已收尾，无代码补丁，无需审批';
    } else if (runLow === 'patch-unready') {
      if (staleChanges) statusLead = '下一步：';
      statusDesc = staleChanges ? '等待独立复核当前补丁' : '需当前补丁的独立复核通过后方可审批';
    } else if (isDoneState(runState)) {
      statusDesc = '本工单已收尾';
    } else if (waitingRaw) {
      var mapped = mapWaitingLabel(waitingRaw).replace(/^(?:等待|等你|无需等待[（(]?)/, '').replace(/[）)]$/, '');
      statusLead = '下一步：';
      statusDesc = mapped || mapWaitingLabel(waitingRaw);
    } else {
      statusLead = '下一步：';
      statusDesc = '交由调度者安排';
    }

    var otherReadyRun = null;
    if (!gateReady && hasAggregate(aggregate)) {
      for (var r = 0; r < (aggregate.runs || []).length; r += 1) {
        var ar = aggregate.runs[r];
        if (!ar || !ar.run || ar.run.runId === run.runId) continue;
        if (ar.gate && ar.gate.ready && ar.run.state !== 'approved' && ar.run.state !== 'rejected') {
          otherReadyRun = ar;
          break;
        }
      }
    }

    var activeFailNote = '';
    if (tone === 'fail') {
      var autoHuman = humanizeAutoReason(auto);
      if (autoHuman) activeFailNote = autoHuman;
      else if (latestFailReason) activeFailNote = latestFailReason;
      else if (d.gate && d.gate.problems && d.gate.problems.length) activeFailNote = d.gate.problems[0];
    }

    return {
      runState: runState,
      stateLabel: stateLabel,
      tone: tone,
      statusLead: statusLead,
      statusDesc: statusDesc,
      waiting: statusLead + statusDesc,
      activeLocal: activeLocal,
      activeChild: activeChild,
      gateReady: gateReady,
      decided: decided,
      auto: auto,
      hasQuota5h: hasQuota5h,
      activeFailNote: activeFailNote,
      otherReadyRun: otherReadyRun
    };
  }

  function shortBaseName(pathText) {
    var s = String(pathText || '').replace(/\\/g, '/').trim();
    if (!s) return '';
    var idx = s.lastIndexOf('/');
    var base = idx >= 0 && idx + 1 < s.length ? s.slice(idx + 1) : s;
    return base.length > 48 ? base.slice(0, 45) + '…' : base;
  }

  function describeTargetIdentity(d) {
    var run = (d && d.run) || {};
    var project = (d && d.project) || {};
    var gate = (d && d.gate) || {};
    var review = (d && d.review) || {};
    var lines = (d && d.diff) || [];
    var files = 0;
    var adds = 0;
    var dels = 0;
    var sample = [];
    var seen = Object.create(null);
    for (var i = 0; i < lines.length; i += 1) {
      var l = lines[i];
      if (l.kind === 'meta' && String(l.text || '').indexOf('diff --git ') === 0) {
        files += 1;
        var base = shortBaseName(fileName(l.text));
        if (base && !seen[base] && sample.length < 3) {
          seen[base] = true;
          sample.push(base);
        }
      } else if (l.kind === 'add') {
        adds += 1;
      } else if (l.kind === 'del') {
        dels += 1;
      }
    }
    var patchLabel = '';
    var arts = (d && d.artifacts) || [];
    for (var a = arts.length - 1; a >= 0; a -= 1) {
      if (arts[a] && arts[a].kind === 'patch' && arts[a].label) {
        patchLabel = String(arts[a].label).trim();
        break;
      }
    }
    var genericLabel = !patchLabel || patchLabel === '开发补丁' || patchLabel === '补丁' ||
      /^patch$|^diff$|^git diff$/i.test(patchLabel);
    var hasPatch = !!gate.patchSha256;
    var filesText = sample.length
      ? (sample.join('、') + (files > sample.length ? (' 等 ' + num(files) + ' 个文件') : ''))
      : '';
    var patchSummary = !hasPatch
      ? '无代码补丁'
      : ((!genericLabel && filesText)
        ? (patchLabel + ' · ' + filesText)
        : (filesText || (!genericLabel ? patchLabel : ('补丁 ' + short(gate.patchSha256)))));
    var changeScope = !hasPatch
      ? '无代码改动'
      : (files > 0 || adds > 0 || dels > 0
        ? (num(files) + ' 个文件 · +' + num(adds) + ' / −' + num(dels))
        : (gate.summary || ('补丁 ' + short(gate.patchSha256))));
    var projectLabel = project.name && project.name !== project.projectId
      ? (project.name + ' (' + project.projectId + ')')
      : (project.projectId || '未命名项目');
    var reviewText = review && review.present
      ? (label(VERDICT_LABEL, review.verdict) +
        (review.model ? ' · ' + review.model : '') +
        (review.blocking > 0 ? ' · 阻断 ' + num(review.blocking) + ' 条' : ''))
      : '无有效复核回执';

    var revisions = Array.isArray(d && d.revisions) ? d.revisions : [];
    var curRev = null;
    for (var ri = 0; ri < revisions.length; ri += 1) {
      if (revisions[ri] && revisions[ri].current) {
        curRev = revisions[ri];
        break;
      }
    }
    if (!curRev && gate.patchSha256) {
      for (var rj = revisions.length - 1; rj >= 0; rj -= 1) {
        if (revisions[rj] && revisions[rj].patchSha256 === gate.patchSha256) {
          curRev = revisions[rj];
          break;
        }
      }
    }
    if (!curRev && revisions.length > 0) {
      curRev = revisions[revisions.length - 1];
    }

    var diffFileCount = (curRev && curRev.diffFileCount > 0) ? curRev.diffFileCount : files;
    var diffFiles = (curRev && Array.isArray(curRev.diffFiles)) ? curRev.diffFiles : [];
    var baseline = (curRev && curRev.baseline) ? String(curRev.baseline) : '';
    var revisionLabel = curRev
      ? ('第 ' + num(curRev.round) + ' 轮（' + (curRev.revisionId || ('rev-' + curRev.round)) + '）' +
        (revisions.length > 1 ? (' / 共 ' + num(revisions.length) + ' 轮') : ''))
      : (hasPatch ? '单版补丁' : '无补丁版本');
    var reviewCoverage = (curRev && curRev.reviewCoverage)
      ? String(curRev.reviewCoverage)
      : (review && review.present ? '整份补丁复核回执' : '未复核');
    var blockerBreakdown = curRev
      ? ('新增 ' + num(curRev.newBlockerCount || 0) + ' / 遗留 ' + num(curRev.legacyBlockerCount || 0) +
        (curRev.resolvedBlockerCount > 0 ? (' · 已解决 ' + num(curRev.resolvedBlockerCount)) : ''))
      : '';

    var decisions = Array.isArray(d && d.decisions) ? d.decisions : [];
    var explicitHumanRejected = String(run.state || '').toLowerCase() === 'rejected' ||
      String((d && d.autonomy && d.autonomy.reasonCode) || '').toUpperCase() === 'HUMAN_REJECTED';
    if (!explicitHumanRejected) {
      for (var di = 0; di < decisions.length; di += 1) {
        if (decisions[di] && decisions[di].decision === 'reject') {
          explicitHumanRejected = true;
          break;
        }
      }
    }

    var autoCode = String((d && d.autonomy && d.autonomy.reasonCode) || '').toUpperCase();
    var integrityCode = (autoCode === 'CHUNK_MISSING' || autoCode === 'DIGEST_MISMATCH' || autoCode === 'HANDOFF_MISMATCH')
      ? autoCode
      : '';
    if (!integrityCode && Array.isArray(gate.problems)) {
      for (var pi = 0; pi < gate.problems.length; pi += 1) {
        var gp = String(gate.problems[pi] || '');
        if (gp.indexOf('CHUNK_MISSING') >= 0 || gp.indexOf('缺片') >= 0) {
          integrityCode = 'CHUNK_MISSING';
          break;
        }
        if (gp.indexOf('HANDOFF_MISMATCH') >= 0 || gp.indexOf('错配') >= 0) {
          integrityCode = 'HANDOFF_MISMATCH';
          break;
        }
        if (gp.indexOf('DIGEST_MISMATCH') >= 0 || gp.indexOf('摘要与实际字节不一致') >= 0) {
          integrityCode = 'DIGEST_MISMATCH';
          break;
        }
      }
    }

    return {
      title: run.title || '未命名任务',
      projectId: project.projectId || '',
      projectLabel: projectLabel,
      runId: run.runId || '',
      shortRunId: short(run.runId),
      hasPatch: hasPatch,
      patchSha256: gate.patchSha256 || '',
      shortPatch: short(gate.patchSha256),
      patchSummary: (curRev && curRev.patchSummary) ? curRev.patchSummary : patchSummary,
      changeScope: changeScope,
      diffFileCount: diffFileCount,
      diffFiles: diffFiles,
      baseline: baseline,
      revisionLabel: revisionLabel,
      reviewCoverage: reviewCoverage,
      blockerBreakdown: blockerBreakdown,
      explicitHumanRejected: explicitHumanRejected,
      integrityCode: integrityCode,
      reviewSha256: gate.reviewSha256 || '',
      shortReview: short(gate.reviewSha256),
      reviewText: reviewText
    };
  }

  function buildDecisionBanner(decided, info) {
    var approved = decided && decided.decision === 'approve';
    var box = el('div', 'decision-banner ' + (approved ? 'is-approved' : 'is-rejected'));
    box.appendChild(el('div', 'decision-banner-title',
      (approved ? '已同意该工单当前版本' : '已驳回该工单当前版本') +
      (decided.createdAt ? (' · 审批于 ' + timeOf(decided.createdAt)) : '')));
    box.appendChild(el('div', 'decision-banner-detail',
      '审批对象：' + info.title + ' · 项目 ' + info.projectLabel + ' · 短工单号 ' + info.shortRunId));
    box.appendChild(el('div', 'decision-banner-detail',
      '补丁摘要：' + info.patchSummary + '（' + info.changeScope + '） · 补丁 ' +
      short(decided.patchSha256) + ' · 复核 ' + short(decided.reviewSha256)));
    if (decided.note) {
      box.appendChild(el('div', 'decision-banner-detail', '审批意见：' + decided.note));
    }
    return box;
  }

  function activeUsageContext(d, aggregate) {
    var hasGroup = !!(hasAggregate(aggregate) && aggregate && aggregate.usage && aggregate.usage.ledger);
    var scope = hasGroup && state.usageScope === 'group' ? 'group' : 'task';
    var ledger = scope === 'group'
      ? aggregate.usage.ledger
      : (d && d.usage && d.usage.ledger) || null;
    var runsCount = hasGroup ? ((aggregate.runs || []).length || (ledger && ledger.runCount) || 1) : 1;
    return {
      scope: scope,
      hasGroup: hasGroup,
      groupCount: runsCount,
      ledger: ledger
    };
  }

  function pctText(ratio) {
    if (typeof ratio !== 'number' || !isFinite(ratio)) return '';
    return (ratio * 100).toFixed(1) + '%';
  }

  function usageMetricView(metric) {
    if (!metric || metric.status === 'NONE') {
      return { value: '无调用', tone: 'muted', sub: '本范围未发生调用' };
    }
    var knownCnt = Number(metric.knownCount || 0) + Number(metric.reportedZeroCount || 0);
    var unkCnt = Number(metric.unknownCount || 0);
    if (metric.status === 'UNKNOWN') {
      return {
        value: '未知（非 0）',
        tone: 'warn',
        sub: num(unkCnt) + ' 项未上报/未确认'
      };
    }
    if (metric.status === 'REPORTED_ZERO') {
      return {
        value: '0（已上报）',
        tone: unkCnt > 0 ? 'warn' : 'muted',
        sub: num(metric.reportedZeroCount || 0) + ' 条真实报零' + (unkCnt > 0 ? ' · 另有 ' + num(unkCnt) + ' 项未知' : '')
      };
    }
    return {
      value: num(metric.totalTokens || 0),
      tone: 'normal',
      sub: num(knownCnt) + ' 条真实回执' + (unkCnt > 0 ? ' · 另有 ' + num(unkCnt) + ' 项未知' : '')
    };
  }

  function recordKindLabel(kind) {
    var map = {
      terminal: '终态回执',
      review: '整单复核',
      review_part: '分片复核',
      codex_hook: 'Codex Hook',
      codex_meter: 'Codex 计量导入',
      stage_missing: '缺失终态'
    };
    return map[kind] || kind || '记录';
  }

  function cacheModeShortLabel(mode, cacheIncluded) {
    if (mode === 'INPUT_INCLUSIVE' || cacheIncluded === true) return '输入已含缓存';
    if (mode === 'CACHE_ADDITIVE') return '缓存单独计入';
    return '口径未知';
  }

  function renderCacheCompactLines(ledger) {
    var lines = [];
    var inc = ledger && ledger.inputInclusiveCache;
    var add = ledger && ledger.cacheAdditiveCache;
    if (inc && inc.hasRecords) {
      if (inc.breakdownTrusted) {
        var r1 = pctText(inc.cacheReadRatio);
        lines.push({
          tag: '输入已含缓存',
          text: '读 ' + num(inc.cacheReadTokens || 0) + (r1 ? '（占输入 ' + r1 + '）' : '') + ' · 不重复加'
        });
      } else {
        lines.push({
          tag: '输入已含缓存',
          text: '细分不可信（' + num(inc.rows) + ' 条 · 总计 ' + num(inc.totalTokens || 0) + '）'
        });
      }
    }
    if (add && add.hasRecords) {
      if (add.breakdownTrusted) {
        var r2 = pctText(add.cacheReadRatio);
        var cw = Number(add.cacheWriteTokens || 0);
        lines.push({
          tag: '缓存单独计入',
          text: '读 ' + num(add.cacheReadTokens || 0) +
            (cw > 0 ? ' / 写 ' + num(cw) : '') +
            (r2 ? '（占输入 ' + r2 + '）' : '') + ' · 另计总计'
        });
      } else {
        lines.push({
          tag: '缓存单独计入',
          text: '细分不可信（' + num(add.rows) + ' 条 · 总计 ' + num(add.totalTokens || 0) + '）'
        });
      }
    }
    if (!lines.length) {
      lines.push({ tag: '', text: '无缓存回执' });
    }
    return lines;
  }

  function openUsageTraceWithFilter(scope, statusFilter) {
    if (scope === 'group' || scope === 'task') {
      if (state.usageScope !== scope) {
        state.usageScope = scope;
        state.usageFilterRun = 'all';
      }
    }
    state.usageTraceOpen = true;
    if (statusFilter) {
      state.usageFilterStatus = statusFilter;
    }
    state.sigs.summary = '';
    if (state.detail) {
      renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
    }
    var panel = qs('tokenUsagePanel');
    if (panel) {
      try {
        panel.scrollIntoView({ behavior: 'smooth', block: 'start' });
      } catch (e) {
        panel.scrollIntoView();
      }
    }
  }

  function renderCacheBucketDetailCard(bucket, title) {
    var card = el('div', 'token-cache-card');
    var head = el('div', 'token-cache-head');
    head.appendChild(el('strong', null, title));
    head.appendChild(el('span', 'pill', num(bucket.rows || 0) + ' 条 · 总计 ' + num(bucket.totalTokens || 0)));
    card.appendChild(head);
    if (bucket.breakdownTrusted) {
      var parts = [
        '非缓存输入 ' + num(bucket.nonCachedInputTokens || 0),
        '缓存读 ' + num(bucket.cacheReadTokens || 0)
      ];
      if (Number(bucket.cacheWriteTokens || 0) > 0 || !bucket.cacheIncluded) {
        parts.push('缓存写 ' + num(bucket.cacheWriteTokens || 0));
      }
      parts.push('输出 ' + num(bucket.outputTokens || 0));
      var ratio = pctText(bucket.cacheReadRatio);
      if (ratio) parts.push('缓存读占比 ' + ratio);
      card.appendChild(el('div', 'token-cache-nums', parts.join(' · ')));
    } else {
      card.appendChild(el('div', 'token-cache-nums is-muted', '部分或全部记录缺少可靠细分字段，不推算整桶非缓存输入与缓存占比'));
    }
    if (bucket.formulaNote) {
      card.appendChild(el('div', 'token-cache-note', bucket.formulaNote));
    }
    return card;
  }

  function formatTraceEntryTokens(entry) {
    if (entry.status === 'UNKNOWN') {
      return {
        main: '未知 / 未上报（非 0）',
        sub: entry.note || '缺少可靠 Token 回执',
        tone: 'warn'
      };
    }
    var modeLabel = cacheModeShortLabel(entry.cacheAccountingMode, entry.cacheIncluded);
    var main = entry.status === 'REPORTED_ZERO'
      ? ('0（真实已报零） · ' + modeLabel)
      : (num(entry.totalTokens || 0) + ' · ' + modeLabel);
    var subParts = [];
    if (entry.breakdownTrusted) {
      subParts.push('非缓存入 ' + num(entry.nonCachedInputTokens || 0));
      subParts.push('缓存读 ' + num(entry.cacheReadTokens || 0));
      if (Number(entry.cacheWriteTokens || 0) > 0) {
        subParts.push('缓存写 ' + num(entry.cacheWriteTokens || 0));
      }
      subParts.push('出 ' + num(entry.outputTokens || 0));
      var r = pctText(entry.cacheReadRatio);
      if (r) subParts.push('缓存占输入 ' + r);
    } else {
      subParts.push('细分字段不可信，仅展示可靠总计');
    }
    if (entry.note) subParts.push(entry.note);
    return {
      main: main,
      sub: subParts.join(' · '),
      tone: entry.status === 'REPORTED_ZERO' ? 'muted' : 'normal'
    };
  }

  function renderTokenTraceBody(container, ledger, scope) {
    clear(container);
    var entries = (ledger && ledger.entries) || [];
    var inc = ledger && ledger.inputInclusiveCache;
    var add = ledger && ledger.cacheAdditiveCache;
    if ((inc && inc.hasRecords) || (add && add.hasRecords)) {
      var cacheGrid = el('div', 'token-cache-grid');
      if (inc && inc.hasRecords) {
        cacheGrid.appendChild(renderCacheBucketDetailCard(inc, '输入已含缓存（不重复加）'));
      }
      if (add && add.hasRecords) {
        cacheGrid.appendChild(renderCacheBucketDetailCard(add, '缓存单独计入（另计总计）'));
      }
      container.appendChild(cacheGrid);
    }

    if (!entries.length) {
      container.appendChild(el('p', 'empty', '本范围暂无可追溯的计量回执或未确认调用记录。'));
      return;
    }

    var runOptions = [];
    var runSeen = Object.create(null);
    var catSet = Object.create(null);
    var actorSet = Object.create(null);
    var stageSet = Object.create(null);
    var statusSet = Object.create(null);
    var hasAttemptCol = false;
    for (var i = 0; i < entries.length; i += 1) {
      var e = entries[i];
      if (e.runId && !runSeen[e.runId]) {
        runSeen[e.runId] = true;
        runOptions.push({
          id: e.runId,
          label: (e.runTitle || '未命名任务') + ' · ' + (e.shortRunId || short(e.runId)) +
            (e.isChildRun ? '（子单）' : '（主单）') + (e.archived ? ' [已归档]' : '')
        });
      }
      if (e.category) catSet[e.category] = true;
      if (e.actor) actorSet[e.actor] = true;
      if (e.stage) stageSet[e.stage] = true;
      if (e.status) statusSet[e.status] = true;
      if (e.attemptId) hasAttemptCol = true;
    }

    if (state.usageFilterRun !== 'all' && !runSeen[state.usageFilterRun]) state.usageFilterRun = 'all';
    if (state.usageFilterActor !== 'all' && !actorSet[state.usageFilterActor]) state.usageFilterActor = 'all';
    if (state.usageFilterStage !== 'all' && !stageSet[state.usageFilterStage]) state.usageFilterStage = 'all';
    if (state.usageFilterCategory !== 'all' && !catSet[state.usageFilterCategory]) state.usageFilterCategory = 'all';
    if (state.usageFilterStatus !== 'all' && !statusSet[state.usageFilterStatus]) state.usageFilterStatus = 'all';

    var filterBar = el('div', 'filters token-filters');
    function addSelectFilter(labelText, curVal, opts, onChange) {
      if (opts.length <= 1) return;
      var lb = el('label', null);
      lb.appendChild(el('span', null, labelText));
      var sel = el('select', null);
      var allOpt = el('option', null, '全部');
      allOpt.value = 'all';
      sel.appendChild(allOpt);
      for (var k = 0; k < opts.length; k += 1) {
        var op = el('option', null, opts[k].label);
        op.value = opts[k].value;
        sel.appendChild(op);
      }
      sel.value = curVal;
      sel.addEventListener('change', function () {
        onChange(sel.value);
        if (state.detail) {
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      });
      lb.appendChild(sel);
      filterBar.appendChild(lb);
    }

    if (scope === 'group' && runOptions.length > 1) {
      addSelectFilter('工单', state.usageFilterRun, runOptions.map(function (r) {
        return { value: r.id, label: r.label };
      }), function (v) { state.usageFilterRun = v; });
    }
    var catOpts = Object.keys(catSet).map(function (c) {
      return { value: c, label: c === 'scheduling' ? '调度（Codex）' : '执行' };
    });
    addSelectFilter('类别', state.usageFilterCategory, catOpts, function (v) { state.usageFilterCategory = v; });

    var actorOpts = Object.keys(actorSet).map(function (a) {
      return { value: a, label: a };
    });
    addSelectFilter('执行器', state.usageFilterActor, actorOpts, function (v) { state.usageFilterActor = v; });

    var stageOpts = Object.keys(stageSet).map(function (s) {
      return { value: s, label: label(STAGE_LABEL, s) };
    });
    addSelectFilter('阶段', state.usageFilterStage, stageOpts, function (v) { state.usageFilterStage = v; });

    var statusOrder = [
      { value: 'KNOWN', label: '真实回执' },
      { value: 'REPORTED_ZERO', label: '真实已报零' },
      { value: 'UNKNOWN', label: '未知 / 未确认' }
    ].filter(function (x) { return !!statusSet[x.value]; });
    addSelectFilter('状态', state.usageFilterStatus, statusOrder, function (v) { state.usageFilterStatus = v; });

    var anyFilter = state.usageFilterRun !== 'all' || state.usageFilterCategory !== 'all' ||
      state.usageFilterActor !== 'all' || state.usageFilterStage !== 'all' || state.usageFilterStatus !== 'all';
    if (anyFilter) {
      var resetBtn = el('button', 'btn-ghost', '重置筛选');
      resetBtn.type = 'button';
      resetBtn.addEventListener('click', function () {
        state.usageFilterRun = 'all';
        state.usageFilterCategory = 'all';
        state.usageFilterActor = 'all';
        state.usageFilterStage = 'all';
        state.usageFilterStatus = 'all';
        if (state.detail) {
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      });
      filterBar.appendChild(resetBtn);
    }
    if (filterBar.childNodes.length) {
      container.appendChild(filterBar);
    }

    var filtered = [];
    for (var j = 0; j < entries.length; j += 1) {
      var item = entries[j];
      if (state.usageFilterRun !== 'all' && item.runId !== state.usageFilterRun) continue;
      if (state.usageFilterCategory !== 'all' && item.category !== state.usageFilterCategory) continue;
      if (state.usageFilterActor !== 'all' && item.actor !== state.usageFilterActor) continue;
      if (state.usageFilterStage !== 'all' && item.stage !== state.usageFilterStage) continue;
      if (state.usageFilterStatus !== 'all' && item.status !== state.usageFilterStatus) continue;
      filtered.push(item);
    }

    if (!filtered.length) {
      container.appendChild(el('p', 'empty', '当前筛选条件下无匹配记录。'));
      return;
    }

    var showRunCol = scope === 'group' || (ledger && ledger.runCount > 1);
    var headers = [];
    if (showRunCol) headers.push('工单');
    headers.push('类别 / 执行器');
    headers.push('阶段 / 来源');
    if (hasAttemptCol) headers.push('调用尝试');
    headers.push('模型 / 会话');
    headers.push('时间');
    headers.push('回执用量与缓存口径');

    var wrap = el('div', 'table-wrap token-trace-wrap');
    var tbl = el('table', 'token-trace-table');
    var thead = el('thead');
    var hr = el('tr');
    for (var h = 0; h < headers.length; h += 1) {
      var th = el('th', null, headers[h]);
      th.scope = 'col';
      hr.appendChild(th);
    }
    thead.appendChild(hr);
    tbl.appendChild(thead);

    var tbody = el('tbody');
    for (var r = 0; r < filtered.length; r += 1) {
      var row = filtered[r];
      var tr = el('tr', row.status === 'UNKNOWN' ? 'is-unknown-row' : '');

      if (showRunCol) {
        var tdRun = el('td', null);
        tdRun.setAttribute('data-label', '工单');
        var runLink = el('a', 'jump', row.runTitle || '未命名任务');
        var targetPid = row.projectId || state.projectId;
        var targetRid = row.runId || '';
        runLink.href = '/external.html?project=' + encodeURIComponent(targetPid) +
          '&run=' + encodeURIComponent(targetRid);
        runLink.title = (row.runTitle || '未命名任务') + ' · ' + targetRid;
        (function (pidRef, ridRef) {
          runLink.addEventListener('click', function (evClick) {
            if (!isPlainClick(evClick) || !pidRef || !ridRef) return;
            evClick.preventDefault();
            navigateToDetail(pidRef, ridRef, '', false);
          });
        })(targetPid, targetRid);
        tdRun.appendChild(runLink);
        var runMeta = el('div', 'trace-sub is-mono',
          (row.shortRunId || short(row.runId)) +
          (row.isChildRun ? ' · 子单' : ' · 主单') +
          (row.archived ? ' · 已归档' : ''));
        tdRun.appendChild(runMeta);
        tr.appendChild(tdRun);
      }

      var tdActor = el('td', null);
      tdActor.setAttribute('data-label', '类别 / 执行器');
      var catBadge = el('span', 'pill ' + (row.category === 'scheduling' ? 'tone-quota' : 'tone-handoff'),
        row.category === 'scheduling' ? '调度' : '执行');
      tdActor.appendChild(catBadge);
      var actorTxt = (row.actor || '未知执行器') + (row.role ? (' · ' + row.role) : '');
      tdActor.appendChild(el('div', 'trace-main', actorTxt));
      tr.appendChild(tdActor);

      var tdStage = el('td', null);
      tdStage.setAttribute('data-label', '阶段 / 来源');
      tdStage.appendChild(el('div', 'trace-main',
        (row.stage ? label(STAGE_LABEL, row.stage) : '—') + ' · ' + recordKindLabel(row.recordKind)));
      var srcBits = [row.imported ? '导入' : '实时'];
      if (row.source) srcBits.push(row.source);
      if (row.eventId) srcBits.push('事件 ' + short(row.eventId));
      tdStage.appendChild(el('div', 'trace-sub', srcBits.join(' · ')));
      tr.appendChild(tdStage);

      if (hasAttemptCol) {
        var tdAtt = el('td', 'is-mono');
        tdAtt.setAttribute('data-label', '调用尝试');
        if (row.attemptId) {
          var attSpan = el('span', null, short(row.attemptId));
          attSpan.title = '完整 attemptId：' + row.attemptId;
          tdAtt.appendChild(attSpan);
        } else {
          tdAtt.textContent = '—';
        }
        tr.appendChild(tdAtt);
      }

      var tdModel = el('td', null);
      tdModel.setAttribute('data-label', '模型 / 会话');
      tdModel.appendChild(el('div', 'trace-main', row.model || '未上报模型'));
      var sessSpan = el('div', 'trace-sub is-mono', row.sessionId ? ('会话 ' + short(row.sessionId)) : '无原生会话');
      if (row.sessionId) sessSpan.title = '完整 sessionId：' + row.sessionId;
      tdModel.appendChild(sessSpan);
      tr.appendChild(tdModel);

      var tdTime = el('td', 'is-mono');
      tdTime.setAttribute('data-label', '时间');
      tdTime.textContent = row.occurredAt ? shortTime(row.occurredAt) : '无时间记录';
      if (row.occurredAt) tdTime.title = timeOf(row.occurredAt);
      tr.appendChild(tdTime);

      var tdTok = el('td', null);
      tdTok.setAttribute('data-label', '回执用量与缓存口径');
      var tokFmt = formatTraceEntryTokens(row);
      tdTok.appendChild(el('div', 'trace-main' + (tokFmt.tone === 'warn' ? ' is-warn' : ''), tokFmt.main));
      if (tokFmt.sub) {
        tdTok.appendChild(el('div', 'trace-sub', tokFmt.sub));
      }
      tr.appendChild(tdTok);

      tbody.appendChild(tr);
    }
    tbl.appendChild(tbody);
    wrap.appendChild(tbl);
    container.appendChild(wrap);
  }

  function ledgerSig(ledger) {
    if (!ledger) return null;
    return [
      ledger.scope,
      ledger.runCount,
      ledger.latestReceiptAt,
      ledger.execution,
      ledger.scheduling,
      ledger.total,
      ledger.inputInclusiveCache,
      ledger.cacheAdditiveCache,
      ledger.unknownCount,
      ledger.dedupedCount,
      ledger.unknownReasons,
      ledger.reconciliation,
      ledger.budget,
      ledger.entries,
      ledger.warnings
    ];
  }

  // 账本已按回执去重，逐笔分组即可。总量、缓存读、缓存写各自保留可信小计。
  function stageTokenAmount(value) {
    if (typeof value === 'string' && value.trim()) value = Number(value);
    return Number.isFinite(value) && value >= 0 ? value : null;
  }

  function collectStageModelRows(entries, category) {
    var byKey = new Map();
    var order = ['design', 'develop', 'review'];
    entries.forEach(function (entry) {
      if (!entry || entry.category !== category) return;
      var missing = entry.recordKind === 'stage_missing';
      var stage = (entry.stage || '').trim();
      var actor = missing ? '' : (entry.actor || '').trim();
      var model = missing ? '' : (entry.model || '').trim();
      var source = missing ? '' : (entry.source || '').trim();
      var imported = !missing && entry.imported === true;
      var key = JSON.stringify([stage, actor, model, source, entry.recordKind, imported]);
      var row = byKey.get(key);
      if (!row) {
        var rank = order.indexOf(stage);
        row = {
          rank: rank < 0 ? order.length : rank,
          stage: stage,
          actor: actor,
          model: model,
          source: missing ? '缺失终态' : (source || '来源未知') + ' · ' +
            (imported ? '导入' : '实时') + recordKindLabel(entry.recordKind),
          attempts: 0,
          total: 0, totalCount: 0,
          read: 0, readCount: 0,
          write: 0, writeCount: 0,
          unknown: 0
        };
        byKey.set(key, row);
      }
      row.attempts += 1;
      var total = stageTokenAmount(entry.totalTokens);
      var known = !missing && ((entry.status === 'KNOWN' && total > 0) ||
        (entry.status === 'REPORTED_ZERO' && total === 0));
      var trusted = known && entry.breakdownTrusted === true;
      var read = trusted ? stageTokenAmount(entry.cacheReadTokens) : null;
      var write = trusted ? stageTokenAmount(entry.cacheWriteTokens) : null;
      if (known) {
        row.total += total;
        row.totalCount += 1;
      }
      if (read !== null) {
        row.read += read;
        row.readCount += 1;
      }
      if (write !== null) {
        row.write += write;
        row.writeCount += 1;
      }
      if (!known || read === null || write === null) row.unknown += 1;
    });
    return Array.from(byKey.values()).sort(function (a, b) { return a.rank - b.rank; });
  }

  function stageModelAmountText(amount, count, attempts) {
    if (!count) return '未知';
    return num(amount) + (count < attempts ? '（已知小计 ' + num(count) + '/' + num(attempts) + '）' : '');
  }

  function renderStageModelTable(rows, usageHeader) {
    var headers = ['阶段', '实际客户端', '实际模型', usageHeader, '缓存读', '缓存写', '未知笔数', '回执来源'];
    return table(headers, rows.map(function (row) {
      var stage = row.stage === 'develop' ? '开发（含修订）' :
        row.stage === 'review' ? '独立复核' : label(STAGE_LABEL, row.stage);
      var totalUnknown = row.attempts - row.totalCount;
      return [
        stage + ' · ' + num(row.attempts) + ' 笔', row.actor || '未知', row.model || '未知',
        stageModelAmountText(row.total, row.totalCount, row.attempts),
        stageModelAmountText(row.read, row.readCount, row.attempts),
        stageModelAmountText(row.write, row.writeCount, row.attempts),
        num(row.unknown) + (row.unknown > totalUnknown ? '（总量未知 ' + num(totalUnknown) + '）' : ''),
        row.source
      ];
    }));
  }

  function renderStageModelDrawer(ledger) {
    var details = el('details', 'token-trace-drawer');
    details.id = 'stageModelDrawer';
    details.open = state.usageStageModelOpen;
    var summary = el('summary');
    summary.appendChild(el('span', 'drawer-title', '阶段与模型'));
    details.appendChild(summary);
    details.addEventListener('toggle', function () {
      if (details.isConnected) state.usageStageModelOpen = details.open;
    });
    var body = el('div', 'token-trace-body');
    details.appendChild(body);
    if (state.usageStageModelStale) {
      body.appendChild(el('p', 'empty', '详情刷新失败，暂无法确认阶段用量。'));
      return details;
    }
    var entries = ledger && Array.isArray(ledger.entries) ? ledger.entries : [];
    var execution = collectStageModelRows(entries, 'execution');
    var scheduling = collectStageModelRows(entries, 'scheduling');
    summary.appendChild(el('span', 'drawer-meta',
      '执行 ' + num(execution.length) + ' 行 · 调度 ' + num(scheduling.length) + ' 行'));
    if (execution.length) {
      body.appendChild(renderStageModelTable(execution, '已知执行用量'));
    } else {
      body.appendChild(el('p', 'empty', '当前范围暂无执行记录。'));
    }
    if (scheduling.length) {
      body.appendChild(el('div', 'trace-main', '调度（不计入执行）'));
      body.appendChild(renderStageModelTable(scheduling, '已知调度用量'));
    }
    if (execution.length || scheduling.length) {
      body.appendChild(el('div', 'token-cache-note',
        '未知笔数包含总量或缓存读写未确认的记录，每笔只计一次。缓存已按回执口径计量，无需再加到总量。'));
    }
    return details;
  }

  function renderTokenOverviewPanel(d, aggregate) {
    var ctx = activeUsageContext(d, aggregate);
    var ledger = ctx.ledger;
    var panel = el('section', 'token-panel');
    panel.id = 'tokenUsagePanel';
    panel.setAttribute('aria-label', 'Token 用量概览');

    var head = el('div', 'token-panel-head');
    var titleBox = el('div', 'token-panel-title-row');
    titleBox.appendChild(el('h3', 'token-panel-title', 'Token 用量'));
    var scopeBadgeText = ctx.scope === 'group'
      ? ('整组 · 共 ' + num(ctx.groupCount) + ' 单')
      : ('当前选中单 · ' + short(d && d.run && d.run.runId));
    titleBox.appendChild(el('span', 'pill ' + (ctx.scope === 'group' ? 'tone-approval' : 'tone-handoff'), scopeBadgeText));
    if (ctx.scope === 'task' && d && d.run && d.run.parentRunId) {
      titleBox.appendChild(el('span', 'pill', '子工单'));
    }
    if (ledger && ledger.entries && ledger.entries.some(function (it) { return it && it.archived; })) {
      titleBox.appendChild(el('span', 'pill tone-archived', ctx.scope === 'group' ? '含已归档单' : '已归档'));
    }
    head.appendChild(titleBox);

    if (ctx.hasGroup) {
      var switcher = el('div', 'token-scope-switch');
      switcher.setAttribute('role', 'group');
      switcher.setAttribute('aria-label', '切换当前选中单或整组用量');
      var btnTask = el('button', 'token-scope-btn' + (ctx.scope === 'task' ? ' is-active' : ''), '当前选中单');
      btnTask.type = 'button';
      btnTask.setAttribute('aria-pressed', ctx.scope === 'task' ? 'true' : 'false');
      btnTask.addEventListener('click', function () {
        if (state.usageScope === 'task') return;
        state.usageScope = 'task';
        state.usageFilterRun = 'all';
        if (state.detail) renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
      });
      var btnGroup = el('button', 'token-scope-btn' + (ctx.scope === 'group' ? ' is-active' : ''), '整组（共 ' + num(ctx.groupCount) + ' 单）');
      btnGroup.type = 'button';
      btnGroup.setAttribute('aria-pressed', ctx.scope === 'group' ? 'true' : 'false');
      btnGroup.addEventListener('click', function () {
        if (state.usageScope === 'group') return;
        state.usageScope = 'group';
        state.usageFilterRun = 'all';
        if (state.detail) renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
      });
      switcher.appendChild(btnTask);
      switcher.appendChild(btnGroup);
      head.appendChild(switcher);
    }
    panel.appendChild(head);

    if (!ledger) {
      panel.appendChild(el('p', 'empty', '暂无结构化用量账本数据。'));
      return panel;
    }

    var execView = usageMetricView(ledger.execution);
    var schedView = usageMetricView(ledger.scheduling);
    var totalView = usageMetricView(ledger.total);
    var cacheLines = renderCacheCompactLines(ledger);
    var unkCount = Number(ledger.unknownCount || 0);

    var grid = el('div', 'token-kpi-grid');

    // 1. 执行用量
    var kExec = el('div', 'token-kpi' + (execView.tone === 'warn' ? ' is-warn' : ''));
    kExec.appendChild(el('div', 'token-kpi-k', '执行用量'));
    kExec.appendChild(el('div', 'token-kpi-v', execView.value));
    kExec.appendChild(el('div', 'token-kpi-sub', execView.sub));
    grid.appendChild(kExec);

    // 2. 调度用量
    var kSched = el('div', 'token-kpi' + (schedView.tone === 'warn' ? ' is-warn' : ''));
    kSched.appendChild(el('div', 'token-kpi-k', '调度用量（Codex）'));
    kSched.appendChild(el('div', 'token-kpi-v', schedView.value));
    kSched.appendChild(el('div', 'token-kpi-sub', schedView.sub));
    grid.appendChild(kSched);

    // 3. 缓存（双口径分列）
    var kCache = el('div', 'token-kpi token-kpi-cache');
    kCache.appendChild(el('div', 'token-kpi-k', '缓存（分口径）'));
    var cacheBox = el('div', 'token-cache-lines');
    for (var ci = 0; ci < cacheLines.length; ci += 1) {
      var line = el('div', 'token-cache-line');
      if (cacheLines[ci].tag) line.appendChild(el('span', 'token-cache-tag', cacheLines[ci].tag));
      line.appendChild(el('span', null, cacheLines[ci].text));
      cacheBox.appendChild(line);
    }
    kCache.appendChild(cacheBox);
    grid.appendChild(kCache);

    // 4. 未知项
    var kUnk = el('div', 'token-kpi' + (unkCount > 0 ? ' is-warn' : ''));
    kUnk.appendChild(el('div', 'token-kpi-k', '未知项'));
    kUnk.appendChild(el('div', 'token-kpi-v', unkCount > 0 ? (num(unkCount) + ' 项未确认') : '0 项'));
    if (unkCount > 0) {
      var reasonParts = (ledger.unknownReasons || []).slice(0, 2).map(function (r) {
        return r.label + ' ' + num(r.count);
      });
      kUnk.appendChild(el('div', 'token-kpi-sub', reasonParts.join(' · ') || '存在未回报或缺失回执'));
      var locateBtn = el('button', 'event-toggle token-locate-btn', '展开查看未知项');
      locateBtn.type = 'button';
      locateBtn.setAttribute('aria-label', '展开详细来源并筛选未知项');
      locateBtn.addEventListener('click', function () {
        openUsageTraceWithFilter(ctx.scope, 'UNKNOWN');
      });
      kUnk.appendChild(locateBtn);
    } else {
      kUnk.appendChild(el('div', 'token-kpi-sub', '无未确认或缺失回执'));
    }
    grid.appendChild(kUnk);

    // 5. 计量截止时间
    var kTime = el('div', 'token-kpi');
    kTime.appendChild(el('div', 'token-kpi-k', '计量截止时间'));
    kTime.appendChild(el('div', 'token-kpi-v is-time',
      ledger.latestReceiptAt ? shortTime(ledger.latestReceiptAt) : '暂无回执'));
    var budget = ledger.budget || {};
    var budgetLabel = budget.configured
      ? ('预算上限 ' + num(budget.limitTokens || 0))
      : '预算未配置';
    var timeSub = el('div', 'token-kpi-sub');
    var measuredSpan = el('span', null, ledger.measuredAt ? ('统计截至 ' + shortTime(ledger.measuredAt) + ' · ') : '');
    measuredSpan.id = 'tokenMeasuredAt';
    timeSub.appendChild(measuredSpan);
    timeSub.appendChild(el('span', null, budgetLabel));
    kTime.appendChild(timeSub);
    grid.appendChild(kTime);

    panel.appendChild(grid);

    panel.appendChild(renderStageModelDrawer(ledger));

    // 一行简明总计、客户端口径与供应商账单边界
    var footParts = [
      '合计：' + totalView.value,
      budget.billingNotice || '当前为客户端观测回执口径；供应商实际扣费与套餐占用以供应商账单为准，数据不充分不估算金额。'
    ];
    panel.appendChild(el('div', 'token-footnote', footParts.join(' · ')));

    var recon = ledger.reconciliation || null;
    if ((recon && (recon.incompleteRecords || Number(recon.unexplainedDelta || 0) !== 0)) ||
        (ledger.warnings && ledger.warnings.length)) {
      var warnMsgs = [];
      if (recon && recon.incompleteRecords) warnMsgs.push(recon.note || '存在事件超限裁剪，当前统计与明细可能不全。');
      if (recon && Number(recon.unexplainedDelta || 0) !== 0) {
        warnMsgs.push('既有总量与可追溯明细差额 ' + num(recon.unexplainedDelta) + ' Token（不伪造明细）。');
      }
      for (var wi = 0; wi < (ledger.warnings || []).length; wi += 1) {
        if (warnMsgs.indexOf(ledger.warnings[wi]) < 0) warnMsgs.push(ledger.warnings[wi]);
      }
      if (warnMsgs.length) {
        panel.appendChild(el('div', 'token-boundary-warn', '边界提示：' + warnMsgs.join(' ')));
      }
    }

    // 详细来源默认折叠
    var traceDetails = el('details', 'token-trace-drawer');
    traceDetails.open = !!state.usageTraceOpen;
    var traceSummary = el('summary', null);
    var entryCount = (ledger.entries || []).length;
    var dedupedCount = Number(ledger.dedupedCount || 0);
    traceSummary.appendChild(el('span', 'drawer-title', '详细来源与追溯'));
    var sumMeta = '共 ' + num(entryCount) + ' 条' +
      (unkCount > 0 ? ('（含 ' + num(unkCount) + ' 未知）') : '') +
      (dedupedCount > 0 ? (' · 去重合并 ' + num(dedupedCount) + ' 条') : '');
    traceSummary.appendChild(el('span', 'drawer-meta', sumMeta));
    traceDetails.appendChild(traceSummary);

    var traceBody = el('div', 'token-trace-body');
    if (traceDetails.open) {
      renderTokenTraceBody(traceBody, ledger, ctx.scope);
    }
    traceDetails.addEventListener('toggle', function () {
      state.usageTraceOpen = traceDetails.open;
      if (traceDetails.open) {
        renderTokenTraceBody(traceBody, ledger, ctx.scope);
      } else {
        clear(traceBody);
      }
    });
    traceDetails.appendChild(traceBody);
    panel.appendChild(traceDetails);
    return panel;
  }

  function recoveryCategoryTone(cat) {
    if (cat === 'TERMINAL_SUCCESS') return 'done';
    if (cat === 'QUOTA_EXHAUSTED') return 'quota';
    if (cat === 'NOT_SENT_CONFIRMED') return 'handoff';
    if (cat === 'DISPATCHED_NO_TERMINAL') return 'quota';
    return 'fail';
  }

  function nativeResultDisplay(val) {
    if (val === 'YES') return { text: '已有原生结果', tone: 'done' };
    if (val === 'NO') return { text: '明确未产出有效结果', tone: 'fail' };
    return { text: '未知（须先回查原会话）', tone: 'quota' };
  }

  function billingRiskTone(risk) {
    if (risk === 'NONE') return 'done';
    if (risk === 'HIGH_POSSIBLE_REBILL') return 'fail';
    if (risk === 'LOW_OR_UNKNOWN') return 'quota';
    return 'archived';
  }

  function renderRecoveryCard(d) {
    var r = d && d.recovery;
    if (!r || r.visible !== true || r.completed === true) return null;
    // 预算暂停且尚未放行重试时，由预算卡片展示唯一一条清晰暂停提示，避免重复堆叠两条提示。
    var allowedPre = Array.isArray(r.allowedActions) ? r.allowedActions : [];
    if (isDetailBudgetPaused(d) && allowedPre.indexOf('RETRY_STAGE') < 0 && allowedPre.indexOf('PROBE') < 0 && allowedPre.indexOf('RECONCILE') < 0) {
      return null;
    }

    var card = el('section', 'recovery-card tone-' + recoveryCategoryTone(r.recoveryCategory));
    card.id = 'recoveryPanel';
    card.setAttribute('aria-label', '中断恢复与诊断');

    var head = el('div', 'recovery-head');
    var titleWrap = el('div', 'recovery-title-wrap');
    var stageName = label(STAGE_LABEL, r.stage || '');
    titleWrap.appendChild(el('strong', 'recovery-title',
      '中断恢复 · 停在「' + stageName + '」阶段（尝试 #' + num(r.attemptNo || 0) + '）'));
    titleWrap.appendChild(el('span', 'pill tone-' + recoveryCategoryTone(r.recoveryCategory), r.categoryLabel || r.recoveryCategory));
    if (r.neonOnlyRoute && r.recoveryCategory === 'QUOTA_EXHAUSTED') {
      titleWrap.appendChild(el('span', 'pill tone-quota', '全 Neon 路线 · 不自动换模型'));
    }
    if (r.readOnlyProject) {
      titleWrap.appendChild(el('span', 'pill tone-archived', '只读历史项目'));
    }
    head.appendChild(titleWrap);
    card.appendChild(head);

    card.appendChild(el('p', 'recovery-reason', r.shortReason || '当前阶段已暂停，请先核对证据后再操作。'));

    var grid = el('div', 'recovery-grid');

    var resInfo = nativeResultDisplay(r.hasNativeResult);
    var cellResult = el('div', 'recovery-cell');
    cellResult.appendChild(el('div', 'recovery-cell-k', '工作是否有结果'));
    cellResult.appendChild(el('div', 'recovery-cell-v tone-' + resInfo.tone, resInfo.text));
    cellResult.appendChild(el('div', 'recovery-cell-sub',
      r.hasNativeResult === 'YES'
        ? '可只读补读并收口，不重复调用模型'
        : (r.hasNativeResult === 'UNKNOWN' ? '断线或进程退出不等于未调用' : '原尝试已保留记录与真实用量')));
    grid.appendChild(cellResult);

    var cellNext = el('div', 'recovery-cell');
    cellNext.appendChild(el('div', 'recovery-cell-k', '现在能做什么'));
    cellNext.appendChild(el('div', 'recovery-cell-v', r.recommendedActionLabel || '保持暂停'));
    var nextSub = r.recoveryHint || '';
    if (r.quotaResetAt && nextSub.indexOf(r.quotaResetAt) < 0) {
      nextSub = '已知恢复时间：' + r.quotaResetAt + (nextSub ? ' · ' + nextSub : '');
    }
    if (nextSub) cellNext.appendChild(el('div', 'recovery-cell-sub', nextSub));
    grid.appendChild(cellNext);

    var cellRisk = el('div', 'recovery-cell');
    cellRisk.appendChild(el('div', 'recovery-cell-k', '是否可能再次消耗额度'));
    cellRisk.appendChild(el('div', 'recovery-cell-v tone-' + billingRiskTone(r.billingRisk), r.billingRiskLabel || '未知'));
    if (r.billingNotice) cellRisk.appendChild(el('div', 'recovery-cell-sub', r.billingNotice));
    grid.appendChild(cellRisk);

    card.appendChild(grid);

    var ev = r.evidence || {};
    var evLine = el('div', 'recovery-evidence');
    evLine.appendChild(el('span', 'recovery-ev-tag', '证据类型：' + (ev.evidenceType || '证据不足')));
    if (ev.safeLocation) {
      evLine.appendChild(el('span', 'recovery-ev-loc is-mono', '安全定位：' + ev.safeLocation));
    }
    if (ev.nativeChecked && ev.checkedAt) {
      evLine.appendChild(el('span', 'recovery-ev-tag', '最近回查：' + shortTime(ev.checkedAt)));
    }
    card.appendChild(evLine);

    if (state.recoveryFeedback && state.recoveryFeedback.runKey === state.runKey) {
      card.appendChild(el('div', 'recovery-feedback ' + (state.recoveryFeedback.isError ? 'is-error' : 'is-ok'),
        state.recoveryFeedback.text));
    }

    var allowed = Array.isArray(r.allowedActions) ? r.allowedActions : [];
    var hasProbe = allowed.indexOf('PROBE') >= 0;
    var hasReconcile = allowed.indexOf('RECONCILE') >= 0;
    var hasRetry = allowed.indexOf('RETRY_STAGE') >= 0;

    if (r.readOnlyProject) {
      card.appendChild(el('div', 'recovery-wait-box',
        '只读历史项目：不可写入、不可补读改写、不可重派；本卡片仅提供脱敏诊断参考。'));
    } else if (r.processAlive) {
      card.appendChild(el('div', 'recovery-wait-box',
        '检测到原调用进程仍在运行，已锁定所有恢复按钮以防重复调用；请等待进程自行结束。'));
    } else if (!hasProbe && !hasReconcile && !hasRetry) {
      card.appendChild(el('div', 'recovery-wait-box',
        r.recoveryHint || '当前处于暂停等待或受限状态，请按上方提示处理后刷新核对。'));
    } else {
      var bar = el('div', 'recovery-actions');
      if (hasProbe) {
        var btnProbe = el('button', 'btn-primary', state.recoveryBusy ? '回查中…' : '回查原会话（不重新调用模型）');
        btnProbe.type = 'button';
        btnProbe.disabled = !!state.recoveryBusy;
        btnProbe.addEventListener('click', function () {
          submitRecoveryAction('PROBE', d, false);
        });
        bar.appendChild(btnProbe);
      }
      if (hasReconcile) {
        var btnRec = el('button', 'btn-primary', state.recoveryBusy ? '收口中…' : '补读结果并收口（不重新调用模型）');
        btnRec.type = 'button';
        btnRec.disabled = !!state.recoveryBusy;
        btnRec.addEventListener('click', function () {
          submitRecoveryAction('RECONCILE', d, false);
        });
        bar.appendChild(btnRec);
      }
      if (hasRetry) {
        var btnRetry = el('button', 'btn-danger-outline',
          state.recoveryBusy ? '提交中…' : '仅重试当前阶段（可能再次计费）');
        btnRetry.type = 'button';
        btnRetry.disabled = !!state.recoveryBusy;
        btnRetry.addEventListener('click', function () {
          openRecoveryConfirm(d);
        });
        bar.appendChild(btnRetry);
      }
      card.appendChild(bar);
    }

    return card;
  }

  function budgetStatusTone(status) {
    if (status === 'OK') return 'done';
    if (status === 'RESERVE_ONLY' || status === 'PAUSED' || status === 'LIMIT_REACHED') return 'quota';
    if (status === 'EXCEEDED') return 'fail';
    return 'handoff';
  }

  function budgetScopeLabel(b) {
    if (!b) return '仅当前单';
    if (b.inheritedFromParent) {
      return '跟随主单关联修订（主单 ' + short(b.scopeRunId) + '）';
    }
    return b.scope === 'RUN_WITH_LINKED_REVISIONS'
      ? '当前需求（含直接关联修订子单）'
      : '仅当前单';
  }

  function budgetSig(b) {
    if (!b) return null;
    var out = {};
    for (var k in b) {
      if (Object.prototype.hasOwnProperty.call(b, k) && k !== 'measuredAt') out[k] = b[k];
    }
    return out;
  }

  function budgetOwnVersion(b) {
    return (b && !b.inheritedFromParent && typeof b.version === 'number') ? b.version : 0;
  }

  function clearBudgetDraft() {
    state.budgetFormOpen = false;
    state.budgetDraft = null;
  }

  function initBudgetDraft(b) {
    var inherited = !!(b && b.inheritedFromParent);
    var configured = !!(b && b.configured);
    state.budgetDraft = {
      runKey: state.runKey,
      expectedVersion: budgetOwnVersion(b),
      soft: (configured && b.softLimitTokens !== null && b.softLimitTokens !== undefined)
        ? String(b.softLimitTokens) : '',
      reserve: (configured && b.reviewReserveTokens !== null && b.reviewReserveTokens !== undefined)
        ? String(b.reviewReserveTokens) : '0',
      includeScheduling: !!(b && b.accountingBasis && b.accountingBasis.includesScheduling),
      includeLinkedRevisions: !!(b && !inherited && b.accountingBasis && b.accountingBasis.includesLinkedRevisions),
      reason: ''
    };
    return state.budgetDraft;
  }

  function getBudgetDraft(b) {
    if (!state.budgetDraft || state.budgetDraft.runKey !== state.runKey) return initBudgetDraft(b);
    return state.budgetDraft;
  }

  function closeBudgetForm() {
    clearBudgetDraft();
    state.sigs.summary = '';
    if (state.detail) renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
  }

  function toggleBudgetForm(b) {
    if (state.budgetFormOpen) { closeBudgetForm(); return; }
    state.budgetFormOpen = true;
    initBudgetDraft(b);
    state.sigs.summary = '';
    if (state.detail) renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
  }

  function jumpToBudgetParentRun(parentRunId) {
    if (!parentRunId) return;
    var sel = qs('run');
    if (sel && sel.options) {
      for (var i = 0; i < sel.options.length; i += 1) {
        if (sel.options[i].value === parentRunId) {
          sel.value = parentRunId;
          sel.dispatchEvent(new Event('change'));
          return;
        }
      }
    }
    if (window.location && window.location.search) {
      var sp = new URLSearchParams(window.location.search);
      if (sp.has('run')) { sp.set('run', parentRunId); window.location.search = '?' + sp.toString(); return; }
      if (sp.has('runId')) { sp.set('runId', parentRunId); window.location.search = '?' + sp.toString(); return; }
    }
    setStatus('请在顶部工单选择中切换到主单 ' + short(parentRunId) + ' 调整预算', false);
  }

  async function submitBudgetUpdate(d, payload) {
    if (!d || !detailFresh(d) || state.budgetBusy) return;
    var capturedGen = state.gen;
    var capturedViewKey = state.activeViewKey;
    var capturedRunKey = state.runKey;
    state.budgetBusy = true;
    state.budgetFeedback = null;
    state.sigs.summary = '';
    renderSummary(d, state.aggregate, aggregateEventList(d, state.aggregate));
    setStatus('正在保存本单软预算设置…', false);
    try {
      var endpoint = '/api/external/projects/' + encodeURIComponent(state.projectId) +
        '/runs/' + encodeURIComponent(state.runId) + '/budget';
      await api(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey) return;
      clearBudgetDraft();
      state.budgetFeedback = {
        runKey: capturedRunKey,
        isError: false,
        text: '已保存本单软预算（仅影响当前单，不自动启动调用；如处于暂停态请确认恢复）。'
      };
      setStatus(state.budgetFeedback.text, false);
      await loadDetail(true);
    } catch (e) {
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey) return;
      var msg = (e && e.status === 409)
        ? ('预算已被更新或冲突（' + (e.detail || e.message) + '），已自动刷新最新额度，请核对后再保存。')
        : ('保存本单预算失败：' + ((e && (e.detail || e.message)) || '未知错误'));
      state.budgetFeedback = {
        runKey: capturedRunKey,
        isError: true,
        text: msg
      };
      setStatus(msg, true);
      if (e && (e.status === 409 || e.status === 403)) {
        await loadDetail(true);
        if (capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
          var latestB = state.detail && state.detail.budget;
          if (e.status === 403 || !latestB || !latestB.writable) clearBudgetDraft();
          else if (state.budgetDraft && state.budgetDraft.runKey === capturedRunKey) {
            state.budgetDraft.expectedVersion = budgetOwnVersion(latestB);
          }
        }
      }
    } finally {
      if (capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
        state.budgetBusy = false;
        if (state.detail) {
          state.sigs.summary = '';
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      }
    }
  }

  function renderBudgetForm(d, b) {
    var draft = getBudgetDraft(b);
    var inherited = !!(b && b.inheritedFromParent);
    var expectedVer = inherited ? 0 : draft.expectedVersion;
    var curOwnVer = budgetOwnVersion(b);
    var form = el('form', 'budget-form');
    form.setAttribute('aria-label', inherited ? '设置本单独立软预算' : '调整本单软预算');
    var fields = el('div', 'budget-form-grid');

    var softLb = el('label', 'budget-field');
    softLb.appendChild(el('span', null, '本单软上限（Token，必填）'));
    var softInput = el('input');
    softInput.type = 'number';
    softInput.min = '1';
    softInput.step = '1';
    softInput.required = true;
    softInput.placeholder = '例如 300000';
    softInput.setAttribute('data-budget-field', 'soft');
    softInput.value = draft.soft;
    softInput.addEventListener('input', function () { draft.soft = softInput.value; });
    softLb.appendChild(softInput);
    fields.appendChild(softLb);

    var reserveLb = el('label', 'budget-field');
    reserveLb.appendChild(el('span', null, '独立复核预留（Token，默认 0）'));
    var reserveInput = el('input');
    reserveInput.type = 'number';
    reserveInput.min = '0';
    reserveInput.step = '1';
    reserveInput.placeholder = '例如 60000';
    reserveInput.setAttribute('data-budget-field', 'reserve');
    reserveInput.value = draft.reserve;
    reserveInput.addEventListener('input', function () { draft.reserve = reserveInput.value; });
    reserveLb.appendChild(reserveInput);
    fields.appendChild(reserveLb);

    form.appendChild(fields);

    var checks = el('div', 'budget-form-checks');
    var schedLb = el('label', 'budget-check');
    var schedInput = el('input');
    schedInput.type = 'checkbox';
    schedInput.setAttribute('data-budget-field', 'includeScheduling');
    schedInput.checked = !!draft.includeScheduling;
    schedInput.addEventListener('change', function () { draft.includeScheduling = schedInput.checked; });
    schedLb.appendChild(schedInput);
    schedLb.appendChild(el('span', null, '计入 Codex 调度用量（默认不含，仅计执行用量）'));
    checks.appendChild(schedLb);

    var linkedLb = el('label', 'budget-check');
    var linkedInput = el('input');
    linkedInput.type = 'checkbox';
    linkedInput.setAttribute('data-budget-field', 'includeLinkedRevisions');
    linkedInput.checked = !!draft.includeLinkedRevisions;
    linkedInput.addEventListener('change', function () { draft.includeLinkedRevisions = linkedInput.checked; });
    linkedLb.appendChild(linkedInput);
    linkedLb.appendChild(el('span', null, '计入同项目直接关联修订子单（默认仅当前单）'));
    checks.appendChild(linkedLb);
    form.appendChild(checks);

    var reasonLb = el('label', 'budget-field');
    reasonLb.appendChild(el('span', null, '变更依据（必填，留痕仅作用于当前单）'));
    var reasonInput = el('input');
    reasonInput.type = 'text';
    reasonInput.maxLength = 300;
    reasonInput.required = true;
    reasonInput.placeholder = '例如：为本单独立复核预留 60,000 Token';
    reasonInput.setAttribute('data-budget-field', 'reason');
    reasonInput.value = draft.reason;
    reasonInput.addEventListener('input', function () { draft.reason = reasonInput.value; });
    reasonLb.appendChild(reasonInput);
    form.appendChild(reasonLb);

    var errNode = el('div', 'budget-form-error', '');
    errNode.setAttribute('role', 'alert');
    errNode.hidden = true;
    form.appendChild(errNode);

    var acts = el('div', 'budget-form-actions');
    var saveBtn = el('button', 'btn-primary is-xs',
      state.budgetBusy ? '保存中…' : (inherited ? '保存为本单独立预算（目标绝对值）' : '保存本单预算（目标绝对值）'));
    saveBtn.type = 'submit';
    saveBtn.disabled = !!state.budgetBusy;
    var cancelBtn = el('button', 'btn-ghost is-xs', '取消');
    cancelBtn.type = 'button';
    cancelBtn.disabled = !!state.budgetBusy;
    cancelBtn.addEventListener('click', closeBudgetForm);
    acts.appendChild(saveBtn);
    acts.appendChild(cancelBtn);
    var verHint = inherited
      ? '本单独立初始版本 v0 · 保存后仅作用于当前子单，不改主单'
      : ('版本 v' + num(expectedVer) + (curOwnVer !== expectedVer ? ('（最新 v' + num(curOwnVer) + '）') : '') + ' · 仅影响当前单，不带到新任务');
    acts.appendChild(el('span', 'budget-version-hint', verHint));
    form.appendChild(acts);

    form.addEventListener('submit', function (e) {
      e.preventDefault();
      errNode.hidden = true;
      var softVal = Number(String(softInput.value || '').trim());
      var resVal = Number(String(reserveInput.value || '0').trim());
      var reasonVal = String(reasonInput.value || '').trim();
      if (!isFinite(softVal) || Math.floor(softVal) !== softVal || softVal <= 0) {
        errNode.textContent = '本单软上限必须为正整数（Token）';
        errNode.hidden = false;
        return;
      }
      if (!isFinite(resVal) || Math.floor(resVal) !== resVal || resVal < 0 || resVal > softVal) {
        errNode.textContent = '复核预留必须介于 0 与本单软上限之间';
        errNode.hidden = false;
        return;
      }
      if (!reasonVal) {
        errNode.textContent = '请填写本次预算调整的变更依据';
        errNode.hidden = false;
        return;
      }
      submitBudgetUpdate(d, {
        softLimitTokens: softVal,
        reviewReserveTokens: resVal,
        includeScheduling: schedInput.checked,
        includeLinkedRevisions: linkedInput.checked,
        expectedVersion: expectedVer,
        reason: reasonVal
      });
    });

    return form;
  }

  function renderBudgetPanel(d) {
    var b = d && d.budget;
    if (!b) return null;
    if (!b.writable && state.budgetFormOpen) clearBudgetDraft();
    var feedback = (state.budgetFeedback && state.budgetFeedback.runKey === state.runKey)
      ? state.budgetFeedback : null;

    // 按需显示：未设置预算的工单保持单行紧凑，不堆大块文案
    if (!b.configured) {
      var compact = el('section', 'budget-compact-strip');
      compact.id = 'budgetPanel';
      compact.setAttribute('aria-label', '本单软预算');
      var row = el('div', 'budget-compact-row');
      var left = el('div', 'budget-compact-left');
      left.appendChild(el('span', 'budget-compact-title', '本单预算：未设置'));
      left.appendChild(el('span', 'budget-compact-note', '沿用原行为，不继承他单额度'));
      if (b.providerQuota5h && b.providerQuota5h.observed) {
        left.appendChild(el('span', 'pill tone-quota',
          '供应商 5h 限额（独立）' + (b.providerQuota5h.resetAt ? (' · 重置 ' + b.providerQuota5h.resetAt) : '')));
      }
      row.appendChild(left);
      if (b.writable) {
        var openBtn = el('button', 'btn-ghost is-xs', state.budgetFormOpen ? '收起设置' : '设置本单预算');
        openBtn.type = 'button';
        openBtn.addEventListener('click', function () { toggleBudgetForm(b); });
        row.appendChild(openBtn);
      }
      compact.appendChild(row);
      if (feedback) {
        compact.appendChild(el('div', 'budget-feedback ' + (feedback.isError ? 'is-error' : 'is-ok'), feedback.text));
      }
      if (b.writable && state.budgetFormOpen) {
        compact.appendChild(renderBudgetForm(d, b));
      }
      return compact;
    }

    var panel = el('section', 'budget-panel tone-' + budgetStatusTone(b.status));
    panel.id = 'budgetPanel';
    panel.setAttribute('aria-label', '本单软预算与复核预留');

    var head = el('div', 'budget-head');
    var titleWrap = el('div', 'budget-title-wrap');
    titleWrap.appendChild(el('strong', 'budget-title', '本单软预算'));
    titleWrap.appendChild(el('span', 'pill tone-' + budgetStatusTone(b.status), b.statusLabel || b.status));
    titleWrap.appendChild(el('span', 'chip',
      b.inheritedFromParent ? budgetScopeLabel(b) : (budgetScopeLabel(b) + ' · v' + num(budgetOwnVersion(b)))));
    head.appendChild(titleWrap);

    if (b.inheritedFromParent) {
      var headActs = el('div', 'budget-form-actions');
      if (b.scopeRunId) {
        var parentBtn = el('button', 'btn-primary is-xs', '前往主单调整');
        parentBtn.type = 'button';
        parentBtn.addEventListener('click', function () { jumpToBudgetParentRun(b.scopeRunId); });
        headActs.appendChild(parentBtn);
      }
      if (b.writable) {
        var indepBtn = el('button', 'btn-ghost is-xs', state.budgetFormOpen ? '收起独立设置' : '改为本单独立设置');
        indepBtn.type = 'button';
        indepBtn.addEventListener('click', function () { toggleBudgetForm(b); });
        headActs.appendChild(indepBtn);
      } else if (b.writeBlockedReason) {
        headActs.appendChild(el('span', 'pill tone-archived', b.writeBlockedReason));
      }
      head.appendChild(headActs);
    } else if (b.writable) {
      var editBtn = el('button', 'btn-ghost is-xs', state.budgetFormOpen ? '收起调整' : '调整本单预算');
      editBtn.type = 'button';
      editBtn.addEventListener('click', function () { toggleBudgetForm(b); });
      head.appendChild(editBtn);
    } else if (b.writeBlockedReason) {
      head.appendChild(el('span', 'pill tone-archived', b.writeBlockedReason));
    }
    panel.appendChild(head);

    if (b.inheritedFromParent && b.scopeRunId) {
      panel.appendChild(el('p', 'budget-basis-note',
        '当前沿用主单 ' + short(b.scopeRunId) + ' 关联预算，建议前往主单统一调整；若需单独设限可点「改为本单独立设置」（以本单 v0 写入，不改主单）。'));
    }

    if (feedback) {
      panel.appendChild(el('div', 'budget-feedback ' + (feedback.isError ? 'is-error' : 'is-ok'), feedback.text));
    }

    // 预算暂停时展示唯一一条清晰提示（含暂停原因、差额/超出值、待完成步骤、下一步）
    var runLow = String((d && d.run && d.run.state) || '').toLowerCase();
    var decided = !!(currentDecision(d) || runLow === 'approved' || runLow === 'rejected');
    var pause = b.pauseInfo;
    if (!decided && pause && pause.paused) {
      var banner = el('div', 'budget-pause-banner');
      banner.setAttribute('role', 'status');
      banner.appendChild(el('div', 'budget-pause-title', '预算暂停 · ' + (pause.summaryMessage || '余额不足，已暂停下一次调用')));
      var stepText = (pause.pendingSteps && pause.pendingSteps.length)
        ? pause.pendingSteps.map(function (s) { return label(STAGE_LABEL, s); }).join(' → ')
        : label(STAGE_LABEL, pause.blockedStage || '');
      var detailBits = [];
      if (stepText) detailBits.push('待完成步骤：' + stepText);
      if (Number(pause.deficitTokens || 0) > 0) detailBits.push('当前差额：' + num(pause.deficitTokens) + ' Token');
      if (Number(pause.overrunTokens || 0) > 0) detailBits.push('已知超出软上限：+' + num(pause.overrunTokens) + ' Token');
      if (detailBits.length) {
        banner.appendChild(el('div', 'budget-pause-meta', detailBits.join(' · ')));
      }
      if (pause.nextStep) {
        banner.appendChild(el('div', 'budget-pause-next', '下一步：' + pause.nextStep));
      }
      panel.appendChild(banner);
    }

    // 首屏四格：已用 · 预留后可用 · 复核预留 · 超出值/总剩余
    var kpis = el('div', 'budget-kpi-grid');

    var unk = Number(b.unconfirmedCount || 0);
    var cUsed = el('div', 'budget-kpi' + (unk > 0 ? ' is-warn' : ''));
    cUsed.appendChild(el('div', 'budget-kpi-k', '已知已用'));
    var usedMain = (Number(b.knownReceiptCount || 0) === 0 && unk > 0)
      ? '待核实（非 0）'
      : (num(b.countedUsageTokens || 0) + ' Token');
    cUsed.appendChild(el('div', 'budget-kpi-v', usedMain));
    var usedSub = '执行 ' + num(b.knownExecutionTokens || 0) +
      (b.accountingBasis && b.accountingBasis.includesScheduling ? (' + 调度 ' + num(b.knownSchedulingTokens || 0)) : '（不含调度）');
    if (unk > 0) usedSub += ' · 另有 ' + num(unk) + ' 条未确认（未计为 0）';
    cUsed.appendChild(el('div', 'budget-kpi-sub', usedSub));
    kpis.appendChild(cUsed);

    var cAvail = el('div', 'budget-kpi' + (!b.nonReviewDispatchAllowed ? ' is-warn' : ''));
    cAvail.appendChild(el('div', 'budget-kpi-k', '可用（扣除复核预留）'));
    cAvail.appendChild(el('div', 'budget-kpi-v', num(b.remainingAfterReserveTokens || 0) + ' Token'));
    cAvail.appendChild(el('div', 'budget-kpi-sub',
      b.nonReviewDispatchAllowed
        ? '设计/开发/修订可用余额'
        : (b.reviewDispatchAllowed ? '已触发预留保护，剩余额度留给独立复核' : '非复核与复核均无可用余额')));
    kpis.appendChild(cAvail);

    var cRes = el('div', 'budget-kpi');
    cRes.appendChild(el('div', 'budget-kpi-k', '复核预留'));
    cRes.appendChild(el('div', 'budget-kpi-v', num(b.reviewReserveTokens || 0) + ' Token'));
    cRes.appendChild(el('div', 'budget-kpi-sub',
      '软上限 ' + num(b.softLimitTokens || 0) + ' · 复核总剩余 ' + num(b.remainingTotalTokens || 0)));
    kpis.appendChild(cRes);

    var overrun = Number(b.overrunTokens || 0);
    var cOver = el('div', 'budget-kpi' + (overrun > 0 ? ' is-fail' : ''));
    cOver.appendChild(el('div', 'budget-kpi-k', overrun > 0 ? '已知超出软上限' : '超限状态'));
    cOver.appendChild(el('div', 'budget-kpi-v', overrun > 0 ? ('+' + num(overrun) + ' Token') : '未超出'));
    cOver.appendChild(el('div', 'budget-kpi-sub',
      overrun > 0
        ? '单次长调用可能跨过软上限，已如实展示'
        : (Number(b.reserveShortfallTokens || 0) > 0
          ? ('已挤占复核预留 ' + num(b.reserveShortfallTokens) + ' Token')
          : '单次长调用不可中途截断，下发前生效')));
    kpis.appendChild(cOver);

    panel.appendChild(kpis);

    if (b.providerQuota5h) {
      var q5 = el('div', 'budget-quota5h-row' + (b.providerQuota5h.observed ? ' is-observed' : ''));
      q5.appendChild(el('span', 'budget-quota5h-k', '供应商 5 小时限额（独立）'));
      q5.appendChild(el('span', 'budget-quota5h-v', b.providerQuota5h.summaryText || ''));
      panel.appendChild(q5);
    }

    if (b.writable && state.budgetFormOpen) {
      panel.appendChild(renderBudgetForm(d, b));
    }

    var det = el('details', 'budget-details');
    det.open = !!state.budgetHistoryOpen;
    det.appendChild(el('summary', null,
      '统计口径与本单变更留痕（' + num((b.history || []).length) + ' 条）'));
    det.addEventListener('toggle', function () { state.budgetHistoryOpen = det.open; });
    var detBody = el('div', 'budget-details-body');
    if (b.accountingBasis && b.accountingBasis.summaryText) {
      detBody.appendChild(el('p', 'budget-basis-note', '口径：' + b.accountingBasis.summaryText));
    }
    if (b.unconfirmedRefs && b.unconfirmedRefs.length) {
      detBody.appendChild(el('p', 'budget-basis-note',
        '未确认回执参考（未计为 0）：' + b.unconfirmedRefs.join('、')));
    }
    if (b.history && b.history.length) {
      detBody.appendChild(table(['版本', '时间', '软上限', '复核预留', '范围', '变更依据'], b.history.map(function (h) {
        return [
          'v' + num(h.version || 0),
          shortTime(h.updatedAt),
          (h.prevSoftLimitTokens !== null && h.prevSoftLimitTokens !== undefined ? (num(h.prevSoftLimitTokens) + ' → ') : '') + num(h.newSoftLimitTokens || 0),
          (h.prevReviewReserveTokens !== null && h.prevReviewReserveTokens !== undefined ? (num(h.prevReviewReserveTokens) + ' → ') : '') + num(h.newReviewReserveTokens || 0),
          h.scope === 'RUN_WITH_LINKED_REVISIONS' ? '含关联修订' : '仅当前单',
          h.reason || '-'
        ];
      })));
    }
    det.appendChild(detBody);
    panel.appendChild(det);

    return panel;
  }

  function buildHeroDigest(d, aggregate, sit, statusBadge) {
    var ov = (d && d.overview) || null;
    var run = (d && d.run) || {};
    var ledger = d && d.usage && d.usage.ledger;
    var ew = state.eventWindow || (d && d.eventWindow) || null;
    var gap = (ew && ew.meteringGap) || null;

    var grid = el('div', 'hero-digest-grid');
    grid.id = 'heroDigest';
    grid.setAttribute('aria-label', '首屏六要素速览');

    // 1. 需求与关系（02/03）
    var cReq = el('div', 'hero-digest-cell');
    cReq.appendChild(el('div', 'hero-digest-k', '需求与关系'));
    cReq.appendChild(el('div', 'hero-digest-v', (ov && ov.requirementTitle) || run.title || '未命名任务'));
    var relLinks = el('div', 'hero-digest-links');
    var parentId = (ov && ov.parentRunId) || run.parentRunId || '';
    var supersededId = (ov && ov.supersededByRunId) || '';
    if (parentId) {
      var pLink = el('a', 'jump', '父单 ' + short(parentId));
      pLink.href = '/external.html?project=' + encodeURIComponent(state.projectId) + '&run=' + encodeURIComponent(parentId);
      relLinks.appendChild(pLink);
    }
    if (hasAggregate(aggregate) && aggregate.runs && aggregate.runs.length > 1) {
      var cLink = el('a', 'jump', '关联 ' + num(aggregate.runs.length) + ' 单');
      cLink.href = '#aggregate';
      relLinks.appendChild(cLink);
    }
    if (supersededId) {
      var sLink = el('a', 'jump', '后续单 ' + short(supersededId));
      sLink.href = '/external.html?project=' + encodeURIComponent(state.projectId) + '&run=' + encodeURIComponent(supersededId);
      relLinks.appendChild(sLink);
    }
    if (relLinks.childNodes.length) {
      cReq.appendChild(relLinks);
    } else {
      cReq.appendChild(el('div', 'hero-digest-sub', (ov && ov.requirementGoal) ? ov.requirementGoal.slice(0, 72) : '独立单工单'));
    }
    grid.appendChild(cReq);

    // 2. 当前阶段（卡在哪）
    var stKind = (statusBadge && statusBadge.blueDot)
      ? 'approval'
      : ((ov && ov.statusKind) || (sit.tone === 'fail' ? 'fail' : (sit.tone === 'quota' ? 'quota' : (sit.tone === 'run' ? 'run' : (sit.tone === 'done' ? 'done' : 'resume')))));
    var cStage = el('div', 'hero-digest-cell' +
      (stKind === 'fail' ? ' is-fail' : (stKind === 'quota' ? ' is-warn' : (stKind === 'approval' ? ' is-approval' : ''))));
    var cStageK = el('div', 'hero-digest-k');
    cStageK.appendChild(el('span', null, '当前阶段'));
    cStageK.appendChild(statusTagNode(stKind, (statusBadge && statusBadge.blueDot) ? '待批' : ((ov && ov.currentStatus) || sit.stateLabel || '未知')));
    cStage.appendChild(cStageK);
    var stageName = label(STAGE_LABEL, (ov && ov.currentStage) || run.currentStage);
    cStage.appendChild(el('div', 'hero-digest-v', stageName + '阶段'));
    var blockMsg = (ov && ov.blockedReason) || sit.activeFailNote || '';
    cStage.appendChild(el('div', 'hero-digest-sub', blockMsg ? ('阻塞/原因：' + blockMsg.slice(0, 88)) : sit.waiting));
    grid.appendChild(cStage);

    // 3. 实际客户端与模型 + 上一阶段交给谁
    var cClient = el('div', 'hero-digest-cell');
    cClient.appendChild(el('div', 'hero-digest-k', '实际客户端与模型'));
    var actClient = (ov && ov.activeClient) ? agentName(ov.activeClient) : '';
    var actModel = (ov && ov.activeModel) || '';
    cClient.appendChild(el('div', 'hero-digest-v',
      (actClient || '未上报/未知') + ' · ' + (actModel || '模型未上报')));
    var prevBits = [];
    if (ov && ov.previousStage) prevBits.push('上一阶段：' + label(STAGE_LABEL, ov.previousStage));
    if (ov && ov.previousHandoffTarget) prevBits.push('交接：' + ov.previousHandoffTarget.slice(0, 48));
    cClient.appendChild(el('div', 'hero-digest-sub', prevBits.length ? prevBits.join(' · ') : '暂无前置交接记录'));
    grid.appendChild(cClient);

    // 4. 最后有效进展 + 新调用感知
    var cProg = el('div', 'hero-digest-cell');
    var cProgK = el('div', 'hero-digest-k');
    cProgK.appendChild(el('span', null, '最后有效进展'));
    if (state.newInvocationsDelta > 0) {
      cProgK.appendChild(el('span', 'hero-digest-badge-new', '+' + num(state.newInvocationsDelta) + ' 次新调用'));
    } else if (ov && Number(ov.totalInvocations || 0) > 0) {
      cProgK.appendChild(el('span', null, '共 ' + num(ov.totalInvocations) + ' 次调用'));
    }
    cProg.appendChild(cProgK);
    var progText = (ov && (ov.lastProgressSummary || ov.lastProgressTitle)) || '暂无非工具类公开结论';
    cProg.appendChild(el('div', 'hero-digest-v', progText.length > 76 ? progText.slice(0, 74) + ' …' : progText));
    var progSub = [];
    if (ov && ov.lastProgressTime) progSub.push('进展于 ' + shortTime(ov.lastProgressTime));
    if (ov && ov.latestInvocationTime) progSub.push('最近调用 ' + shortTime(ov.latestInvocationTime));
    cProg.appendChild(el('div', 'hero-digest-sub', progSub.length ? progSub.join(' · ') : '尚未产生模型调用'));
    grid.appendChild(cProg);

    // 5. 当前用量 + 来源 + 计量缺口
    var hasGap = !!(gap && gap.hasGap) || !!(ov && ov.hasMeteringGap);
    var cUsage = el('div', 'hero-digest-cell' + (hasGap ? ' is-warn' : ''));
    var cUsageK = el('div', 'hero-digest-k');
    cUsageK.appendChild(el('span', null, '当前用量'));
    if (hasGap) cUsageK.appendChild(statusTagNode('quota', '有计量缺口'));
    cUsage.appendChild(cUsageK);
    var usageMain = (ledger && ledger.total)
      ? ('合计 ' + usageMetricView(ledger.total).value)
      : ((ov && ov.usageSummary) || '暂无已知用量');
    cUsage.appendChild(el('div', 'hero-digest-v', usageMain));
    var uSub = hasGap
      ? ((gap && gap.reason) || (ov && ov.meteringGapSummary) || '存在未覆盖或未确认回执')
      : ((gap && gap.usageSource) || (ov && ov.usageSource) || '服务端全量账本快照');
    cUsage.appendChild(el('div', 'hero-digest-sub', uSub.length > 82 ? uSub.slice(0, 80) + ' …' : uSub));
    grid.appendChild(cUsage);

    // 6. 下一步
    var cNext = el('div', 'hero-digest-cell' + (statusBadge && statusBadge.blueDot ? ' is-approval' : ''));
    cNext.appendChild(el('div', 'hero-digest-k', '下一步'));
    cNext.appendChild(el('div', 'hero-digest-v', (ov && ov.nextStep) || sit.statusDesc || '查看下方时间线'));
    var nextAnchor = (ov && ov.nextAnchor) || (statusBadge && statusBadge.showApprovalJump ? '#approval' : '#timeline');
    var nextLinks = el('div', 'hero-digest-links');
    var nLink = el('a', 'jump',
      nextAnchor === '#approval' ? '直达人工审批 →' :
        (nextAnchor === '#budgetPanel' ? '直达本单预算 →' :
          (nextAnchor === '#review' ? '查看多版本复核 →' :
            (nextAnchor === '#recoveryPanel' ? '查看中断恢复 →' : '查看执行时间线 →'))));
    nLink.href = nextAnchor;
    nextLinks.appendChild(nLink);
    if (d && Array.isArray(d.reviewVersions) && d.reviewVersions.length > 0) {
      var rvLink = el('a', 'jump', '共 ' + num(d.reviewVersions.length) + ' 版复核');
      rvLink.href = '#review';
      nextLinks.appendChild(rvLink);
    }
    cNext.appendChild(nextLinks);
    grid.appendChild(cNext);

    return grid;
  }

  var environmentVersion = '';
  function renderEnvironment(d) {
    var card = qs('environment');
    if (!card || !d || !d.run) return;
    var run = d.run;
    var key = run.projectId + '/' + run.runId;
    var version = JSON.stringify([key, state.gen, (d.autonomy || {}).updatedAt, run.state]);
    if (version === environmentVersion) return;
    environmentVersion = version;
    var drawer = card.querySelector('details');
    var body = card.querySelector('.body');
    var meta = qs('environmentMeta');
    var serial = 0;
    body.textContent = '';
    meta.textContent = '展开检查环境与本单绑定';
    function current() {
      return state.viewMode === 'detail' && state.runKey === key && environmentVersion === version;
    }
    async function inspect() {
      if (!current() || !drawer.open) return;
      var request = ++serial;
      body.textContent = '正在核对本机配置与工作区…';
      var url = '/api/external/projects/' + encodeURIComponent(run.projectId) +
        '/runs/' + encodeURIComponent(run.runId) + '/environments';
      try {
        var data = await api(url, { cache: 'no-store' });
        if (!current() || request !== serial) return;
        var binding = data.binding;
        var types = { local: '本机', 'mac-air': 'MacBook Air', server: '远程服务器', 'cloud-sandbox': '云沙箱' };
        var actions = { design: '设计', worktree: '隔离目录', develop: '开发', review: '复核' };
        var status = { ready: '就绪', unavailable: '不可用', unknown: '未知',
          unsupported: '能力不足', not_connected: '未接入', disabled: '已停用' };
        meta.textContent = data.blocked ? '派发受限' : '已选 ' + data.selected + ' · 环境就绪';
        body.textContent = '';
        if (data.blocked) body.appendChild(el('p', 'warn', (data.selected || '未识别环境') + ' · ' + data.blocked));
        body.appendChild(el('h3', null, binding ? '本单绑定 · ' + (types[binding.type] || '未知') + ' · ' + binding.id : '本单尚无可核实的绑定'));
        if (binding) {
          body.appendChild(el('p', null, timeOf(binding.boundAt) + ' · Git 基线 ' + short(binding.baseRevision) +
            ' · 工作区 ' + short(binding.workspaceId) + (binding.worktreeId ? '（已核实）' : '（已预留）')));
        }
        data.entries.forEach(function (entry) {
          var name = (entry.id === data.selected ? '当前配置 · ' : '') + (types[entry.type] || '未知类型') +
            ' · ' + entry.id + (entry.enabled ? '' : ' · 未启用');
          body.appendChild(el('h3', null, name));
          body.appendChild(el('p', entry.status === 'ready' ? '' : 'muted',
            (status[entry.status] || '未知') + ' · ' + entry.reason));
          if (entry.capabilities.length) {
            var names = entry.capabilities.map(function (cap) { return actions[cap]; });
            body.appendChild(el('p', 'muted', '声明能力 · ' + names.join('、')));
          }
        });
        body.appendChild(el('p', 'muted', '本次只核对执行环境，模型额度、工具权限及代码审批各自生效。'));
      } catch (_) {
        if (!current() || request !== serial) return;
        meta.textContent = '暂时无法核实';
        body.textContent = '未取得本单的环境信息。请稍后重新展开核对。';
      }
    }
    drawer.ontoggle = inspect;
    if (drawer.open) inspect();
  }

  function renderSummary(d, aggregate, evList) {
    renderEnvironment(d);
    var body = qs('summary').querySelector('.body');
    var sit = computeSituation(d, aggregate, evList);
    var statusBadge = deriveTicketStatusBadge(d, aggregate, evList, sit);
    var designResume = deriveDesignReadDeniedSummary(d, sit);
    var targetInfo = describeTargetIdentity(d);

    // 预算输入期间只替换速览与用量区，避免打断输入或让用量停在旧快照。
    if (isBudgetFormFocused() && !state.budgetBusy) {
      var existingDigest = qs('heroDigest');
      if (existingDigest && existingDigest.parentNode) {
        existingDigest.parentNode.replaceChild(buildHeroDigest(d, aggregate, sit, statusBadge), existingDigest);
      }
      var usagePanel = qs('tokenUsagePanel');
      if (usagePanel) usagePanel.replaceWith(renderTokenOverviewPanel(d, aggregate));
      state.sigs.summary = '';
      state.summaryDeferred = true;
      var bp = qs('budgetPanel');
      if (bp && !bp._deferBound) {
        bp._deferBound = true;
        bp.addEventListener('focusout', function () {
          setTimeout(function () {
            if (state.summaryDeferred && !isBudgetFormFocused() && state.detail) {
              state.summaryDeferred = false;
              renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
            }
          }, 80);
        });
      }
      return;
    }
    state.summaryDeferred = false;

    var sig = JSON.stringify([
      d.project, d.run, d.brief, d.url, d.eventsTotal, d.waitingOn, d.autonomy, d.recovery, budgetSig(d.budget), d.readOnlyProject,
      d.overview, state.newInvocationsDelta,
      d.reviewVersions ? d.reviewVersions.length : 0,
      state.eventWindow ? [state.eventWindow.truncated, state.eventWindow.meteringGap] : null,
      state.recoveryBusy,
      state.recoveryFeedback && state.recoveryFeedback.runKey === state.runKey ? state.recoveryFeedback : null,
      state.budgetFormOpen, state.budgetBusy, state.budgetHistoryOpen,
      state.budgetFeedback && state.budgetFeedback.runKey === state.runKey ? state.budgetFeedback : null,
      state.preflightBusy,
      state.releaseBusy,
      releaseSummarySig(d),
      d.stages, d.gate, d.review, d.decisions,
      ledgerSig(d.usage && d.usage.ledger),
      ledgerSig(aggregate && aggregate.usage && aggregate.usage.ledger),
      hasAggregate(aggregate), aggregate === null,
      state.usageScope, state.usageStageModelStale,
      state.usageFilterRun, state.usageFilterCategory, state.usageFilterActor, state.usageFilterStage, state.usageFilterStatus,
      sit.tone, sit.stateLabel, sit.waiting, sit.hasQuota5h, sit.activeFailNote,
      statusBadge,
      sit.activeLocal ? [sit.activeLocal.attemptId, sit.activeLocal.agent, sit.activeLocal.stage] : null,
      sit.activeChild ? [sit.activeChild.runId, sit.activeChild.agent, sit.activeChild.stage, sit.activeChild.title, sit.activeChild.count] : null,
      sit.otherReadyRun && sit.otherReadyRun.run.runId,
      designResume,
      targetInfo
    ]);
    if (state.sigs.summary === sig) {
      var activeCtx = activeUsageContext(d, aggregate);
      var mNode = qs('tokenMeasuredAt');
      if (mNode && activeCtx.ledger && activeCtx.ledger.measuredAt) {
        mNode.textContent = '统计截至 ' + shortTime(activeCtx.ledger.measuredAt) + ' · ';
      }
      return;
    }
    renderIfChanged('summary', sig, body, function (node) {
      var run = d.run || {};
      var project = d.project || {};

      var eyebrow = el('div', 'hero-eyebrow');
      eyebrow.appendChild(el('span', 'pill', '项目 ' + targetInfo.projectLabel));
      var runPill = el('span', 'pill is-mono', '工单 ' + targetInfo.shortRunId);
      runPill.title = '完整工单号：' + targetInfo.runId;
      eyebrow.appendChild(runPill);
      eyebrow.appendChild(el('span', null, '阶段 ' + label(STAGE_LABEL, run.currentStage)));
      if (run.parentRunId) {
        var parentLink = el('a', 'jump', '← 返回主工单与汇总');
        parentLink.href = '/external.html?project=' + encodeURIComponent(state.projectId) +
          '&run=' + encodeURIComponent(run.parentRunId) + '#aggregate';
        eyebrow.appendChild(parentLink);
      }
      if (hasAggregate(aggregate)) {
        var aggLink = el('a', 'jump', '关联 ' + num(aggregate.runs.length) + ' 个工单');
        aggLink.href = '#aggregate';
        eyebrow.appendChild(aggLink);
      }
      node.appendChild(eyebrow);

      node.appendChild(el('p', 'title', run.title || '未命名任务'));

      var goal = extractBriefGoal(d.brief);
      if (goal) {
        node.appendChild(el('p', 'hero-goal', goal));
      }

      if (aggregate === null) {
        node.appendChild(el('p', 'warn', '关联汇总暂时读取失败，当前仅显示本工单数据，页面会自动重试。'));
      }

      var bar = el('div', 'hero-status-bar tone-' + sit.tone);
      var mainBox = el('div', 'hero-status-main');
      var topRow = el('div', 'hero-status-top');
      var stPill = el('span', 'pill tone-' + sit.tone + (statusBadge.blueDot ? ' is-approval-reminder' : ''));
      if (statusBadge.blueDot) {
        stPill.setAttribute('role', 'status');
        stPill.setAttribute('aria-live', 'polite');
        var bDot = el('span', 'approval-blue-dot');
        bDot.setAttribute('aria-hidden', 'true');
        stPill.appendChild(bDot);
        stPill.appendChild(el('span', null, '待本人审批'));
      } else {
        stPill.appendChild(el('span', dotClass(sit.gateReady ? 'awaiting_user' : (sit.tone === 'run' ? 'running' : (sit.tone === 'fail' ? 'failed' : (sit.tone === 'quota' ? 'changes_requested' : sit.runState))))));
        stPill.appendChild(el('span', null, sit.stateLabel));
      }
      topRow.appendChild(stPill);

      var waitEl = el('span', 'hero-waiting');
      if (sit.statusLead) waitEl.appendChild(el('span', null, sit.statusLead));
      waitEl.appendChild(el('strong', null, sit.statusDesc));
      topRow.appendChild(waitEl);

      if (sit.hasQuota5h) {
        topRow.appendChild(el('span', 'pill tone-quota', '含五小时限额'));
      }
      mainBox.appendChild(topRow);

      var routeText = '';
      if (sit.tone !== 'run' && !sit.decided) {
        if (sit.runState === 'patch-unready') routeText = '已有补丁改动，需独立复核通过后方可审批';
        else if (hasReviewablePatch(d) && d.gate && d.gate.summary && !/补丁\s*无.*文件\s*0/.test(d.gate.summary)) routeText = d.gate.summary;
      }
      if (routeText) mainBox.appendChild(el('div', 'hero-route', routeText));
      bar.appendChild(mainBox);

      var cta = el('div', 'hero-cta');
      if (statusBadge.showApprovalJump) {
        var goApprove = el('button', 'btn-approval', '待本人审批 · 定位到审批区');
        goApprove.type = 'button';
        goApprove.addEventListener('click', function () { focusApprovalSection(true); });
        cta.appendChild(goApprove);
      } else if (sit.otherReadyRun) {
        var subApprove = el('a', 'btn-approval', '去原工单审批');
        subApprove.href = (sit.otherReadyRun.url || '#') + '#approval';
        subApprove.style.textDecoration = 'none';
        cta.appendChild(subApprove);
      } else if (sit.decided) {
        var viewApprove = el('a', 'jump', '查看审批决定');
        viewApprove.href = '#approval';
        cta.appendChild(viewApprove);
      }
      if (sit.activeChild && sit.activeChild.url) {
        var childLink = el('a', 'jump', '查看子工单 →');
        childLink.href = sit.activeChild.url + '#timeline';
        cta.appendChild(childLink);
      }
      if (d.diff && d.diff.length) {
        var viewDiff = el('a', 'jump', '看代码改动');
        viewDiff.href = '#diff';
        cta.appendChild(viewDiff);
      }
      if (hasReviewablePatch(d) || sit.decided) {
        var runPreBtn = el('button', 'btn-ghost', state.preflightBusy ? '预检中…' : '交付预检（只读）');
        runPreBtn.type = 'button';
        runPreBtn.disabled = !!state.preflightBusy;
        runPreBtn.addEventListener('click', function () {
          revealSection('#preflight', true);
          runPreflight();
        });
        cta.appendChild(runPreBtn);
      }
      if (cta.childNodes.length) bar.appendChild(cta);
      node.appendChild(bar);

      node.appendChild(buildHeroDigest(d, aggregate, sit, statusBadge));

      var releaseStrip = renderReleaseSummaryStrip(d);
      if (releaseStrip) {
        node.appendChild(releaseStrip);
      }

      if (targetInfo.hasPatch) {
        var idStrip = el('div', 'target-identity-strip');
        idStrip.appendChild(el('span', 'ti-k', '补丁摘要'));
        idStrip.appendChild(el('span', 'ti-v', targetInfo.patchSummary));
        idStrip.appendChild(el('span', 'ti-k', '· 改动范围'));
        idStrip.appendChild(el('span', 'ti-v', targetInfo.changeScope));
        if (targetInfo.shortPatch) {
          var pPill = el('span', 'pill is-mono', '补丁 ' + targetInfo.shortPatch);
          pPill.title = '完整补丁 sha256：' + targetInfo.patchSha256;
          idStrip.appendChild(pPill);
        }
        idStrip.appendChild(el('span', 'chip', '复核 ' + targetInfo.reviewText));
        node.appendChild(idStrip);
      }

      if (sit.decided) {
        node.appendChild(buildDecisionBanner(sit.decided, targetInfo));
      }

      if (sit.activeFailNote) {
        node.appendChild(el('div', 'hero-alert', '停下原因：' + sit.activeFailNote));
      }

      if (d.stages && d.stages.length) {
        var track = el('div', 'stage-track');
        for (var i = 0; i < d.stages.length; i += 1) {
          var st = d.stages[i];
          var cls = 'stage-pill';
          if (isQuota5h(st.reasonCode)) cls += ' is-quota';
          else if (isFailState(st.status)) cls += ' is-fail';
          else if (isRunningState(st.status)) cls += ' is-run';
          else if (isDoneState(st.status)) cls += ' is-done';
          var sp = el('span', cls);
          sp.appendChild(el('span', dotClass(st.status)));
          sp.appendChild(el('span', 'st-name', label(STAGE_LABEL, st.stage)));
          var subParts = [statusText(st.status) + (isDesignReadDenied(st.reasonCode) ? '（只读被拒）' : '')];
          if (st.client) subParts.push(agentName(st.client));
          if (st.model) subParts.push(st.model);
          sp.appendChild(el('span', 'st-sub', subParts.join(' · ')));
          track.appendChild(sp);
        }
        node.appendChild(track);
      }

      var budgetPanel = renderBudgetPanel(d);
      if (budgetPanel) {
        node.appendChild(budgetPanel);
      }

      var recoveryCard = renderRecoveryCard(d);
      if (recoveryCard) {
        node.appendChild(recoveryCard);
      }

      var designResumeCard = renderDesignReadDeniedCard(designResume);
      if (designResumeCard) {
        node.appendChild(designResumeCard);
      }

      node.appendChild(renderTokenOverviewPanel(d, aggregate));

      var fold = el('details', 'fold');
      fold.open = !!state.expanded.__detail;
      fold.appendChild(el('summary', null, '任务简报与技术信息（ID、时间、链接）'));
      fold.addEventListener('toggle', function () { state.expanded.__detail = fold.open; });
      var inner = el('div', 'body');
      var techRows = [
        ['项目', project.projectId + (project.externalId ? '（外部标识 ' + project.externalId + '）' : '')],
        ['运行 ID', run.runId || '-'],
        ['创建时间', timeOf(run.createdAt)],
        ['更新时间', timeOf(run.updatedAt)]
      ];
      if (sit.auto) {
        if (sit.auto.status) techRows.push(['调度状态', String(sit.auto.status)]);
        if (sit.auto.route) techRows.push(['调度路线', String(sit.auto.route)]);
        if (sit.auto.action) techRows.push(['调度动作', String(sit.auto.action)]);
        if (sit.auto.reasonCode) techRows.push(['原因代码', String(sit.auto.reasonCode)]);
        if (sit.auto.pauseReason) techRows.push(['暂停原因', String(sit.auto.pauseReason)]);
        if (sit.auto.detail) techRows.push(['调度详情', String(sit.auto.detail)]);
      }
      inner.appendChild(dl(techRows));
      inner.appendChild(el('p', 'url', '详情链接：' + location.origin + d.url));
      var act = el('div', 'inline-actions');
      var btn = el('button', 'btn-ghost', '复制链接');
      btn.type = 'button';
      btn.addEventListener('click', function () { copyLink(location.origin + d.url); });
      act.appendChild(btn);
      inner.appendChild(act);
      inner.appendChild(el('h3', null, '完整任务简报'));
      var open = !!state.expanded.__brief;
      var toggle = el('button', 'event-toggle', open ? '收起简报' : '展开简报');
      toggle.type = 'button';
      var pre = el('pre', 'text', sanitizePublicText(d.brief || '（无）'));
      pre.hidden = !open;
      toggle.addEventListener('click', function () {
        var now = !pre.hidden;
        pre.hidden = now;
        state.expanded.__brief = !now;
        toggle.textContent = now ? '展开简报' : '收起简报';
      });
      inner.appendChild(toggle);
      inner.appendChild(pre);
      fold.appendChild(inner);
      node.appendChild(fold);
    });
  }

  // ---------- 可读执行经过 ----------

  function isExplicitFailTerminal(ev) {
    if (!ev || ev.type !== 'terminal' || ev.provenance === 'import') return false;
    if (ev.ok === true) return false;
    if (ev.exitCode !== null && ev.exitCode !== undefined && Number(ev.exitCode) === 0) return false;
    if (ev.status && isDoneState(ev.status)) return false;
    var title = String(ev.title || '').trim();
    if (/^阶段(?:完成|结束)[：:\s]/.test(title)) return false;
    if (ev.ok === false) return true;
    if (ev.exitCode !== null && ev.exitCode !== undefined && Number(ev.exitCode) !== 0) return true;
    if (ev.status && isFailState(ev.status)) return true;
    var code = String(ev.reasonCode || '').toLowerCase();
    if (isQuota5h(code) || isDesignReadDenied(code) || (code && /(fail|err|block|abort|timeout|reject|interrupt|cancel)/.test(code))) return true;
    if (/^阶段(?:未成功|失败|中断|中止|超时)[：:\s]/.test(title)) return true;
    var firstLine = String(ev.body || '').trim().split(/\r?\n/)[0] || '';
    if (/^API Error:/i.test(firstLine)) return true;
    return false;
  }

  function isEventFailLike(ev) {
    if (!ev) return false;
    var title = String(ev.title || '').trim();
    var code = String(ev.reasonCode || '').toLowerCase();
    var body = String(ev.body || '');
    if (ev.ok === false) return true;
    if (ev.exitCode !== null && ev.exitCode !== undefined && Number(ev.exitCode) !== 0) return true;
    if (ev.status && isFailState(ev.status)) return true;
    if (isQuota5h(code)) return false;
    if (isDesignReadDenied(code)) {
      return ev.source !== 'codex-dispatch' && ev.source !== 'hub-autonomy' && ev.type !== 'handoff' && ev.type === 'terminal';
    }
    if (code && /(fail|err|block|abort|timeout|reject|interrupt|cancel)/.test(code)) return true;
    if (ev.ok === true) return false;
    if (ev.exitCode !== null && ev.exitCode !== undefined && Number(ev.exitCode) === 0) return false;
    if (ev.status && isDoneState(ev.status)) return false;
    var isDisp = ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff';
    if (isDisp) {
      if (/^(?:交给|交由|派给|指派)/.test(title)) return false;
      if (/^(?:调度|自动调度|自主调度|Hub(?:\s*调度)?|阶段)(?:失败|异常|中断|中止|超时|未成功|出错|报错)/i.test(title)) return true;
      return ev.type === 'terminal' && /^\s*API Error:/i.test(body);
    }
    if (ev.type === 'review') {
      var head = title + '\n' + body.slice(0, 300);
      if (/\b(FAIL|BLOCK)\b/i.test(head)) return true;
      if (/\bCHANGES_REQUESTED\b|需修改/i.test(head) && hasBlockingFlag(head)) return true;
      if (hasNegativeSuccess(title) || /(?:^|[\s·|：:])(?:复核)?(?:未通过|不通过|复核失败|复核异常|被拒)(?:$|[\s·|：:])/.test(title)) return true;
      return false;
    }
    if (ev.type === 'terminal') {
      if (/^阶段(?:完成|结束)[：:\s]/.test(title)) return false;
      if (hasNegativeSuccess(title)) return true;
      if (/^\s*API Error:/i.test(body)) return true;
      var cleanTitle = title.replace(/(?:非审批回执|无阻断|没有阻断|非阻断|不阻断|零阻断|0\s*[个项条]?\s*阻断|阻断\s*[:：=]?\s*0\b|no\s+block(?:er|ing)s?|block(?:er|ing)s?\s*[:=]\s*0\b)/gi, '');
      if (/^(?:阶段)?(?:未成功|失败|中断|中止|阻断|报错|出错|超时|异常)|(?:阶段|执行|任务|运行|复核|调用|分片[^：:·|\s]*)\s*(?:失败|中断|中止|阻断|报错|出错|超时|异常|未通过|不通过|被拒)|\b(?:failed|failure|error|interrupted|aborted|blocked|timeout|timed\s*out|rejected)\b/i.test(cleanTitle)) {
        return true;
      }
    }
    return false;
  }

  function isQuotaFailEvent(ev) {
    if (!ev || ev.provenance === 'import') return false;
    var isExec = ev.source !== 'codex-dispatch' && ev.source !== 'hub-autonomy' && ev.type !== 'handoff';
    if (!isExec) return false;
    if (ev.type === 'tool' || ev.type === 'step' || ev.type === 'message' || ev.type === 'file' || ev.type === 'usage') return false;
    if (ev.ok === true || (ev.status && isDoneState(ev.status))) return false;
    if (ev.exitCode !== null && ev.exitCode !== undefined && Number(ev.exitCode) === 0) return false;
    if (isQuota5h(ev.reasonCode)) return true;
    if (!isExplicitFailTerminal(ev)) return false;
    return isQuotaErrorText(ev.body);
  }

  function isQuotaSwitchEvent(ev) {
    if (!ev || ev.provenance === 'import') return false;
    var isDisp = ev.source === 'codex-dispatch' || ev.source === 'hub-autonomy' || ev.type === 'handoff';
    if (!isDisp) return false;
    var title = String(ev.title || '').trim();
    var quotaRe = /(?:五小时|5\s*小时|5h)\s*限额|QUOTA_5H/i;
    var switchRe = /(?:改由|改派|切换|切到|降级(?:为|至|到)|接续|fallback)/i;
    var titleIsSwitch = quotaRe.test(title) && switchRe.test(title);
    if (isExplicitHandoffTitle(title)) return false;
    if (ev.type === 'handoff' && !titleIsSwitch) return false;
    if (ev.source === 'hub-autonomy' && parseHubDispatch(ev.body || ev.title) && !titleIsSwitch) return false;
    if (isQuota5h(ev.reasonCode)) return true;
    if (titleIsSwitch && !/(?:讨论|介绍|方案|规划|说明|文档|需求|设计|评审|建议)/.test(title)) {
      return true;
    }
    if (ev.source === 'hub-autonomy' && ev.type !== 'message') {
      var head = String(ev.body || '').trim().split(/\r?\n/).slice(0, 3).join(' ');
      if (quotaRe.test(head) && switchRe.test(head) && !/(?:讨论|介绍|方案|规划|文档|建议)/.test(head)) return true;
    }
    return false;
  }

  function isPairableHandoff(ev) {
    if (!ev || ev.attemptId) return false;
    if (isQuotaSwitchEvent(ev) || isEventFailLike(ev)) return false;
    if (ev.type === 'handoff') return true;
    if (ev.source === 'codex-dispatch' && isExplicitHandoffTitle(ev.title)) return true;
    if (ev.source === 'hub-autonomy' && (ev.type === 'meta' || ev.type === 'message')) {
      return isExplicitHandoffTitle(ev.title) || !!parseHubDispatch(ev.body || ev.title);
    }
    return false;
  }

  function isMachineStageTitle(title) {
    return /^阶段(?:开始|完成|结束|未成功|失败)[：:\s]/.test(String(title || '').trim());
  }

  function formatErrorForCard(ev, stMeta) {
    var body = String((ev && ev.body) || '').trim();
    var title = String((ev && ev.title) || '').trim();
    var reason = (stMeta && stMeta.reason) ? String(stMeta.reason).trim() : '';
    var hasRaw = !!(body && (/API Error|Request\s*id|request_id|trace_id|status\s*code|\b4\d\d\b|\b5\d\d\b/i.test(body) || body.length > 160 || body.indexOf('\n') >= 0));
    var summary = '';
    if (body) {
      var first = body.split(/\r?\n/)[0].trim();
      first = first.replace(/\s*[·|,]?\s*(?:Request\s*id|request_id|trace_id)\s*[:=]\s*\S+/gi, '').trim();
      if (first.length > 140) first = first.slice(0, 138) + ' …';
      summary = first;
    }
    if (!summary) summary = reason || title || '未返回具体错误正文';
    return {
      summary: summary,
      rawExtra: hasRaw ? body : ''
    };
  }

  function detectVerdict(ev, d, runId) {
    var body = String((ev && ev.body) || '');
    var lead = leadingVerdictOf(body);
    var blocks = extractBlockLines(body);
    if (lead === 'CHANGES_REQUESTED' || blocks.length) return 'CHANGES_REQUESTED';
    if (lead) return lead;
    var title = String((ev && ev.title) || '');
    if (/\bCHANGES_REQUESTED\b|需修改/i.test(title)) return 'CHANGES_REQUESTED';
    if (/\bBLOCK\b/i.test(title)) return 'BLOCK';
    if (/\bFAIL\b|未通过|不通过/i.test(title) || hasNegativeSuccess(title)) return 'FAIL';
    if (/\bPASS\b|通过/i.test(title) && !/非审批回执/.test(title)) return 'PASS';
    if (d && d.run && d.run.runId === runId && d.review && d.review.present && d.review.sessionId && ev && ev.sessionId === d.review.sessionId) {
      return String(d.review.verdict || '').toUpperCase();
    }
    var head = body.slice(0, 160);
    if (/\bCHANGES_REQUESTED\b|需修改/i.test(head)) return 'CHANGES_REQUESTED';
    if (/\bFAIL\b|未通过|不通过/i.test(head) || hasNegativeSuccess(head)) return 'FAIL';
    if (/\bPASS\b/i.test(head)) return 'PASS';
    return '';
  }

  function reviewPartBadge(parts) {
    var total = 0;
    var seen = Object.create(null);
    var count = 0;
    for (var i = 0; i < parts.length; i += 1) {
      var m = /(\d+)\s*\/\s*(\d+)/.exec(String(parts[i].title || '')) || /(\d+)\s*\/\s*(\d+)/.exec(String(parts[i].source || ''));
      if (m && Number(m[2]) > total) total = Number(m[2]);
      var dk = m ? (m[1] + '/' + m[2]) : (parts[i].sessionId || String(i));
      if (!seen[dk]) {
        seen[dk] = true;
        count += 1;
      }
    }
    if (total > 0) {
      return count >= total
        ? ('分片复核汇总中（' + count + '/' + total + '）')
        : ('分片复核中（' + count + '/' + total + '）');
    }
    return '分片复核中（已回传 ' + count + ' 片）';
  }

  function reviewPartSummaryText(partInfos, active) {
    var lines = [active ? '分片复核进行中（以整单原生复核为准）：' : '分片中间回执（非最终复核与审批回执）：'];
    for (var i = 0; i < partInfos.length; i += 1) {
      var p = partInfos[i];
      var pe = p.ev;
      var labelTxt = p.label ? ('第 ' + p.label + ' 片') : String(pe.title || ('分片 ' + (i + 1))).trim();
      var vTxt = p.needChanges ? '需修改' : (p.verdict ? (VERDICT_LABEL[p.verdict] || p.verdict) : (p.noConclusion ? '未取得复核结论' : (p.failed ? '异常' : '已回传')));
      var tTxt = (pe.tokens && pe.tokens.known) ? (' · ' + tokensShort(pe.tokens)) : '';
      lines.push('· ' + labelTxt + '：' + vTxt + tTxt);
    }
    return lines.join('\n');
  }

  function isAttemptRunning(it, idx, items, curRunId, d, runInfo, stageByAttempt, stageLatestAttempt) {
    var stMeta = (it.runId === curRunId && it.attemptId) ? stageByAttempt[it.attemptId] : null;
    if (stMeta) return isRunningState(stMeta.status);
    if (it.runId === curRunId && it._stage && it.attemptId && stageLatestAttempt[it._stage] && stageLatestAttempt[it._stage] !== it.attemptId) {
      return false;
    }
    for (var n = idx + 1; n < items.length; n += 1) {
      var later = items[n];
      if (!later || later.runId !== it.runId) continue;
      if (later.kind === 'dispatch' && (isQuotaSwitchEvent(later.ev) || isEventFailLike(later.ev))) return false;
      if (later.kind === 'attempt') {
        if (later._stage && it._stage && later._stage !== it._stage) return false;
        if (it._stage === 'review' && later._stage === 'review' && later.id !== it.id) return false;
      }
    }
    if (it.runId === curRunId) {
      var rState = (d && d.run && d.run.state) || '';
      var aObj = d && d.autonomy && d.autonomy.present ? d.autonomy : null;
      var stageRun = false;
      for (var k = 0; k < ((d && d.stages) || []).length; k += 1) {
        var sObj = d.stages[k];
        if (sObj && isRunningState(sObj.status) && (!it._stage || sObj.stage === it._stage)) {
          stageRun = true;
          break;
        }
      }
      return isRunningState(rState) || !!(aObj && isRunningState(aObj.status)) || stageRun;
    }
    return !!(runInfo[it.runId] && isRunningState(runInfo[it.runId].state));
  }

  function buildFlowItems(evList, d, aggregate) {
    var curRunId = (d && d.run && d.run.runId) || '';
    var designResume = deriveDesignReadDeniedSummary(d, null);
    var multiRun = hasAggregate(aggregate);
    var runInfo = Object.create(null);
    if (multiRun) {
      for (var r = 0; r < (aggregate.runs || []).length; r += 1) {
        var ar = aggregate.runs[r];
        if (ar && ar.run && ar.run.runId) {
          runInfo[ar.run.runId] = { title: ar.run.title || '未命名工单', url: ar.url || '', state: ar.run.state || '' };
        }
      }
    }

    var stageByAttempt = Object.create(null);
    var stageLatestAttempt = Object.create(null);
    for (var s = 0; s < ((d && d.stages) || []).length; s += 1) {
      var st = d.stages[s];
      if (st && st.attemptId) {
        stageByAttempt[st.attemptId] = st;
        if (st.stage) stageLatestAttempt[st.stage] = st.attemptId;
      }
    }

    var dedup = [];
    var seen = Object.create(null);
    for (var i = 0; i < evList.length; i += 1) {
      var ev = evList[i];
      var k = eventKey(ev);
      if (seen[k]) continue;
      seen[k] = true;
      dedup.push({ ev: ev, key: k, seq: i });
    }
    dedup.sort(function (a, b) {
      var ta = String(a.ev.time || '');
      var tb = String(b.ev.time || '');
      if (ta !== tb) return ta < tb ? -1 : 1;
      return a.seq - b.seq;
    });

    var reviews = reviewUsageIndex(evList);
    var items = [];
    var attemptMap = Object.create(null);
    var sessionMap = Object.create(null);
    var pendingInternal = null;

    function flushInternal() {
      if (pendingInternal) {
        items.push(pendingInternal);
        pendingInternal = null;
      }
    }

    function pushInternal(ev, runId) {
      if (pendingInternal && pendingInternal.runId === runId && agentKeyOf(pendingInternal.agent) === agentKeyOf(ev.agent)) {
        pendingInternal.events.push(ev);
        return;
      }
      flushInternal();
      pendingInternal = {
        kind: 'internal-group',
        id: 'grp:' + eventKey(ev),
        runId: runId,
        runTitle: ev._runTitle || (runInfo[runId] && runInfo[runId].title) || '',
        agent: ev.agent || '',
        startTime: ev.time || '',
        events: [ev]
      };
    }

    for (var idx = 0; idx < dedup.length; idx += 1) {
      var evItem = dedup[idx].ev;
      if (evItem.type === 'usage') continue; // 用量计量归入用量区与原始事件
      var runId = evItem._runId || curRunId;
      var isDispatch = evItem.source === 'codex-dispatch' || evItem.source === 'hub-autonomy';

      if (isDispatch) {
        var keepSwitchOrFail = isQuotaSwitchEvent(evItem) || isEventFailLike(evItem);
        if (evItem.type === 'step' && !keepSwitchOrFail) {
          pushInternal(evItem, runId);
          continue;
        }
        if (evItem.source === 'hub-autonomy' && evItem.type === 'meta' && !keepSwitchOrFail &&
            !isExplicitHandoffTitle(evItem.title) && !parseHubDispatch(evItem.body || evItem.title)) {
          pushInternal(evItem, runId);
          continue;
        }
        flushInternal();
        var prev = items.length ? items[items.length - 1] : null;
        if (prev && prev.kind === 'dispatch' && prev.runId === runId &&
            agentKeyOf(prev.agent) === agentKeyOf(evItem.agent) &&
            prev.ev.title === evItem.title && prev.ev.body === evItem.body) {
          continue;
        }
        items.push({
          kind: 'dispatch',
          id: 'ev:' + dedup[idx].key,
          runId: runId,
          runTitle: evItem._runTitle || (runInfo[runId] && runInfo[runId].title) || '',
          agent: evItem.agent || (evItem.source === 'hub-autonomy' ? 'Hub' : 'Codex'),
          startTime: evItem.time || '',
          ev: evItem
        });
        continue;
      }

      if (evItem.attemptId) {
        flushInternal();
        var attKey = runId + '::' + evItem.attemptId;
        var att = attemptMap[attKey];
        if (!att) {
          att = {
            kind: 'attempt',
            id: 'att:' + attKey,
            runId: runId,
            runTitle: evItem._runTitle || (runInfo[runId] && runInfo[runId].title) || '',
            attemptId: evItem.attemptId,
            startTime: evItem.time || '',
            events: []
          };
          attemptMap[attKey] = att;
          items.push(att);
        }
        att.events.push(evItem);
        if (evItem.sessionId) {
          sessionMap[runId + '::' + (evItem.stage || '') + '::' + evItem.sessionId] = att;
          sessionMap[runId + '::' + evItem.sessionId] = att;
        }
        continue;
      }

      if (evItem.type === 'review' || isReviewPartEvent(evItem)) {
        flushInternal();
        var sKey = evItem.sessionId ? (runId + '::' + (evItem.stage || 'review') + '::' + evItem.sessionId) : '';
        var sKeyAny = evItem.sessionId ? (runId + '::' + evItem.sessionId) : '';
        var targetAtt = (sKey && sessionMap[sKey]) || (sKeyAny && sessionMap[sKeyAny]) || null;
        // 避免把后继复核结论混压到已经失败/限额的旧尝试中
        var targetHasFail = false;
        if (targetAtt && targetAtt.events) {
          for (var tf = 0; tf < targetAtt.events.length; tf += 1) {
            var te = targetAtt.events[tf];
            if ((te.type === 'terminal' || te.type === 'review') && (isEventFailLike(te) || isQuotaFailEvent(te))) {
              targetHasFail = true;
              break;
            }
          }
        }
        if (targetAtt && !targetHasFail) {
          targetAtt.events.push(evItem);
          continue;
        }
        var revAtt = {
          kind: 'attempt',
          id: 'rev:' + dedup[idx].key,
          runId: runId,
          runTitle: evItem._runTitle || (runInfo[runId] && runInfo[runId].title) || '',
          attemptId: '',
          startTime: evItem.time || '',
          events: [evItem]
        };
        if (sKey) sessionMap[sKey] = revAtt;
        if (sKeyAny) sessionMap[sKeyAny] = revAtt;
        items.push(revAtt);
        continue;
      }

      if (evItem.type === 'handoff' || evItem.type === 'message' || evItem.type === 'terminal') {
        flushInternal();
        items.push({
          kind: 'dispatch',
          id: 'ev:' + dedup[idx].key,
          runId: runId,
          runTitle: evItem._runTitle || (runInfo[runId] && runInfo[runId].title) || '',
          agent: evItem.agent || '',
          startTime: evItem.time || '',
          ev: evItem
        });
        continue;
      }

      pushInternal(evItem, runId);
    }
    flushInternal();

    // 预提取每个 attempt 的真实 agent 与 stage，再将最近未配对的交接与紧随调用精确关联
    for (var p = 0; p < items.length; p += 1) {
      var pit = items[p];
      if (pit.kind !== 'attempt') continue;
      var pAgent = '';
      var pStage = '';
      var pModel = '';
      for (var pe = 0; pe < pit.events.length; pe += 1) {
        if (!pAgent && pit.events[pe].agent) pAgent = pit.events[pe].agent;
        if (!pStage && pit.events[pe].stage) pStage = pit.events[pe].stage;
        if (pit.events[pe].model) pModel = pit.events[pe].model;
      }
      var pMeta = (pit.runId === curRunId && pit.attemptId) ? stageByAttempt[pit.attemptId] : null;
      if (!pAgent && pMeta && pMeta.client) pAgent = pMeta.client;
      if (!pStage && pMeta && pMeta.stage) pStage = pMeta.stage;
      if (!pModel && pMeta && pMeta.model) pModel = pMeta.model;
      pit._agentKey = agentKeyOf(pAgent);
      pit._stage = pStage;
      pit._model = pModel;
    }

    var pendingHandoffs = [];
    for (var q = 0; q < items.length; q += 1) {
      var qit = items[q];
      if (qit.kind === 'dispatch') {
        if (isQuotaSwitchEvent(qit.ev) || isEventFailLike(qit.ev)) {
          for (var ex = 0; ex < pendingHandoffs.length; ex += 1) {
            if (pendingHandoffs[ex].runId === qit.runId) pendingHandoffs[ex].expired = true;
          }
        } else if (isPairableHandoff(qit.ev)) {
          var hm = parseHandoffMeta(qit.ev);
          var hStage = qit.ev.stage || '';
          if (/调度交接[：:\s]*review\b|(?:^|[·|／/—–\s])(?:只|仅|独立|重新|二次)?复核/i.test(hm.title || '')) {
            hStage = 'review';
          }
          pendingHandoffs.push({
            item: qit,
            meta: hm,
            runId: qit.runId,
            stage: hStage,
            targetAgent: hm.targetAgent,
            used: false,
            expired: false
          });
        }
      } else if (qit.kind === 'attempt') {
        var matchedH = null;
        for (var h = pendingHandoffs.length - 1; h >= 0; h -= 1) {
          var cand = pendingHandoffs[h];
          if (cand.used || cand.expired) continue;
          if (cand.runId !== qit.runId) continue;
          if (cand.stage && qit._stage && cand.stage !== qit._stage && cand.stage !== 'orchestrate') continue;
          if (cand.targetAgent && qit._agentKey && cand.targetAgent !== qit._agentKey) {
            var candIsClaudeCli = cand.meta && /claude\s*code|\bcli:claude\b/i.test(cand.meta.invocation || '');
            var modelAliasMatch =
              (qit._agentKey === 'claude' && (cand.targetAgent === 'kimi' || cand.targetAgent === 'glm') &&
                qit._model && qit._model.toLowerCase().indexOf(cand.targetAgent) >= 0) ||
              (qit._agentKey === 'antigravity' && cand.targetAgent === 'claude' && !candIsClaudeCli &&
                ((qit._model && /opus|claude|sonnet/i.test(qit._model)) ||
                 (cand.meta && ((cand.meta.model && /opus|claude|sonnet/i.test(cand.meta.model)) ||
                   /\b(?:opus|sonnet)\b/i.test(cand.meta.title || '')))));
            if (!modelAliasMatch) continue;
          }
          matchedH = cand;
          break;
        }
        if (matchedH) {
          matchedH.used = true;
          matchedH.item._paired = true;
          qit._handoff = matchedH.meta;
          qit._handoffEv = matchedH.item.ev;
          for (var oh = 0; oh < pendingHandoffs.length; oh += 1) {
            var oldH = pendingHandoffs[oh];
            if (!oldH.used && !oldH.expired && oldH.runId === qit.runId &&
                oldH.stage === matchedH.stage && oldH.targetAgent === matchedH.targetAgent) {
              oldH.expired = true;
            }
          }
        }
      }
    }

    var briefNorm = normalizeCompare(d && d.brief);
    var goalNorm = normalizeCompare(extractBriefGoal(d && d.brief));
    var cards = [];
    var stepNo = 0;

    function lastAttemptCardForRun(targetRunId) {
      for (var lc = cards.length - 1; lc >= 0; lc -= 1) {
        if (cards[lc].kind === 'internal-group') continue;
        if (cards[lc].runId === targetRunId) {
          return cards[lc]._isAttempt ? cards[lc] : null;
        }
      }
      return null;
    }

    for (var c = 0; c < items.length; c += 1) {
      var it = items[c];
      if (it._paired) continue;
      if (it.kind === 'internal-group') {
        cards.push(it);
        continue;
      }

      if (it.kind === 'dispatch') {
        var dev = it.ev;
        var dQuota = isQuotaSwitchEvent(dev);
        var dFail = !dQuota && isEventFailLike(dev);
        var dReply = extractReadableReply(dev.body, false);

        if (!dQuota && !dFail && it.runId === curRunId && briefNorm && dev.body) {
          var devNorm = normalizeCompare(dev.body);
          if (devNorm === briefNorm || (/(?:本次目标|任务目标|任务简报)/.test(dev.title || '') && (devNorm === goalNorm || briefNorm.indexOf(devNorm) === 0))) {
            continue;
          }
        }

        if (!dQuota && !dFail && dev.type === 'message' && dReply.text) {
          var prevAtt = lastAttemptCardForRun(it.runId);
          if (prevAtt && prevAtt.reply && prevAtt.reply.text &&
              normalizeCompare(dReply.text) === normalizeCompare(prevAtt.reply.text)) {
            var rLabel = (dev.title || ((agentName(it.agent) || '调度者') + ' 已收到交付说明')) +
              (dev.time ? ' · ' + shortTime(dev.time) : '');
            prevAtt.receipts.push(rLabel);
            continue;
          }
        }

        var dAutoResume = isHubDesignAutoResumeEvent(dev);
        var dSameRun = !it.runId || it.runId === curRunId;
        var dAutoResumeCount = (dAutoResume && dSameRun && designResume && designResume.autoResumeCount) ? designResume.autoResumeCount : 1;
        var dTone = (dAutoResume && dAutoResumeCount > 1) ? 'fail' : 'handoff';
        var dBadge = dev.type === 'handoff' ? '交接' : (dAutoResume ? ('自动接续 ' + num(dAutoResumeCount) + '/1') : (dev.source === 'hub-autonomy' ? 'Hub 调度' : '调度说明'));
        if (dQuota) {
          dTone = 'quota';
          dBadge = '限额切换';
        } else if (dFail) {
          dTone = 'fail';
          dBadge = '调度异常';
        }

        var dHub = parseHubDispatch(dev.body || dev.title);
        var dActor = agentName(it.agent) || (dev.source === 'hub-autonomy' ? 'Hub 调度' : '调度者');
        var dInv = '';
        if (dHub && dHub.invocation) dInv = dHub.invocation;
        else if (dev.source !== 'codex-dispatch' && dev.source !== 'hub-autonomy') dInv = invocationText(dev);

        var dTask = '';
        var dTaskLead = '';
        var dHeadline = dev.title || '';
        if (dHub) {
          var targetWho = dHub.agent ? (agentName(dHub.agent) || dHub.agent) : '';
          if (dHub.role && targetWho) dHeadline = '安排 ' + dHub.role + ' · ' + targetWho;
          else if (targetWho) dHeadline = '安排 ' + targetWho;
          dTask = [dHub.task, dHub.reason, dHub.extra.join('\n')].filter(Boolean).join('\n').trim();
          dTaskLead = dActor + ' 安排';
          dReply = mkReply();
        }

        var dFailure = '';
        if (dFail && dReply.text && /API Error|Request\s*id/i.test(dReply.text)) {
          var dErr = formatErrorForCard(dev, null);
          dFailure = dErr.summary;
          dReply = mkReply('', dErr.rawExtra, 'error');
        }

        stepNo += 1;
        cards.push({
          kind: 'step',
          category: 'dispatch',
          _isAttempt: false,
          stepNo: stepNo,
          compact: !dQuota && !dFail && dev.type !== 'handoff',
          id: it.id,
          runId: it.runId,
          runTitle: (multiRun && it.runId && it.runId !== curRunId) ? it.runTitle : '',
          tone: dTone,
          statusKind: dQuota ? 'quota' : (dFail ? 'fail' : 'resume'),
          badge: dBadge,
          actor: dActor,
          avatar: agentBadge(it.agent),
          stage: dev.stage || '',
          model: (dHub && dHub.model) || dev.model || '',
          invocation: dInv,
          headline: dHeadline,
          taskLead: dTaskLead,
          task: dTask,
          reply: dReply,
          failureReason: dFailure,
          receipts: [],
          hasLateArrival: !!dev._lateArrival,
          tokenShort: isMetered(dev) ? tokensShort(dev.tokens) : '',
          tokenDetail: isMetered(dev) ? tokensText(dev.tokens, dev.agent) : '',
          startTime: dev.time || '',
          endTime: '',
          internal: []
        });
        continue;
      }

      // 合并后的单次执行步骤卡
      var evs = it.events;
      var metaEv = null;
      var termEv = null;
      var revEv = null;
      var reviewPartEvs = [];
      var msgEvs = [];
      var agent = '';
      var stage = '';
      var model = '';
      var source = '';
      var quotaFailEv = null, stepErrEv = null;
      for (var k = 0; k < evs.length; k += 1) {
        var e = evs[k];
        if (!agent && e.agent) agent = e.agent;
        if (!stage && e.stage) stage = e.stage;
        if (e.model) model = e.model;
        if ((!source || source.indexOf('review-part|') === 0) && e.source) {
          if (!source || e.source.indexOf('review-part|') !== 0) source = e.source;
        }
        if (!quotaFailEv && isQuotaFailEvent(e)) quotaFailEv = e;
        if (e.type === 'meta' && !metaEv) metaEv = e;
        if (e.type === 'terminal') {
          if (isReviewPartEvent(e)) reviewPartEvs.push(e);
          else termEv = e;
        }
        if (e.type === 'review') {
          if (isReviewPartEvent(e)) reviewPartEvs.push(e);
          else revEv = e;
        }
        if (e.type === 'message' && e.body) msgEvs.push(e);
        if (e.type === 'step' && (/error_message/i.test(String(e.title || '')) || isEventFailLike(e))) stepErrEv = e;
      }

      var stMeta = ((!it.runId || it.runId === curRunId) && it.attemptId) ? (stageByAttempt[it.attemptId] || stageByAttempt[String(it.attemptId).trim()]) : null;
      if (stMeta) {
        if (!model && stMeta.model) model = stMeta.model;
        if (!agent && stMeta.client) agent = stMeta.client;
      }

      var hInfo = it._handoff || null;
      if (hInfo && !model && hInfo.model) model = hInfo.model;

      var hasQuotaFail = !!quotaFailEv || !!(stMeta && isQuota5h(stMeta.reasonCode));
      var tone = 'run';
      var badge = '执行中';
      var failureReason = '';
      var extraReceipts = [];
      var reply = mkReply();
      var primaryEv = null;

      if (hasQuotaFail) {
        tone = 'quota';
        badge = '遇到五小时限额';
        var qSrc = quotaFailEv || termEv;
        var qRaw = String((qSrc && qSrc.body) || (stMeta && stMeta.reason) || '').trim();
        var resetAt = extractQuotaResetTime(qRaw);
        failureReason = '遇到五小时限额' + (resetAt ? ' · 预计重置时间：' + resetAt : '');
        if (qRaw) reply = mkReply('', qRaw, 'error');
        primaryEv = qSrc;
      } else if (revEv) {
        var v = detectVerdict(revEv, d, it.runId);
        var revBlocking = hasBlockingFlag((revEv.title || '') + '\n' + String(revEv.body || '').slice(0, 600)) || extractBlockLines(revEv.body).length > 0;
        if (v === 'PASS') { tone = 'done'; badge = '复核通过'; }
        else if (v === 'CHANGES_REQUESTED' && revBlocking) { tone = 'fail'; badge = '复核阻断（需修改）'; }
        else if (v === 'CHANGES_REQUESTED') { tone = 'quota'; badge = '复核需修改'; }
        else if (v === 'FAIL' || v === 'BLOCK') { tone = 'fail'; badge = '复核' + (VERDICT_LABEL[v] || '未通过'); }
        else if (isEventFailLike(revEv)) { tone = 'fail'; badge = '复核异常'; }
        else { tone = 'done'; badge = '复核已记录'; }
        primaryEv = revEv.body ? revEv : (msgEvs.length ? msgEvs[msgEvs.length - 1] : null);
        if (primaryEv) reply = extractReadableReply(primaryEv.body, primaryEv === revEv);
        if (reviewPartEvs.length) {
          extraReceipts.push('含 ' + num(reviewPartEvs.length) + ' 份分片回执，以最终整份补丁原生复核为准');
        }
      } else if (reviewPartEvs.length) {
        var partInfos = [];
        var partSeen = Object.create(null);
        var distinctParts = 0;
        var maxTotal = 0;
        var firstChanges = null, firstFail = null, firstEmpty = null;
        for (var pi = 0; pi < reviewPartEvs.length; pi += 1) {
          var pInfo = parseReviewPart(reviewPartEvs[pi]);
          partInfos.push(pInfo);
          if (pInfo.total > maxTotal) maxTotal = pInfo.total;
          var pKey = pInfo.label || pInfo.ev.sessionId || String(pi);
          if (!partSeen[pKey]) {
            partSeen[pKey] = true;
            distinctParts += 1;
          }
          if (!firstChanges && pInfo.needChanges) firstChanges = pInfo;
          if (!firstFail && pInfo.failed) firstFail = pInfo;
          if (!firstEmpty && pInfo.noConclusion) firstEmpty = pInfo;
        }
        var activePartRun = !termEv && isAttemptRunning(it, c, items, curRunId, d, runInfo, stageByAttempt, stageLatestAttempt);
        if (firstChanges) {
          tone = 'fail';
          badge = firstChanges.label ? ('复核需修改 · 第 ' + firstChanges.label + ' 片') : '复核需修改';
          primaryEv = firstChanges.ev;
          if (firstChanges.blocks.length) {
            var blk0 = firstChanges.blocks[0];
            failureReason = '阻断意见：' + (blk0.length > 160 ? blk0.slice(0, 158) + ' …' : blk0);
            reply = mkReply(
              firstChanges.blocks.length > 1 ? ('其余阻断：' + firstChanges.blocks.slice(1).join('；')) : '',
              String(firstChanges.reply.rawExtra || firstChanges.ev.body || '').trim()
            );
          } else {
            failureReason = firstChanges.label ? ('第 ' + firstChanges.label + ' 片要求修改') : '分片复核要求修改';
            reply = Object.assign({}, firstChanges.reply, { hashes: [] });
          }
          if (distinctParts > 1) {
            extraReceipts.push('共收到 ' + num(distinctParts) + (maxTotal ? '/' + num(maxTotal) : '') + ' 片回执');
          }
        } else if (firstFail) {
          tone = 'fail';
          badge = firstFail.label ? ('复核未通过 · 第 ' + firstFail.label + ' 片') : '分片复核未通过';
          var fpErr = formatErrorForCard(firstFail.ev, stMeta);
          failureReason = fpErr.summary;
          primaryEv = firstFail.ev;
          reply = Object.assign({}, firstFail.reply, { hashes: [] });
        } else if (firstEmpty) {
          tone = 'fail';
          badge = '未取得复核结论' + (firstEmpty.label ? (' · 第 ' + firstEmpty.label + ' 片') : '');
          var ncSrc = stepErrEv || (termEv && isEventFailLike(termEv) ? termEv : null);
          var ncErr = ncSrc ? formatErrorForCard(ncSrc, stMeta) : null;
          var ncMsg = (ncErr && !/^error_message$/i.test(ncErr.summary)) ? ncErr.summary : (stMeta && stMeta.reason || '');
          failureReason = ncMsg ? ('未取得复核结论：' + ncMsg) : '终态为空，未取得复核结论';
          primaryEv = firstEmpty.ev;
          reply = mkReply(partInfos.length > 1 ? reviewPartSummaryText(partInfos, false) : '', ncErr && ncErr.rawExtra, 'error');
        } else if (termEv && isEventFailLike(termEv)) {
          tone = 'fail';
          badge = maxTotal > 0 ? ('分片未完成（' + distinctParts + '/' + maxTotal + '）') : '分片未完成';
          var tpErr = formatErrorForCard(termEv, stMeta);
          failureReason = tpErr.summary;
          primaryEv = termEv;
          reply = mkReply(reviewPartSummaryText(partInfos, false), tpErr.rawExtra, 'error');
        } else if (stMeta && isFailState(stMeta.status)) {
          tone = 'fail';
          badge = maxTotal > 0 ? ('分片未完成（' + distinctParts + '/' + maxTotal + '）') : statusText(stMeta.status);
          failureReason = stMeta.reason || '分片复核阶段未完成';
          reply = mkReply(reviewPartSummaryText(partInfos, false));
        } else if (activePartRun) {
          tone = 'run';
          badge = reviewPartBadge(reviewPartEvs);
          reply = mkReply(reviewPartSummaryText(partInfos, true));
        } else {
          tone = 'handoff';
          if (partInfos.length === 1 && partInfos[0].label) {
            badge = '部分回执 · 第 ' + partInfos[0].label + ' 片';
            primaryEv = partInfos[0].ev;
            var singleNote = '第 ' + partInfos[0].label + ' 片回执' +
              (partInfos[0].passed ? '为通过' : '已记录') +
              '（仅分片中间回执，非最终复核与审批回执）。';
            reply = mkReply(
              partInfos[0].reply.text ? (singleNote + '\n' + partInfos[0].reply.text) : singleNote,
              partInfos[0].reply.hasRawExtra ? partInfos[0].reply.rawExtra : ''
            );
          } else {
            badge = maxTotal > 0
              ? (distinctParts >= maxTotal
                ? ('分片已回传（' + distinctParts + '/' + maxTotal + '，待原生终判）')
                : ('分片部分回执（' + distinctParts + '/' + maxTotal + '）'))
              : ('分片部分回执（' + distinctParts + ' 片）');
            reply = mkReply(reviewPartSummaryText(partInfos, false));
          }
        }
      } else if (termEv) {
        var sameRun = !it.runId || it.runId === curRunId;
        var itemAttemptId = String(it.attemptId || '').trim();
        var isRecheckFirstDenied = !!(sameRun && designResume &&
          designResume.firstDenied && designResume.firstDenied.confirmedByRecheck &&
          itemAttemptId && itemAttemptId === designResume.firstDenied.attemptId &&
          !isDesignReadDenied(termEv.reasonCode));
        var stDesignActive = !!(stMeta && stMeta.stage === 'design' && !isDoneState(stMeta.status));
        var stDesignDenied = !!(stDesignActive && isDesignReadDenied(stMeta.reasonCode));
        var stDesignPaused = !!(stDesignActive && String(stMeta.status || '').toLowerCase() === 'paused');
        var termFail = isRecheckFirstDenied || stDesignDenied || stDesignPaused || isEventFailLike(termEv) ||
          (stMeta && (isFailState(stMeta.status) || (stMeta.exitCode !== null && stMeta.exitCode !== undefined && stMeta.exitCode !== 0)));
        if (termFail) {
          tone = 'fail';
          var fTxt = String(termEv.title || '') + ' ' + String(stMeta ? stMeta.status : '');
          if (isRecheckFirstDenied) {
            badge = '原生补核确认只读被拒';
          } else if (stDesignPaused && !isDesignReadDenied(termEv.reasonCode) && !stDesignDenied) {
            badge = (sameRun && designResume && designResume.resume && itemAttemptId === designResume.resume.attemptId)
              ? '接续已暂停' : '设计已暂停';
          } else if (isDesignReadDenied(termEv.reasonCode) || stDesignDenied) {
            if (sameRun && designResume && itemAttemptId === designResume.firstDenied.attemptId) {
              badge = '初次只读被拒（DESIGN_READ_DENIED）';
            } else if (sameRun && designResume && designResume.resume && itemAttemptId === designResume.resume.attemptId) {
              badge = '接续仍只读被拒（DESIGN_READ_DENIED）';
            } else {
              badge = '只读被拒（DESIGN_READ_DENIED）';
            }
          } else if (/中断|interrupted/i.test(fTxt)) badge = '已中断';
          else if (/超时|timeout/i.test(fTxt)) badge = '已超时';
          else if (hasNegativeSuccess(fTxt)) badge = '未成功';
          else badge = '执行失败';
          var errInfo = formatErrorForCard(termEv, stMeta);
          failureReason = errInfo.summary;
          if (errInfo.rawExtra) reply = mkReply('', errInfo.rawExtra, 'error');
          primaryEv = termEv;
        } else {
          tone = 'done';
          badge = '已完成';
          primaryEv = termEv.body ? termEv : (msgEvs.length ? msgEvs[msgEvs.length - 1] : null);
          if (primaryEv) reply = extractReadableReply(primaryEv.body, false);
        }
      } else {
        if (stMeta) {
          if (isFailState(stMeta.status)) { tone = 'fail'; badge = statusText(stMeta.status); }
          else if (isDoneState(stMeta.status)) { tone = 'done'; badge = '已完成'; }
          else if (!isRunningState(stMeta.status)) { tone = 'handoff'; badge = statusText(stMeta.status); }
        } else if (it.runId !== curRunId && runInfo[it.runId] && !isRunningState(runInfo[it.runId].state)) {
          tone = isFailState(runInfo[it.runId].state) ? 'fail' : 'done';
          badge = statusText(runInfo[it.runId].state);
        } else if (!isAttemptRunning(it, c, items, curRunId, d, runInfo, stageByAttempt, stageLatestAttempt)) {
          tone = 'handoff';
          badge = '未返回终态';
        }
        primaryEv = msgEvs.length ? msgEvs[msgEvs.length - 1] : null;
        if (primaryEv) reply = extractReadableReply(primaryEv.body, false);
        if (tone === 'fail' && !reply.text) {
          failureReason = (stMeta && stMeta.reason) || '未返回具体错误正文';
        }
      }

      var meteredEv = null;
      var partTokens = null;
      if (revEv && revEv.tokens && revEv.tokens.known) meteredEv = revEv;
      else if (termEv && termEv.tokens && termEv.tokens.known) meteredEv = termEv;
      else if (reviewPartEvs.length) partTokens = sumReviewPartTokens(reviewPartEvs);
      if (!meteredEv && !partTokens) {
        if (revEv) meteredEv = revEv;
        else if (termEv && !coveredByReview(termEv, reviews)) meteredEv = termEv;
        else if (reviewPartEvs.length) meteredEv = reviewPartEvs[0];
      }

      var metaHub = metaEv ? parseHubDispatch(metaEv.body || metaEv.title) : null;
      var role = (hInfo && hInfo.role) || (metaHub && metaHub.role) || (stage === 'review' ? '独立复核' : '');
      var agentLabel = agentName(agent) || '外部 Agent';
      var actor = role ? (role + ' · ' + agentLabel) : agentLabel;

      var invocation = (hInfo && hInfo.invocation) || (metaHub && metaHub.invocation) ||
        invocationText({ source: source, provenance: metaEv ? metaEv.provenance : '' });

      var taskLead = '';
      var taskText = '';
      var headline = '';
      if (hInfo && hInfo.task) {
        taskLead = hInfo.dispatcher + ' 安排';
        taskText = hInfo.task;
      } else if (metaHub && (metaHub.task || metaHub.reason)) {
        taskLead = '调度任务';
        taskText = [metaHub.task, metaHub.reason].filter(Boolean).join('\n');
      } else if (metaEv && metaEv.body) {
        taskLead = '任务说明';
        taskText = String(metaEv.body).trim();
      } else if (revEv && revEv.title && !isMachineStageTitle(revEv.title)) {
        headline = revEv.title;
      } else if (metaEv && metaEv.title && !isMachineStageTitle(metaEv.title)) {
        headline = metaEv.title;
      }

      var internal = [];
      for (var m = 0; m < evs.length; m += 1) {
        var ie = evs[m];
        if (ie === primaryEv && (ie.type === 'message' || ie.type === 'review' || ie.type === 'terminal')) continue;
        internal.push(ie);
      }

      var tagSameRun = !it.runId || it.runId === curRunId;
      var tagAttemptId = String(it.attemptId || '').trim();
      var extraTag = (tagSameRun && designResume && designResume.hasAutoResume &&
        designResume.resume && tagAttemptId && tagAttemptId === designResume.resume.attemptId)
        ? ('自动接续 ' + num(designResume.autoResumeCount || 1) + '/1') : '';
      var isReviewCard = !!(revEv || reviewPartEvs.length || stage === 'review');
      var cardLate = false, cardSessionId = '', sidAmbig = false, cardEids = Object.create(null);
      for (var lcIdx = 0; lcIdx < evs.length; lcIdx += 1) {
        var lcEv = evs[lcIdx];
        if (lcEv._lateArrival) cardLate = true;
        var lcEid = String(lcEv.eventId || '').trim();
        if (lcEid) cardEids[lcEid] = true;
        var lcSid = String(lcEv.sessionId || '').trim();
        if (lcSid) {
          if (!cardSessionId) cardSessionId = lcEv.sessionId;
          else if (String(cardSessionId).trim() !== lcSid) sidAmbig = true;
        }
      }
      var revEid = String((revEv && revEv.eventId) || '').trim();
      var termEid = String((termEv && termEv.eventId) || '').trim();
      if (revEid) cardEids[revEid] = true;
      if (termEid) cardEids[termEid] = true;
      var matchedReviewVer = null;
      if (tagSameRun && isReviewCard && d && Array.isArray(d.reviewVersions)) {
        var byEv = null, byAtt = null, bySid = null, sidHits = 0;
        var cardSid = sidAmbig ? '' : String(cardSessionId || '').trim();
        for (var rvIdx = 0; rvIdx < d.reviewVersions.length; rvIdx += 1) {
          var rvv = d.reviewVersions[rvIdx];
          if (!rvv) continue;
          var rEid = String(rvv.eventId || '').trim(), rAid = String(rvv.attemptId || '').trim(), rSid = String(rvv.sessionId || '').trim();
          var aidDiff = !!(tagAttemptId && rAid && rAid !== tagAttemptId);
          var eidHit = !!(rEid && cardEids[rEid]);
          if (cardSid && rSid === cardSid) {
            sidHits += 1;
            if (!aidDiff && !(rEid && (revEid || termEid) && !eidHit)) bySid = rvv;
          }
          if (!byEv && eidHit && !aidDiff) byEv = rvv;
          else if (!byAtt && tagAttemptId && rAid === tagAttemptId && !(rEid && revEid && !eidHit)) byAtt = rvv;
        }
        matchedReviewVer = byEv || byAtt || (sidHits === 1 ? bySid : null);
      }
      var cardStatusKind = tone === 'fail' ? 'fail'
        : (tone === 'quota' ? 'quota'
          : (tone === 'done' ? 'done'
            : (tone === 'run' ? 'run' : 'resume')));
      stepNo += 1;
      cards.push({
        kind: 'step',
        category: isReviewCard ? 'review' : 'reply',
        _isAttempt: true,
        attemptId: tagAttemptId,
        reviewVersion: matchedReviewVer ? matchedReviewVer.version : 0,
        reviewVersionLabel: matchedReviewVer ? matchedReviewVer.versionLabel : '',
        stepNo: stepNo,
        compact: false,
        id: it.id,
        runId: it.runId,
        runTitle: (multiRun && it.runId && it.runId !== curRunId) ? it.runTitle : '',
        tone: tone,
        statusKind: cardStatusKind,
        badge: badge,
        extraTag: extraTag,
        actor: actor,
        agentKey: agentKeyOf(agent),
        avatar: agentBadge(agent),
        stage: stage,
        model: model,
        invocation: invocation,
        headline: headline,
        taskLead: taskLead,
        task: taskText,
        reply: reply,
        failureReason: failureReason,
        receipts: extraReceipts,
        hasLateArrival: cardLate,
        tokenShort: partTokens ? tokensShort(partTokens) : (meteredEv ? tokensShort(meteredEv.tokens) : ''),
        tokenDetail: partTokens ? tokensText(partTokens, agent) : (meteredEv ? tokensText(meteredEv.tokens, meteredEv.agent) : ''),
        startTime: evs[0] ? (evs[0].time || '') : '',
        endTime: evs.length > 1 ? (evs[evs.length - 1].time || '') : '',
        internal: internal
      });
    }

    // 清晰区分同一阶段的失败/限额尝试与后续接续结论
    var lastFailByStage = Object.create(null);
    for (var fc = 0; fc < cards.length; fc += 1) {
      var cc = cards[fc];
      if (!cc || !cc._isAttempt) continue;
      var stKey = (cc.runId || curRunId) + '::' + (cc.stage || '_');
      var prevFail = lastFailByStage[stKey];
      if (prevFail) {
        cc.isContinuation = true;
        cc.continuedFromStep = prevFail.stepNo;
        cc.continuedFromBadge = prevFail.badge;
        prevFail.hasLaterAttempt = true;
      }
      if (cc.tone === 'fail' || cc.tone === 'quota') {
        cc.isFailedAttempt = true;
        lastFailByStage[stKey] = cc;
      } else if (cc.tone === 'done') {
        lastFailByStage[stKey] = null;
      }
    }

    // 补充「产物」里程碑节点（按时间插入，不重复大段卡片）
    var artList = (d && Array.isArray(d.artifacts)) ? d.artifacts : [];
    var seenArt = Object.create(null);
    var milestoneNodes = [];
    var ART_KIND_LABEL = { design: '设计产物', patch: '代码补丁', summary: '交付摘要', review: '复核正文', receipt: '复核回执' };
    for (var ai = 0; ai < artList.length; ai += 1) {
      var art = artList[ai];
      if (!art || !art.kind) continue;
      var ak = art.kind + ':' + (art.sha256 || art.file || ai);
      if (seenArt[ak]) continue;
      seenArt[ak] = true;
      var anchor = art.kind === 'patch' ? '#diff' : ((art.kind === 'review' || art.kind === 'receipt') ? '#review' : '#files');
      milestoneNodes.push({
        kind: 'artifact-node',
        category: 'artifact',
        id: 'art:' + ak,
        runId: curRunId,
        tone: 'done',
        statusKind: 'done',
        badge: ART_KIND_LABEL[art.kind] || art.kind,
        actor: '产物 · ' + (art.label || ART_KIND_LABEL[art.kind] || art.kind),
        avatar: '产',
        stage: art.stage || '',
        detail: [
          art.sha256 ? ('校验 ' + short(art.sha256)) : '',
          art.bytes ? (num(art.bytes) + ' B') : ''
        ].filter(Boolean).join(' · '),
        targetAnchor: anchor,
        startTime: art.createdAt || ''
      });
    }

    // 补充全部历史与当前「人工决定」节点
    var decList = (d && Array.isArray(d.decisions)) ? d.decisions : [];
    for (var di = 0; di < decList.length; di += 1) {
      var dec = decList[di];
      if (!dec) continue;
      var isAppr = dec.decision === 'approve';
      milestoneNodes.push({
        kind: 'approval-node',
        category: 'decision',
        id: 'decided:' + curRunId + ':' + (dec.decisionId || di),
        runId: curRunId,
        tone: isAppr ? 'done' : 'fail',
        statusKind: isAppr ? 'done' : 'fail',
        badge: decisionText(dec) + (dec.valid ? '' : '（旧版已失效）'),
        actor: '人工决定',
        avatar: '审',
        headline: '本人' + decisionText(dec) + (dec.valid ? '当前补丁' : '历史补丁版本'),
        detail: [
          dec.note ? ('审批意见：' + dec.note) : '',
          dec.patchSha256 ? ('补丁 ' + short(dec.patchSha256)) : '',
          dec.reviewSha256 ? ('复核 ' + short(dec.reviewSha256)) : ''
        ].filter(Boolean).join(' · '),
        targetUrl: '',
        startTime: dec.createdAt || '',
        time: dec.createdAt || ''
      });
    }

    // 按时间将产物与历史决定并入主干时间线
    if (milestoneNodes.length) {
      var combined = [];
      for (var ci = 0; ci < cards.length; ci += 1) combined.push({ card: cards[ci], time: String(cards[ci].startTime || '').trim(), order: ci, prio: 1 });
      for (var mi = 0; mi < milestoneNodes.length; mi += 1) combined.push({ card: milestoneNodes[mi], time: String(milestoneNodes[mi].startTime || '').trim(), order: cards.length + mi, prio: 2 });
      combined.sort(function (a, b) {
        if (a.time !== b.time) {
          if (!a.time) return 1;
          if (!b.time) return -1;
          var cmp = compareIsoTime(a.time, b.time);
          if (cmp !== 0) return cmp;
        }
        return a.prio !== b.prio ? a.prio - b.prio : a.order - b.order;
      });
      cards = combined.map(function (x) { return x.card; });
    }

    // 待本人审批状态里程碑节点（排在末尾）
    var sit = computeSituation(d, aggregate, evList);
    if (sit.gateReady) {
      cards.push({
        kind: 'approval-node',
        category: 'decision',
        id: 'gate:' + curRunId,
        tone: 'approval',
        statusKind: 'approval',
        badge: '待批',
        actor: '人工决定',
        avatar: '审',
        headline: '当前补丁与独立复核已就绪，等待本人审批',
        detail: (d.gate && d.gate.summary && !/补丁\s*无.*文件\s*0/.test(d.gate.summary))
          ? d.gate.summary : '请查看代码改动与独立复核结论后做出决定。',
        targetUrl: '',
        time: ''
      });
    } else if (sit.otherReadyRun) {
      cards.push({
        kind: 'approval-node',
        category: 'decision',
        id: 'gate-other:' + sit.otherReadyRun.run.runId,
        tone: 'approval',
        statusKind: 'approval',
        badge: '关联单待批',
        actor: '原工单审批',
        avatar: '审',
        headline: '关联工单「' + (sit.otherReadyRun.run.title || '未命名') + '」等待人工审批',
        detail: '审批需在对应原工单独立提交，不会合并补丁或权限。',
        targetUrl: (sit.otherReadyRun.url || '#') + '#approval',
        time: ''
      });
    }

    return cards;
  }

  function internalSummaryText(list) {
    var tools = 0;
    var steps = 0;
    var metas = 0;
    var others = 0;
    var failCount = 0;
    var recentCount = 0;
    var lastTool = '';
    var firstT = '';
    var lastT = '';
    for (var i = 0; i < list.length; i += 1) {
      var ev = list[i];
      var t = ev.type;
      if (t === 'tool') {
        tools += 1;
        if (ev.title) lastTool = String(ev.title).replace(/^工具\s+/, '');
      } else if (t === 'step') steps += 1;
      else if (t === 'meta') metas += 1;
      else others += 1;
      if (isEventFailLike(ev) || /error/i.test(String(ev.title || ''))) failCount += 1;
      if (ev._recentDelta) recentCount += 1;
      if (ev.time) {
        if (!firstT) firstT = ev.time;
        lastT = ev.time;
      }
    }
    var parts = [];
    if (tools) parts.push('工具 ' + num(tools) + ' 步');
    if (steps) parts.push('步骤 ' + num(steps));
    if (metas) parts.push('元信息 ' + num(metas));
    if (others) parts.push('其他 ' + num(others));
    if (failCount) parts.push('异常 ' + num(failCount));
    if (lastTool) parts.push('最后：' + lastTool.slice(0, 32));
    if (firstT && lastT && firstT !== lastT) {
      parts.push(shortTime(firstT).slice(-8) + '–' + shortTime(lastT).slice(-8));
    }
    if (recentCount > 0) parts.push('+' + num(recentCount) + ' 新');
    return '折叠的工具与内部步骤（共 ' + num(list.length) + ' 项' + (parts.length ? ' · ' + parts.join(' · ') : '') + '）';
  }

  function setSelectIfPresent(sel, val) {
    if (!sel) return 'all';
    for (var i = 0; i < sel.options.length; i += 1) {
      if (sel.options[i].value === val) {
        sel.value = val;
        return val;
      }
    }
    sel.value = 'all';
    return 'all';
  }

  function openRawEventsDrawer(opts) {
    var drawer = qs('rawEventsDrawer');
    if (!drawer) return;
    if (opts) {
      if (opts.type !== undefined) state.typeFilter = setSelectIfPresent(qs('typeFilter'), opts.type);
      if (opts.stage !== undefined) state.stageFilter = setSelectIfPresent(qs('stageFilter'), opts.stage);
      if (opts.agent !== undefined) state.agentFilter = setSelectIfPresent(qs('agentFilter'), opts.agent);
      state.rawLimit = RAW_PAGE_SIZE;
      state.rawSig = '';
    }
    drawer.open = true;
    state.expanded.__rawDrawer = true;
    paintEvents();
    requestAnimationFrame(function () {
      try {
        drawer.scrollIntoView({ behavior: 'smooth', block: 'start' });
      } catch (e) {
        drawer.scrollIntoView();
      }
    });
  }

  function renderInternalDrawer(drawerKey, list, labelText, filterHint) {
    var det = el('details', 'inner-steps');
    det.open = !!state.expanded[drawerKey];
    det.appendChild(el('summary', null, labelText || internalSummaryText(list)));
    var ul = null;
    var renderedCount = 0;

    function buildRow(ev) {
      var li = el('li', 'inner-row' + (ev.type === 'tool' ? ' is-tool' : ''));
      var head = el('div', 'inner-row-head');
      head.appendChild(el('span', chipClass(ev), TYPE_LABEL[ev.type] || ev.type));
      head.appendChild(el('span', 'inner-row-title', ev.title || '(无标题)'));
      head.appendChild(el('span', 'event-meta', shortTime(ev.time)));
      li.appendChild(head);
      if (ev.body) {
        var pv = previewOf(ev.body, 160);
        if (pv.short) {
          li.appendChild(el('div', 'inner-row-body', pv.text));
        } else {
          var ek = 'inner-ev:' + eventKey(ev);
          var isOpen = !!state.expanded[ek];
          var bodyNode = el('div', 'inner-row-body', isOpen ? ev.body : pv.text);
          var btn = el('button', 'event-toggle', isOpen ? '收起' : '展开详情');
          btn.type = 'button';
          (function (keyRef, fullText, shortText, boxRef, btnRef) {
            btnRef.addEventListener('click', function () {
              var next = !state.expanded[keyRef];
              state.expanded[keyRef] = next;
              boxRef.textContent = next ? fullText : shortText;
              btnRef.textContent = next ? '收起' : '展开详情';
            });
          })(ek, ev.body, pv.text, bodyNode, btn);
          li.appendChild(bodyNode);
          li.appendChild(btn);
        }
      }
      return li;
    }

    function paintInner() {
      if (!ul) {
        ul = el('ul', 'inner-list');
        det.appendChild(ul);
      }
      var limitKey = drawerKey + ':limit';
      var target = Math.min(list.length, state.expanded[limitKey] || INNER_PAGE_SIZE);
      clear(ul);
      var frag = document.createDocumentFragment();
      for (var i = 0; i < target; i += 1) {
        frag.appendChild(buildRow(list[i]));
      }
      renderedCount = target;
      if (renderedCount < list.length) {
        var remain = list.length - renderedCount;
        var more = el('li', 'list-more');
        more.appendChild(el('span', 'event-meta', '已显示 ' + num(renderedCount) + ' / 共 ' + num(list.length) + ' 项'));
        var step = Math.min(50, remain);
        var btnMore = el('button', 'btn-ghost', '加载更多（+' + num(step) + '）');
        btnMore.type = 'button';
        btnMore.addEventListener('click', function () {
          state.expanded[limitKey] = renderedCount + 50;
          paintInner();
        });
        more.appendChild(btnMore);
        var btnRaw = el('button', 'btn-ghost', '直达原始事件全表');
        btnRaw.type = 'button';
        btnRaw.addEventListener('click', function () {
          openRawEventsDrawer(filterHint || { type: 'all', stage: 'all', agent: 'all' });
        });
        more.appendChild(btnRaw);
        frag.appendChild(more);
      }
      ul.appendChild(frag);
    }

    if (det.open) paintInner();
    det.addEventListener('toggle', function () {
      state.expanded[drawerKey] = det.open;
      persistRunUiState();
      if (det.open) {
        paintInner();
      } else if (ul) {
        det.removeChild(ul);
        ul = null;
        renderedCount = 0;
      }
    });
    return det;
  }

  function reviewVerdictKind(verdict) {
    var v = String(verdict || '').toUpperCase();
    if (v === 'PASS') return 'done';
    if (v === 'CHANGES_REQUESTED' || v === 'QUOTA') return 'quota';
    if (v === 'FAIL' || v === 'BLOCK') return 'fail';
    return 'resume';
  }

  function jumpToReviewVersion(versionNum, openReviewPanel) {
    if (openReviewPanel) {
      state.selectedReviewVersion = versionNum;
      persistRunUiState();
      if (state.detail) renderReview(state.detail);
      revealSection('#review', true);
      return;
    }
    var list = qs('flowSteps');
    var target = list ? list.querySelector('.flow-item[data-review-version="' + String(versionNum) + '"]') : null;
    if (target) {
      try { target.scrollIntoView({ behavior: 'smooth', block: 'center' }); } catch (e) { target.scrollIntoView(); }
      target.classList.add('is-flash');
      setTimeout(function () { target.classList.remove('is-flash'); }, 1200);
      return;
    }
    state.selectedReviewVersion = versionNum;
    persistRunUiState();
    if (state.detail) renderReview(state.detail);
    revealSection('#review', true);
  }

  function renderTimelineMetaBar(d, aggregate) {
    var bar = qs('timelineMetaBar');
    if (!bar) return;
    var ew = state.eventWindow || (d && d.eventWindow) || null;
    var revVersions = (d && Array.isArray(d.reviewVersions)) ? d.reviewVersions : [];
    var loadedCount = (d && Array.isArray(d.events)) ? d.events.length : 0;
    var totalAvail = ew ? Number(ew.totalAvailable || loadedCount) : Number((d && d.eventsTotal) || loadedCount);
    var totalScanned = ew ? Number(ew.totalScanned || totalAvail) : totalAvail;
    var hasOlder = !!(state.hasOlder && state.beforeCursor);
    var truncated = !!(ew && ew.truncated);
    var gap = (ew && ew.meteringGap) || null;
    var hasGap = !!(gap && gap.hasGap);

    if (!hasOlder && !truncated && !hasGap && revVersions.length === 0 && totalAvail <= 160) {
      clear(bar);
      bar.hidden = true;
      return;
    }

    var sig = JSON.stringify([
      loadedCount, totalAvail, totalScanned, hasOlder, state.omittedBeforeCount, state.historyLoading,
      truncated, ew && ew.scanCapped, ew && ew.truncatedOmittedCount,
      ew && ew.coveredFromSeq, ew && ew.coveredToSeq, ew && ew.coveredFromTime, ew && ew.coveredToTime,
      gap, revVersions.map(function (r) { return [r.version, r.verdict, r.blocking, r.current]; }),
      state.selectedReviewVersion
    ]);
    if (state.sigs.timelineMeta === sig && !bar.hidden) return;
    state.sigs.timelineMeta = sig;

    clear(bar);
    bar.hidden = false;

    // 1. 结论优先增量读取与历史分页控制行
    var topRow = el('div', 'timeline-meta-row');
    var infoText = el('div', 'timeline-meta-text');
    var covBits = [];
    covBits.push('已加载 ' + num(loadedCount) + ' / 可用 ' + num(totalAvail) + ' 条');
    if (totalScanned > totalAvail) covBits.push('原始扫描 ' + num(totalScanned) + ' 条');
    if (hasOlder && state.omittedBeforeCount > 0) {
      covBits.push('先显示结论与最近过程，尚有 ' + num(state.omittedBeforeCount) + ' 条较早工具/步骤未展开');
    } else if (ew && ew.coveredFromTime && ew.coveredToTime) {
      covBits.push('覆盖范围：' + shortTime(ew.coveredFromTime) + ' ～ ' + shortTime(ew.coveredToTime) +
        (ew.coveredFromSeq > 0 && ew.coveredToSeq > 0 ? ('（序号 #' + num(ew.coveredFromSeq) + '–#' + num(ew.coveredToSeq) + '）') : ''));
    }
    infoText.textContent = covBits.join(' · ');
    topRow.appendChild(infoText);

    var acts = el('div', 'timeline-meta-actions');
    if (hasOlder) {
      var loadOlderBtn = el('button', 'btn-ghost',
        state.historyLoading ? '正在按游标加载更早历史…' : ('按游标加载更早历史（+250）'));
      loadOlderBtn.type = 'button';
      loadOlderBtn.disabled = !!state.historyLoading;
      loadOlderBtn.addEventListener('click', function () { loadOlderHistory(); });
      acts.appendChild(loadOlderBtn);
      var loadAllBtn = el('button', 'btn-ghost', '读取完整历史（原接口）');
      loadAllBtn.type = 'button';
      loadAllBtn.disabled = !!state.historyLoading;
      loadAllBtn.addEventListener('click', function () { loadDetail(true, { forceFullLegacy: true }); });
      acts.appendChild(loadAllBtn);
    }
    if (acts.childNodes.length) topRow.appendChild(acts);
    bar.appendChild(topRow);

    // 2. 截断覆盖范围与计量缺口显式说明行
    if (truncated || hasGap) {
      var gapRow = el('div', 'timeline-gap-row');
      var parts = [];
      if (truncated) {
        parts.push('已触发截断上限（覆盖序号 #' + num(ew.coveredFromSeq || 0) + '–#' + num(ew.coveredToSeq || 0) +
          (ew.coveredFromTime ? (' · ' + shortTime(ew.coveredFromTime) + ' ～ ' + shortTime(ew.coveredToTime)) : '') +
          '，省略 ' + num(ew.truncatedOmittedCount || 0) + ' 条）');
      }
      if (gap) {
        if (gap.uncoveredRange) parts.push('未覆盖范围：' + gap.uncoveredRange);
        parts.push('计量缺口：' + (gap.reason || '存在未确认回执'));
        if (gap.usageSource) parts.push('用量来源：' + gap.usageSource);
      }
      gapRow.textContent = parts.join(' · ');
      bar.appendChild(gapRow);
    }

    // 3. 多轮复核按版本快切条（如 0e79ff87 的四次复核 v1/v2/v3/v4）
    if (revVersions.length > 0) {
      var rvBar = el('div', 'review-ver-bar');
      rvBar.appendChild(el('span', 'review-ver-label', '复核版本（共 ' + num(revVersions.length) + ' 版）：'));
      for (var i = 0; i < revVersions.length; i += 1) {
        var rv = revVersions[i];
        var vBtn = el('button', 'review-ver-btn' + (rv.current ? ' is-active' : ''));
        vBtn.type = 'button';
        vBtn.title = rv.versionLabel + ' · ' + (rv.time ? timeOf(rv.time) : '') +
          (rv.model ? (' · ' + rv.model) : '') + '（点击在时间线定位）';
        vBtn.appendChild(el('span', null, rv.versionLabel));
        var vLabel = rv.verdict ? (VERDICT_LABEL[rv.verdict] || (rv.verdict === 'QUOTA' ? '限额' : rv.verdict)) : '已记录';
        vBtn.appendChild(statusTagNode(reviewVerdictKind(rv.verdict), vLabel));
        (function (verNo) {
          vBtn.addEventListener('click', function () {
            jumpToReviewVersion(verNo, false);
          });
        })(rv.version);
        rvBar.appendChild(vBtn);
      }
      var openPanelBtn = el('button', 'btn-ghost', '按版本对比全部复核 ↓');
      openPanelBtn.type = 'button';
      openPanelBtn.addEventListener('click', function () {
        jumpToReviewVersion('all', true);
      });
      rvBar.appendChild(openPanelBtn);
      bar.appendChild(rvBar);
    }
  }

  function renderTimelineFilterBar(cards) {
    var bar = qs('timelineFilterBar');
    if (!bar) return;
    var counts = { all: 0, dispatch: 0, reply: 0, artifact: 0, review: 0, decision: 0 };
    for (var i = 0; i < cards.length; i += 1) {
      var c = cards[i];
      if (!c) continue;
      counts.all += 1;
      if (c.category && counts[c.category] !== undefined) counts[c.category] += 1;
    }
    if (counts.all === 0) {
      clear(bar);
      bar.hidden = true;
      return;
    }
    var sig = JSON.stringify([state.timelineCategory, counts]);
    if (state.sigs.timelineFilter === sig && !bar.hidden) return;
    state.sigs.timelineFilter = sig;
    clear(bar);
    bar.hidden = false;
    var defs = [
      { key: 'all', label: '全部主干' },
      { key: 'dispatch', label: '派发' },
      { key: 'reply', label: '代理公开答复' },
      { key: 'artifact', label: '产物' },
      { key: 'review', label: '复核' },
      { key: 'decision', label: '人工决定' }
    ];
    for (var j = 0; j < defs.length; j += 1) {
      var def = defs[j];
      var cnt = counts[def.key] || 0;
      if (def.key !== 'all' && cnt === 0) continue;
      var btn = el('button', 'tl-filter-btn' + (state.timelineCategory === def.key ? ' is-active' : ''),
        def.label + ' (' + num(cnt) + ')');
      btn.type = 'button';
      btn.setAttribute('aria-pressed', state.timelineCategory === def.key ? 'true' : 'false');
      (function (k) {
        btn.addEventListener('click', function () {
          if (state.timelineCategory === k) return;
          state.timelineCategory = k;
          persistRunUiState();
          if (state.detail) {
            renderFlow(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
          }
        });
      })(def.key);
      bar.appendChild(btn);
    }
  }

  function flowCardNode(card) {
    if (card.kind === 'internal-group') {
      var gli = el('li', 'flow-item is-internal-group');
      gli.setAttribute('data-card-id', card.id);
      var grail = el('div', 'flow-rail');
      grail.appendChild(el('span', 'avatar is-small'));
      gli.appendChild(grail);
      var gbox = el('div', 'flow-box');
      var prefix = card.agent ? agentName(card.agent) + ' · ' : '';
      gbox.appendChild(renderInternalDrawer(
        'inner:' + card.id,
        card.events,
        prefix + internalSummaryText(card.events),
        { type: 'tool', stage: 'all', agent: agentKeyOf(card.agent) || 'all' }
      ));
      gli.appendChild(gbox);
      return gli;
    }

    if (card.kind === 'artifact-node') {
      var mli = el('li', 'flow-item is-artifact-node');
      mli.setAttribute('data-card-id', card.id);
      var mrail = el('div', 'flow-rail');
      mrail.appendChild(el('span', 'avatar tone-done', card.avatar || '产'));
      mli.appendChild(mrail);
      var mbox = el('div', 'flow-box tone-done');
      var mhead = el('div', 'flow-head');
      var mcat = categoryTagNode('artifact');
      if (mcat) mhead.appendChild(mcat);
      mhead.appendChild(el('span', 'flow-actor', card.actor));
      mhead.appendChild(statusTagNode('done', card.badge));
      if (card.stage) mhead.appendChild(el('span', 'pill', label(STAGE_LABEL, card.stage)));
      if (card.startTime) mhead.appendChild(el('span', 'flow-time', shortTime(card.startTime)));
      mbox.appendChild(mhead);
      var mmeta = el('div', 'flow-meta-row');
      if (card.detail) mmeta.appendChild(el('span', null, card.detail));
      if (card.targetAnchor) {
        var mlink = el('a', 'jump',
          card.targetAnchor === '#diff' ? '查看代码改动 →' : (card.targetAnchor === '#review' ? '查看独立复核 →' : '查看交付文件 →'));
        mlink.href = card.targetAnchor;
        mmeta.appendChild(mlink);
      }
      if (mmeta.childNodes.length) mbox.appendChild(mmeta);
      mli.appendChild(mbox);
      return mli;
    }

    if (card.kind === 'approval-node') {
      var ali = el('li', 'flow-item');
      ali.setAttribute('data-card-id', card.id);
      var arail = el('div', 'flow-rail');
      arail.appendChild(el('span', 'avatar tone-' + card.tone, card.avatar));
      ali.appendChild(arail);
      var abox = el('div', 'flow-box tone-' + card.tone);
      var ahead = el('div', 'flow-head');
      var acat = categoryTagNode('decision');
      if (acat) ahead.appendChild(acat);
      ahead.appendChild(el('span', 'flow-actor', card.actor));
      ahead.appendChild(statusTagNode(card.statusKind || (card.tone === 'approval' ? 'approval' : (card.tone === 'done' ? 'done' : 'fail')), card.badge));
      if (card.time) ahead.appendChild(el('span', 'flow-time', shortTime(card.time)));
      abox.appendChild(ahead);
      abox.appendChild(el('div', 'flow-reply', card.headline + (card.detail ? '\n' + card.detail : '')));
      var aact = el('div', 'flow-actions');
      if (card.targetUrl) {
        var olink = el('a', 'btn-approval', '打开原工单审批');
        olink.href = card.targetUrl;
        olink.style.textDecoration = 'none';
        aact.appendChild(olink);
      } else {
        var abtn = el('button', card.tone === 'approval' ? 'btn-approval' : 'btn-ghost', card.tone === 'approval' ? '展开审批并确认' : '查看审批记录');
        abtn.type = 'button';
        abtn.addEventListener('click', function () {
          if (card.tone === 'approval') focusApprovalSection(true);
          else revealSection('#approval', true);
        });
        aact.appendChild(abtn);
      }
      abox.appendChild(aact);
      ali.appendChild(abox);
      return ali;
    }

    var liCls = 'flow-item' +
      (card.compact ? ' is-note' : '') +
      (card.isFailedAttempt ? ' is-failed-attempt' : '') +
      (card.isContinuation ? ' is-continuation-attempt' : '');
    var li = el('li', liCls);
    li.setAttribute('data-card-id', card.id);
    if (card.reviewVersion > 0) li.setAttribute('data-review-version', String(card.reviewVersion));
    var rail = el('div', 'flow-rail');
    rail.appendChild(el('span', 'avatar tone-' + card.tone, card.avatar));
    li.appendChild(rail);

    var box = el('div', 'flow-box tone-' + card.tone);
    if (card.isContinuation) {
      var cBan = el('div', 'flow-continuation-banner');
      cBan.appendChild(statusTagNode('resume', '接续'));
      cBan.appendChild(el('span', null,
        '独立新尝试（承接自 #' + num(card.continuedFromStep || 0) + ' ' + (card.continuedFromBadge || '失败尝试') + '，结论与旧失败尝试分开展示）'));
      box.appendChild(cBan);
    }

    var head = el('div', 'flow-head');
    if (card.stepNo > 0) head.appendChild(el('span', 'step-no', '#' + card.stepNo));
    var catNode = categoryTagNode(card.category);
    if (catNode) head.appendChild(catNode);
    head.appendChild(el('span', 'flow-actor', card.actor));
    head.appendChild(statusTagNode(card.statusKind || (card.tone === 'fail' ? 'fail' : (card.tone === 'quota' ? 'quota' : (card.tone === 'done' ? 'done' : (card.tone === 'run' ? 'run' : 'resume')))), card.badge));
    if (card.reviewVersionLabel) {
      var rvBadge = el('button', 'review-ver-btn', card.reviewVersionLabel);
      rvBadge.type = 'button';
      rvBadge.title = '在独立复核区按版本查看 ' + card.reviewVersionLabel;
      (function (verNo) {
        rvBadge.addEventListener('click', function () { jumpToReviewVersion(verNo, true); });
      })(card.reviewVersion);
      head.appendChild(rvBadge);
    }
    if (card.hasLaterAttempt) head.appendChild(el('span', 'pill tone-archived', '历史失败尝试'));
    if (card.extraTag) head.appendChild(statusTagNode('resume', card.extraTag));
    if (card.hasLateArrival) head.appendChild(el('span', 'flow-late-tag', '补录回执'));
    if (card.stage) head.appendChild(el('span', 'pill', label(STAGE_LABEL, card.stage)));
    if (card.startTime) head.appendChild(el('span', 'flow-time', shortTime(card.startTime)));
    box.appendChild(head);

    var metaRow = el('div', 'flow-meta-row');
    if (card.invocation) metaRow.appendChild(el('span', null, card.invocation));
    if (card.model) metaRow.appendChild(el('span', null, '模型 ' + card.model));
    if (card.tokenShort) {
      var tk = el('span', null, card.tokenShort);
      if (card.tokenDetail) tk.title = card.tokenDetail;
      metaRow.appendChild(tk);
    }
    if (card.runTitle && card.runId) {
      var rlink = el('a', 'jump', '子任务 · ' + card.runTitle);
      rlink.href = '/external.html?project=' + encodeURIComponent(state.projectId) +
        '&run=' + encodeURIComponent(card.runId) + '#timeline';
      rlink.title = card.runTitle + ' · ' + card.runId;
      metaRow.appendChild(rlink);
    }
    if (card.reply && card.reply.hashes && card.reply.hashes.length) {
      metaRow.appendChild(el('span', null, '校验 ' + short(card.reply.hashes[0]) + '…'));
    }
    if (metaRow.childNodes.length) box.appendChild(metaRow);

    if (card.headline || card.task) {
      var tbox = el('div', 'flow-task');
      if (card.headline) tbox.appendChild(el('strong', null, card.headline));
      if (card.task) {
        if (card.headline) tbox.appendChild(el('span', null, ' · '));
        if (card.taskLead) tbox.appendChild(el('strong', null, card.taskLead + '：'));
        var tpv = previewOf(card.task, 160);
        if (tpv.short) {
          tbox.appendChild(el('span', null, tpv.text));
        } else {
          var tkey = 'task:' + card.id;
          var topen = !!state.expanded[tkey];
          var tspan = el('span', null, topen ? card.task : tpv.text);
          var tbtn = el('button', 'event-toggle', topen ? '收起任务' : '展开任务');
          tbtn.type = 'button';
          tbtn.style.marginLeft = '6px';
          (function (keyRef, fullText, shortText, spanRef, btnRef) {
            btnRef.addEventListener('click', function () {
              var next = !state.expanded[keyRef];
              state.expanded[keyRef] = next;
              persistRunUiState();
              spanRef.textContent = next ? fullText : shortText;
              btnRef.textContent = next ? '收起任务' : '展开任务';
            });
          })(tkey, card.task, tpv.text, tspan, tbtn);
          tbox.appendChild(tspan);
          tbox.appendChild(tbtn);
        }
      }
      box.appendChild(tbox);
    }

    if (card.failureReason) {
      box.appendChild(el('div', 'flow-alert' + (card.tone === 'quota' ? ' is-quota' : ''), card.failureReason));
    }

    if (card.reply && card.reply.text) {
      var rpv = previewOf(card.reply.text, card.compact ? 180 : 280);
      if (rpv.short) {
        box.appendChild(el('div', 'flow-reply-box', rpv.text));
      } else {
        var rkey = 'reply:' + card.id;
        var ropen = !!state.expanded[rkey];
        var rdiv = el('div', 'flow-reply-box', ropen ? card.reply.text : rpv.text);
        var rbtn = el('button', 'event-toggle', ropen ? '收起全文' : '展开全文');
        rbtn.type = 'button';
        rbtn.setAttribute('aria-expanded', ropen ? 'true' : 'false');
        (function (keyRef, fullText, shortText, divRef, btnRef) {
          btnRef.addEventListener('click', function () {
            var next = !state.expanded[keyRef];
            state.expanded[keyRef] = next;
            persistRunUiState();
            divRef.textContent = next ? fullText : shortText;
            btnRef.textContent = next ? '收起全文' : '展开全文';
            btnRef.setAttribute('aria-expanded', next ? 'true' : 'false');
          });
        })(rkey, card.reply.text, rpv.text, rdiv, rbtn);
        box.appendChild(rdiv);
        box.appendChild(rbtn);
      }
    }

    if (card.receipts && card.receipts.length) {
      box.appendChild(el('div', 'flow-receipt', card.receipts.join(' · ')));
    }

    if (card.reply && card.reply.hasRawExtra) {
      var rawKey = 'raw:' + card.id;
      var rawDet = el('details', 'inner-steps');
      rawDet.open = !!state.expanded[rawKey];
      var rawLabel = card.reply.rawKind === 'error'
        ? '查看原始报错与请求 ID'
        : (card.reply.editCount > 0
          ? '查看原始交付文稿（含 ' + num(card.reply.editCount) + ' 处代码变更块' +
            (card.reply.editFiles.length ? '：' + card.reply.editFiles.join('、') : '') + '）'
          : '查看完整原始回复（含校验哈希）');
      rawDet.appendChild(el('summary', null, rawLabel));
      var rawPre = null;
      function fillRaw() {
        if (rawPre) return;
        rawPre = el('pre', 'text', sanitizePublicText(card.reply.rawExtra));
        rawDet.appendChild(rawPre);
      }
      if (rawDet.open) fillRaw();
      rawDet.addEventListener('toggle', function () {
        state.expanded[rawKey] = rawDet.open;
        persistRunUiState();
        if (rawDet.open) {
          fillRaw();
        } else if (rawPre) {
          rawDet.removeChild(rawPre);
          rawPre = null;
        }
      });
      box.appendChild(rawDet);
    }

    if (card.internal && card.internal.length) {
      box.appendChild(renderInternalDrawer(
        'inner:' + card.id,
        card.internal,
        '',
        { type: 'tool', stage: card.stage || 'all', agent: card.agentKey || 'all' }
      ));
    }

    li.appendChild(box);
    return li;
  }

  function cardSig(c) {
    return JSON.stringify([
      c.id, c.category || '', c.stepNo || 0, c.actor || '', c.tone, c.statusKind || '', c.badge,
      c.extraTag || '', c.reviewVersion || 0, c.hasLaterAttempt ? 1 : 0, c.isContinuation ? 1 : 0,
      c.continuedFromStep || 0, c.hasLateArrival ? 1 : 0,
      c.model || '', c.tokenShort || '', c.failureReason || '',
      c.task ? c.task.length : 0,
      c.receipts ? c.receipts.length : 0,
      c.reply ? (c.reply.text.length + ':' + (c.reply.hasRawExtra ? c.reply.rawExtra.length : 0)) : 0,
      c.internal ? c.internal.length : (c.events ? c.events.length : 0)
    ]);
  }

  function renderFlow(d, aggregate, evList) {
    var listNode = qs('flowSteps');
    var allCards = buildFlowItems(evList, d, aggregate);
    renderTimelineFilterBar(allCards);
    var filtered = state.timelineCategory === 'all'
      ? allCards
      : allCards.filter(function (c) { return c && c.category === state.timelineCategory; });
    var ordered = state.sortOrder === 'desc' ? filtered.slice().reverse() : filtered;

    var sigParts = [state.sortOrder, state.timelineCategory, ordered.length];
    var cardSigs = new Array(ordered.length);
    for (var i = 0; i < ordered.length; i += 1) {
      var cs = cardSig(ordered[i]);
      cardSigs[i] = cs;
      sigParts.push(cs);
    }
    var sig = JSON.stringify(sigParts);
    if (state.sigs.flow === sig) return;
    state.sigs.flow = sig;

    // 滚动回看锚点保护：记录视口内首个可见卡片及偏移，更新后补偿滚动位置，不抢焦点
    var readingHistory = isUserReadingHistory();
    var anchorId = '';
    var anchorTop = 0;
    if (readingHistory && listNode) {
      var existingItems = listNode.children;
      for (var a = 0; a < existingItems.length; a += 1) {
        var child = existingItems[a];
        var cid = child && child.getAttribute ? child.getAttribute('data-card-id') : '';
        if (!cid) continue;
        var rect = child.getBoundingClientRect();
        if (rect.bottom > 70) {
          anchorId = cid;
          anchorTop = rect.top;
          break;
        }
      }
    }

    if (!ordered.length) {
      clear(listNode);
      listNode.appendChild(el('li', 'empty', state.timelineCategory === 'all' ? '暂无执行记录' : '当前类别下暂无执行记录'));
      return;
    }

    // 按 data-card-id 复用未变化节点，避免整块重绘导致展开态与焦点丢失
    var existingById = Object.create(null);
    var childrenNow = listNode.children;
    for (var ex = 0; ex < childrenNow.length; ex += 1) {
      var nodeEl = childrenNow[ex];
      var nodeId = nodeEl && nodeEl.getAttribute ? nodeEl.getAttribute('data-card-id') : '';
      if (nodeId && !existingById[nodeId]) existingById[nodeId] = nodeEl;
    }

    var desiredNodes = new Array(ordered.length);
    var desiredNodeById = Object.create(null);
    for (var j = 0; j < ordered.length; j += 1) {
      var card = ordered[j];
      var prevNode = existingById[card.id];
      if (prevNode && prevNode._cardSig === cardSigs[j]) {
        desiredNodes[j] = prevNode;
      } else {
        var fresh = flowCardNode(card);
        fresh._cardSig = cardSigs[j];
        desiredNodes[j] = fresh;
      }
      desiredNodeById[card.id] = desiredNodes[j];
    }

    // 移除已不在列表中的旧节点（如空提示或筛选移除项）
    for (var rm = listNode.children.length - 1; rm >= 0; rm -= 1) {
      var curChild = listNode.children[rm];
      var curId = curChild && curChild.getAttribute ? curChild.getAttribute('data-card-id') : '';
      if (!curId || desiredNodeById[curId] !== curChild) {
        listNode.removeChild(curChild);
      }
    }

    // 顺序对齐（仅移动或插入变更节点，不动未变节点）
    for (var pos = 0; pos < desiredNodes.length; pos += 1) {
      var want = desiredNodes[pos];
      var atPos = listNode.children[pos] || null;
      if (atPos !== want) {
        listNode.insertBefore(want, atPos);
      }
    }
    while (listNode.children.length > desiredNodes.length) {
      listNode.removeChild(listNode.lastElementChild);
    }

    if (readingHistory && anchorId) {
      var anchored = null;
      for (var ac = 0; ac < listNode.children.length; ac += 1) {
        if (listNode.children[ac].getAttribute('data-card-id') === anchorId) {
          anchored = listNode.children[ac];
          break;
        }
      }
      if (anchored) {
        var newTop = anchored.getBoundingClientRect().top;
        var deltaY = newTop - anchorTop;
        if (Math.abs(deltaY) >= 1) {
          window.scrollBy(0, deltaY);
        }
      }
    }
  }

  // ---------- 关联工单汇总 ----------

  function aggregateRunLink(item, hash, text) {
    var link = el('a', 'jump', text);
    link.href = (item.url || '#') + hash;
    return link;
  }

  function appendAggregateTokenGroup(node, title, buckets, missing) {
    node.appendChild(el('h3', null, title));
    var rows = [];
    var total = 0;
    var knownRows = 0;
    for (var i = 0; i < (buckets || []).length; i += 1) {
      var bucket = buckets[i];
      var t = bucket.tokens;
      if (!t || t.known !== true || !(bucket.rows > 0)) continue;
      total += Number(t.total || 0);
      knownRows += Number(bucket.rows || 0);
      rows.push([
        bucket.cacheIncluded ? '输入含缓存' : '输入不含缓存',
        num(t.total), num(t.input), num(t.cacheRead), num(bucket.inputWithoutCacheRead),
        num(t.output), num(t.cacheCreation), num(bucket.rows)
      ]);
    }
    if (rows.length) {
      node.appendChild(el('p', 'total', title + '总量：' + num(total) + ' Token（去重后 ' + num(knownRows) + ' 条已知记录）'));
      node.appendChild(table([
        '输入口径', '总 Token', '输入', '缓存读', '输入去除缓存读', '输出', '缓存写', '条数'
      ], rows));
    } else {
      node.appendChild(el('p', 'empty', title + '：未上报或暂无已知用量（非 0）'));
    }
    if (missing > 0) {
      node.appendChild(el('p', 'warn', title + '另有 ' + num(missing) + ' 条去重后用量未知，未计入合计，不能理解为实际消耗或计费为 0。'));
    }
  }

  function renderAggregate(a) {
    var visible = hasAggregate(a);
    qs('aggregate').hidden = !visible;
    qs('aggregateJump').hidden = !visible;
    if (!visible) return;
    var meta = qs('aggregateMeta');
    if (meta) meta.textContent = '共 ' + num((a.runs || []).length) + ' 个工单 · 只读 · 审批在原工单提交';
    var body = qs('aggregate').querySelector('.body');
    var sig = JSON.stringify([a.runs, a.usage && a.usage.execution, a.usage && a.usage.scheduling, ledgerSig(a.usage && a.usage.ledger), a.warnings]);
    renderIfChanged('aggregate', sig, body, function (node) {
      node.appendChild(el('p', 'summary', '共 ' + num(a.runs.length) + ' 个关联工单。点击入口会打开对应原工单；不会合并补丁、决定、回执或权限。'));
      var grid = el('div', 'usage-grid aggregate-runs');
      for (var i = 0; i < a.runs.length; i += 1) {
        var item = a.runs[i];
        var run = item.run || {};
        var box = el('div', 'usage-cell aggregate-run');
        box.appendChild(el('div', 'who', (run.title || '未命名任务') + (run.runId === a.run.runId ? ' · 主工单' : ' · 子工单')));
        box.appendChild(el('div', 'summary', statusText(run.state) + ' · 阶段 ' + label(STAGE_LABEL, run.currentStage)));
        box.appendChild(el('div', 'note', 'ID ' + short(run.runId) + ' · 事件 ' + num(item.eventsTotal || 0) + ' 条'));
        var decided = run.state === 'approved' || run.state === 'rejected';
        box.appendChild(el('div', 'note', decided ? '已记录该原工单的独立决定' :
          (item.gate && item.gate.ready ? '当前补丁可去原工单审批' : '审批与补丁状态以原工单为准')));
        var actions = el('div', 'inline-actions');
        actions.appendChild(aggregateRunLink(item, '#timeline', '执行经过'));
        actions.appendChild(aggregateRunLink(item, '#diff', '代码改动'));
        actions.appendChild(aggregateRunLink(item, '#review', '独立复核'));
        actions.appendChild(aggregateRunLink(item, '#approval', '原工单审批'));
        actions.appendChild(aggregateRunLink(item, '#stages', '会话用量'));
        box.appendChild(actions);
        grid.appendChild(box);
      }
      node.appendChild(grid);

      var usage = a.usage || {};
      var groupLedger = usage.ledger || null;
      var groupUsageBar = el('div', 'token-compact-bar');
      if (groupLedger) {
        var gExec = usageMetricView(groupLedger.execution);
        var gSched = usageMetricView(groupLedger.scheduling);
        var gTot = usageMetricView(groupLedger.total);
        groupUsageBar.appendChild(el('span', 'token-compact-text',
          '整组去重汇总：执行 ' + gExec.value + ' · 调度 ' + gSched.value + ' · 合计 ' + gTot.value +
          (groupLedger.unknownCount > 0 ? (' · 未知 ' + num(groupLedger.unknownCount) + ' 项') : '') +
          (groupLedger.dedupedCount > 0 ? (' · 去重省略 ' + num(groupLedger.dedupedCount) + ' 条') : '')));
        var jumpGroupBtn = el('button', 'btn-ghost', '在上方查看整组缓存与逐条追溯 ↑');
        jumpGroupBtn.type = 'button';
        jumpGroupBtn.addEventListener('click', function () {
          openUsageTraceWithFilter('group', 'all');
        });
        groupUsageBar.appendChild(jumpGroupBtn);
      } else {
        groupUsageBar.appendChild(el('span', 'token-compact-text',
          '整组执行：' + bucketTotalText(usage.execution, usage.executionMissing || 0) +
          ' · Codex 调度：' + bucketTotalText(usage.scheduling, usage.schedulingMissing || 0)));
      }
      node.appendChild(groupUsageBar);
      for (var w = 0; w < (a.warnings || []).length; w += 1) {
        node.appendChild(el('p', 'warn', '关联告警：' + a.warnings[w]));
      }
    });
  }

  function table(headers, rows) {
    var wrap = el('div', 'table-wrap');
    var t = el('table');
    var thead = el('thead');
    var hr = el('tr');
    for (var i = 0; i < headers.length; i += 1) {
      var th = el('th', null, headers[i]);
      th.scope = 'col';
      hr.appendChild(th);
    }
    thead.appendChild(hr);
    t.appendChild(thead);
    var tbody = el('tbody');
    for (var r = 0; r < rows.length; r += 1) {
      var tr = el('tr');
      for (var c = 0; c < rows[r].length; c += 1) {
        var td = el('td', null, rows[r][c]);
        td.setAttribute('data-label', headers[c] || '');
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
    t.appendChild(tbody);
    wrap.appendChild(t);
    return wrap;
  }

  function hasCodexImport(d) {
    var evs = d.events || [];
    for (var i = 0; i < evs.length; i += 1) {
      var ev = evs[i];
      if (ev.type === 'usage' && isCodex(ev.agent) && ev.provenance === 'import' && ev.source === 'codex-meter') {
        return true;
      }
    }
    return false;
  }

  function hasCodexHook(d) {
    var evs = d.events || [];
    for (var i = 0; i < evs.length; i += 1) {
      var ev = evs[i];
      if (ev.type === 'usage' && isCodex(ev.agent) && ev.provenance === 'hook' && ev.source === 'codex-hook:PostModelRequest') {
        return true;
      }
    }
    return false;
  }

  function codexSourceText(d) {
    var imported = hasCodexImport(d);
    var hooked = hasCodexHook(d);
    if (hooked && imported) {
      return 'Codex：有 Hook 实时记录（codex-hook:PostModelRequest）；另有本机 codex-meter 计量区间导入，去重后计入。';
    }
    if (hooked) {
      return 'Codex：有 Hook 实时记录（type=usage · codex-hook:PostModelRequest）。';
    }
    if (imported) {
      return 'Codex：仅有本机 codex-meter 计量区间导入，尚无实时 Hook 记录。';
    }
    return 'Codex：无实时 Hook 或本机计量区间导入凭据，采集状态未知。';
  }

  function reviewUsageKey(ev) {
    if (ev.stage !== 'review' || ev.sessionId === null || ev.sessionId === undefined) return '';
    var sessionId = String(ev.sessionId);
    var agent = agentKeyOf(ev.agent);
    if (!sessionId.trim() || !agent) return '';
    return JSON.stringify([ev._runId || '', agent, sessionId]);
  }

  function reviewUsageIndex(list) {
    var index = Object.create(null);
    for (var i = 0; i < list.length; i += 1) {
      var ev = list[i];
      if (ev.type !== 'review') continue;
      var key = reviewUsageKey(ev);
      if (key) index[key] = true;
    }
    return index;
  }

  function coveredByReview(ev, reviews) {
    if (ev.type !== 'terminal' || (ev.tokens && ev.tokens.known === true)) return false;
    var key = reviewUsageKey(ev);
    return !!key && reviews[key] === true;
  }

  function unknownUsageNote(d) {
    var evs = d.events || [];
    var reviews = reviewUsageIndex(evs);
    var count = 0;
    for (var i = 0; i < evs.length; i += 1) {
      var ev = evs[i];
      var relevant = ev.type === 'terminal' || ev.type === 'review' ||
        (ev.type === 'usage' && isCodex(ev.agent));
      if (relevant && (!ev.tokens || ev.tokens.known !== true) && !coveredByReview(ev, reviews)) count += 1;
    }
    return count ? '另有 ' + num(count) + ' 条未上报用量，未计入合计。' : '';
  }

  // 只在展开时请求当前工单的历史配置。不会从今天的调度路由反推历史。
  function attemptConfigPanel(run) {
    var panel = el('details');
    panel.appendChild(el('summary', 'drawer-title', '每次派发的配置与实际模型'));
    var body = panel.appendChild(el('div', 'attempt-config-body'));
    var roles = { design: '设计', develop: '开发', revision: '修订', review: '独立复核' };
    var triggers = { initial: '首次', quota: '限额接续', retry: '重试', revision: '退回修订', 'read-denied': '拒权接续' };
    var modes = { 'no-tools': '禁用工具', lightweight: '轻量单步设计',
      'plain-text': '纯文本禁工具', 'client-default': '客户端默认', smart: '智能权限', 'workspace-edit': '隔离编辑' };
    var labels = { role: '角色', client: '客户端', model: '请求模型', permissions: '工具权限',
      quotaPolicy: '限额策略', split: '分片方式', baseline: 'Git 基线' };
    var request = 0;
    async function refreshConfigs() {
      if (!panel.open) return;
      var current = ++request;
      if (!body.hasChildNodes()) body.textContent = '正在读取本工单配置…';
      try {
        var path = '/api/external/projects/' + encodeURIComponent(run.projectId) +
          '/runs/' + encodeURIComponent(run.runId) + '/attempt-configs';
        var rows = await api(path, { cache: 'no-store' });
        if (!panel.isConnected || current !== request) return;
        if (!rows.length) {
          body.textContent = '本工单尚无派发快照。旧记录不按当前配置补填。';
          return;
        }
        var seen = new Map();
        var values = rows.map(function (row, i) {
          var prev = row.previousAttemptId ? seen.get(row.previousAttemptId) : rows[i - 1];
          var changed = prev && Object.keys(labels).filter(function (k) { return row[k] !== prev[k]; });
          var diff = prev ? '对比第 ' + prev.ordinal + ' 次 · ' +
            (changed.length ? changed.map(function (k) { return labels[k]; }).join('、') + '变化' :
              row.configVersion === prev.configVersion ? '配置相同' : '配置摘要变化') :
            row.previousAttemptId ? '前驱无快照' : '首份快照';
          seen.set(row.attemptId, row);
          return [
            '第 ' + row.ordinal + ' 次 · ' + (roles[row.role] || '未知') + ' · ' + shortTime(row.startedAt),
            (triggers[row.trigger] || '未知') + ' · ' + short(row.attemptId),
            agentName(row.client) + ' · ' + (row.model || '未知'),
            row.reportedModel || '未知',
            (modes[row.permissions] || '未知') + (row.quotaPolicy ? ' · 可切换' : '') + (row.split ? ' · 分片' : ''),
            short(row.configVersion) + ' · ' + (short(row.baseline) || '基线未知'), diff
          ];
        });
        body.replaceChildren(table(['尝试', '发起原因', '请求', '终态报告', '策略', '配置版本 · Git', '变化'], values.reverse()));
      } catch (_) {
        if (current === request) body.textContent = '无法读取快照，收起后可重新打开。';
      }
    }
    panel.addEventListener('toggle', refreshConfigs);
    return { panel: panel, refresh: refreshConfigs };
  }

  var configPanel = null;
  function renderStages(d) {
    var meta = qs('stagesMeta');
    var ledger = d && d.usage && d.usage.ledger;
    if (meta) {
      if (ledger) {
        var exV = usageMetricView(ledger.execution);
        var scV = usageMetricView(ledger.scheduling);
        var unkSuffix = ledger.unknownCount > 0 ? (' · 未知 ' + num(ledger.unknownCount) + ' 项') : '';
        meta.textContent = '执行 ' + exV.value + ' · 调度 ' + scV.value + unkSuffix + ' · ' + num((d.stages || []).length) + ' 阶段';
      } else {
        var usage = d.usage;
        var mText = usage && usage.total && usage.total.known === true
          ? '已统计 ' + num(usage.total.total) + ' Token · ' + num((d.stages || []).length) + ' 个阶段'
          : num((d.stages || []).length) + ' 个阶段 · 暂无已知总用量';
        meta.textContent = mText;
      }
    }
    var body = qs('stages').querySelector('.body');
    if (!body) return;
    if (d.run && d.run.projectId && d.run.runId) {
      var key = d.run.projectId + '/' + d.run.runId;
      var version = JSON.stringify([d.run.updatedAt, d.stages]);
      if (!configPanel || configPanel.key !== key || !configPanel.panel.isConnected) {
        if (configPanel) configPanel.panel.remove();
        configPanel = attemptConfigPanel(d.run);
        configPanel.key = key;
        body.before(configPanel.panel);
      } else if (configPanel.version !== version) {
        configPanel.refresh();
      }
      configPanel.version = version;
    }
    var designResume = deriveDesignReadDeniedSummary(d, null);
    var sig = JSON.stringify([d.stages, ledgerSig(d.usage && d.usage.ledger), d.eventsTotal, codexSourceText(d), designResume]);
    renderIfChanged('stages', sig, body, function (node) {
      if (ledger) {
        var compactBar = el('div', 'token-compact-bar');
        var exM = usageMetricView(ledger.execution);
        var scM = usageMetricView(ledger.scheduling);
        var totM = usageMetricView(ledger.total);
        compactBar.appendChild(el('span', 'token-compact-text',
          '本单实绩：执行 ' + exM.value + ' · 调度 ' + scM.value + ' · 合计 ' + totM.value +
          (ledger.unknownCount > 0 ? (' · 未知 ' + num(ledger.unknownCount) + ' 项') : '')));
        var jumpTopBtn = el('button', 'btn-ghost', '展开上方 Token 详细来源 ↑');
        jumpTopBtn.type = 'button';
        jumpTopBtn.addEventListener('click', function () {
          openUsageTraceWithFilter('task', 'all');
        });
        compactBar.appendChild(jumpTopBtn);
        node.appendChild(compactBar);
        var codexNote = codexSourceText(d);
        if (codexNote) node.appendChild(el('p', 'warn', codexNote));
      }
      if (!d.stages.length) {
        node.appendChild(el('p', 'empty', '暂无阶段记录'));
        return;
      }
      node.appendChild(el('h3', null, '阶段进展'));
      node.appendChild(table(['阶段', '状态', '参与方', '模型', '来源', '退出码', '阶段累计（含此前尝试）'], d.stages.map(function (s) {
        var reasonSuffix = isQuota5h(s.reasonCode)
          ? '（5h 限额）'
          : (isDesignReadDenied(s.reasonCode) ? '（只读被拒 DESIGN_READ_DENIED）' : '');
        return [
          label(STAGE_LABEL, s.stage),
          statusText(s.status) + reasonSuffix,
          s.client ? agentName(s.client) : '-',
          s.model || '-',
          s.source === 'import' ? '导入' : s.source === 'live' ? '实时' : '-',
          s.exitCode === null || s.exitCode === undefined ? '-' : String(s.exitCode),
          tokensText(s.tokens, s.client)
        ];
      })));
      if (designResume) {
        node.appendChild(el('p', 'warn',
          '设计阶段说明：阶段累计已包含' +
          (designResume.firstDenied && designResume.firstDenied.confirmedByRecheck ? '首轮原生补核确认只读被拒' : '首轮只读被拒（DESIGN_READ_DENIED）') +
          (designResume.hasAutoResume ? '与自动接续（1/1）' : '') +
          '各次已知终态，与工单总计一致、不重复累加；分次明细见上方概览区。'));
      }
      var notes = d.stages.filter(function (s) { return s.reason; });
      for (var n = 0; n < notes.length; n += 1) {
        node.appendChild(el('p', 'warn', label(STAGE_LABEL, notes[n].stage) + '：' + notes[n].reason));
      }
    });
  }

  // ---------- 原始事件筛选 ----------

  function eventKey(ev) {
    var prefix = ev._runId ? 'run:' + ev._runId + '|' : '';
    if (ev.eventId) return prefix + ev.eventId;
    return prefix + [ev.time, ev.type, ev.stage, ev.sessionId, ev.attemptId, ev.title].join('|');
  }

  function appendEvents(list) {
    var seen = Object.create(null);
    var reviews = reviewUsageIndex(list);
    var next = [];
    for (var i = 0; i < list.length; i += 1) {
      var ev = list[i];
      var k = eventKey(ev);
      if (seen[k]) continue;
      seen[k] = true;
      next.push({ key: k, ev: ev, covered: coveredByReview(ev, reviews) });
    }
    next.sort(function (a, b) {
      var ta = String(a.ev.time || '');
      var tb = String(b.ev.time || '');
      if (ta !== tb) return ta < tb ? 1 : -1;
      return a.key < b.key ? 1 : -1;
    });
    state.rawList = next;
    state.known = next.length;
    paintEvents();
  }

  function matchType(ev, f) {
    if (f === 'all') return true;
    if (f === 'usage') return ev.type === 'usage';
    if (f === 'orchestrate') return ev.stage === 'orchestrate';
    if (f === 'talk' && (ev.type === 'terminal' || ev.type === 'review') && ev.body) return true;
    return GROUP[ev.type] === f;
  }

  function matchAgent(ev, f) {
    if (f === 'all') return true;
    return agentKeyOf(ev.agent) === f;
  }

  function filteredRawEvents() {
    var src = state.rawList || [];
    var rows = [];
    for (var i = 0; i < src.length; i += 1) {
      var item = src[i];
      var ev = item.ev;
      if (!matchType(ev, state.typeFilter)) continue;
      if (state.stageFilter !== 'all' && ev.stage !== state.stageFilter) continue;
      if (!matchAgent(ev, state.agentFilter)) continue;
      rows.push(item);
    }
    return rows;
  }

  function paintEvents() {
    var drawer = qs('rawEventsDrawer');
    var ol = qs('events');
    var rows = filteredRawEvents();
    var isOpen = !!(drawer && drawer.open);
    if (!isOpen) {
      if (ol.firstChild) clear(ol);
      state.rawSig = '';
      var hasFilter = state.typeFilter !== 'all' || state.stageFilter !== 'all' || state.agentFilter !== 'all';
      qs('eventCount').textContent = hasFilter
        ? '匹配 ' + num(rows.length) + ' / 共 ' + num(state.known) + ' 条（展开后加载）'
        : '共 ' + num(state.known) + ' 条（展开后加载）';
      return;
    }

    var limit = Math.max(RAW_PAGE_SIZE, state.rawLimit || RAW_PAGE_SIZE);
    var shown = Math.min(rows.length, limit);
    var sigParts = [state.typeFilter, state.stageFilter, state.agentFilter, state.known, rows.length, shown];
    for (var s = 0; s < shown; s += 1) {
      sigParts.push(rows[s].key + (rows[s].covered ? ':1' : ':0'));
    }
    var sig = JSON.stringify(sigParts);
    qs('eventCount').textContent = shown < rows.length
      ? '已加载 ' + num(shown) + ' / 匹配 ' + num(rows.length) + ' · 共 ' + num(state.known) + ' 条'
      : '显示 ' + num(rows.length) + ' / 共 ' + num(state.known) + ' 条';
    if (state.rawSig === sig && ol.firstChild) return;
    state.rawSig = sig;

    var top = ol.scrollTop;
    var left = ol.scrollLeft;
    clear(ol);
    if (!rows.length) {
      ol.appendChild(el('li', 'empty', '暂无匹配事件'));
      return;
    }
    var frag = document.createDocumentFragment();
    for (var j = 0; j < shown; j += 1) {
      frag.appendChild(eventNode(rows[j].ev, rows[j].covered));
    }
    if (shown < rows.length) {
      var remain = rows.length - shown;
      var moreLi = el('li', 'list-more');
      moreLi.appendChild(el('span', 'event-meta', '还有 ' + num(remain) + ' 条未加载（共 ' + num(rows.length) + ' 条匹配）'));
      var btnMore = el('button', 'btn-ghost', '加载更多（+' + num(Math.min(RAW_PAGE_SIZE, remain)) + '）');
      btnMore.type = 'button';
      btnMore.addEventListener('click', function () {
        state.rawLimit = shown + RAW_PAGE_SIZE;
        state.rawSig = '';
        paintEvents();
      });
      moreLi.appendChild(btnMore);
      if (remain > RAW_PAGE_SIZE) {
        var btnAll = el('button', 'btn-ghost', '全部加载（共 ' + num(rows.length) + ' 条）');
        btnAll.type = 'button';
        btnAll.addEventListener('click', function () {
          state.rawLimit = rows.length;
          state.rawSig = '';
          paintEvents();
        });
        moreLi.appendChild(btnAll);
      }
      frag.appendChild(moreLi);
    }
    ol.appendChild(frag);
    ol.scrollTop = top;
    ol.scrollLeft = left;
  }

  function eventNode(ev, covered) {
    var k = eventKey(ev);
    var li = el('li', eventClass(ev));
    li._ev = ev;
    li._covered = covered;
    var head = el('div', 'event-head');
    head.appendChild(el('span', chipClass(ev), TYPE_LABEL[ev.type] || ev.type));
    head.appendChild(el('span', 'event-title', ev.title || ''));
    if (ev.agent) head.appendChild(el('span', 'chip', agentName(ev.agent)));
    if (ev.stage) head.appendChild(el('span', 'chip', label(STAGE_LABEL, ev.stage)));
    if (isQuotaFailEvent(ev)) head.appendChild(el('span', 'pill tone-quota', '遇到五小时限额'));
    else if (isBudgetPausedCode(ev.reasonCode)) head.appendChild(el('span', 'pill tone-quota', '预算暂停'));
    else if (isQuotaSwitchEvent(ev)) head.appendChild(el('span', 'pill tone-quota', '限额切换'));
    else if (isHubDesignAutoResumeEvent(ev)) head.appendChild(el('span', 'pill tone-handoff', '自动接续（1/1）'));
    else if (ev.type === 'terminal' && isDesignReadDenied(ev.reasonCode)) head.appendChild(el('span', 'pill tone-fail', '只读被拒（DESIGN_READ_DENIED）'));
    else if (isEventFailLike(ev)) head.appendChild(el('span', 'pill tone-fail', '未成功'));
    if (ev._lateArrival) head.appendChild(el('span', 'flow-late-tag', '补录回执'));
    if (ev._runId) {
      var runTitle = ev._runTitle || '未命名任务';
      var runLink = el('a', 'jump', runTitle + ' · ' + short(ev._runId));
      runLink.title = runTitle + ' · 完整 run ID：' + ev._runId;
      runLink.href = '/external.html?project=' + encodeURIComponent(state.projectId) +
        '&run=' + encodeURIComponent(ev._runId) + '#timeline';
      head.appendChild(runLink);
    }
    head.appendChild(el('span', 'event-meta', provenanceText(ev) + (ev.model ? ' · 模型 ' + ev.model : '')));
    head.appendChild(el('span', 'event-meta', timeOf(ev.time)));
    if (isMetered(ev)) head.appendChild(el('span', 'event-meta', covered ? '同源终态不重复计量；用量见复核回执' : tokensText(ev.tokens, ev.agent)));
    li.appendChild(head);

    if (ev.body) {
      var pv = previewOf(ev.body, 180);
      if (pv.short) {
        li.appendChild(el('div', 'event-body', pv.text));
      } else {
        var open = !!state.expanded[k];
        var previewNode = el('div', 'event-body preview', pv.text);
        previewNode.hidden = open;
        var full = el('div', 'event-body', ev.body);
        full.hidden = !open;
        var btn = el('button', 'event-toggle', open ? '收起内容' : '展开全文');
        btn.type = 'button';
        btn.setAttribute('aria-expanded', open ? 'true' : 'false');
        btn.addEventListener('click', function () {
          var now = !full.hidden;
          full.hidden = now;
          previewNode.hidden = !now;
          state.expanded[k] = !now;
          btn.textContent = now ? '展开全文' : '收起内容';
          btn.setAttribute('aria-expanded', now ? 'false' : 'true');
        });
        li.appendChild(previewNode);
        li.appendChild(full);
        li.appendChild(btn);
      }
    }
    return li;
  }

  // ---------- 文件、差异、复核、审批 ----------

  function renderFiles(d) {
    var meta = qs('filesMeta');
    var count = (d.artifacts || []).length;
    if (meta) meta.textContent = count ? num(count) + ' 个产物文件' : '暂无产物文件';
    var body = qs('files').querySelector('.body');
    var sig = JSON.stringify(d.artifacts);
    renderIfChanged('files', sig, body, function (node) {
      if (!count) {
        node.appendChild(el('p', 'empty', '暂无交付产物'));
        return;
      }
      var rows = d.artifacts.map(function (a) {
        return [a.kind, a.label || '-', short(a.sha256), a.stage ? label(STAGE_LABEL, a.stage) : '-', num(a.bytes) + ' B', timeOf(a.createdAt)];
      });
      node.appendChild(table(['类别', '标签', '校验摘要', '阶段', '大小', '时间'], rows));
    });
  }

  function fileName(text) {
    var m = /^diff --git a\/(.+?) b\/(.+)$/.exec(String(text));
    return m ? m[2] : String(text);
  }

  function diffRow(l) {
    var row = el('div', 'diff-line ' + l.kind);
    row.appendChild(el('span', 'ln', l.oldLine === null || l.oldLine === undefined ? '' : String(l.oldLine)));
    row.appendChild(el('span', 'ln', l.newLine === null || l.newLine === undefined ? '' : String(l.newLine)));
    row.appendChild(el('span', 'sign', l.kind === 'add' ? '+' : l.kind === 'del' ? '-' : ''));
    row.appendChild(el('span', 'text', l.text));
    return row;
  }

  function fileBlock(file) {
    var wrap = el('details', 'file');
    wrap.appendChild(el('summary', null, file.name + '  +' + file.adds + ' −' + file.dels));
    var box = el('div', 'file-lines');
    var built = false;
    wrap.addEventListener('toggle', function () {
      if (!wrap.open || built) return; // 展开时才渲染行，避免一次铺开上千行
      built = true;
      for (var i = 0; i < file.lines.length; i += 1) box.appendChild(diffRow(file.lines[i]));
    });
    wrap.appendChild(box);
    return wrap;
  }

  function renderDiff(d) {
    var body = qs('diffBody');
    var meta = qs('diffMeta');
    var lines = d.diff || [];
    var sig = JSON.stringify([d.gate && d.gate.patchSha256, lines.length]);
    if (state.sigs.diff === sig) return; // 补丁未变则不重绘，保留阅读位置
    state.sigs.diff = sig;
    var top = body.scrollTop;
    clear(body);
    if (!lines.length) {
      if (meta) meta.textContent = '暂无代码改动';
      body.appendChild(el('p', 'empty', '本工单当前暂无代码差异'));
      return;
    }
    var files = [];
    var cur = null;
    var totalAdds = 0;
    var totalDels = 0;
    for (var i = 0; i < lines.length; i += 1) {
      var l = lines[i];
      if (l.kind === 'meta' && String(l.text).indexOf('diff --git ') === 0) {
        cur = { name: fileName(l.text), lines: [], adds: 0, dels: 0 };
        files.push(cur);
        continue;
      }
      if (!cur) {
        cur = { name: '（补丁头部）', lines: [], adds: 0, dels: 0 };
        files.push(cur);
      }
      cur.lines.push(l);
      if (l.kind === 'add') { cur.adds += 1; totalAdds += 1; }
      else if (l.kind === 'del') { cur.dels += 1; totalDels += 1; }
    }
    if (meta) meta.textContent = num(files.length) + ' 个文件 · +' + num(totalAdds) + ' −' + num(totalDels);
    for (var f = 0; f < files.length; f += 1) body.appendChild(fileBlock(files[f]));
    body.scrollTop = top;
  }

  function renderReviewVersionCard(rv, d) {
    var card = el('div', 'review-ver-card' + (rv.current ? ' is-current' : ''));
    var head = el('div', 'review-ver-card-head');
    head.appendChild(el('strong', null, rv.versionLabel));
    var vLabel = rv.verdict ? (VERDICT_LABEL[rv.verdict] || (rv.verdict === 'QUOTA' ? '限额' : rv.verdict)) : '已记录';
    head.appendChild(statusTagNode(reviewVerdictKind(rv.verdict), vLabel));
    if (rv.current) head.appendChild(el('span', 'pill tone-handoff', '当前最新复核'));
    if (rv.previousVersion > 0) {
      head.appendChild(statusTagNode('resume', '承接自 复核 v' + num(rv.previousVersion)));
    }
    if (rv.blocking > 0) head.appendChild(statusTagNode('fail', '阻断 ' + num(rv.blocking) + ' 条'));
    if (rv.time) head.appendChild(el('span', 'flow-time', timeOf(rv.time)));
    card.appendChild(head);

    var meta = el('div', 'review-ver-meta');
    meta.appendChild(el('span', null, '客户端：' + (rv.client ? agentName(rv.client) : '未上报')));
    meta.appendChild(el('span', null, '模型：' + (rv.model || '未上报')));
    if (rv.patchSha256) meta.appendChild(el('span', null, '补丁 ' + short(rv.patchSha256)));
    if (rv.reviewSha256) meta.appendChild(el('span', null, '回执 ' + short(rv.reviewSha256)));
    if (rv.tokens && rv.tokens.known) meta.appendChild(el('span', null, '用量 ' + tokensShort(rv.tokens)));
    if (rv.source) meta.appendChild(el('span', null, '来源 ' + rv.source));
    var matchedRev = null;
    if (d && Array.isArray(d.revisions) && rv.patchSha256) {
      for (var mr = 0; mr < d.revisions.length; mr += 1) {
        if (d.revisions[mr] && d.revisions[mr].patchSha256 === rv.patchSha256) {
          matchedRev = d.revisions[mr];
          break;
        }
      }
    }
    if (matchedRev) {
      meta.appendChild(el('span', null, '修订 ' + matchedRev.revisionId));
      if (matchedRev.reviewCoverage) meta.appendChild(el('span', null, '覆盖 ' + matchedRev.reviewCoverage));
      if ((matchedRev.newBlockerCount || 0) > 0 || (matchedRev.legacyBlockerCount || 0) > 0) {
        meta.appendChild(el('span', null, '阻断分布：新增 ' + num(matchedRev.newBlockerCount || 0) + ' / 遗留 ' + num(matchedRev.legacyBlockerCount || 0)));
      }
    }
    card.appendChild(meta);

    var bodyText = sanitizePublicText(rv.body || rv.summary || '');
    if (bodyText) {
      var cleaned = extractReadableReply(bodyText, true);
      card.appendChild(el('div', 'flow-reply-box', cleaned.text || bodyText));
    } else {
      card.appendChild(el('p', 'empty', '该版本未附带详细复核正文。'));
    }

    var jumpBtn = el('button', 'btn-ghost', '在时间线定位 ' + rv.versionLabel);
    jumpBtn.type = 'button';
    jumpBtn.addEventListener('click', function () {
      jumpToReviewVersion(rv.version, false);
    });
    var actRow = el('div', 'inline-actions');
    actRow.appendChild(jumpBtn);
    card.appendChild(actRow);
    return card;
  }

  function renderReview(d) {
    var meta = qs('reviewMeta');
    var r = d.review;
    var versions = Array.isArray(d.reviewVersions) ? d.reviewVersions : [];
    var hasPatch = !!(d.gate && d.gate.patchSha256);
    if (meta) {
      meta.className = 'drawer-meta';
      var verSuffix = versions.length > 1 ? (' · 共 ' + num(versions.length) + ' 版复核') : '';
      if (!r || !r.present) {
        meta.textContent = (versions.length > 0 ? ('已记录 ' + num(versions.length) + ' 轮复核') : (hasPatch ? '等待有效复核回执' : '无补丁，无需复核回执'));
      } else {
        var v = String(r.verdict || '').toUpperCase();
        meta.textContent = label(VERDICT_LABEL, r.verdict) + (r.model ? ' · ' + r.model : '') + verSuffix;
        if (v === 'PASS') meta.className = 'drawer-meta tone-done';
        else if (v === 'CHANGES_REQUESTED') meta.className = 'drawer-meta tone-quota';
        else if (v === 'FAIL' || v === 'BLOCK') meta.className = 'drawer-meta tone-fail';
      }
    }
    var body = qs('review').querySelector('.body');
    var sig = JSON.stringify([d.review, versions, hasPatch, state.selectedReviewVersion]);
    renderIfChanged('review', sig, body, function (node) {
      if (versions.length > 0) {
        var selVer = state.selectedReviewVersion;
        var currentVer = versions[versions.length - 1];
        for (var ci = 0; ci < versions.length; ci += 1) {
          if (versions[ci].current) { currentVer = versions[ci]; break; }
        }
        var activeVerNum = selVer === 'all' ? 'all' : (selVer === 'current' ? currentVer.version : Number(selVer));
        var matchedOne = null;
        if (activeVerNum !== 'all') {
          for (var vi = 0; vi < versions.length; vi += 1) {
            if (versions[vi].version === activeVerNum) { matchedOne = versions[vi]; break; }
          }
          if (!matchedOne) matchedOne = currentVer;
        }

        var vBar = el('div', 'review-ver-bar');
        vBar.appendChild(el('span', 'review-ver-label', '按版本查看（共 ' + num(versions.length) + ' 次复核）：'));
        for (var k = 0; k < versions.length; k += 1) {
          var rvItem = versions[k];
          var isAct = activeVerNum !== 'all' && matchedOne && matchedOne.version === rvItem.version;
          var btn = el('button', 'review-ver-btn' + (isAct ? ' is-active' : ''));
          btn.type = 'button';
          btn.appendChild(el('span', null, rvItem.versionLabel));
          var vl = rvItem.verdict ? (VERDICT_LABEL[rvItem.verdict] || (rvItem.verdict === 'QUOTA' ? '限额' : rvItem.verdict)) : '已记录';
          btn.appendChild(statusTagNode(reviewVerdictKind(rvItem.verdict), vl));
          (function (vNo) {
            btn.addEventListener('click', function () {
              state.selectedReviewVersion = vNo;
              persistRunUiState();
              if (state.detail) renderReview(state.detail);
            });
          })(rvItem.version);
          vBar.appendChild(btn);
        }
        if (versions.length > 1) {
          var allBtn = el('button', 'review-ver-btn' + (activeVerNum === 'all' ? ' is-active' : ''), '全部版本（' + num(versions.length) + '）');
          allBtn.type = 'button';
          allBtn.addEventListener('click', function () {
            state.selectedReviewVersion = 'all';
            persistRunUiState();
            if (state.detail) renderReview(state.detail);
          });
          vBar.appendChild(allBtn);
        }
        node.appendChild(vBar);

        var verList = el('div', 'review-ver-list');
        if (activeVerNum === 'all') {
          for (var ai = 0; ai < versions.length; ai += 1) {
            verList.appendChild(renderReviewVersionCard(versions[ai], d));
          }
        } else if (matchedOne) {
          verList.appendChild(renderReviewVersionCard(matchedOne, d));
        }
        node.appendChild(verList);
      }

      if (!r || !r.present) {
        if (versions.length === 0) {
          node.appendChild(
            el(
              'p',
              'empty',
              hasPatch
                ? '暂无独立复核回执：尚未收到当前补丁的有效复核结果。'
                : '暂无独立复核回执：当前无补丁改动，无需生成审批回执。'
            )
          );
        }
        return;
      }
      var source = r.source === 'native-review' ? '本机原生（native-review）' :
        (r.source === 'scheduler-review' ? '调度导入（scheduler-review）' : '未知来源');
      if (versions.length === 0) {
        node.appendChild(el('p', 'summary', '结论：' + label(VERDICT_LABEL, r.verdict) + ' · 来源：' + source + '（仅作外部独立复核，不等于内部完成）'));
        if (r.body) {
          var cleaned = extractReadableReply(sanitizePublicText(r.body), true);
          node.appendChild(el('h3', null, '复核说明'));
          node.appendChild(el('div', 'flow-reply-box', cleaned.text));
        }
      }
      var tech = el('details', 'fold');
      tech.open = !!state.expanded.__reviewTech;
      tech.appendChild(el('summary', null, '当前审批回执核验参数与原始正文'));
      tech.addEventListener('toggle', function () {
        state.expanded.__reviewTech = tech.open;
        persistRunUiState();
      });
      tech.appendChild(
        dl([
          ['结论', label(VERDICT_LABEL, r.verdict)],
          ['来源', source],
          ['运行时', r.runtime || '-'],
          ['模型', r.model || '-'],
          ['会话', r.sessionId || '无原生会话'],
          ['轮次 / 工具 / 拒绝', r.turns + ' / ' + r.tools + ' / ' + r.denied],
          ['退出码', String(r.exitCode)],
          ['阻断项', String(r.blocking)],
          ['回执 patch sha256', r.patchSha256 || '-'],
          ['回执摘要', r.sha256 || '-'],
          ['登记时间', timeOf(r.receivedAt)]
        ])
      );
      if (r.body) tech.appendChild(el('pre', 'text', sanitizePublicText(r.body)));
      node.appendChild(tech);
    });
  }

  var toolAccessVersion = '';
  var toolExpiryTimer;
  var toolNotice = null;
  async function renderToolAccess(d) {
    var panel = qs('toolAccess');
    if (!panel) return;
    var run = d.run;
    var auto = d.autonomy || {};
    var key = run.projectId + '/' + run.runId;
    var archived = isDetailArchived(d);
    var version = JSON.stringify([key, state.gen, auto.status, auto.reasonCode, auto.updatedAt, d.readOnlyProject, archived]);
    if (version === toolAccessVersion) return;
    toolAccessVersion = version;
    clearTimeout(toolExpiryTimer);
    panel.hidden = true;
    var body = panel.querySelector('.body');
    body.textContent = '';
    if (!auto.present) return;
    var url = '/api/external/projects/' + encodeURIComponent(run.projectId) +
      '/runs/' + encodeURIComponent(run.runId) + '/tool-calls';
    var labels = { requires_action: '等你决定', approved: '已允许，等待执行', denied: '已拒绝',
      expired: '已过期', invalidated: '已失效', consumed: '已消费' };
    function current() {
      return toolAccessVersion === version && state.runKey === key && state.viewMode === 'detail';
    }
    function actions(call, name) {
      var row = el('div', 'actions');
      var choices = call.canReapply ? ['reapply'] : ['allow', 'deny'];
      choices.forEach(function (decision) {
        var label = { allow: '允许这一次', deny: '拒绝这一次', reapply: '重新申请' }[decision];
        var btn = el('button', decision === 'deny' ? 'btn-danger-solid' : 'btn-primary', label);
        btn.type = 'button';
        btn.addEventListener('click', async function () {
          if (!current()) return;
          if (!window.confirm(run.title + '\n' + label + ' · ' + name + '\n' + call.target +
              '\n参数摘要 ' + short(call.parameterHash) +
              (call.canReapply ? '\n仅重新核对目标并生成新申请，需另行允许。' :
                '\n允许后 Hub 将继续原任务，不代表同意补丁或发布。'))) return;
          if (!current()) return;
          row.querySelectorAll('button').forEach(function (b) { b.disabled = true; });
          try {
            await api(url + '/decision', { method: 'POST', headers: { 'Content-Type': 'application/json' },
              body: JSON.stringify({ batchId: call.batchId, callId: call.callId,
                parameterHash: call.parameterHash, decision: decision }) });
            if (current()) {
              toolNotice = null;
              row.textContent = '已记录，正在核对进度';
            }
          } catch (error) {
            if (!current()) return;
            toolNotice = { key: key, id: call.callId, text: error.status === 409
              ? '操作未生效。请核对最新申请、项目策略、基线及有效期，再决定是否重新申请。'
              : '暂时无法确认本次操作。请先核对最新记录，不会自动重发。' };
            row.textContent = toolNotice.text;
          }
          if (current()) {
            toolAccessVersion = '';
            loadDetail(false);
          }
        });
        row.appendChild(btn);
      });
      return row;
    }
    try {
      var calls = await api(url, { cache: 'no-store' });
      if (!current() || !calls.length) return;
      panel.hidden = false;
      calls.slice().reverse().forEach(function (call) {
        var name = (call.tool === 'prepare' ? '创建隔离工作区' : '采集本次差异') +
          (call.action === 'write' ? '（写入）' : '（只读源码）');
        if (toolNotice && toolNotice.key === key && toolNotice.id === call.callId) {
          var notice = el('p', 'warn', toolNotice.text);
          notice.setAttribute('role', 'alert');
          body.appendChild(notice);
        }
        body.appendChild(el('h3', null, (labels[call.status] || '待核对') + ' · ' + name));
        body.appendChild(el('p', null, [call.actor, call.stage === 'develop' ? '开发阶段' : call.stage,
          call.target, call.reason].join(' · ')));
        body.appendChild(el('p', 'muted', '批次 ' + short(call.batchId) + ' · 调用 ' + short(call.callId) +
          ' · 参数 ' + short(call.parameterHash) + ' · 到期 ' + timeOf(call.expiresAt)));
        if (d.readOnlyProject || archived) return;
        if (call.canReapply) {
          body.appendChild(actions(call, name));
        } else if (call.status === 'requires_action' && auto.reasonCode === 'TOOL_REQUIRES_ACTION') {
          var buttons = actions(call, name);
          body.appendChild(buttons);
          toolExpiryTimer = setTimeout(function () {
            if (!current()) return;
            buttons.textContent = '本次授权已到期，请刷新核对';
            toolAccessVersion = '';
          }, Math.max(0, Date.parse(call.expiresAt) - Date.now()));
        }
      });
      body.appendChild(el('p', 'muted', '只覆盖 Hub 可拦截的工具。客户端内部操作继续使用原沙箱限制，无法在这里逐次批准。'));
    } catch (_) {
      if (!current()) return;
      toolAccessVersion = '';
      if (auto.reasonCode === 'TOOL_REQUIRES_ACTION') {
        panel.hidden = false;
        body.textContent = toolNotice && toolNotice.key === key ? toolNotice.text : '工具申请暂时不可读，等待刷新';
      }
    }
  }

  function renderApproval(d) {
    var body = qs('approval').querySelector('.body');
    var meta = qs('approvalMeta');
    var card = qs('approval');
    if (!detailFresh(d)) {
      card.classList.remove('needs-attention');
      if (meta) { meta.textContent = '读取中…'; meta.className = 'drawer-meta'; }
      renderIfChanged('approval', 'stale', body, function (node) {
        node.appendChild(el('p', 'empty', '正在读取该任务的审批状态…'));
      });
      return;
    }
    var decided = currentDecision(d);
    var info = describeTargetIdentity(d);
    var blockedByHumanReject = !!info.explicitHumanRejected && !decided;
    var ready = !!(d.gate && d.gate.ready && !decided && !info.explicitHumanRejected && !info.integrityCode && d.readOnlyProject !== true);
    card.classList.toggle('needs-attention', ready);
    if (meta) {
      if (ready) {
        meta.textContent = '等待你审批 · ' + info.revisionLabel + ' · ' + num(info.diffFileCount) + ' 个文件';
        meta.className = 'drawer-meta tone-approval';
      } else if (decided) {
        meta.textContent = decisionText(decided) + '（当前摘要）';
        meta.className = 'drawer-meta ' + (decided.decision === 'approve' ? 'tone-done' : 'tone-fail');
      } else if (blockedByHumanReject) {
        meta.textContent = '已人工拒绝并终结';
        meta.className = 'drawer-meta tone-fail';
      } else if (info.integrityCode) {
        meta.textContent = '核验异常（' + info.integrityCode + '）待人工核对';
        meta.className = 'drawer-meta tone-fail';
      } else if (d.run && d.run.state === 'discussion-complete') {
        meta.textContent = '纯讨论，无需审批';
        meta.className = 'drawer-meta';
      } else {
        meta.textContent = '暂不可审批';
        meta.className = 'drawer-meta';
      }
    }
    var revisions = Array.isArray(d.revisions) ? d.revisions : [];
    var sig = JSON.stringify([d.gate, d.decisions, info, revisions, d.autonomy]);
    renderIfChanged('approval', sig, body, function (node) {
      var gate = d.gate;
      var targetRows = [
        ['任务标题', info.title],
        ['所属项目', info.projectLabel],
        ['短工单号', info.shortRunId + (info.runId ? '（完整：' + info.runId + '）' : '')],
        ['对应版本', info.revisionLabel + (info.baseline ? (' · 基线 ' + short(info.baseline)) : '')],
        ['差异文件数', info.hasPatch ? (num(info.diffFileCount) + ' 个文件 · ' + info.changeScope) : '无代码改动'],
        ['补丁摘要', info.patchSummary],
        ['补丁校验', info.patchSha256 || '无'],
        ['独立复核覆盖', info.reviewText + ' · ' + info.reviewCoverage + (info.reviewSha256 ? ' · ' + info.shortReview : '')]
      ];
      if (info.blockerBreakdown) {
        targetRows.push(['本版阻断统计', info.blockerBreakdown]);
      }
      var targetBox = dl(targetRows);
      targetBox.className = 'kv approval-target';
      node.appendChild(targetBox);

      if (info.diffFiles && info.diffFiles.length > 0) {
        var filesFold = el('details', 'fold');
        filesFold.appendChild(el('summary', null, '查看当前版本全部差异文件（' + num(info.diffFiles.length) + ' 个）'));
        var filesUl = el('ul', 'problems');
        for (var fi = 0; fi < info.diffFiles.length; fi += 1) {
          filesUl.appendChild(el('li', null, info.diffFiles[fi]));
        }
        filesFold.appendChild(filesUl);
        node.appendChild(filesFold);
      }

      node.appendChild(el('p', 'warn', '审批只记录外部意见，不合并、不推送、不发布，也不授予内部执行权；旧版本的复核或决定绝不解锁新补丁。'));

      if (info.integrityCode) {
        node.appendChild(el('p', 'warn',
          '完整性与交接校验拦截（' + info.integrityCode + '）：检测到缺片、摘要不符或交接错配，已锁定审批按钮并停止自动推进，请逐项核对版本、差异文件与回执。'));
      }
      if (blockedByHumanReject) {
        node.appendChild(el('p', 'warn',
          '该工单已有明确人工拒绝决定并已终结，尊重拒绝决定，不可继续审批或自动重启。'));
      }

      if (gate.problems && gate.problems.length) {
        node.appendChild(el('h3', null, '暂不可审批的原因'));
        var ul = el('ul', 'problems');
        for (var i = 0; i < gate.problems.length; i += 1) ul.appendChild(el('li', null, gate.problems[i]));
        node.appendChild(ul);
      }

      if (decided) {
        node.appendChild(buildDecisionBanner(decided, info));
        node.appendChild(el('p', 'warn', '当前补丁与复核版本已记录决定，不可重复提交。'));
      }
      if (ready) {
        var actions = el('div', 'actions');
        var approve = el('button', 'btn-primary', '同意');
        approve.type = 'button';
        approve.addEventListener('click', function () { openConfirm('approve'); });
        var reject = el('button', null, '驳回');
        reject.type = 'button';
        reject.addEventListener('click', function () { openConfirm('reject'); });
        actions.appendChild(approve);
        actions.appendChild(reject);
        node.appendChild(actions);
      } else if (!decided) {
        node.appendChild(el('p', 'empty', '当前不可审批。'));
      }

      if (revisions.length > 0) {
        node.appendChild(el('h3', null, '原根单修订与复核谱系（只增不改，共 ' + num(revisions.length) + ' 版）'));
        node.appendChild(table(
          ['版本', '基线', '补丁摘要 / 文件数', '独立复核覆盖与结论', '阻断（新增/遗留/已解）', '人工决定', '时间'],
          revisions.map(function (rv) {
            var revTitle = (rv.revisionId || ('rev-' + rv.round)) + (rv.current ? '（当前）' : '（历史）');
            var revDec = !rv.decision
              ? '未决定'
              : ((rv.decision === 'approve' ? '同意' : '驳回') + (rv.decisionValid ? '（当前有效）' : '（历史版本）'));
            var blkText = '新增 ' + num(rv.newBlockerCount || 0) + ' / 遗留 ' + num(rv.legacyBlockerCount || 0) +
              (rv.resolvedBlockerCount > 0 ? (' / 已解 ' + num(rv.resolvedBlockerCount)) : '');
            var revInfo = (rv.reviewVerdict ? label(VERDICT_LABEL, rv.reviewVerdict) : '未复核') +
              (rv.reviewCoverage ? (' · ' + rv.reviewCoverage) : '') +
              (rv.reviewSha256 ? (' · ' + short(rv.reviewSha256)) : '');
            return [
              revTitle,
              rv.baseline ? short(rv.baseline) : '-',
              (rv.patchSummary || short(rv.patchSha256)) + ' · ' + short(rv.patchSha256),
              revInfo,
              blkText,
              revDec,
              timeOf(rv.createdAt)
            ];
          })
        ));
        for (var bi = 0; bi < revisions.length; bi += 1) {
          var revItem = revisions[bi];
          if (!revItem || !Array.isArray(revItem.blockers) || revItem.blockers.length === 0) continue;
          var blkFold = el('details', 'fold');
          blkFold.appendChild(el('summary', null,
            (revItem.revisionId || ('rev-' + revItem.round)) + ' 阻断明细（共 ' + num(revItem.blockers.length) +
            ' 条：新增 ' + num(revItem.newBlockerCount || 0) + ' / 遗留 ' + num(revItem.legacyBlockerCount || 0) + '）'));
          var blkUl = el('ul', 'problems');
          for (var bj = 0; bj < revItem.blockers.length; bj += 1) {
            var bItem = revItem.blockers[bj];
            var tag = bItem.origin === 'LEGACY' ? '[遗留 LEGACY]' : '[新增 NEW]';
            var fp = bItem.filePath ? (' [' + bItem.filePath + ']') : '';
            blkUl.appendChild(el('li', null, tag + fp + ' ' + bItem.text));
          }
          blkFold.appendChild(blkUl);
          node.appendChild(blkFold);
        }
      }

      node.appendChild(el('h3', null, '已记录的决定（历史只增不改）'));
      if (!d.decisions.length) {
        node.appendChild(el('p', 'empty', '暂无决定'));
        return;
      }
      node.appendChild(table(['决定', '状态', '意见', '补丁', '复核', '时间'], d.decisions.map(function (x) {
        return [
          x.decision === 'approve' ? '同意' : '驳回',
          x.valid ? '有效' : '已失效（补丁或复核已变化）',
          x.note || '-',
          short(x.patchSha256),
          short(x.reviewSha256),
          timeOf(x.createdAt)
        ];
      })));
    });
  }

  // ---------- SH-08 只读交付预检与同源中文报告 ----------

  function preflightToneOf(verdict) {
    if (verdict === 'APPLICABLE') return 'done';
    if (verdict === 'INCLUDED') return 'handoff';
    if (verdict === 'REAPPROVAL_REQUIRED') return 'quota';
    if (verdict === 'CONFLICT') return 'fail';
    return 'quota';
  }

  function preflightEvidenceTone(st) {
    if (st === 'PASS') return 'done';
    if (st === 'MISSING') return 'quota';
    return 'fail';
  }

  function preflightFileTone(st) {
    if (st === 'APPLICABLE') return 'done';
    if (st === 'INCLUDED' || st === 'INCLUDED_INTEGRATED') return 'handoff';
    return 'fail';
  }

  function copyPreflightReportText(text) {
    if (!text) return;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(
        function () { setStatus('已复制同源中文交付预检报告', false); },
        function () { setStatus('复制失败，请在下方报告区手动选择复制', true); }
      );
    } else {
      setStatus('当前环境不支持剪贴板写入，请在下方报告区手动复制', true);
    }
  }

  function downloadPreflightReportText(data) {
    if (!data || !data.reportText) return;
    try {
      var blob = new Blob([data.reportText], { type: 'text/markdown;charset=utf-8' });
      var url = URL.createObjectURL(blob);
      var a = document.createElement('a');
      a.href = url;
      a.download = 'preflight-' + String(data.shortRunId || 'report').replace(/[^A-Za-z0-9_-]+/g, '-') + '.md';
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(function () { URL.revokeObjectURL(url); }, 30000);
    } catch (e) {
      setStatus('导出报告失败，可直接复制下方中文报告', true);
    }
  }

  async function runPreflight() {
    var d = state.detail;
    if (!d || !detailFresh(d) || state.preflightBusy) return;
    var capturedGen = state.gen;
    var capturedViewKey = state.activeViewKey;
    var capturedRunKey = state.runKey;
    var pid = state.projectId;
    var rid = state.runId;
    var patchAtCheck = (d.gate && d.gate.patchSha256) || '';
    var reviewAtCheck = (d.gate && d.gate.reviewSha256) || '';
    var decCountAtCheck = (d.decisions || []).length;

    state.preflightBusy = true;
    state.sigs.preflight = '';
    state.sigs.summary = '';
    renderPreflight(d);
    setStatus('正在隔离环境中按当前实时主线执行只读交付预检…', false);
    try {
      var endpoint = '/api/external/projects/' + encodeURIComponent(pid) +
        '/runs/' + encodeURIComponent(rid) + '/preflight';
      var data = await api(endpoint);
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey || capturedRunKey !== state.runKey) {
        return;
      }
      state.preflight = {
        runKey: capturedRunKey,
        data: data,
        error: '',
        patchShaAtCheck: patchAtCheck,
        reviewShaAtCheck: reviewAtCheck,
        decisionCountAtCheck: decCountAtCheck
      };
      setStatus('交付预检完成（只读）：' + (data.verdictLabel || data.verdict) + ' · ' + (data.releaseActionLabel || ''), false);
    } catch (e) {
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey || capturedRunKey !== state.runKey) {
        return;
      }
      var msg = (e && (e.detail || e.message)) || '只读交付预检失败';
      state.preflight = {
        runKey: capturedRunKey,
        data: null,
        error: msg,
        patchShaAtCheck: patchAtCheck,
        reviewShaAtCheck: reviewAtCheck,
        decisionCountAtCheck: decCountAtCheck
      };
      setStatus('交付预检失败：' + msg, true);
    } finally {
      if (capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
        state.preflightBusy = false;
        state.sigs.preflight = '';
        state.sigs.summary = '';
        if (state.detail) {
          renderPreflight(state.detail);
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      }
    }
  }

  function renderPreflight(d) {
    var card = qs('preflight');
    if (!card) return;
    var body = card.querySelector('.body');
    var meta = qs('preflightMeta');
    if (!detailFresh(d)) {
      if (meta) { meta.textContent = '读取中…'; meta.className = 'drawer-meta'; }
      renderIfChanged('preflight', 'stale', body, function (node) {
        node.appendChild(el('p', 'empty', '正在读取工单状态…'));
      });
      return;
    }

    var pf = (state.preflight && state.preflight.runKey === state.runKey) ? state.preflight : null;
    var data = pf && pf.data ? pf.data : null;
    var curPatch = (d.gate && d.gate.patchSha256) || '';
    var curReview = (d.gate && d.gate.reviewSha256) || '';
    var curDecCount = (d.decisions || []).length;
    var isStale = !!(pf && data && (
      pf.patchShaAtCheck !== curPatch ||
      pf.reviewShaAtCheck !== curReview ||
      pf.decisionCountAtCheck !== curDecCount
    ));

    if (meta) {
      meta.className = 'drawer-meta';
      if (state.preflightBusy) {
        meta.textContent = '正在实时核对当前主线与八项证据…';
        meta.className = 'drawer-meta tone-handoff';
      } else if (pf && pf.error) {
        meta.textContent = '预检失败 · 点击重试';
        meta.className = 'drawer-meta tone-fail';
      } else if (data) {
        var tone = preflightToneOf(data.verdict);
        meta.textContent = (isStale ? '工单已变化（旧结果失效）· ' : '') +
          (data.verdictLabel || data.verdict) +
          (data.currentMainSha ? (' · 主线 ' + short(data.currentMainSha)) : '');
        meta.className = 'drawer-meta tone-' + (isStale ? 'quota' : tone);
      } else {
        meta.textContent = '未执行 · 按当前实时主线核对（只读）';
      }
    }

    var sig = JSON.stringify([
      state.preflightBusy,
      state.preflightReportOpen,
      isStale,
      pf ? [pf.error, data && data.checkedAt, data && data.verdict, data && data.currentMainSha, data && data.patchSha256] : null,
      curPatch, curReview, curDecCount
    ]);
    renderIfChanged('preflight', sig, body, function (node) {
      var bar = el('div', 'preflight-toolbar');
      var triggerBtn = el('button', 'btn-primary',
        state.preflightBusy ? '预检执行中…' : (data ? '重新执行交付预检（按实时主线）' : '执行交付预检（只读）'));
      triggerBtn.type = 'button';
      triggerBtn.disabled = !!state.preflightBusy;
      triggerBtn.addEventListener('click', function () { runPreflight(); });
      bar.appendChild(triggerBtn);

      if (data && data.reportText) {
        var copyBtn = el('button', 'btn-ghost', '复制同一份中文报告');
        copyBtn.type = 'button';
        copyBtn.addEventListener('click', function () { copyPreflightReportText(data.reportText); });
        bar.appendChild(copyBtn);

        var dlBtn = el('button', 'btn-ghost', '导出中文报告 (.md)');
        dlBtn.type = 'button';
        dlBtn.addEventListener('click', function () { downloadPreflightReportText(data); });
        bar.appendChild(dlBtn);
      }
      bar.appendChild(el('span', 'preflight-readonly-tag', '仅只读预检 · 不合并 / 不提交 / 不推送 / 不建 PR / 不部署'));
      node.appendChild(bar);

      if (pf && pf.error) {
        node.appendChild(el('p', 'warn', '只读交付预检未完成：' + pf.error));
      }

      if (!data) {
        node.appendChild(el('p', 'empty',
          '点击「执行交付预检（只读）」后，本地 Hub 将在独立隔离临时目录中按当前实时主线核对项目、目标分支、开发基线、当前主线、最终补丁、独立复核、本人有效决定与编译摘要八项证据，并逐文件比对实际内容与共享文件。'));
        return;
      }

      if (isStale) {
        node.appendChild(el('div', 'preflight-stale-banner',
          '检测到工单补丁、复核或审批决定已发生变化（主线也可能已前进），下方旧预检快照已失效，请点击「重新执行交付预检（按实时主线）」重新核对。'));
      }

      var vTone = preflightToneOf(data.verdict);
      var hero = el('div', 'preflight-hero tone-' + vTone);
      var heroTop = el('div', 'preflight-hero-top');
      heroTop.appendChild(el('span', 'pill tone-' + vTone, '综合结论：' + (data.verdictLabel || data.verdict)));
      heroTop.appendChild(el('span', 'pill tone-' + (data.allowDelivery ? 'done' : 'fail'), data.releaseActionLabel || (data.allowDelivery ? '预检通过（仅只读）' : '停止放行')));
      heroTop.appendChild(el('span', 'chip', '隔离内容比对：' + (data.contentVerdictLabel || data.contentVerdict)));
      if (data.checkedAt) {
        heroTop.appendChild(el('span', 'flow-time', '检查于 ' + timeOf(data.checkedAt)));
      }
      hero.appendChild(heroTop);

      var facts = el('div', 'preflight-facts');
      facts.appendChild(el('span', 'chip', '目标分支：' + (data.targetBranch || '未解析')));
      facts.appendChild(el('span', 'chip', '开发基线：' + (data.baselineSha ? short(data.baselineSha) : '缺失')));
      facts.appendChild(el('span', 'chip', '实时主线：' + (data.currentMainSha ? short(data.currentMainSha) : '无法解析') +
        (typeof data.commitsAhead === 'number' && data.commitsAhead >= 0 ? ('（前进 ' + num(data.commitsAhead) + ' 提交）') : '')));
      facts.appendChild(el('span', 'chip', '最终补丁：' + (data.patchSha256 ? short(data.patchSha256) : '缺失')));
      hero.appendChild(facts);

      hero.appendChild(el('p', 'preflight-readonly-note', data.readOnlyStatement || '本检查在隔离环境只读完成。'));
      node.appendChild(hero);

      if (Array.isArray(data.blockingReasons) && data.blockingReasons.length > 0) {
        var blkBox = el('div', 'preflight-blockers');
        blkBox.appendChild(el('strong', null, '阻断原因（共 ' + num(data.blockingReasons.length) + ' 项）'));
        var blkOl = el('ol', 'problems');
        for (var b = 0; b < data.blockingReasons.length; b += 1) {
          blkOl.appendChild(el('li', null, data.blockingReasons[b]));
        }
        blkBox.appendChild(blkOl);
        node.appendChild(blkBox);
      }

      if (Array.isArray(data.nextSteps) && data.nextSteps.length > 0) {
        var nextBox = el('div', 'preflight-next');
        nextBox.appendChild(el('strong', null, '下一步建议'));
        var nextOl = el('ol', 'problems');
        for (var ns = 0; ns < data.nextSteps.length; ns += 1) {
          nextOl.appendChild(el('li', null, data.nextSteps[ns]));
        }
        nextBox.appendChild(nextOl);
        node.appendChild(nextBox);
      }

      if (Array.isArray(data.warnings) && data.warnings.length > 0) {
        for (var w = 0; w < data.warnings.length; w += 1) {
          node.appendChild(el('p', 'warn', data.warnings[w]));
        }
      }

      node.appendChild(el('h3', null, '版本绑定与八项证据链核对'));
      if (Array.isArray(data.evidences) && data.evidences.length > 0) {
        var evWrap = el('div', 'table-wrap');
        var evTable = el('table');
        var evHead = el('thead');
        var evHr = el('tr');
        ['核对要素', '状态', '当前核验值', '核对说明'].forEach(function (h) {
          var th = el('th', null, h);
          th.scope = 'col';
          evHr.appendChild(th);
        });
        evHead.appendChild(evHr);
        evTable.appendChild(evHead);
        var evBody = el('tbody');
        for (var ei = 0; ei < data.evidences.length; ei += 1) {
          var ev = data.evidences[ei];
          var tr = el('tr');
          var td0 = el('td', null, ev.label || ev.key);
          td0.setAttribute('data-label', '核对要素');
          var td1 = el('td');
          td1.setAttribute('data-label', '状态');
          td1.appendChild(el('span', 'pill tone-' + preflightEvidenceTone(ev.status), ev.statusLabel || ev.status));
          var td2 = el('td', 'mono-cell', ev.value || '—');
          td2.setAttribute('data-label', '当前核验值');
          var td3 = el('td', null, ev.detail || '');
          td3.setAttribute('data-label', '核对说明');
          tr.appendChild(td0);
          tr.appendChild(td1);
          tr.appendChild(td2);
          tr.appendChild(td3);
          evBody.appendChild(tr);
        }
        evTable.appendChild(evBody);
        evWrap.appendChild(evTable);
        node.appendChild(evWrap);
      }

      if (Array.isArray(data.relatedCommits) && data.relatedCommits.length > 0) {
        node.appendChild(el('h3', null, '关联主线提交（共 ' + num(data.relatedCommits.length) + ' 个）'));
        node.appendChild(table(
          ['提交', '说明', '触及本补丁文件'],
          data.relatedCommits.map(function (c) {
            return [
              c.shortSha || short(c.sha),
              c.subject || '-',
              (c.files || []).join('、') + '（' + num(c.touchedPatchFiles || 0) + ' 个）'
            ];
          })
        ));
      }

      if (Array.isArray(data.sharedFiles) && data.sharedFiles.length > 0) {
        node.appendChild(el('h3', null, '共享文件逐项核对（共 ' + num(data.sharedFiles.length) + ' 个）'));
        node.appendChild(table(
          ['共享文件路径', '核对判定', '关联提交', '核对依据'],
          data.sharedFiles.map(function (sf) {
            return [
              sf.path,
              sf.statusLabel || sf.status,
              (sf.relatedCommits && sf.relatedCommits.length) ? sf.relatedCommits.join('、') : '—',
              sf.basis + (sf.conflictDetail ? ('；冲突：' + sf.conflictDetail) : '')
            ];
          })
        ));
      }

      node.appendChild(el('h3', null, '全部文件影响明细（共 ' + num((data.fileImpacts || []).length) + ' 个）'));
      if (Array.isArray(data.fileImpacts) && data.fileImpacts.length > 0) {
        var fWrap = el('div', 'table-wrap');
        var fTable = el('table');
        var fHead = el('thead');
        var fHr = el('tr');
        ['文件路径', '共享文件', '变更类型', '隔离比对结论', '关联提交', '核对依据'].forEach(function (h) {
          var th = el('th', null, h);
          th.scope = 'col';
          fHr.appendChild(th);
        });
        fHead.appendChild(fHr);
        fTable.appendChild(fHead);
        var fBody = el('tbody');
        for (var fi = 0; fi < data.fileImpacts.length; fi += 1) {
          var f = data.fileImpacts[fi];
          var ftr = el('tr');
          var ftd0 = el('td', 'mono-cell', f.path);
          ftd0.setAttribute('data-label', '文件路径');
          var ftd1 = el('td', null, f.sharedFile ? '是' : '否');
          ftd1.setAttribute('data-label', '共享文件');
          var ftd2 = el('td', null, f.changeTypeLabel || f.changeType);
          ftd2.setAttribute('data-label', '变更类型');
          var ftd3 = el('td');
          ftd3.setAttribute('data-label', '隔离比对结论');
          ftd3.appendChild(el('span', 'pill tone-' + preflightFileTone(f.status), f.statusLabel || f.status));
          var ftd4 = el('td', 'mono-cell', (f.relatedCommits && f.relatedCommits.length) ? f.relatedCommits.join('、') : '—');
          ftd4.setAttribute('data-label', '关联提交');
          var ftd5 = el('td', null, f.basis || '');
          ftd5.setAttribute('data-label', '核对依据');
          ftr.appendChild(ftd0);
          ftr.appendChild(ftd1);
          ftr.appendChild(ftd2);
          ftr.appendChild(ftd3);
          ftr.appendChild(ftd4);
          ftr.appendChild(ftd5);
          fBody.appendChild(ftr);
        }
        fTable.appendChild(fBody);
        fWrap.appendChild(fTable);
        node.appendChild(fWrap);
      } else {
        node.appendChild(el('p', 'empty', '暂无可比对的补丁文件'));
      }

      if (Array.isArray(data.workspaceOverlaps) && data.workspaceOverlaps.length > 0) {
        node.appendChild(el('h3', null, '本地工作区保护提示（仅只读发现，未触碰）'));
        node.appendChild(table(
          ['相对路径', '状态', '保护说明'],
          data.workspaceOverlaps.map(function (ov) {
            return [ov.path, ov.kindLabel || ov.kind, ov.note || ''];
          })
        ));
      }

      var repDet = el('details', 'fold preflight-report-fold');
      repDet.open = !!state.preflightReportOpen;
      repDet.appendChild(el('summary', null, '完整中文报告（与本地 Hub 单一事实源完全一致）'));
      repDet.addEventListener('toggle', function () { state.preflightReportOpen = repDet.open; });
      repDet.appendChild(el('pre', 'text preflight-report', data.reportText || ''));
      node.appendChild(repDet);
    });
  }

  // ---------- SH-09 同源只读发布记录（直推主线 / PR · 审批与发布解耦 · 双轨证据） ----------

  function isSafeGithubUrl(url) {
    return typeof url === 'string' &&
      /^https:\/\/github\.com\/[A-Za-z0-9][\w-]*\/[A-Za-z0-9][\w.-]*\/(?:pull\/[1-9]\d*|commit\/[a-f0-9]{40})$/.test(url);
  }

  function releaseApprovalTone(status) {
    if (status === 'APPROVED') return 'done';
    if (status === 'PENDING') return 'approval';
    if (status === 'STALE') return 'quota';
    if (status === 'REJECTED' || status === 'INVALID') return 'fail';
    return 'archived';
  }

  function releaseLocalTone(status) {
    if (status === 'MERGED_LOCALLY') return 'handoff';
    if (status === 'REVERTED') return 'fail';
    if (status === 'UNKNOWN') return 'quota';
    return 'archived';
  }

  function releaseHistoricalTone(status) {
    if (status === 'VERIFIED_EXACT' || status === 'VERIFIED_COMBINED') return 'done';
    if (status === 'UNVERIFIED') return 'quota';
    return 'archived';
  }

  function releaseContainmentTone(status) {
    if (status === 'FULLY_CONTAINED') return 'done';
    if (status === 'PARTIALLY_DIVERGED' || status === 'ABSENT_IN_OLDER_SNAPSHOT') return 'handoff';
    if (status === 'UNVERIFIED') return 'quota';
    return 'archived';
  }

  function releaseDeliveryTone(status, allowRedelivery) {
    if (allowRedelivery === true || status === 'ALLOWED') return 'done';
    if (status === 'BLOCKED_ALREADY_INTEGRATED') return 'handoff';
    if (status === 'BLOCKED_CONFLICT') return 'fail';
    return 'quota';
  }

  function releaseSourceTone(status, stale) {
    if (stale === true || status === 'STALE' || status === 'UNVERIFIED' || status === 'INCOMPLETE') return 'quota';
    if (status === 'VERIFIED' || status === 'READY') return 'done';
    if (status === 'CONFLICT' || status === 'PERMISSION_DENIED') return 'fail';
    return 'archived';
  }

  function releaseRemoteTone(status, remoteSuccess) {
    if (status === 'MERGED' && remoteSuccess === true) return 'done';
    if (status === 'PUSHED' || status === 'PR_OPEN') return 'handoff';
    if (status === 'UNAUTHORIZED' || status === 'MISMATCH' || status === 'CLOSED_UNMERGED') return 'fail';
    if (status === 'UNVERIFIED' || status === 'STALE') return 'quota';
    return 'archived';
  }

  function releaseAssocTone(status) {
    if (status === 'LINKED') return 'done';
    if (status === 'STALE') return 'quota';
    if (status === 'REJECTED') return 'fail';
    return 'archived';
  }

  function releaseCheckTone(status) {
    if (status === 'VERIFIED') return 'done';
    if (status === 'UNAUTHORIZED') return 'fail';
    return 'quota';
  }

  function releaseSnapshotFor(d) {
    var rel = (state.release && state.release.runKey === state.runKey) ? state.release : null;
    var data = rel && rel.data ? rel.data : null;
    var curPatch = (d && d.gate && d.gate.patchSha256) || '';
    var curReview = (d && d.gate && d.gate.reviewSha256) || '';
    var curDecCount = (d && d.decisions ? d.decisions.length : 0);
    var isStale = !!(rel && data && (
      rel.patchShaAtCheck !== curPatch ||
      rel.reviewShaAtCheck !== curReview ||
      rel.decisionCountAtCheck !== curDecCount
    ));
    return { rel: rel, data: data, isStale: isStale };
  }

  function releaseSummarySig(d) {
    var snap = releaseSnapshotFor(d);
    if (!snap.rel) return null;
    var data = snap.data;
    return [
      snap.isStale,
      snap.rel.error || '',
      data ? [
        data.checkedAt, data.lastVerifiedAt, data.route, data.targetRepo, data.targetBranch,
        data.localCommitShort, data.remoteProgress, data.remoteSuccess,
        data.approval && data.approval.status,
        data.localMerge && data.localMerge.status,
        data.pullRequest && [data.pullRequest.present, data.pullRequest.number, data.pullRequest.state, data.pullRequest.url],
        data.association && data.association.status,
        data.evidence && data.evidence.remote && data.evidence.remote.status,
        data.evidence && data.evidence.differences ? data.evidence.differences.length : 0,
        data.verification && [
          data.verification.historicalIntegration && [
            data.verification.historicalIntegration.status,
            data.verification.historicalIntegration.commitShortSha,
            data.verification.historicalIntegration.reasonCode
          ],
          data.verification.subsequentChange && data.verification.subsequentChange.status,
          data.verification.currentContainment && [
            data.verification.currentContainment.authoritativeStatus,
            data.verification.currentContainment.workbenchStatus
          ],
          data.verification.deliveryEligibility && [
            data.verification.deliveryEligibility.status,
            data.verification.deliveryEligibility.allowRedelivery
          ],
          data.verification.sources && [
            data.verification.sources.isolatedWorkbench && data.verification.sources.isolatedWorkbench.headShortSha,
            data.verification.sources.authoritativeMainline && [
              data.verification.sources.authoritativeMainline.status,
              data.verification.sources.authoritativeMainline.headShortSha,
              data.verification.sources.authoritativeMainline.stale
            ],
            data.verification.sources.remoteReleaseTarget && [
              data.verification.sources.remoteReleaseTarget.status,
              data.verification.sources.remoteReleaseTarget.headShortSha,
              data.verification.sources.remoteReleaseTarget.stale
            ]
          ]
        ]
      ] : null
    ];
  }

  function copyReleaseReportText(text) {
    if (!text) return;
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(
        function () { setStatus('已复制同源中文发布记录报告', false); },
        function () { setStatus('复制失败，请在下方报告区手动选择复制', true); }
      );
    } else {
      setStatus('当前环境不支持剪贴板写入，请在下方报告区手动复制', true);
    }
  }

  function downloadReleaseReportText(data) {
    if (!data || !data.reportText) return;
    try {
      var blob = new Blob([data.reportText], { type: 'text/markdown;charset=utf-8' });
      var url = URL.createObjectURL(blob);
      var a = document.createElement('a');
      a.href = url;
      a.download = 'release-record-' + String(data.shortRunId || 'report').replace(/[^A-Za-z0-9_-]+/g, '-') + '.md';
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(function () { URL.revokeObjectURL(url); }, 30000);
    } catch (e) {
      setStatus('导出发布报告失败，可直接复制下方中文报告', true);
    }
  }

  async function loadReleaseRecord(manual) {
    var d = state.detail;
    if (!d || !detailFresh(d) || state.releaseBusy) return;
    var capturedGen = state.gen;
    var capturedViewKey = state.activeViewKey;
    var capturedRunKey = state.runKey;
    var pid = state.projectId;
    var rid = state.runId;
    var patchAtCheck = (d.gate && d.gate.patchSha256) || '';
    var reviewAtCheck = (d.gate && d.gate.reviewSha256) || '';
    var decCountAtCheck = (d.decisions || []).length;

    state.releaseBusy = true;
    state.sigs.release = '';
    state.sigs.summary = '';
    renderRelease(d);
    if (manual) {
      setStatus('正在执行只读发布状态核查（不创建分支或 PR，不改原记录）…', false);
    }
    try {
      var endpoint = '/api/external/projects/' + encodeURIComponent(pid) +
        '/runs/' + encodeURIComponent(rid) + '/release';
      var data = await api(endpoint);
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey || capturedRunKey !== state.runKey) {
        return;
      }
      state.release = {
        runKey: capturedRunKey,
        data: data,
        error: '',
        patchShaAtCheck: patchAtCheck,
        reviewShaAtCheck: reviewAtCheck,
        decisionCountAtCheck: decCountAtCheck
      };
      if (manual) {
        setStatus('只读发布核查完成：远端进度「' + (data.remoteProgressLabel || data.remoteProgress) + '」· ' + clock(), false);
      }
    } catch (e) {
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey || capturedRunKey !== state.runKey) {
        return;
      }
      var msg = (e && (e.detail || e.message)) || '只读发布记录查询失败';
      state.release = {
        runKey: capturedRunKey,
        data: null,
        error: msg,
        patchShaAtCheck: patchAtCheck,
        reviewShaAtCheck: reviewAtCheck,
        decisionCountAtCheck: decCountAtCheck
      };
      if (manual) {
        setStatus('只读发布核查失败：' + msg, true);
      }
    } finally {
      if (capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
        state.releaseBusy = false;
        state.sigs.release = '';
        state.sigs.summary = '';
        if (state.detail) {
          renderRelease(state.detail);
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      }
    }
  }

  function renderReleaseSummaryStrip(d) {
    if (!detailFresh(d)) return null;
    var snap = releaseSnapshotFor(d);
    var data = snap.data;

    var box = el('section', 'release-strip');
    box.id = 'releaseSummaryStrip';
    box.setAttribute('aria-label', '发布与远端状态速览（只读）');

    var head = el('div', 'release-strip-head');
    var titleWrap = el('div', 'release-strip-title-wrap');
    titleWrap.appendChild(el('strong', 'release-strip-title', '发布状态一览（只读）'));
    if (data) {
      titleWrap.appendChild(el('span', 'chip', data.routeLabel || data.route));
      if (data.targetRepo || data.targetBranch) {
        titleWrap.appendChild(el('span', 'pill is-mono',
          (data.targetRepo || '未登记仓库') + ' @ ' + (data.targetBranch || '未解析')));
      }
      if (snap.isStale) {
        titleWrap.appendChild(el('span', 'pill tone-quota', '工单已变化，请重新核对'));
      }
    }
    head.appendChild(titleWrap);

    var acts = el('div', 'release-strip-actions');
    var refreshBtn = el('button', 'btn-ghost is-xs', state.releaseBusy ? '核查中…' : '只读核对');
    refreshBtn.type = 'button';
    refreshBtn.disabled = !!state.releaseBusy;
    refreshBtn.addEventListener('click', function () { loadReleaseRecord(true); });
    acts.appendChild(refreshBtn);

    var detailBtn = el('a', 'jump', '查看证据与明细 ↓');
    detailBtn.href = '#release';
    acts.appendChild(detailBtn);
    head.appendChild(acts);
    box.appendChild(head);

    if (state.releaseBusy && !data) {
      box.appendChild(el('div', 'release-strip-note', '正在从本机 Hub 只读核对审批、本地合入、远端目标分支与 PR 状态…'));
      return box;
    }
    if (snap.rel && snap.rel.error && !data) {
      box.appendChild(el('div', 'release-strip-note is-error', '只读发布记录暂不可用：' + snap.rel.error));
      return box;
    }
    if (!data) {
      box.appendChild(el('div', 'release-strip-note', '点击「只读核对」查看审批、本地合入、远端进度、PR 状态及双轨证据来源。'));
      return box;
    }

    var pills = el('div', 'release-strip-pills');
    var v = data.verification || null;
    var hist = v && v.historicalIntegration ? v.historicalIntegration : null;
    var cont = v && v.currentContainment ? v.currentContainment : null;
    var deliv = v && v.deliveryEligibility ? v.deliveryEligibility : null;
    var srcs = v && v.sources ? v.sources : null;

    // 1. 是否已审批（独立）
    var ap = data.approval || {};
    var p1 = el('div', 'release-mini-cell');
    p1.appendChild(el('span', 'release-mini-k', '外部审批（独立）'));
    p1.appendChild(el('span', 'pill tone-' + releaseApprovalTone(ap.status), ap.statusLabel || ap.status || '未知'));
    pills.appendChild(p1);

    // 2. 历史合入事实（权威主线内容证据）
    var lm = data.localMerge || {};
    var p2 = el('div', 'release-mini-cell');
    p2.appendChild(el('span', 'release-mini-k', hist ? '历史合入事实' : '是否已本地合入'));
    if (hist) {
      p2.appendChild(el('span', 'pill tone-' + releaseHistoricalTone(hist.status),
        (hist.statusLabel || hist.status || '未核实') + (hist.commitShortSha ? (' · ' + hist.commitShortSha) : '')));
    } else {
      p2.appendChild(el('span', 'pill tone-' + releaseLocalTone(lm.status),
        (lm.statusLabel || lm.status || '未知') + (data.localCommitShort ? (' · ' + data.localCommitShort) : '')));
    }
    pills.appendChild(p2);

    // 3. 当前包含与后续变化（权威主线 / 隔离副本）
    if (cont) {
      var p2b = el('div', 'release-mini-cell');
      p2b.appendChild(el('span', 'release-mini-k', '当前包含（主线 / 副本）'));
      var contText = (cont.authoritativeStatusLabel || cont.authoritativeStatus || '未核实') +
        (cont.workbenchStatus && cont.workbenchStatus !== cont.authoritativeStatus
          ? (' / 副本：' + (cont.workbenchStatusLabel || cont.workbenchStatus))
          : '');
      p2b.appendChild(el('span', 'pill tone-' + releaseContainmentTone(cont.authoritativeStatus), contText));
      pills.appendChild(p2b);
    }

    // 4. 远端目标分支进度
    var p3 = el('div', 'release-mini-cell');
    p3.appendChild(el('span', 'release-mini-k', '远端实际发布'));
    p3.appendChild(el('span', 'pill tone-' + releaseRemoteTone(data.remoteProgress, data.remoteSuccess),
      data.remoteProgressLabel || data.remoteProgress || '未核实'));
    pills.appendChild(p3);

    // 5. 交付预检门槛 / PR 进展
    var pr = data.pullRequest || {};
    var p4 = el('div', 'release-mini-cell');
    if (pr.present && pr.number) {
      p4.appendChild(el('span', 'release-mini-k', 'PR 进度'));
      var prTone = pr.state === 'MERGED' && data.remoteSuccess ? 'done'
        : ((pr.state === 'OPEN' || pr.state === 'DRAFT') ? 'handoff'
          : (pr.state === 'CLOSED_UNMERGED' ? 'fail' : 'quota'));
      var prRow = el('span', 'release-mini-inline');
      prRow.appendChild(el('span', 'pill tone-' + prTone, '#' + num(pr.number) + ' · ' + (pr.stateLabel || pr.state)));
      if (isSafeGithubUrl(pr.url)) {
        var prLink = el('a', 'jump', 'GitHub ↗');
        prLink.href = pr.url;
        prLink.target = '_blank';
        prLink.rel = 'noopener noreferrer';
        prRow.appendChild(prLink);
      }
      p4.appendChild(prRow);
    } else if (deliv) {
      p4.appendChild(el('span', 'release-mini-k', '再次交付预检门槛'));
      p4.appendChild(el('span', 'pill tone-' + releaseDeliveryTone(deliv.status, deliv.allowRedelivery),
        deliv.statusLabel || deliv.status || '未放行'));
    } else {
      p4.appendChild(el('span', 'release-mini-k', 'PR 进度'));
      p4.appendChild(el('span', 'pill tone-archived', pr.stateLabel || '直推主线（无 PR）'));
    }
    pills.appendChild(p4);
    box.appendChild(pills);

    // 证据来源、核对时间与差异速览
    var ev = data.evidence || {};
    var locEv = ev.local || {};
    var remEv = ev.remote || {};
    var diffs = Array.isArray(ev.differences) ? ev.differences : [];
    var footBits = [];
    if (srcs) {
      var wbS = srcs.isolatedWorkbench;
      var auS = srcs.authoritativeMainline;
      var rmS = srcs.remoteReleaseTarget;
      if (wbS) {
        footBits.push('隔离副本：' + (wbS.branch || '—') + (wbS.headShortSha ? ('@' + wbS.headShortSha) : ''));
      }
      if (auS) {
        footBits.push('权威主线：' + (auS.configured
          ? ((auS.displayName || '权威主线') + (auS.branch ? (' ' + auS.branch) : '') + (auS.headShortSha ? ('@' + auS.headShortSha) : '') + ' · ' + (auS.statusLabel || auS.status))
          : '未配置独立来源'));
      }
      if (rmS) {
        footBits.push('远端目标：' + (rmS.configured
          ? ((rmS.repository || rmS.displayName || '远端') + (rmS.branch ? (':' + rmS.branch) : '') + ' · ' + (rmS.statusLabel || rmS.status))
          : '未配置'));
      }
      footBits.push('核对于 ' + (data.lastVerifiedAt ? shortTime(data.lastVerifiedAt) : '—'));
    } else {
      footBits = [
        '本地证据：' + (locEv.source || '本地 Git / 预检'),
        '远端核查：' + (remEv.statusLabel || remEv.status || '未核实') + (remEv.source ? ('（' + remEv.source + '）') : ''),
        '最后核对：' + (data.lastVerifiedAt ? shortTime(data.lastVerifiedAt) : '—')
      ];
    }
    box.appendChild(el('div', 'release-strip-foot', footBits.join(' · ')));

    if (diffs.length > 0) {
      box.appendChild(el('div', 'release-strip-diff',
        '证据差异（' + num(diffs.length) + ' 项）：' + diffs[0]));
    }
    return box;
  }

  function renderRelease(d) {
    var card = qs('release');
    if (!card) return;
    var body = card.querySelector('.body');
    var meta = qs('releaseMeta');
    if (!detailFresh(d)) {
      if (meta) { meta.textContent = '读取中…'; meta.className = 'drawer-meta'; }
      renderIfChanged('release', 'stale', body, function (node) {
        node.appendChild(el('p', 'empty', '正在读取工单状态…'));
      });
      return;
    }

    var snap = releaseSnapshotFor(d);
    var rel = snap.rel;
    var data = snap.data;
    var isStale = snap.isStale;

    if (meta) {
      meta.className = 'drawer-meta';
      if (state.releaseBusy) {
        meta.textContent = '正在执行只读核查（本地证据 + 远端状态）…';
        meta.className = 'drawer-meta tone-handoff';
      } else if (rel && rel.error) {
        meta.textContent = '核查失败 · 点击重试';
        meta.className = 'drawer-meta tone-fail';
      } else if (data) {
        var rTone = releaseRemoteTone(data.remoteProgress, data.remoteSuccess);
        meta.textContent = (isStale ? '旧快照已失效 · ' : '') +
          '远端：' + (data.remoteProgressLabel || data.remoteProgress) +
          ' · 本地：' + ((data.localMerge && data.localMerge.statusLabel) || '未知') +
          (data.lastVerifiedAt ? (' · 核对于 ' + shortTime(data.lastVerifiedAt)) : '');
        meta.className = 'drawer-meta tone-' + (isStale ? 'quota' : rTone);
      } else {
        meta.textContent = '待核对 · 直推主线 / PR 同源只读视图';
      }
    }

    var sig = JSON.stringify([
      state.releaseBusy,
      state.releaseReportOpen,
      isStale,
      rel ? [rel.error, data && data.checkedAt, data && data.lastVerifiedAt, data && data.remoteProgress, data && data.localCommit, releaseSummarySig(d)] : null,
      d.gate && d.gate.patchSha256,
      d.gate && d.gate.reviewSha256,
      (d.decisions || []).length
    ]);
    renderIfChanged('release', sig, body, function (node) {
      var bar = el('div', 'preflight-toolbar');
      var triggerBtn = el('button', 'btn-primary',
        state.releaseBusy ? '只读核查中…' : (data ? '重新核对发布状态（只读）' : '查询只读发布记录'));
      triggerBtn.type = 'button';
      triggerBtn.disabled = !!state.releaseBusy;
      triggerBtn.addEventListener('click', function () { loadReleaseRecord(true); });
      bar.appendChild(triggerBtn);

      if (data && data.reportText) {
        var copyBtn = el('button', 'btn-ghost', '复制同一份中文报告');
        copyBtn.type = 'button';
        copyBtn.addEventListener('click', function () { copyReleaseReportText(data.reportText); });
        bar.appendChild(copyBtn);

        var dlBtn = el('button', 'btn-ghost', '导出中文报告 (.md)');
        dlBtn.type = 'button';
        dlBtn.addEventListener('click', function () { downloadReleaseReportText(data); });
        bar.appendChild(dlBtn);
      }
      bar.appendChild(el('span', 'preflight-readonly-tag', '仅只读查询与核查 · 不建分支 / 不建 PR / 不推送 / 不发布 / 不改原记录'));
      node.appendChild(bar);

      if (rel && rel.error) {
        node.appendChild(el('p', 'warn', '只读发布记录查询未完成：' + rel.error));
      }

      if (!data) {
        node.appendChild(el('p', 'empty',
          '点击「查询只读发布记录」将从本机 Hub 获取与工作台同源的只读发布记录：分别核对外部审批、本地主线合入、登记目标范围内的远端进度、PR 状态与显式关联的内部发布回执。'));
        return;
      }

      if (isStale) {
        node.appendChild(el('div', 'preflight-stale-banner',
          '检测到工单补丁、复核或审批决定已发生变化，下方旧发布记录快照已失效，请点击「重新核对发布状态（只读）」刷新。'));
      }

      // 多维解耦状态卡片：审批 | 历史合入事实 | 后续变化与当前包含 | 远端实际发布 | 再次交付预检门槛 | PR 进展
      var ap = data.approval || {};
      var lm = data.localMerge || {};
      var pr = data.pullRequest || {};
      var ev = data.evidence || {};
      var locEv = ev.local || {};
      var remEv = ev.remote || {};
      var assoc = data.association || {};
      var diffs = Array.isArray(ev.differences) ? ev.differences : [];
      var ver = data.verification || null;
      var hist = ver && ver.historicalIntegration ? ver.historicalIntegration : null;
      var sub = ver && ver.subsequentChange ? ver.subsequentChange : null;
      var cont = ver && ver.currentContainment ? ver.currentContainment : null;
      var deliv = ver && ver.deliveryEligibility ? ver.deliveryEligibility : null;
      var srcs = ver && ver.sources ? ver.sources : null;

      var kpiGrid = el('div', 'release-kpi-grid' + (ver ? ' is-six' : ''));

      var kAp = el('div', 'release-kpi tone-' + releaseApprovalTone(ap.status));
      kAp.appendChild(el('div', 'release-kpi-k', '外部审批（独立）'));
      kAp.appendChild(el('div', 'release-kpi-v', ap.statusLabel || ap.status || '未知'));
      kAp.appendChild(el('div', 'release-kpi-sub', ap.detail || ''));
      kAp.appendChild(el('div', 'release-kpi-notice', ap.independenceNotice || '审批通过并不代表发布完成。'));
      kpiGrid.appendChild(kAp);

      if (hist) {
        var kHist = el('div', 'release-kpi tone-' + releaseHistoricalTone(hist.status));
        kHist.appendChild(el('div', 'release-kpi-k', '1. 历史合入事实（内容证据）'));
        kHist.appendChild(el('div', 'release-kpi-v', hist.statusLabel || hist.status || '未核实'));
        var histMeta = [];
        if (hist.commitShortSha) histMeta.push('合入提交 ' + hist.commitShortSha + (hist.parentShortSha ? ('（父 ' + hist.parentShortSha + '）') : ''));
        if (hist.totalFilesCount > 0) histMeta.push('文件 ' + num(hist.matchedFilesCount || 0) + '/' + num(hist.totalFilesCount));
        if (hist.reasonCode && hist.reasonCode !== 'OK') histMeta.push('原因码 ' + hist.reasonCode);
        kHist.appendChild(el('div', 'release-kpi-sub',
          (histMeta.length ? (histMeta.join(' · ') + ' — ') : '') + (hist.detail || '')));
        kpiGrid.appendChild(kHist);

        var kCont = el('div', 'release-kpi tone-' + releaseContainmentTone(cont ? cont.authoritativeStatus : 'UNVERIFIED'));
        kCont.appendChild(el('div', 'release-kpi-k', '2. 后续变化与当前包含'));
        kCont.appendChild(el('div', 'release-kpi-v',
          (sub ? (sub.statusLabel || sub.status) : '未核实') + ' · 主线' + (cont ? (cont.authoritativeStatusLabel || cont.authoritativeStatus) : '未核实')));
        var contLines = [];
        if (cont && cont.authoritativeDetail) contLines.push('权威主线：' + cont.authoritativeDetail);
        if (cont && cont.workbenchDetail) contLines.push('隔离副本：' + (cont.workbenchStatusLabel || '') + ' — ' + cont.workbenchDetail);
        kCont.appendChild(el('div', 'release-kpi-sub', contLines.join('；')));
        kpiGrid.appendChild(kCont);
      } else {
        var kLoc = el('div', 'release-kpi tone-' + releaseLocalTone(lm.status));
        kLoc.appendChild(el('div', 'release-kpi-k', '2. 是否已本地合入'));
        kLoc.appendChild(el('div', 'release-kpi-v', lm.statusLabel || lm.status || '未知'));
        kLoc.appendChild(el('div', 'release-kpi-sub',
          (data.localCommitShort ? ('本地提交：' + data.localCommitShort + ' · ') : '') + (lm.detail || '')));
        kpiGrid.appendChild(kLoc);
      }

      var kRem = el('div', 'release-kpi tone-' + releaseRemoteTone(data.remoteProgress, data.remoteSuccess));
      kRem.appendChild(el('div', 'release-kpi-k', hist ? '3. 远端目标分支实际发布' : '3. 远端目标分支进度'));
      kRem.appendChild(el('div', 'release-kpi-v', data.remoteProgressLabel || data.remoteProgress || '未核实'));
      kRem.appendChild(el('div', 'release-kpi-sub', remEv.summary || ''));
      kpiGrid.appendChild(kRem);

      if (deliv) {
        var kDeliv = el('div', 'release-kpi tone-' + releaseDeliveryTone(deliv.status, deliv.allowRedelivery));
        kDeliv.appendChild(el('div', 'release-kpi-k', '4. 再次交付预检许可（严格门槛）'));
        kDeliv.appendChild(el('div', 'release-kpi-v', deliv.statusLabel || deliv.status || '未放行'));
        kDeliv.appendChild(el('div', 'release-kpi-sub', deliv.detail || ''));
        kDeliv.appendChild(el('div', 'release-kpi-notice', '历史合入结果绝不解锁旧补丁或降低交付门槛。'));
        kpiGrid.appendChild(kDeliv);
      }

      var prTone = pr.present
        ? (pr.state === 'MERGED' && data.remoteSuccess ? 'done'
          : ((pr.state === 'OPEN' || pr.state === 'DRAFT') ? 'handoff'
            : (pr.state === 'CLOSED_UNMERGED' ? 'fail' : 'quota')))
        : 'archived';
      var kPr = el('div', 'release-kpi tone-' + prTone);
      kPr.appendChild(el('div', 'release-kpi-k', hist ? '5. PR 进展' : '4. PR 进展'));
      kPr.appendChild(el('div', 'release-kpi-v',
        pr.present && pr.number ? ('#' + num(pr.number) + ' · ' + (pr.stateLabel || pr.state)) : (pr.stateLabel || '直推主线（无 PR）')));
      kPr.appendChild(el('div', 'release-kpi-sub', pr.detail || ''));
      if (pr.present && isSafeGithubUrl(pr.url)) {
        var prA = el('a', 'jump', '打开可核实 PR 链接 ↗');
        prA.href = pr.url;
        prA.target = '_blank';
        prA.rel = 'noopener noreferrer';
        kPr.appendChild(prA);
      }
      kpiGrid.appendChild(kPr);
      node.appendChild(kpiGrid);

      // 三源只读核验来源与观测时间表（脱敏逻辑标识，不含本机路径或凭据）
      if (srcs) {
        node.appendChild(el('h3', null, '三源只读核验来源与观测时间（隔离副本 / 权威主线 / 远端目标）'));
        var sWrap = el('div', 'table-wrap');
        var sTable = el('table');
        var sHead = el('thead');
        var sHr = el('tr');
        ['核验通道', '逻辑来源名', '仓库 / 分支', '观测 HEAD', '观测时间', '状态 / 原因码'].forEach(function (h) {
          var th = el('th', null, h);
          th.scope = 'col';
          sHr.appendChild(th);
        });
        sHead.appendChild(sHr);
        sTable.appendChild(sHead);
        var sBody = el('tbody');
        var sourceRows = [
          ['隔离工作副本', srcs.isolatedWorkbench],
          ['权威只读主线', srcs.authoritativeMainline],
          ['远端发布目标', srcs.remoteReleaseTarget]
        ];
        for (var si = 0; si < sourceRows.length; si += 1) {
          var sLabel = sourceRows[si][0];
          var sm = sourceRows[si][1];
          if (!sm) continue;
          var str = el('tr');
          var std0 = el('td', null, sLabel);
          std0.setAttribute('data-label', '核验通道');
          var std1 = el('td', null, (sm.displayName || '—') + (sm.sourceType ? ('（' + sm.sourceType + '）') : ''));
          std1.setAttribute('data-label', '逻辑来源名');
          var std2 = el('td', 'mono-cell', (sm.repository ? (sm.repository + ' @ ') : '') + (sm.branch || '—'));
          std2.setAttribute('data-label', '仓库 / 分支');
          var std3 = el('td', 'mono-cell', sm.headShortSha || '—');
          std3.setAttribute('data-label', '观测 HEAD');
          var std4 = el('td', null, sm.observedAt ? timeOf(sm.observedAt) : '—');
          std4.setAttribute('data-label', '观测时间');
          var std5 = el('td');
          std5.setAttribute('data-label', '状态 / 原因码');
          std5.appendChild(el('span', 'pill tone-' + releaseSourceTone(sm.status, sm.stale),
            (sm.statusLabel || sm.status || '未知') + (sm.reasonCode && sm.reasonCode !== 'OK' ? (' · ' + sm.reasonCode) : '')));
          if (sm.detail) {
            std5.appendChild(el('div', 'release-src-detail', sm.detail));
          }
          str.appendChild(std0);
          str.appendChild(std1);
          str.appendChild(std2);
          str.appendChild(std3);
          str.appendChild(std4);
          str.appendChild(std5);
          sBody.appendChild(str);
        }
        sTable.appendChild(sBody);
        sWrap.appendChild(sTable);
        node.appendChild(sWrap);
      }

      // 若存在后续触及共享文件的提交，只读列出作为事实参考
      if (sub && Array.isArray(sub.laterCommits) && sub.laterCommits.length > 0) {
        node.appendChild(el('h3', null, '合入后触及共享文件的后续提交（只读事实参考 · 共 ' + num(sub.laterCommits.length) + ' 笔）'));
        node.appendChild(table(
          ['后续提交', '提交时间', '提交说明', '触及共享文件'],
          sub.laterCommits.map(function (lc) {
            return [
              lc.shortSha || short(lc.sha),
              lc.committedAt ? shortTime(lc.committedAt) : '—',
              lc.subject || '—',
              (lc.files && lc.files.length) ? lc.files.join('、') : '—'
            ];
          })
        ));
      }

      // 路线与目标详情
      var targetPairs = [
        ['发布路线', (data.routeLabel || data.route) + '（' + (data.route || 'UNKNOWN') + '）'],
        ['目标仓库', data.targetRepo || '未登记单一 GitHub 仓库'],
        ['目标分支', data.targetBranch || '未解析'],
        ['本地提交', data.localCommit ? (data.localCommitShort + '（' + data.localCommit + '）') : '无'],
        ['远端目标 HEAD', remEv.remoteTargetHeadSha ? (short(remEv.remoteTargetHeadSha) + '（' + remEv.remoteTargetHeadSha + '）') : '未获取'],
        ['最后核对时间', data.lastVerifiedAt ? (timeOf(data.lastVerifiedAt) + ' 北京时间') : '—']
      ];
      if (pr.present && pr.mergeCommit) {
        targetPairs.push(['PR 合入提交', short(pr.mergeCommit) + '（' + pr.mergeCommit + '）']);
      }
      node.appendChild(dl(targetPairs));

      // 差异醒目提示
      if (diffs.length > 0) {
        var diffBox = el('div', 'release-diff-box');
        diffBox.appendChild(el('strong', null, '本地证据与远端证据差异（共 ' + num(diffs.length) + ' 项 · 绝不以本地推断远端）'));
        var diffUl = el('ul', 'problems');
        for (var di = 0; di < diffs.length; di += 1) {
          diffUl.appendChild(el('li', null, diffs[di]));
        }
        diffBox.appendChild(diffUl);
        node.appendChild(diffBox);
      }

      if (Array.isArray(data.warnings) && data.warnings.length > 0) {
        for (var wi = 0; wi < data.warnings.length; wi += 1) {
          node.appendChild(el('p', 'warn', data.warnings[wi]));
        }
      }

      // 四元组显式关联面板
      node.appendChild(el('h3', null, '内部开发发布回执显式关联（四元组校验）'));
      var assocCard = el('div', 'release-assoc-card');
      var assocTop = el('div', 'release-assoc-top');
      assocTop.appendChild(el('span', 'pill tone-' + releaseAssocTone(assoc.status), assoc.statusLabel || assoc.status || '未关联'));
      assocTop.appendChild(el('span', 'chip', '项目：' + (assoc.projectMatched ? '匹配' : '未匹配')));
      assocTop.appendChild(el('span', 'chip', '工单：' + (assoc.ticketMatched ? '匹配' : '未匹配')));
      assocTop.appendChild(el('span', 'chip', '精确版本：' + (assoc.versionMatched ? '匹配' : '未匹配')));
      assocTop.appendChild(el('span', 'chip', '目标校验来源：' + (assoc.targetSourceMatched ? '匹配' : '未匹配')));
      if (assoc.receiptRef) {
        assocTop.appendChild(el('span', 'pill is-mono', assoc.receiptRef));
      }
      assocCard.appendChild(assocTop);
      assocCard.appendChild(el('p', 'release-assoc-reason', assoc.reason || ''));
      node.appendChild(assocCard);

      // 双轨证据面板：本地证据 vs 远端只读核查证据
      node.appendChild(el('h3', null, '证据来源（本地证据与远端核查分离展示）'));
      var evGrid = el('div', 'release-evidence-grid');

      var locCard = el('div', 'release-ev-card');
      var locHead = el('div', 'release-ev-head');
      locHead.appendChild(el('strong', null, '本地证据'));
      locHead.appendChild(el('span', 'chip', locEv.observedAt ? ('观测于 ' + shortTime(locEv.observedAt)) : '未观测'));
      locCard.appendChild(locHead);
      locCard.appendChild(el('div', 'release-ev-source', '来源：' + (locEv.source || '—')));
      locCard.appendChild(el('p', 'release-ev-summary', locEv.summary || ''));
      if (Array.isArray(locEv.facts) && locEv.facts.length > 0) {
        var locUl = el('ul', 'release-ev-facts');
        for (var lf = 0; lf < locEv.facts.length; lf += 1) {
          locUl.appendChild(el('li', null, locEv.facts[lf]));
        }
        locCard.appendChild(locUl);
      }
      evGrid.appendChild(locCard);

      var remCard = el('div', 'release-ev-card');
      var remHead = el('div', 'release-ev-head');
      remHead.appendChild(el('strong', null, '远端只读核查证据'));
      remHead.appendChild(el('span', 'pill tone-' + releaseCheckTone(remEv.status), remEv.statusLabel || remEv.status || '未核实'));
      remCard.appendChild(remHead);
      remCard.appendChild(el('div', 'release-ev-source',
        '来源：' + (remEv.source || '—') + (remEv.lastVerifiedAt ? (' · 核对于 ' + timeOf(remEv.lastVerifiedAt)) : '')));
      remCard.appendChild(el('p', 'release-ev-summary', remEv.summary || ''));
      if (remEv.failureReason) {
        remCard.appendChild(el('p', 'warn', '无法核查/受限原因：' + remEv.failureReason));
      }
      if (Array.isArray(remEv.facts) && remEv.facts.length > 0) {
        var remUl = el('ul', 'release-ev-facts');
        for (var rf = 0; rf < remEv.facts.length; rf += 1) {
          remUl.appendChild(el('li', null, remEv.facts[rf]));
        }
        remCard.appendChild(remUl);
      }
      evGrid.appendChild(remCard);
      node.appendChild(evGrid);

      // 逐提交远端核实表（区分已核实历史合入提交的远端实际状态）
      var checks = Array.isArray(remEv.commitChecks) ? remEv.commitChecks : [];
      if (checks.length > 0) {
        node.appendChild(el('h3', null, '已核实合入提交的远端核实明细（共 ' + num(checks.length) + ' 笔）'));
        var cWrap = el('div', 'table-wrap');
        var cTable = el('table');
        var cHead = el('thead');
        var cHr = el('tr');
        ['本地提交', '提交说明', '远端核实结论', '可核实链接', '核查说明'].forEach(function (h) {
          var th = el('th', null, h);
          th.scope = 'col';
          cHr.appendChild(th);
        });
        cHead.appendChild(cHr);
        cTable.appendChild(cHead);
        var cBody = el('tbody');
        for (var ci = 0; ci < checks.length; ci += 1) {
          var ck = checks[ci];
          var ctr = el('tr');
          var td0 = el('td', 'mono-cell', ck.shortSha || short(ck.sha));
          td0.setAttribute('data-label', '本地提交');
          var td1 = el('td', null, ck.subject || '—');
          td1.setAttribute('data-label', '提交说明');
          var td2 = el('td');
          td2.setAttribute('data-label', '远端核实结论');
          td2.appendChild(el('span', 'pill tone-' + releaseRemoteTone(ck.status, ck.verifiedOnRemoteTarget),
            ck.statusLabel || ck.status));
          var td3 = el('td');
          td3.setAttribute('data-label', '可核实链接');
          if (isSafeGithubUrl(ck.commitUrl)) {
            var ca = el('a', 'jump', 'GitHub Commit ↗');
            ca.href = ck.commitUrl;
            ca.target = '_blank';
            ca.rel = 'noopener noreferrer';
            td3.appendChild(ca);
          } else {
            td3.textContent = '—';
          }
          var td4 = el('td', null, ck.detail || '');
          td4.setAttribute('data-label', '核查说明');
          ctr.appendChild(td0);
          ctr.appendChild(td1);
          ctr.appendChild(td2);
          ctr.appendChild(td3);
          ctr.appendChild(td4);
          cBody.appendChild(ctr);
        }
        cTable.appendChild(cBody);
        cWrap.appendChild(cTable);
        node.appendChild(cWrap);
      }

      node.appendChild(el('p', 'preflight-readonly-note', data.readOnlyStatement || ''));

      var relRepDet = el('details', 'fold preflight-report-fold');
      relRepDet.open = !!state.releaseReportOpen;
      relRepDet.appendChild(el('summary', null, '完整中文发布报告（与本机 Hub 单一事实源完全一致）'));
      relRepDet.addEventListener('toggle', function () { state.releaseReportOpen = relRepDet.open; });
      relRepDet.appendChild(el('pre', 'text preflight-report', data.reportText || ''));
      node.appendChild(relRepDet);
    });
  }
  // ---------- 审批 ----------

  function showDialog() {
    var dlg = qs('confirm');
    if (dlg.showModal) dlg.showModal();
    else dlg.setAttribute('open', '');
  }

  function closeConfirm() {
    var dlg = qs('confirm');
    state.frozen = null; // 关闭即作废，提交必须重新发起确认
    if (!dlg) return;
    if (qs('confirmSubmit')) qs('confirmSubmit').disabled = false;
    if (dlg.close && dlg.open) dlg.close();
    else dlg.removeAttribute('open');
  }

  function openConfirm(decision) {
    var d = state.detail;
    if (!d || !detailFresh(d)) return; // 切换期间或旧状态一律不许发起确认
    var info = describeTargetIdentity(d);
    if (!d.gate || !d.gate.ready || currentDecision(d) || info.explicitHumanRejected || info.integrityCode) return;
    var dlg = qs('confirm');
    if (dlg.open) return; // 已有确认弹窗时不叠加，避免误批
    // 冻结确认时的切换代次、视图键、项目、运行与两项完整摘要：提交只针对这一版。
    state.frozen = {
      gen: state.gen,
      viewKey: state.activeViewKey,
      projectId: state.projectId,
      runId: state.runId,
      decision: decision,
      patchSha256: d.gate.patchSha256,
      reviewSha256: d.gate.reviewSha256,
      title: info.title
    };
    qs('confirmTitle').textContent = decision === 'approve' ? '确认同意该工单补丁' : '确认驳回该工单补丁';
    var targetEl = qs('confirmTarget');
    if (targetEl) {
      clear(targetEl);
      var rows = [
        ['审批操作', decision === 'approve' ? '同意（approve）' : '驳回（reject）'],
        ['任务标题', info.title],
        ['所属项目', info.projectLabel],
        ['短工单号', info.shortRunId + (info.runId ? '（完整：' + info.runId + '）' : '')],
        ['对应版本', info.revisionLabel + (info.baseline ? (' · 基线 ' + short(info.baseline)) : '')],
        ['差异文件数', num(info.diffFileCount) + ' 个文件 · ' + info.changeScope],
        ['补丁摘要', info.patchSummary],
        ['补丁校验', d.gate.patchSha256],
        ['复核版本与覆盖', info.reviewText + ' · ' + info.reviewCoverage + ' · ' + d.gate.reviewSha256]
      ];
      for (var i = 0; i < rows.length; i += 1) {
        targetEl.appendChild(el('dt', null, rows[i][0]));
        targetEl.appendChild(el('dd', null, rows[i][1]));
      }
    }
    qs('confirmSummary').textContent = d.gate.summary || '';
    qs('confirmNote').value = '';
    qs('confirmAck').checked = false;
    qs('confirmError').textContent = '';
    qs('confirmSubmit').disabled = false;
    showDialog();
  }

  function checkFrozen(d) {
    var f = state.frozen;
    if (!f) return;
    var dlg = qs('confirm');
    if (f.gen !== state.gen || f.viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
      state.frozen = null;
      closeConfirm();
      setStatus('视图或目标工单已切换，审批弹窗已关闭', true);
      return;
    }
    var g = (d && d.gate) || {};
    if (!detailFresh(d) ||
        f.projectId !== state.projectId || f.runId !== state.runId ||
        f.patchSha256 !== g.patchSha256 || f.reviewSha256 !== g.reviewSha256 || !g.ready || currentDecision(d)) {
      state.frozen = null;
      if (dlg && dlg.open) {
        qs('confirmSubmit').disabled = true;
        qs('confirmError').textContent = '后台刷新检测到补丁、复核或审批状态已变化，已锁定当前弹窗禁止提交。请点击「取消」关闭并重新核对最新状态。';
      } else {
        closeConfirm();
      }
      setStatus('补丁、复核或决定状态已变化，已阻止旧版本提交，请重新核对', true);
    }
  }

  async function submitDecision() {
    var f = state.frozen;
    if (!f) {
      qs('confirmError').textContent = '确认信息已失效，请取消关闭后重新核对最新状态';
      return;
    }
    var d = state.detail;
    var g = (d && d.gate) || {};
    if (f.gen !== state.gen || f.viewKey !== state.activeViewKey || !detailFresh(d) || !g.ready || currentDecision(d) ||
        f.projectId !== state.projectId || f.runId !== state.runId ||
        f.patchSha256 !== g.patchSha256 || f.reviewSha256 !== g.reviewSha256) {
      state.frozen = null;
      qs('confirmSubmit').disabled = true;
      qs('confirmError').textContent = '任务、补丁、复核或决定状态已变化，已阻止旧版本提交。请取消关闭后重新核对。';
      setStatus('任务、补丁、复核或决定状态已变化，请重新核对后再提交', true);
      return;
    }
    if (!qs('confirmAck').checked) {
      qs('confirmError').textContent = '请先勾选“我已核对上面的项目、工单号、补丁摘要与代码改动”';
      return;
    }
    var submit = qs('confirmSubmit');
    submit.disabled = true;
    var capturedGen = f.gen;
    var capturedViewKey = f.viewKey;
    try {
      var base = '/api/external/projects/' + encodeURIComponent(f.projectId) + '/runs/' + encodeURIComponent(f.runId);
      var saved = await api(base + '/decisions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          decision: f.decision,
          note: qs('confirmNote').value,
          patchSha256: f.patchSha256,
          reviewSha256: f.reviewSha256,
          acknowledged: true
        })
      });
      state.frozen = null;
      closeConfirm();
      if (capturedGen === state.gen && capturedViewKey === state.activeViewKey &&
          saved && detailFresh(d) && g.patchSha256 === f.patchSha256 && g.reviewSha256 === f.reviewSha256) {
        d.decisions = (d.decisions || []).concat(saved);
        d.run = d.run || {};
        d.run.state = saved.decision === 'approve' ? 'approved' : 'rejected';
        render(d);
        setStatus('已记录决定（' + (saved.decision === 'approve' ? '同意' : '驳回') + ' · 工单 ' + short(f.runId) + '）', false);
        await loadDetail(true);
      }
    } catch (e) {
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey) return;
      if (e.status === 409 || e.status === 403 || e.status === 404) {
        state.frozen = null;
        submit.disabled = true;
        qs('confirmError').textContent = '提交被服务端拒绝：' + (e.detail || e.message) + '。请取消关闭弹窗并重新核对最新状态。';
        loadDetail(true);
      } else {
        qs('confirmError').textContent = '提交失败：' + (e.detail || e.message);
      }
    } finally {
      if (state.frozen && capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
        submit.disabled = false;
      }
    }
  }

  // ---------- SH-04 统一中断恢复操作与单阶段风险确认 ----------

  function showRecoveryDialog() {
    var dlg = qs('recoveryConfirmDialog');
    if (!dlg) return;
    if (dlg.showModal) dlg.showModal();
    else dlg.setAttribute('open', '');
  }

  function closeRecoveryConfirm() {
    var dlg = qs('recoveryConfirmDialog');
    state.recoveryFrozen = null;
    if (!dlg) return;
    if (qs('recoveryConfirmSubmit')) qs('recoveryConfirmSubmit').disabled = false;
    if (dlg.close && dlg.open) dlg.close();
    else dlg.removeAttribute('open');
  }

  function openRecoveryConfirm(d) {
    if (!d || !detailFresh(d) || state.recoveryBusy) return;
    var r = d.recovery;
    if (!r || !r.visible || r.completed || r.readOnlyProject || r.processAlive) return;
    if (!Array.isArray(r.allowedActions) || r.allowedActions.indexOf('RETRY_STAGE') < 0) return;
    var dlg = qs('recoveryConfirmDialog');
    if (!dlg || dlg.open) return;

    state.recoveryFrozen = {
      gen: state.gen,
      viewKey: state.activeViewKey,
      projectId: state.projectId,
      runId: state.runId,
      stage: r.stage || '',
      attemptNo: r.attemptNo || 0,
      attemptId: r.attemptId || '',
      recoveryCategory: r.recoveryCategory || '',
      pauseId: r.pauseId || ''
    };

    var info = describeTargetIdentity(d);
    qs('recoveryConfirmTitle').textContent = '确认仅重试「' + label(STAGE_LABEL, r.stage) + '」阶段（可能再次计费）';
    var targetEl = qs('recoveryConfirmTarget');
    if (targetEl) {
      clear(targetEl);
      var rows = [
        ['所属项目', info.projectLabel],
        ['工单号', info.shortRunId + (info.runId ? '（完整：' + info.runId + '）' : '')],
        ['目标阶段', label(STAGE_LABEL, r.stage) + '（尝试 #' + num(r.attemptNo || 0) + '）'],
        ['中断分类', r.categoryLabel || r.recoveryCategory],
        ['简短原因', r.shortReason || '-'],
        ['脱敏证据定位', (r.evidence && r.evidence.safeLocation) || '-'],
        ['计费风险', r.billingRiskLabel || '可能再次消耗额度']
      ];
      for (var i = 0; i < rows.length; i += 1) {
        targetEl.appendChild(el('dt', null, rows[i][0]));
        targetEl.appendChild(el('dd', null, rows[i][1]));
      }
    }
    var warnText = r.recoveryCategory === 'DISPATCHED_NO_TERMINAL'
      ? '高风险提示：原调用未见终态，可能已在供应商侧执行并计费；继续重试将发起全新模型调用并可能再次消耗额度，系统无法提供供应商侧不重复计费保证。'
      : (r.neonOnlyRoute && r.recoveryCategory === 'QUOTA_EXHAUSTED'
        ? '全 Neon 路线提示：不会切换其他模型；请先确认额度已恢复。继续重试可能再次消耗额度，系统无法提供供应商侧不重复计费保证。'
        : '风险提示：本次操作将仅针对当前单个失败阶段发起新的模型调用，可能再次消耗额度；系统无法提供供应商侧不重复计费保证。');
    qs('recoveryConfirmWarn').textContent = warnText;
    qs('recoveryConfirmAck').checked = false;
    qs('recoveryConfirmError').textContent = '';
    qs('recoveryConfirmSubmit').disabled = false;
    showRecoveryDialog();
  }

  function checkRecoveryFrozen(d) {
    var f = state.recoveryFrozen;
    if (!f) return;
    var dlg = qs('recoveryConfirmDialog');
    if (f.gen !== state.gen || f.viewKey !== state.activeViewKey || state.viewMode !== 'detail') {
      closeRecoveryConfirm();
      return;
    }
    var r = (d && d.recovery) || null;
    var stillValid = !!(detailFresh(d) && r && r.visible && !r.completed && !r.readOnlyProject && !r.processAlive &&
      f.projectId === state.projectId && f.runId === state.runId &&
      f.stage === (r.stage || '') &&
      f.attemptNo === (r.attemptNo || 0) &&
      f.attemptId === (r.attemptId || '') &&
      f.recoveryCategory === (r.recoveryCategory || '') &&
      f.pauseId === (r.pauseId || '') &&
      Array.isArray(r.allowedActions) && r.allowedActions.indexOf('RETRY_STAGE') >= 0);
    if (!stillValid) {
      state.recoveryFrozen = null;
      if (dlg && dlg.open) {
        qs('recoveryConfirmSubmit').disabled = true;
        qs('recoveryConfirmError').textContent = '后台刷新检测到阶段、尝试号或中断状态已变化，已锁定弹窗禁止提交。请点击「取消」关闭并重新核对最新诊断。';
      } else {
        closeRecoveryConfirm();
      }
    }
  }

  async function submitRecoveryAction(action, d, confirmed) {
    if (!d || !detailFresh(d) || state.recoveryBusy) return;
    var r = d.recovery;
    if (!r || !r.visible || r.completed || r.readOnlyProject) return;
    var capturedGen = state.gen;
    var capturedViewKey = state.activeViewKey;
    var capturedRunKey = state.runKey;
    state.recoveryBusy = true;
    state.recoveryFeedback = null;
    state.sigs.summary = '';
    renderSummary(d, state.aggregate, aggregateEventList(d, state.aggregate));
    setStatus(action === 'PROBE' ? '正在只读回查原会话（不调用模型）…' :
      (action === 'RECONCILE' ? '正在补读原生终态并收口（不调用模型）…' : '正在提交单阶段重试请求…'), false);
    try {
      var endpoint = '/api/external/projects/' + encodeURIComponent(state.projectId) +
        '/runs/' + encodeURIComponent(state.runId) + '/recovery';
      var res = await api(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          action: action,
          stage: r.stage,
          expectedAttemptNo: r.attemptNo,
          expectedAttemptId: r.attemptId || '',
          expectedCategory: r.recoveryCategory || '',
          expectedPauseId: r.pauseId || '',
          billingRiskConfirmed: confirmed === true
        })
      });
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey) return;
      state.recoveryFeedback = {
        runKey: capturedRunKey,
        isError: false,
        text: (res && res.message) || '恢复操作已完成。'
      };
      setStatus(state.recoveryFeedback.text, false);
      await loadDetail(true);
    } catch (e) {
      if (capturedGen !== state.gen || capturedViewKey !== state.activeViewKey) return;
      state.recoveryFeedback = {
        runKey: capturedRunKey,
        isError: true,
        text: '操作被拒绝或失败：' + (e.detail || e.message)
      };
      setStatus(state.recoveryFeedback.text, true);
      if (e.status === 409 || e.status === 403) {
        await loadDetail(true);
      }
    } finally {
      if (capturedGen === state.gen && capturedViewKey === state.activeViewKey) {
        state.recoveryBusy = false;
        if (state.detail) {
          state.sigs.summary = '';
          renderSummary(state.detail, state.aggregate, aggregateEventList(state.detail, state.aggregate));
        }
      }
    }
  }

  async function submitConfirmedStageRetry() {
    var f = state.recoveryFrozen;
    if (!f) {
      qs('recoveryConfirmError').textContent = '确认信息已失效，请取消关闭后重新核对最新状态';
      return;
    }
    var d = state.detail;
    var r = (d && d.recovery) || null;
    if (f.gen !== state.gen || f.viewKey !== state.activeViewKey || !detailFresh(d) || !r ||
        f.stage !== (r.stage || '') || f.attemptNo !== (r.attemptNo || 0) ||
        f.attemptId !== (r.attemptId || '') || f.recoveryCategory !== (r.recoveryCategory || '') ||
        f.pauseId !== (r.pauseId || '')) {
      state.recoveryFrozen = null;
      qs('recoveryConfirmSubmit').disabled = true;
      qs('recoveryConfirmError').textContent = '工单阶段或尝试号已变化，已阻止旧版本重试。请关闭后重新核对。';
      return;
    }
    if (!qs('recoveryConfirmAck').checked) {
      qs('recoveryConfirmError').textContent = '请先勾选确认计费风险与单阶段重试说明';
      return;
    }
    var submit = qs('recoveryConfirmSubmit');
    submit.disabled = true;
    closeRecoveryConfirm();
    await submitRecoveryAction('RETRY_STAGE', d, true);
  }

  // ---------- 启动 ----------

  function bind() {
    if (state.bound) return;
    state.bound = true;
    var backInbox = qs('backToInbox');
    if (backInbox) {
      backInbox.addEventListener('click', function (e) {
        if (!isPlainClick(e)) return;
        e.preventDefault();
        navigateToInbox('', 'all', '', false);
      });
    }
    qs('project').addEventListener('change', function () {
      var nextProject = qs('project').value || '';
      if (nextProject === state.projectId) return;
      // 跨项目切换先回到该项目收件箱，由人明确点选工单，绝不自动跳到第一条工单。
      navigateToInbox(nextProject, 'all', '', false);
    });
    qs('run').addEventListener('change', function () {
      var nextRun = qs('run').value || '';
      if (!nextRun || !state.projectId || nextRun === state.runId) return;
      navigateToDetail(state.projectId, nextRun, '', false);
    });
    qs('refresh').addEventListener('click', function () {
      if (state.viewMode === 'inbox') loadInbox(true);
      else if (state.viewMode === 'detail') {
        loadDetail(false);
        loadReleaseRecord(true);
      }
    });
    qs('sortToggle').addEventListener('click', function () {
      state.sortOrder = state.sortOrder === 'asc' ? 'desc' : 'asc';
      persistRunUiState();
      if (state.detail) render(state.detail, state.aggregate);
    });
    qs('jumpLatest').addEventListener('click', function () {
      state.pendingNewCount = 0;
      state.pendingNewCalls = 0;
      renderTimelineNewNotice();
      var list = qs('flowSteps');
      var target = state.sortOrder === 'asc' ? list.lastElementChild : list.firstElementChild;
      if (!target) return;
      try {
        target.scrollIntoView({ behavior: 'smooth', block: 'center' });
      } catch (e) {
        target.scrollIntoView();
      }
      target.classList.add('is-flash');
      setTimeout(function () { target.classList.remove('is-flash'); }, 1200);
    });
    qs('typeFilter').addEventListener('change', function () {
      state.typeFilter = qs('typeFilter').value;
      state.rawLimit = RAW_PAGE_SIZE;
      state.rawSig = '';
      paintEvents();
    });
    qs('stageFilter').addEventListener('change', function () {
      state.stageFilter = qs('stageFilter').value;
      state.rawLimit = RAW_PAGE_SIZE;
      state.rawSig = '';
      paintEvents();
    });
    qs('agentFilter').addEventListener('change', function () {
      state.agentFilter = qs('agentFilter').value;
      state.rawLimit = RAW_PAGE_SIZE;
      state.rawSig = '';
      paintEvents();
    });
    var drawers = document.querySelectorAll('details.section-details');
    for (var i = 0; i < drawers.length; i += 1) {
      (function (det) {
        det.addEventListener('toggle', function () {
          var sec = det.getAttribute('data-section');
          if (sec) {
            state.openSections[sec] = det.open;
            persistRunUiState();
          }
        });
      })(drawers[i]);
    }
    var rawDrawer = qs('rawEventsDrawer');
    if (rawDrawer) {
      rawDrawer.addEventListener('toggle', function () {
        state.expanded.__rawDrawer = rawDrawer.open;
        persistRunUiState();
        state.rawSig = '';
        paintEvents();
      });
    }
    document.addEventListener('click', function (e) {
      var a = e.target && e.target.closest ? e.target.closest('a[href^="#"]') : null;
      if (!a) return;
      if (state.viewMode !== 'detail') return;
      var href = a.getAttribute('href');
      if (!href || href.length < 2) return;
      if (href === '#approval' ? focusApprovalSection(true) : revealSection(href, true)) {
        e.preventDefault();
        try {
          history.replaceState(null, '', location.pathname + location.search + href);
        } catch (err) {
          /* 忽略 */
        }
      }
    });
    window.addEventListener('hashchange', function () {
      if (state.viewMode === 'detail') {
        if (location.hash === '#approval') focusApprovalSection(true);
        else revealSection(location.hash, true);
      }
    });
    window.addEventListener('popstate', function () {
      if (!state.enabledReady) return;
      routeFromLocation();
    });
    qs('confirm').addEventListener('close', function () {
      state.frozen = null;
    });
    qs('confirmCancel').addEventListener('click', closeConfirm);
    qs('confirmSubmit').addEventListener('click', submitDecision);
    qs('confirmForm').addEventListener('submit', function (e) {
      e.preventDefault();
    });
    if (qs('recoveryConfirmDialog')) {
      qs('recoveryConfirmDialog').addEventListener('close', function () {
        state.recoveryFrozen = null;
      });
    }
    if (qs('recoveryConfirmCancel')) qs('recoveryConfirmCancel').addEventListener('click', closeRecoveryConfirm);
    if (qs('recoveryConfirmSubmit')) qs('recoveryConfirmSubmit').addEventListener('click', submitConfirmedStageRetry);
    if (qs('recoveryConfirmForm')) {
      qs('recoveryConfirmForm').addEventListener('submit', function (e) {
        e.preventDefault();
      });
    }
  }

  async function connectAndStart() {
    setStatus('正在连接本机 Hub…', false);
    try {
      var en = await api('/api/external/enabled');
      if (!en || en.enabled !== true) {
        state.enabledReady = false;
        showTargetError({
          title: '外部执行工作台未启用',
          reason: '当前本机 Hub 未启用外部工作台：' + ((en && en.reason) || '未知原因'),
          hideBack: true,
          retryFn: function () { connectAndStart(); }
        });
        return;
      }
    } catch (e) {
      state.enabledReady = false;
      showTargetError({
        title: '无法连接本机 Hub',
        status: e.status || '',
        reason: e.detail || e.message,
        hideBack: true,
        retryFn: function () { connectAndStart(); }
      });
      return;
    }
    state.enabledReady = true;
    routeFromLocation();
    if (state.timer) clearInterval(state.timer);
    state.timer = setInterval(function () {
      if (document.hidden) return;
      if (state.viewMode === 'detail') {
        var live = eventStream && eventStream.readyState === 1;
        if (!live || state.incrementalError || Date.now() - lastStreamCheck >= 15000) {
          lastStreamCheck = Date.now();
          loadDetail(false); // 断线期间沿用原间隔；在线也定期补核子工单及未推送的记录
        }
      } else if (state.viewMode === 'inbox') {
        state.pollTick += 1;
        if (state.pollTick % 2 === 0) {
          loadInbox(false);
        }
      }
    }, 2500);
  }

  function init() {
    function resumeDetail() {
      if (document.hidden) closeEventStream();
      else if (state.viewMode === 'detail') loadDetail(false);
    }
    document.addEventListener('visibilitychange', resumeDetail);
    window.addEventListener('pagehide', closeEventStream);
    window.addEventListener('pageshow', function (e) { if (e.persisted) resumeDetail(); });
    bind();
    connectAndStart();
  }

  init();
})();
