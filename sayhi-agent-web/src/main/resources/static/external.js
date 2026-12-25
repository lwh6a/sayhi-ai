/* 外部执行时间线页面：只读展示 + 本人审批。全部同源请求，不使用 innerHTML / inline JS。 */
(function () {
  'use strict';

  var state = {
    projectId: '',
    runId: '',
    runKey: '',
    cursor: '',
    expanded: {},
    sigs: {},
    nodes: {},
    known: 0,
    detail: null,
    aggregate: null,
    frozen: null,
    typeFilter: 'all',
    stageFilter: 'all',
    agentFilter: 'all',
    timer: null,
    loading: false,
    queued: false,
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
    waiting: '当前空闲 / 等待后续安排',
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
    'discussion-complete': '讨论已结束',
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
    claude: 'claude',
    'claude code': 'claude',
    'claude-code': 'claude',
    mcode: 'mcode',
    'minimax code': 'mcode',
    'minimax-code': 'mcode',
    agy: 'antigravity',
    antigravity: 'antigravity'
  };

  var AGENT_LABEL = { codex: 'Codex', claude: 'Claude Code', mcode: 'MiniMax Code', antigravity: 'Antigravity' };

  var AGENT_ORDER = ['codex', 'claude', 'mcode', 'antigravity'];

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

  function label(map, value) {
    if (value === null || value === undefined || value === '') return '未知';
    var key = String(value);
    return map[key] || map[key.toLowerCase()] || key;
  }

  function statusText(v) {
    if (v === null || v === undefined || v === '') return '未知';
    var key = String(v);
    return STATUS_LABEL[key] || STATUS_LABEL[key.toLowerCase()] || '其他';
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

  function isCodex(v) {
    return agentKeyOf(v) === 'codex';
  }

  function dotClass(status) {
    var s = String(status === null || status === undefined ? '' : status).toLowerCase();
    if (s === 'done' || s === 'completed' || s === 'discussion-complete' || s === 'success' || s === 'succeeded' || s === 'finished' || s === 'approved') return 'dot ok';
    if (s === 'failed' || s === 'error' || s === 'blocked' || s === 'rejected' || s === 'interrupted' || s === 'aborted' || s === 'canceled' || s === 'cancelled') return 'dot bad';
    if (s === 'waiting' || s === 'pending' || s === 'queued' || s === 'patch-unready' || s === 'needs_review' || s === 'needs-review' || s === 'awaiting_review' || s === 'awaiting-approval' || s === 'awaiting_approval' || s === 'needs_changes' || s === 'changes_requested' || s === 'changes-requested') return 'dot warn';
    if (s === 'running' || s === 'in_progress' || s === 'in-progress' || s === 'active' || s === 'started' || s === 'reviewing' || s === 'created') return 'dot run';
    return 'dot';
  }

  var PREVIEW_LIMIT = 180;

  function previewOf(text) {
    var s = String(text === null || text === undefined ? '' : text);
    if (s.length <= PREVIEW_LIMIT) return { short: true, text: s };
    var cut = s.slice(0, PREVIEW_LIMIT);
    var nl = cut.lastIndexOf('\n');
    if (nl > 60) cut = cut.slice(0, nl);
    return { short: false, text: cut + ' …' };
  }

  function provenanceText(ev) {
    if (ev.type === 'usage' && ev.provenance === 'import' && ev.source === 'codex-meter') {
      return '导入 · 本机 codex-meter 计量区间';
    }
    if (ev.type === 'usage' && ev.provenance === 'hook' && ev.source === 'codex-hook:PostModelRequest') {
      return 'Hook 实时 · codex-hook:PostModelRequest';
    }
    if (ev.type === 'usage') return ev.provenance === 'import' ? '导入' : '计量来源未知';
    if (ev.type === 'review' && ev.source === 'native-review') return '本机原生 · native-review';
    if (ev.type === 'review' && ev.source === 'scheduler-review') return '调度导入 · scheduler-review';
    if (ev.provenance === 'hook') return 'Hook 实时';
    if (ev.provenance === 'import') return '导入';
    return '实时';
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
    return !!d && d === state.detail &&
      !!d.project && d.project.projectId === state.projectId &&
      !!d.run && d.run.runId === state.runId &&
      state.runKey === state.projectId + '/' + state.runId;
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

  async function api(path, options) {
    var opts = options || {};
    opts.headers = Object.assign({ Accept: 'application/json' }, opts.headers || {});
    var res = await fetch(path, opts);
    if (!res.ok) {
      var msg = 'HTTP ' + res.status;
      try {
        var text = await res.text();
        if (text) msg += '：' + text.slice(0, 200);
      } catch (e) {
        /* 忽略 */
      }
      throw new Error(msg);
    }
    return res.json();
  }

  // ---------- 选择器 ----------

  function fillSelect(select, items, valueKey, labelFn, current) {
    clear(select);
    for (var i = 0; i < items.length; i += 1) {
      var opt = el('option', null, labelFn(items[i]));
      opt.value = items[i][valueKey];
      select.appendChild(opt);
    }
    if (current) select.value = current;
    if (!select.value && items.length) select.value = items[0][valueKey];
  }

  async function loadProjects() {
    try {
      var projects = await api('/api/external/projects');
      if (!projects.length) {
        setStatus('尚未登记项目', true);
        return;
      }
      fillSelect(qs('project'), projects, 'projectId', function (p) {
        return p.projectId + (p.name && p.name !== p.projectId ? ' · ' + p.name : '');
      }, state.projectId);
      state.projectId = qs('project').value;
      await loadRuns();
    } catch (e) {
      setStatus('读取项目失败：' + e.message, true);
    }
  }

  function syncUrl() {
    var url = '/external.html?project=' + encodeURIComponent(state.projectId) +
      '&run=' + encodeURIComponent(state.runId);
    try {
      history.replaceState(null, '', url);
    } catch (e) {
      /* 忽略 */
    }
  }

  async function loadRuns() {
    var projectId = state.projectId;
    var gen = state.gen;
    try {
      var runs = await api('/api/external/projects/' + encodeURIComponent(projectId) + '/runs');
      if (projectId !== state.projectId || gen !== state.gen) return;
      if (!runs.length) {
        clear(qs('run'));
        setStatus('该项目还没有运行记录', true);
        return;
      }
      fillSelect(qs('run'), runs, 'runId', function (r) {
        return (r.title || '未命名') + ' · ' + label(STATUS_LABEL, r.state) + ' · ' + short(r.runId);
      }, state.runId);
      state.runId = qs('run').value;
      syncUrl();
      await loadDetail(true);
    } catch (e) {
      if (projectId === state.projectId && gen === state.gen) {
        setStatus('读取运行列表失败：' + e.message, true);
      }
    }
  }

  // ---------- 详情 ----------

  function detailUrl(after) {
    var base = '/api/external/projects/' + encodeURIComponent(state.projectId) + '/runs/' + encodeURIComponent(state.runId);
    return after ? base + '?after=' + encodeURIComponent(after) : base;
  }

  function resetRun(key) {
    state.gen += 1; // 任何切换都作废在途响应与已发起的确认
    state.runKey = key;
    state.cursor = '';
    state.expanded = {};
    state.sigs = {};
    state.nodes = {};
    state.known = 0;
    state.detail = null;
    state.aggregate = null;
    state.frozen = null;
    state.queued = false;
    closeConfirm();
    clear(qs('events'));
    qs('aggregate').hidden = true;
    qs('aggregateJump').hidden = true;
  }

  function showLoading() {
    var ids = ['summary', 'stages', 'approval', 'review', 'files'];
    for (var i = 0; i < ids.length; i += 1) {
      var body = qs(ids[i]).querySelector('.body');
      clear(body);
      body.appendChild(el('p', 'empty', '读取中…'));
    }
    var diff = qs('diffBody');
    clear(diff);
    diff.appendChild(el('p', 'empty', '读取中…'));
    qs('eventCount').textContent = '';
  }

  function beginSwitch() {
    resetRun('');
    showLoading();
    setStatus('正在切换任务…', false);
  }

  async function loadDetail(full) {
    if (!state.projectId || !state.runId) return;
    var key = state.projectId + '/' + state.runId;
    if (key !== state.runKey) {
      resetRun(key);
      showLoading();
      full = true;
    }
    if (state.loading) {
      state.queued = true; // 在途请求结束后按最新选择重取
      return;
    }
    state.loading = true;
    var gen = state.gen;
    try {
      // 每次都独立重取聚合，子任务变化不依赖主任务恰好产生新事件。
      // 聚合读取失败时保留原单任务页面，不扩大故障面。
      var responses = await Promise.all([
        api(detailUrl('')),
        api(detailUrl('') + '/aggregate').catch(function () { return null; })
      ]);
      var d = responses[0];
      var aggregate = responses[1];
      if (gen !== state.gen || key !== state.runKey) {
        state.queued = true; // 切换任务后丢弃旧响应，避免串线
        return;
      }
      state.detail = d;
      if (d.cursor) state.cursor = d.cursor;
      render(d, aggregate);
      checkFrozen(d);
      setStatus('已连接 · 更新于 ' + clock(), false);
    } catch (e) {
      if (gen === state.gen && key === state.runKey) {
        setStatus('连接失败，稍后自动重试：' + e.message, true);
      } else {
        state.queued = true;
      }
    } finally {
      state.loading = false;
      if (state.queued) {
        state.queued = false;
        loadDetail(true);
      }
    }
  }

  function renderIfChanged(key, sig, node, build) {
    if (state.sigs[key] === sig) return;
    state.sigs[key] = sig;
    var top = node.scrollTop;
    var left = node.scrollLeft;
    clear(node);
    build(node);
    node.scrollTop = top;
    node.scrollLeft = left;
  }

  function syncRunOption(d) {
    var select = qs('run');
    var opt = select.options[select.selectedIndex];
    var run = d.run || {};
    if (opt && opt.value === run.runId) {
      opt.textContent = (run.title || '未命名') + ' · ' + label(STATUS_LABEL, run.state) + ' · ' + short(run.runId);
    }
  }

  function hasAggregate(a) {
    return !!(a && ((a.runs && a.runs.length > 1) || (a.warnings && a.warnings.length)));
  }

  function aggregateEventList(d, a) {
    if (!hasAggregate(a)) return d.events || [];
    var runs = Object.create(null);
    for (var i = 0; i < (a.runs || []).length; i += 1) {
      var run = a.runs[i].run || {};
      if (run.runId) runs[run.runId] = run;
    }
    return (a.events || []).map(function (item) {
      var ev = Object.assign({}, item.event || {});
      var run = runs[item.runId] || {};
      ev._runId = item.runId || '';
      ev._runTitle = run.title || '未命名任务';
      return ev;
    });
  }

  function syncAggregateDetail(d, a) {
    if (!hasAggregate(a) || !d.run || !d.run.runId) return;
    var runId = d.run.runId;
    if (a.run && a.run.runId === runId) a.run = Object.assign({}, a.run, d.run);
    for (var i = 0; i < (a.runs || []).length; i += 1) {
      var item = a.runs[i];
      if (!item.run || item.run.runId !== runId) continue;
      a.runs[i] = Object.assign({}, item, {
        run: Object.assign({}, item.run, d.run),
        gate: d.gate,
        eventsTotal: d.eventsTotal
      });
    }
    var events = [];
    for (var j = 0; j < (a.events || []).length; j += 1) {
      if (a.events[j].runId !== runId) events.push(a.events[j]);
    }
    for (var k = 0; k < (d.events || []).length; k += 1) {
      events.push({ runId: runId, event: d.events[k] });
    }
    a.events = events;
  }

  function render(d, aggregate) {
    if (arguments.length < 2) {
      aggregate = state.aggregate; // 审批后的局部刷新不改变当前汇总模式
      syncAggregateDetail(d, aggregate);
    }
    state.aggregate = aggregate;
    syncRunOption(d);
    renderSummary(d, aggregate);
    renderAggregate(aggregate);
    renderStages(d);
    renderApproval(d);
    appendEvents(aggregateEventList(d, aggregate));
    qs('timelineMode').textContent = hasAggregate(aggregate) ? '主/子任务 · 最近在前' : '最近在前';
    renderDiff(d);
    renderReview(d);
    renderFiles(d);
  }

  function dl(pairs) {
    var box = el('dl', 'kv');
    for (var i = 0; i < pairs.length; i += 1) {
      box.appendChild(el('dt', null, pairs[i][0]));
      box.appendChild(el('dd', null, pairs[i][1]));
    }
    return box;
  }

  function latestEvent(d) {
    var list = d.events || [];
    var best = null;
    for (var i = 0; i < list.length; i += 1) {
      var ev = list[i];
      if (!best || String(ev.time || '') > String(best.time || '')) best = ev;
    }
    return best;
  }

  function latestSig(d) {
    var ev = latestEvent(d);
    if (!ev) return '';
    var body = ev.body ? String(ev.body) : '';
    return eventKey(ev) + '|' + (ev.title || '') + '|' + body.length + '|' + body.slice(0, 40);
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
      for (var j = 0; j < AGENT_ORDER.length; j += 1) {
        var k = AGENT_ORDER[j];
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

  function renderSummary(d, aggregate) {
    var body = qs('summary').querySelector('.body');
    var sig = JSON.stringify([
      d.project, d.run, d.brief, d.url, d.eventsTotal,
      d.gate, d.review, d.decisions, d.usage && d.usage.agents, latestSig(d),
      hasAggregate(aggregate), aggregate === null
    ]);
    renderIfChanged('summary', sig, body, function (node) {
      var run = d.run || {};
      var project = d.project || {};
      var decided = currentDecision(d);
      var runState = decided ? (decided.decision === 'approve' ? 'approved' : 'rejected') : run.state;
      node.appendChild(el('p', 'title', run.title || '未命名任务'));
      if (run.parentRunId) {
        var parentNav = el('div', 'inline-actions');
        var parentLink = el('a', 'jump', '← 返回主任务与汇总');
        parentLink.href = '/external.html?project=' + encodeURIComponent(state.projectId) +
          '&run=' + encodeURIComponent(run.parentRunId) + '#aggregate';
        parentNav.appendChild(parentLink);
        node.appendChild(parentNav);
      }
      if (aggregate === null) {
        node.appendChild(el('p', 'warn', '暂时只能看到当前工单：关联汇总读取失败，将随页面自动刷新重试。当前时间线、差异、复核、用量和审批均只针对本工单。'));
      } else if (hasAggregate(aggregate)) {
        node.appendChild(el('p', 'summary', '已显示主/子任务只读汇总；下方时间线包含所有关联工单，差异、复核、用量和审批仍属于当前原工单。'));
      }

      var row = el('div', 'row');
      var st = el('span', 'chip');
      st.appendChild(el('span', dotClass(runState)));
      st.appendChild(el('span', null, statusText(runState)));
      row.appendChild(st);
      row.appendChild(el('span', 'chip', '阶段 · ' + label(STAGE_LABEL, run.currentStage)));
      row.appendChild(el('span', 'chip', '事件 ' + num(d.eventsTotal || 0) + ' 条'));
      if (d.gate && d.gate.patchSha256) {
        var currentReceipt = !!(d.review && d.review.present && d.review.patchSha256 === d.gate.patchSha256
          && d.gate.reviewSha256 && d.review.sha256 === d.gate.reviewSha256);
        var verdict = currentReceipt ? String(d.review.verdict || '').trim().toUpperCase() : '';
        var receiptText = !currentReceipt ? '暂无回执'
          : (d.gate.ready ? '已通过' : (verdict === 'CHANGES_REQUESTED' ? '需修改' : '未通过核验'));
        row.appendChild(el('span', 'chip', '本轮复核 · ' + receiptText));
      }
      row.appendChild(el('span', 'chip', decided ? '决定已记录' : (d.gate && d.gate.ready ? '可审批' : '暂不可审批')));
      var jump = el('a', 'jump', decided ? '查看决定' : (d.gate && d.gate.ready ? '去审批' : '查看审批状态'));
      jump.href = '#approval';
      row.appendChild(jump);
      node.appendChild(row);
      if (runState === 'discussion-complete') {
        node.appendChild(el('p', 'empty', '本轮为纯讨论，设计、开发、复核均已完成，无补丁改动，无需审批。'));
      } else if (runState === 'patch-unready') {
        node.appendChild(el('p', 'warn', '已登记补丁，等待当前补丁的有效复核通过后才可审批。'));
      }

      var cells = agentTotals(d, false);
      if (cells.length) {
        var grid = el('div', 'usage-grid');
        for (var i = 0; i < cells.length; i += 1) grid.appendChild(usageCell(cells[i]));
        node.appendChild(grid);
      } else {
        node.appendChild(el('p', 'empty', '暂无用量数据（无数据不等于 0）'));
      }

      var line = el('p', 'latest');
      line.appendChild(el('span', 'label', '最近活动'));
      var latest = latestEvent(d);
      if (latest) {
        line.appendChild(el('span', chipClass(latest), TYPE_LABEL[latest.type] || latest.type));
        line.appendChild(el('span', 'event-title', latest.title || ''));
        var bits = [timeOf(latest.time)];
        if (latest.agent) bits.push(agentName(latest.agent));
        if (latest.stage) bits.push(label(STAGE_LABEL, latest.stage));
        line.appendChild(el('span', 'event-meta', bits.filter(Boolean).join(' · ')));
        var pv = previewOf(latest.body);
        if (pv.text) line.appendChild(el('span', 'event-meta', pv.text.replace(/\s+/g, ' ')));
      } else {
        line.appendChild(el('span', 'event-meta', '暂无'));
      }
      node.appendChild(line);

      var fold = el('details', 'fold');
      fold.open = !!state.expanded.__detail;
      fold.appendChild(el('summary', null, '详情与链接（ID、时间、任务简报）'));
      fold.addEventListener('toggle', function () { state.expanded.__detail = fold.open; });
      var inner = el('div', 'body');
      inner.appendChild(dl([
        ['项目', project.projectId + (project.externalId ? '（外部标识 ' + project.externalId + '）' : '')],
        ['运行 ID', run.runId || '-'],
        ['创建时间', timeOf(run.createdAt)],
        ['更新时间', timeOf(run.updatedAt)]
      ]));
      inner.appendChild(el('p', 'url', '详情链接：' + location.origin + d.url));
      var act = el('div', 'inline-actions');
      var btn = el('button', null, '复制链接');
      btn.type = 'button';
      btn.addEventListener('click', function () { copyLink(location.origin + d.url); });
      act.appendChild(btn);
      inner.appendChild(act);
      inner.appendChild(el('h3', null, '公开任务简报'));
      var open = !!state.expanded.__brief;
      var toggle = el('button', 'event-toggle', open ? '收起简报' : '展开简报');
      toggle.type = 'button';
      var pre = el('pre', 'text', d.brief || '（无）');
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
    var body = qs('aggregate').querySelector('.body');
    var sig = JSON.stringify([a.runs, a.usage, a.warnings]);
    renderIfChanged('aggregate', sig, body, function (node) {
      node.appendChild(el('p', 'summary', '共 ' + num(a.runs.length) + ' 个关联工单。点击入口会打开对应原工单；不会合并补丁、决定、回执或权限。'));
      node.appendChild(el('p', 'summary', '各卡片可直达原工单的按会话用量与对话；下方为关联汇总用量，原工单“用量”区只统计本工单。'));
      var grid = el('div', 'usage-grid aggregate-runs');
      for (var i = 0; i < a.runs.length; i += 1) {
        var item = a.runs[i];
        var run = item.run || {};
        var box = el('div', 'usage-cell aggregate-run');
        box.appendChild(el('div', 'who', (run.title || '未命名任务') + (run.runId === a.run.runId ? ' · 主任务' : ' · 子任务')));
        box.appendChild(el('div', 'summary', statusText(run.state) + ' · 阶段 ' + label(STAGE_LABEL, run.currentStage)));
        box.appendChild(el('div', 'note', 'run ' + (run.runId || '-') + ' · 事件 ' + num(item.eventsTotal || 0) + ' 条'));
        var decided = run.state === 'approved' || run.state === 'rejected';
        box.appendChild(el('div', 'note', decided ? '已记录该原工单的独立决定' :
          (item.gate && item.gate.ready ? '当前补丁可独立审批' : '审批与补丁状态以原工单为准')));
        var actions = el('div', 'inline-actions');
        actions.appendChild(aggregateRunLink(item, '#stages', '会话用量'));
        actions.appendChild(aggregateRunLink(item, '#timeline', '对话记录'));
        actions.appendChild(aggregateRunLink(item, '#diff', '原补丁差异'));
        actions.appendChild(aggregateRunLink(item, '#review', '独立复核'));
        actions.appendChild(aggregateRunLink(item, '#approval', '原工单审批'));
        box.appendChild(actions);
        grid.appendChild(box);
      }
      node.appendChild(grid);

      var usage = a.usage || {};
      node.appendChild(el('p', 'warn', '以下只汇总可核对的真实记录，不估算费用。输入含缓存时只从输入中减一次缓存读；不同缓存口径不混算。去重省略 ' + num(usage.dedupedCount || 0) + ' 条重复终态/计量记录。'));
      appendAggregateTokenGroup(node, '执行用量', usage.execution, usage.executionMissing || 0);
      appendAggregateTokenGroup(node, 'Codex 调度用量', usage.scheduling, usage.schedulingMissing || 0);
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
      return 'Codex：有 Hook 实时记录（codex-hook:PostModelRequest）；另有本机 codex-meter 计量区间导入，按请求或区间的事件编号去重后计入。';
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
    return JSON.stringify([agent, sessionId]);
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

  function renderStages(d) {
    var body = qs('stages').querySelector('.body');
    var unknownNote = unknownUsageNote(d);
    var sig = JSON.stringify([d.stages, d.usage, d.eventsTotal, codexSourceText(d), unknownNote]);
    renderIfChanged('stages', sig, body, function (node) {
      var usage = d.usage;
      if (usage) {
        var totalText = usage.total && usage.total.known === true
          ? num(usage.total.total) + ' Token（计入 ' + num(usage.terminals) + ' 条）'
          : (usage.terminals > 0 ? '未上报（非 0）' : '暂无数据（非 0）');
        node.appendChild(el('p', 'total', '已统计用量 ' + totalText));
        var notes = [
          '仅按真实终态统计（同会话同阶段不重复计），合计已含缓存（Codex 输入已含缓存读）；无数据或未上报均不按 0 计，不估算费用，模型也不代表套餐或计费归属。'
        ];
        if (unknownNote) notes.push(unknownNote);
        var codexNote = codexSourceText(d);
        if (codexNote) notes.push(codexNote);
        node.appendChild(el('p', 'warn', notes.join(' ')));
        var cells = agentTotals(d, true);
        var grid = el('div', 'usage-grid');
        var codex = null;
        var others = [];
        for (var i = 0; i < cells.length; i += 1) {
          grid.appendChild(usageCell(cells[i]));
          if (cells[i].key === 'codex') codex = cells[i];
          else others.push(cells[i]);
        }
        node.appendChild(grid);
        node.appendChild(el('p', 'warn', '分组小计：Codex ' + sumCells(codex ? [codex] : []) + ' · 其余客户端 ' + sumCells(others)));
      }
      if (!d.stages.length) {
        node.appendChild(el('p', 'empty', '暂无阶段记录'));
        return;
      }
      node.appendChild(el('h3', null, '阶段进展'));
      node.appendChild(table(['阶段', '状态', 'Agent', '模型', '来源', '退出码', '阶段累计（含此前尝试）'], d.stages.map(function (s) {
        return [
          label(STAGE_LABEL, s.stage),
          statusText(s.status),
          s.client ? agentName(s.client) : '-',
          s.model || '-',
          s.source === 'import' ? '导入' : s.source === 'live' ? '实时' : '-',
          s.exitCode === null || s.exitCode === undefined ? '-' : String(s.exitCode),
          tokensText(s.tokens, s.client)
        ];
      })));
      var notes = d.stages.filter(function (s) { return s.reason; });
      for (var n = 0; n < notes.length; n += 1) {
        node.appendChild(el('p', 'warn', label(STAGE_LABEL, notes[n].stage) + '：' + notes[n].reason));
      }
      if (usage && usage.rows && usage.rows.length) {
        var fold = el('details', 'fold');
        fold.open = !!state.expanded.__rows;
        fold.appendChild(el('summary', null, '按会话明细（' + num(usage.rows.length) + ' 条）'));
        fold.addEventListener('toggle', function () { state.expanded.__rows = fold.open; });
        fold.appendChild(table(['Agent', '阶段', '会话', '模型', '来源', '时间', '用量'], usage.rows.map(function (r) {
          return [
            r.agent ? agentName(r.agent) : '-',
            label(STAGE_LABEL, r.stage),
            r.sessionId ? short(r.sessionId) : '无原生会话',
            r.model || '-',
            r.imported ? '导入' : '实时',
            timeOf(r.time),
            tokensText(r.tokens, r.agent)
          ];
        })));
        node.appendChild(fold);
      }
    });
  }

  function eventKey(ev) {
    var prefix = ev._runId ? 'run:' + ev._runId + '|' : '';
    if (ev.eventId) return prefix + ev.eventId;
    return prefix + [ev.time, ev.type, ev.stage, ev.sessionId, ev.attemptId, ev.title].join('|');
  }

  function appendEvents(list) {
    var added = 0;
    var removed = 0;
    var seen = Object.create(null);
    var reviews = reviewUsageIndex(list);
    var ol = qs('events');
    var top = ol.scrollTop;
    var left = ol.scrollLeft;
    for (var i = 0; i < list.length; i += 1) {
      var ev = list[i];
      var k = eventKey(ev);
      seen[k] = true;
      var covered = coveredByReview(ev, reviews);
      var old = state.nodes[k];
      if (old) {
        if ((old._covered === true) === covered) continue;
        var replacement = eventNode(ev, covered);
        state.nodes[k] = replacement;
        if (old.parentNode) old.parentNode.replaceChild(replacement, old);
        continue;
      }
      state.nodes[k] = eventNode(ev, covered);
      state.known += 1;
      added += 1;
    }
    // 关联解除或汇总暂时不可用时也移除旧节点，不把其他 run 的事件留在当前视图。
    var oldKeys = Object.keys(state.nodes);
    for (var j = 0; j < oldKeys.length; j += 1) {
      if (seen[oldKeys[j]]) continue;
      delete state.nodes[oldKeys[j]];
      state.known -= 1;
      removed += 1;
    }
    if (added || removed || !ol.firstChild) {
      paintEvents();
      ol.scrollTop = top;
      ol.scrollLeft = left;
    }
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

  function paintEvents() {
    var ol = qs('events');
    var ids = Object.keys(state.nodes);
    var rows = [];
    for (var i = 0; i < ids.length; i += 1) {
      var node = state.nodes[ids[i]];
      var ev = node._ev;
      if (!matchType(ev, state.typeFilter)) continue;
      if (state.stageFilter !== 'all' && ev.stage !== state.stageFilter) continue;
      if (!matchAgent(ev, state.agentFilter)) continue;
      rows.push(node);
    }
    rows.sort(function (a, b) {
      if (a._ev.time !== b._ev.time) return a._ev.time < b._ev.time ? 1 : -1;
      return eventKey(a._ev) < eventKey(b._ev) ? 1 : -1;
    });
    clear(ol);
    qs('eventCount').textContent = '显示 ' + num(rows.length) + ' / 共 ' + num(state.known) + ' 条';
    if (!rows.length) {
      ol.appendChild(el('li', 'empty', '暂无事件'));
      return;
    }
    for (var j = 0; j < rows.length; j += 1) ol.appendChild(rows[j]);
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
    if (isMetered(ev)) head.appendChild(el('span', 'event-meta', covered ? '同源终态不重复计量；用量见复核回执' : tokensText(ev.tokens, ev.agent))); // 只有终态与计量才显示用量
    li.appendChild(head);

    if (ev.body) {
      var pv = previewOf(ev.body);
      if (pv.short) {
        li.appendChild(el('div', 'event-body', pv.text));
      } else {
        var open = !!state.expanded[k];
        li.appendChild(el('div', 'event-body preview', pv.text));
        var btn = el('button', 'event-toggle', open ? '收起内容' : '展开全文');
        btn.type = 'button';
        btn.setAttribute('aria-expanded', open ? 'true' : 'false');
        var full = el('div', 'event-body', ev.body);
        full.hidden = !open;
        btn.addEventListener('click', function () {
          var now = !full.hidden;
          full.hidden = now;
          state.expanded[k] = !now;
          btn.textContent = now ? '展开全文' : '收起内容';
          btn.setAttribute('aria-expanded', now ? 'false' : 'true');
        });
        li.appendChild(btn);
        li.appendChild(full);
      }
    }
    return li;
  }

  function renderFiles(d) {
    var body = qs('files').querySelector('.body');
    var sig = JSON.stringify(d.artifacts);
    renderIfChanged('files', sig, body, function (node) {
      if (!d.artifacts.length) {
        node.appendChild(el('p', 'empty', '暂无产物'));
        return;
      }
      var rows = d.artifacts.map(function (a) {
        return [a.kind, a.label || '-', short(a.sha256), a.stage || '-', String(a.bytes), timeOf(a.createdAt)];
      });
      node.appendChild(table(['类别', '标签', 'sha256', '阶段', '字节', '时间'], rows));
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
    var lines = d.diff || [];
    var sig = JSON.stringify([d.gate.patchSha256, lines.length]);
    if (state.sigs.diff === sig) return; // 补丁未变则不重绘，保留阅读位置
    state.sigs.diff = sig;
    var top = body.scrollTop;
    clear(body);
    if (!lines.length) {
      body.appendChild(el('p', 'empty', '暂无差异'));
      return;
    }
    var files = [];
    var cur = null;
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
      if (l.kind === 'add') cur.adds += 1;
      else if (l.kind === 'del') cur.dels += 1;
    }
    for (var f = 0; f < files.length; f += 1) body.appendChild(fileBlock(files[f]));
    body.scrollTop = top;
  }

  function renderReview(d) {
    var body = qs('review').querySelector('.body');
    var hasPatch = !!(d.gate && d.gate.patchSha256);
    var sig = JSON.stringify([d.review, hasPatch]);
    renderIfChanged('review', sig, body, function (node) {
      var r = d.review;
      if (!r || !r.present) {
        node.appendChild(
          el(
            'p',
            'empty',
            hasPatch
              ? '暂无独立复核回执：尚未收到当前补丁的有效复核结果。'
              : '暂无独立复核回执：当前无补丁改动，无需生成审批回执。'
          )
        );
        return;
      }
      var source = r.source === 'native-review' ? '本机原生（native-review）' :
        (r.source === 'scheduler-review' ? '调度导入（scheduler-review）' : '未知来源');
      node.appendChild(el('p', null, '来源：' + source + '；仅作外部独立复核，不等于内部完成。'));
      node.appendChild(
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
      if (r.body) {
        node.appendChild(el('h3', null, '复核正文'));
        node.appendChild(el('pre', 'text', r.body));
      }
    });
  }

  function renderApproval(d) {
    var body = qs('approval').querySelector('.body');
    if (!detailFresh(d)) {
      renderIfChanged('approval', 'stale', body, function (node) {
        node.appendChild(el('p', 'empty', '正在读取该任务的审批状态…'));
      });
      return;
    }
    var sig = JSON.stringify([d.gate, d.decisions]);
    renderIfChanged('approval', sig, body, function (node) {
      var gate = d.gate;
      node.appendChild(el('p', 'summary', '摘要：' + gate.summary));
      node.appendChild(el('p', 'warn', '审批只记录外部意见，不合并、不推送、不发布，也不授予内部执行权。'));

      if (gate.problems && gate.problems.length) {
        node.appendChild(el('h3', null, '暂不可审批的原因'));
        var ul = el('ul', 'problems');
        for (var i = 0; i < gate.problems.length; i += 1) ul.appendChild(el('li', null, gate.problems[i]));
        node.appendChild(ul);
      }

      var decided = currentDecision(d);
      if (decided) {
        node.appendChild(el('p', 'summary', decisionText(decided) + '（当前摘要），不可重复提交。'));
      }
      if (gate.ready && !decided) {
        var actions = el('div', 'actions');
        var approve = el('button', null, '同意');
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

      node.appendChild(el('h3', null, '已记录的决定'));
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
    if (dlg.close && dlg.open) dlg.close();
    else dlg.removeAttribute('open');
  }

  function openConfirm(decision) {
    var d = state.detail;
    if (!d || !detailFresh(d)) return; // 切换期间或旧状态一律不许发起确认
    if (!d.gate || !d.gate.ready || currentDecision(d)) return;
    var dlg = qs('confirm');
    if (dlg.open) return; // 已有确认弹窗时不叠加，避免误批
    // 冻结确认时的切换代次、项目、运行与两项完整摘要：提交只针对这一版。
    state.frozen = {
      gen: state.gen,
      projectId: state.projectId,
      runId: state.runId,
      decision: decision,
      patchSha256: d.gate.patchSha256,
      reviewSha256: d.gate.reviewSha256
    };
    qs('confirmTitle').textContent = decision === 'approve' ? '确认同意' : '确认驳回';
    qs('confirmSummary').textContent =
      d.gate.summary + ' · 补丁 ' + d.gate.patchSha256 + ' · 复核 ' + d.gate.reviewSha256;
    qs('confirmNote').value = '';
    qs('confirmAck').checked = false;
    qs('confirmError').textContent = '';
    showDialog();
  }

  function checkFrozen(d) {
    var f = state.frozen;
    if (!f) return;
    var g = d.gate || {};
    if (f.gen !== state.gen || !detailFresh(d) ||
        f.projectId !== state.projectId || f.runId !== state.runId ||
        f.patchSha256 !== g.patchSha256 || f.reviewSha256 !== g.reviewSha256 || !g.ready || currentDecision(d)) {
      state.frozen = null;
      closeConfirm();
      setStatus('任务、补丁、复核或决定状态已变化，审批弹窗已关闭，请重新核对后再提交', true);
    }
  }

  async function submitDecision() {
    var f = state.frozen;
    if (!f) {
      qs('confirmError').textContent = '确认信息已失效，请关闭后重新发起';
      return;
    }
    var d = state.detail;
    var g = (d && d.gate) || {};
    if (f.gen !== state.gen || !detailFresh(d) || !g.ready || currentDecision(d) ||
        f.projectId !== state.projectId || f.runId !== state.runId ||
        f.patchSha256 !== g.patchSha256 || f.reviewSha256 !== g.reviewSha256) {
      state.frozen = null;
      closeConfirm();
      setStatus('任务、补丁、复核或决定状态已变化，请重新核对后再提交', true);
      return;
    }
    if (!qs('confirmAck').checked) {
      qs('confirmError').textContent = '请先勾选“我已核对上面的摘要与差异”';
      return;
    }
    var submit = qs('confirmSubmit');
    submit.disabled = true;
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
      if (saved && detailFresh(d) && g.patchSha256 === f.patchSha256 && g.reviewSha256 === f.reviewSha256) {
        d.decisions = (d.decisions || []).concat(saved);
        d.run = d.run || {};
        d.run.state = saved.decision === 'approve' ? 'approved' : 'rejected';
        render(d);
      }
      setStatus('已记录决定', false);
      await loadDetail(true);
    } catch (e) {
      qs('confirmError').textContent = '提交失败：' + e.message;
    } finally {
      submit.disabled = false;
    }
  }

  // ---------- 启动 ----------

  function bind() {
    qs('project').addEventListener('change', function () {
      state.projectId = qs('project').value;
      state.runId = '';
      beginSwitch(); // 切换任务立即清空旧详情并作废确认，避免误批
      loadRuns();
    });
    qs('run').addEventListener('change', function () {
      state.runId = qs('run').value;
      beginSwitch();
      syncUrl();
      loadDetail(true);
    });
    qs('refresh').addEventListener('click', function () {
      loadDetail(true);
    });
    qs('typeFilter').addEventListener('change', function () {
      state.typeFilter = qs('typeFilter').value;
      paintEvents();
    });
    qs('stageFilter').addEventListener('change', function () {
      state.stageFilter = qs('stageFilter').value;
      paintEvents();
    });
    qs('agentFilter').addEventListener('change', function () {
      state.agentFilter = qs('agentFilter').value;
      paintEvents();
    });
    qs('confirm').addEventListener('close', function () {
      state.frozen = null;
    });
    qs('confirmCancel').addEventListener('click', closeConfirm);
    qs('confirmSubmit').addEventListener('click', submitDecision);
    qs('confirmForm').addEventListener('submit', function (e) {
      e.preventDefault();
    });
  }

  async function init() {
    var params = new URLSearchParams(location.search);
    state.projectId = params.get('project') || '';
    state.runId = params.get('run') || '';
    bind();
    showLoading();
    try {
      var en = await api('/api/external/enabled');
      if (!en || en.enabled !== true) {
        setStatus('外部执行未启用：' + ((en && en.reason) || '未知'), true);
        return;
      }
    } catch (e) {
      setStatus('无法连接本机 Hub：' + e.message, true);
      return;
    }
    await loadProjects();
    if (state.timer) clearInterval(state.timer);
    state.timer = setInterval(function () {
      if (document.hidden) return;
      loadDetail(false); // 轮询只补数据，不重置展开、筛选、滚动与二次确认
    }, 2500);
  }

  init();
})();
