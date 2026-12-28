/* 跨已授权项目统一收件箱（无依赖轻量模块；禁止 innerHTML / inline JS）。 */
(function (global) {
  'use strict';

  var BUCKETS = [
    { key: 'all', label: '全部' },
    { key: 'pending_approval', label: '待我审批', tone: 'approval' },
    { key: 'running', label: '正在执行', tone: 'run' },
    { key: 'attention', label: '异常与待处理', tone: 'quota' },
    { key: 'history', label: '已处理 / 历史', tone: 'done' }
  ];

  var SECTION_META = {
    pending_approval: {
      title: '待我审批',
      sub: '已通过独立复核与审批闸门校验，请点进详情核对差异后人工确认',
      tone: 'approval'
    },
    running: {
      title: '正在执行',
      sub: '进行中的阶段或自主调度任务',
      tone: 'run'
    },
    attention: {
      title: '异常 / 需修改 / 待有效复核',
      sub: '含需修改、执行失败、已暂停或无有效复核的工单，不会作为待批项',
      tone: 'quota'
    },
    history: {
      title: '已处理 / 历史',
      sub: '已同意、已驳回、已完成或历史记录',
      tone: 'done'
    }
  };

  function el(tag, cls, text) {
    var node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined && text !== null) node.textContent = String(text);
    return node;
  }

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function isPlainClick(e) {
    return e && e.button === 0 && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey;
  }

  function create(opts) {
    var root = opts.container;
    var helpers = opts.helpers;
    var onOpenRun = opts.onOpenRun;
    var onRefresh = opts.onRefresh;
    var onProjectFilterChange = opts.onProjectFilterChange;
    var onFilterStateChange = opts.onFilterStateChange;

    var ui = {
      bucket: 'all',
      project: '',
      query: '',
      data: null,
      error: '',
      loading: false,
      lastRenderSig: ''
    };

    var refs = {};
    var built = false;

    function buildShell() {
      if (built) return;
      built = true;
      clear(root);

      var headCard = el('div', 'card inbox-head-card');
      var headTop = el('div', 'inbox-head-top');
      var titleBox = el('div', 'inbox-title-box');
      titleBox.appendChild(el('h2', null, '统一工单收件箱'));
      refs.subtitle = el('p', 'inbox-sub', '跨已授权项目汇总 · 待我审批优先置顶 · 点选明确工单后再核对与审批');
      titleBox.appendChild(refs.subtitle);
      headTop.appendChild(titleBox);

      var headActions = el('div', 'inbox-head-actions');
      refs.meta = el('span', 'inbox-meta', '');
      headActions.appendChild(refs.meta);
      refs.refreshBtn = el('button', 'btn-ghost', '刷新列表');
      refs.refreshBtn.type = 'button';
      refs.refreshBtn.addEventListener('click', function () {
        if (onRefresh) onRefresh(true);
      });
      headActions.appendChild(refs.refreshBtn);
      headTop.appendChild(headActions);
      headCard.appendChild(headTop);

      refs.buckets = el('div', 'inbox-buckets');
      refs.buckets.setAttribute('role', 'tablist');
      refs.buckets.setAttribute('aria-label', '按状态分桶筛选');
      headCard.appendChild(refs.buckets);

      var controls = el('div', 'inbox-controls');
      var projLabel = el('label', 'inbox-control');
      projLabel.appendChild(el('span', null, '项目'));
      refs.projectSelect = el('select');
      refs.projectSelect.id = 'inboxProjectFilter';
      refs.projectSelect.addEventListener('change', function () {
        ui.project = refs.projectSelect.value || '';
        ui.lastRenderSig = '';
        if (onProjectFilterChange) {
          onProjectFilterChange(ui.project, { bucket: ui.bucket, query: ui.query });
        } else {
          paintBuckets();
          paintList();
        }
      });
      projLabel.appendChild(refs.projectSelect);
      controls.appendChild(projLabel);

      var searchLabel = el('label', 'inbox-control inbox-control-search');
      searchLabel.appendChild(el('span', null, '搜索'));
      refs.searchInput = el('input');
      refs.searchInput.type = 'search';
      refs.searchInput.id = 'inboxSearch';
      refs.searchInput.placeholder = '按任务标题、短工单号、项目或补丁摘要定位工单…';
      refs.searchInput.autocomplete = 'off';
      refs.searchInput.addEventListener('input', function () {
        ui.query = refs.searchInput.value || '';
        ui.lastRenderSig = '';
        paintBuckets();
        paintList();
        if (onFilterStateChange) onFilterStateChange({ bucket: ui.bucket, project: ui.project, query: ui.query });
      });
      searchLabel.appendChild(refs.searchInput);
      controls.appendChild(searchLabel);

      refs.clearBtn = el('button', 'btn-ghost', '清空筛选');
      refs.clearBtn.type = 'button';
      refs.clearBtn.hidden = true;
      refs.clearBtn.addEventListener('click', function () {
        var projChanged = !!ui.project;
        ui.bucket = 'all';
        ui.project = '';
        ui.query = '';
        refs.searchInput.value = '';
        refs.projectSelect.value = '';
        ui.lastRenderSig = '';
        paintBuckets();
        paintList();
        if (projChanged && onProjectFilterChange) {
          onProjectFilterChange('', { bucket: ui.bucket, query: ui.query });
        } else if (onFilterStateChange) {
          onFilterStateChange({ bucket: ui.bucket, project: ui.project, query: ui.query });
        }
      });
      controls.appendChild(refs.clearBtn);
      headCard.appendChild(controls);

      refs.banner = el('div', 'inbox-banner', '');
      refs.banner.hidden = true;
      headCard.appendChild(refs.banner);

      root.appendChild(headCard);

      refs.list = el('div', 'inbox-sections');
      root.appendChild(refs.list);
    }

    function itemStatusMeta(item) {
      if (item.canApprove) {
        return { text: '待我审批', tone: 'approval', dot: 'dot approval' };
      }
      if (item.approvalState === 'approved') {
        return { text: '已同意', tone: 'done', dot: 'dot ok' };
      }
      if (item.approvalState === 'rejected') {
        return { text: '已驳回', tone: 'fail', dot: 'dot bad' };
      }
      if (item.approvalState === 'changes_requested') {
        return { text: '复核需修改', tone: 'quota', dot: 'dot warn' };
      }
      if (item.bucket === 'running') {
        var st = item.currentStage ? helpers.stageLabel(item.currentStage) + '进行中' : '进行中';
        return { text: st, tone: 'run', dot: 'dot run' };
      }
      if (item.bucket === 'attention') {
        if (String(item.reasonCode || '').toUpperCase() === 'QUOTA_5H') {
          return { text: '限额暂停', tone: 'quota', dot: 'dot warn' };
        }
        if (item.approvalState === 'review_invalid' && item.autonomyStatus !== 'paused') {
          return { text: '待有效复核', tone: 'quota', dot: 'dot warn' };
        }
        if (item.autonomyStatus === 'paused') {
          return { text: '已暂停', tone: 'fail', dot: 'dot bad' };
        }
        return { text: helpers.statusText(item.state), tone: 'fail', dot: 'dot bad' };
      }
      return {
        text: helpers.statusText(item.state),
        tone: item.state === 'completed' || item.state === 'discussion-complete' ? 'done' : 'handoff',
        dot: helpers.dotClass(item.state)
      };
    }

    function matchesQuery(item, tokens) {
      if (!tokens.length) return true;
      var stMeta = itemStatusMeta(item);
      var hay = [
        item.title,
        item.runId,
        item.shortRunId,
        item.projectId,
        item.projectName,
        item.patchSummary,
        item.shortPatchSha,
        item.patchSha256,
        item.changeStat,
        item.approvalSummary,
        item.reviewVerdict,
        item.reviewModel,
        item.state,
        stMeta.text,
        item.currentStage ? helpers.stageLabel(item.currentStage) : '',
        item.reasonCode
      ].join(' ').toLowerCase();
      for (var i = 0; i < tokens.length; i += 1) {
        if (hay.indexOf(tokens[i]) < 0) return false;
      }
      return true;
    }

    function queryTokens() {
      var raw = String(ui.query || '').trim().toLowerCase();
      if (!raw) return [];
      return raw.split(/\s+/).filter(Boolean);
    }

    function projectFilteredItems() {
      var items = (ui.data && ui.data.items) || [];
      if (!ui.project) return items;
      return items.filter(function (it) { return it.projectId === ui.project; });
    }

    function computeBucketCounts(items) {
      var counts = { all: items.length, pending_approval: 0, running: 0, attention: 0, history: 0 };
      for (var i = 0; i < items.length; i += 1) {
        var b = items[i].bucket || 'history';
        if (counts[b] !== undefined) counts[b] += 1;
        else counts.history += 1;
      }
      return counts;
    }

    function syncProjectSelect() {
      var projects = (ui.data && ui.data.projects) || [];
      var prev = ui.project;
      clear(refs.projectSelect);
      var allOpt = el('option', null, '全部已授权项目（' + helpers.num(projects.length) + ' 个）');
      allOpt.value = '';
      refs.projectSelect.appendChild(allOpt);
      var foundPrev = !prev;
      for (var i = 0; i < projects.length; i += 1) {
        var p = projects[i];
        var label = p.projectId + (p.name && p.name !== p.projectId ? ' · ' + p.name : '');
        if (ui.data && ui.data.primaryProjectId && ui.data.primaryProjectId === p.projectId) {
          label += '（主项目）';
        }
        var opt = el('option', null, label);
        opt.value = p.projectId;
        refs.projectSelect.appendChild(opt);
        if (p.projectId === prev) foundPrev = true;
      }
      if (prev && !foundPrev) {
        var extra = el('option', null, prev + '（未授权或未找到）');
        extra.value = prev;
        refs.projectSelect.appendChild(extra);
      }
      refs.projectSelect.value = prev;
    }

    function paintBuckets() {
      var baseItems = projectFilteredItems();
      var tokens = queryTokens();
      var matched = tokens.length ? baseItems.filter(function (it) { return matchesQuery(it, tokens); }) : baseItems;
      var counts = computeBucketCounts(matched);

      clear(refs.buckets);
      for (var i = 0; i < BUCKETS.length; i += 1) {
        var b = BUCKETS[i];
        var cnt = counts[b.key] || 0;
        var active = ui.bucket === b.key;
        var cls = 'inbox-tab';
        if (active) cls += ' is-active';
        if (b.key === 'pending_approval' && cnt > 0) cls += ' has-pending';
        if (b.tone) cls += ' tone-' + b.tone;
        var btn = el('button', cls);
        btn.type = 'button';
        btn.setAttribute('role', 'tab');
        btn.setAttribute('aria-selected', active ? 'true' : 'false');
        btn.appendChild(el('span', 'inbox-tab-label', b.label));
        btn.appendChild(el('span', 'inbox-tab-count', helpers.num(cnt)));
        (function (key) {
          btn.addEventListener('click', function () {
            if (ui.bucket === key) return;
            ui.bucket = key;
            ui.lastRenderSig = '';
            paintBuckets();
            paintList();
            if (onFilterStateChange) onFilterStateChange({ bucket: ui.bucket, project: ui.project, query: ui.query });
          });
        })(b.key);
        refs.buckets.appendChild(btn);
      }

      refs.clearBtn.hidden = !(ui.bucket !== 'all' || ui.project || String(ui.query || '').trim());
    }

    function makeRunLink(item, hash, cls, text) {
      var a = el('a', cls, text);
      var base = item.url || ('/external.html?project=' + encodeURIComponent(item.projectId) + '&run=' + encodeURIComponent(item.runId));
      a.href = hash ? (base + hash) : base;
      a.addEventListener('click', function (e) {
        if (!isPlainClick(e) || !onOpenRun) return;
        e.preventDefault();
        onOpenRun(item, hash || '');
      });
      return a;
    }

    function renderItemCard(item) {
      var stMeta = itemStatusMeta(item);
      var card = el('article', 'inbox-item is-' + (item.bucket || 'history'));

      var top = el('div', 'inbox-item-top');
      var pill = el('span', 'pill tone-' + stMeta.tone);
      pill.appendChild(el('span', stMeta.dot));
      pill.appendChild(el('span', null, stMeta.text));
      top.appendChild(pill);

      var titleLink = makeRunLink(
        item,
        item.canApprove ? '#approval' : '',
        'inbox-item-title',
        item.title || '未命名任务'
      );
      top.appendChild(titleLink);

      var timeStr = item.updatedAt || item.createdAt || '';
      if (timeStr) {
        var tEl = el('span', 'inbox-item-time', helpers.shortTime(timeStr));
        tEl.title = '更新时间：' + helpers.timeOf(item.updatedAt || item.createdAt) +
          (item.createdAt ? ' · 创建于：' + helpers.timeOf(item.createdAt) : '');
        top.appendChild(tEl);
      }
      card.appendChild(top);

      var idRow = el('div', 'inbox-item-ids');
      var projLabel = item.projectName && item.projectName !== item.projectId
        ? item.projectName + ' (' + item.projectId + ')'
        : item.projectId;
      idRow.appendChild(el('span', 'pill', '项目 ' + projLabel));
      var runPill = el('span', 'pill is-mono', '工单 ' + (item.shortRunId || helpers.short(item.runId)));
      runPill.title = '完整工单号：' + item.runId;
      idRow.appendChild(runPill);
      if (item.currentStage) {
        idRow.appendChild(el('span', 'chip', '阶段 ' + helpers.stageLabel(item.currentStage)));
      }
      if (item.parentRunId) {
        idRow.appendChild(el('span', 'chip', '子工单'));
      }
      card.appendChild(idRow);

      var hasPatch = !!item.patchSha256;
      var showPatchBox = hasPatch || item.canApprove ||
        item.approvalState === 'approved' || item.approvalState === 'rejected' ||
        item.approvalState === 'changes_requested' || item.approvalState === 'review_invalid';
      if (showPatchBox) {
        var diffBox = el('div', 'inbox-patch-box' + (item.canApprove ? ' is-pending' : ''));
        if (hasPatch) {
          var line1 = el('div', 'inbox-patch-main');
          line1.appendChild(el('span', 'inbox-patch-k', '改动摘要'));
          line1.appendChild(el('span', 'inbox-patch-v', item.patchSummary || ('补丁 ' + item.shortPatchSha)));
          diffBox.appendChild(line1);

          var line2 = el('div', 'inbox-patch-meta');
          if (item.changeStat) line2.appendChild(el('span', 'inbox-stat', item.changeStat));
          if (item.shortPatchSha) {
            var pSha = el('span', 'pill is-mono', '补丁 ' + item.shortPatchSha);
            pSha.title = '完整补丁 sha256：' + item.patchSha256;
            line2.appendChild(pSha);
          }
          if (item.canApprove) {
            line2.appendChild(el('span', 'pill tone-done', '复核通过' + (item.reviewModel ? ' · ' + item.reviewModel : '')));
          } else if (item.approvalState === 'changes_requested') {
            line2.appendChild(el('span', 'pill tone-quota', '复核需修改' + (item.reviewBlocking > 0 ? '（阻断 ' + helpers.num(item.reviewBlocking) + ' 条）' : '')));
          } else if (item.approvalState === 'review_invalid') {
            line2.appendChild(el('span', 'pill tone-quota', '无有效复核回执 · 不可审批'));
          } else if (item.reviewVerdict) {
            line2.appendChild(el('span', 'chip', '复核 ' + helpers.verdictLabel(item.reviewVerdict) + (item.reviewModel ? ' · ' + item.reviewModel : '')));
          }
          diffBox.appendChild(line2);
        } else if (item.approvalState === 'changes_requested') {
          diffBox.appendChild(el('div', 'inbox-patch-meta', '独立复核要求修改，当前不可审批'));
        }

        if (item.approvalState === 'approved' || item.approvalState === 'rejected') {
          var decCls = 'inbox-decision-note ' + (item.approvalState === 'approved' ? 'is-approved' : 'is-rejected');
          var decText = item.approvalSummary || (item.approvalState === 'approved' ? '已同意' : '已驳回');
          if (item.decidedAt) decText += ' · ' + helpers.shortTime(item.decidedAt);
          diffBox.appendChild(el('div', decCls, '已记录审批：' + decText));
        }
        card.appendChild(diffBox);
      } else if (item.autonomyStatus === 'paused' || item.reasonCode) {
        var noteText = String(item.reasonCode || '').toUpperCase() === 'QUOTA_5H'
          ? '遇到五小时限额，已暂停自动推进'
          : (item.autonomyStatus === 'paused' ? '自主调度已暂停，请打开工单查看原因' : '');
        if (noteText) card.appendChild(el('div', 'inbox-item-note', noteText));
      }

      var act = el('div', 'inbox-item-actions');
      if (item.canApprove) {
        act.appendChild(makeRunLink(item, '#approval', 'btn-approval inbox-action-link', '进入核对与审批 →'));
        act.appendChild(makeRunLink(item, '#diff', 'jump', '代码改动'));
        act.appendChild(makeRunLink(item, '#review', 'jump', '独立复核'));
        act.appendChild(makeRunLink(item, '#timeline', 'jump', '执行经过'));
      } else {
        act.appendChild(makeRunLink(item, '', 'btn-ghost inbox-action-link', '打开工单详情'));
        if (hasPatch) act.appendChild(makeRunLink(item, '#diff', 'jump', '代码改动'));
        if (item.approvalState === 'approved' || item.approvalState === 'rejected') {
          act.appendChild(makeRunLink(item, '#approval', 'jump', '审批记录'));
        }
        act.appendChild(makeRunLink(item, '#timeline', 'jump', '执行经过'));
      }
      card.appendChild(act);
      return card;
    }

    function renderGroup(bucketKey, items) {
      var meta = SECTION_META[bucketKey];
      var sec = el('section', 'card inbox-group is-' + bucketKey);
      var head = el('div', 'inbox-group-head');
      var h2 = el('h2', null, meta.title);
      h2.appendChild(el('span', 'pill tone-' + meta.tone, helpers.num(items.length) + ' 条'));
      head.appendChild(h2);
      head.appendChild(el('span', 'inbox-group-sub', meta.sub));
      sec.appendChild(head);

      if (!items.length) {
        sec.appendChild(el('p', 'empty', bucketKey === 'pending_approval' ? '当前没有待我审批的工单' : '该分类下暂无工单'));
        return sec;
      }
      var list = el('div', 'inbox-list');
      for (var i = 0; i < items.length; i += 1) {
        list.appendChild(renderItemCard(items[i]));
      }
      sec.appendChild(list);
      return sec;
    }

    function paintList() {
      var baseItems = projectFilteredItems();
      var tokens = queryTokens();
      var matched = tokens.length ? baseItems.filter(function (it) { return matchesQuery(it, tokens); }) : baseItems;
      var shown = ui.bucket === 'all'
        ? matched
        : matched.filter(function (it) { return it.bucket === ui.bucket; });

      var sig = JSON.stringify([
        ui.loading,
        ui.error,
        ui.bucket,
        ui.project,
        ui.query,
        ui.data ? ui.data.generatedAt : '',
        shown.map(function (it) {
          return [it.projectId, it.runId, it.state, it.bucket, it.canApprove, it.approvalState, it.updatedAt, it.patchSha256, it.reviewSha256, it.approvalSummary];
        })
      ]);
      if (ui.lastRenderSig === sig && refs.list.firstChild) return;
      ui.lastRenderSig = sig;

      clear(refs.list);

      if (ui.loading && !ui.data) {
        var loadCard = el('div', 'card');
        loadCard.appendChild(el('p', 'empty', '正在加载跨项目统一收件箱…'));
        refs.list.appendChild(loadCard);
        return;
      }

      if (!ui.data) {
        var emptyCard = el('div', 'card');
        emptyCard.appendChild(el('p', 'empty', ui.error || '暂无可展示的工单数据'));
        refs.list.appendChild(emptyCard);
        return;
      }

      if (!shown.length) {
        var noCard = el('div', 'card');
        if (tokens.length || ui.project || ui.bucket !== 'all') {
          noCard.appendChild(el('p', 'empty', '当前筛选条件下没有匹配的工单。'));
        } else {
          noCard.appendChild(el('p', 'empty', '已授权项目中暂无外部工单记录。'));
        }
        refs.list.appendChild(noCard);
        return;
      }

      if (ui.bucket !== 'all') {
        refs.list.appendChild(renderGroup(ui.bucket, shown));
        return;
      }

      var grouped = { pending_approval: [], running: [], attention: [], history: [] };
      for (var i = 0; i < shown.length; i += 1) {
        var b = shown[i].bucket || 'history';
        if (!grouped[b]) grouped.history.push(shown[i]);
        else grouped[b].push(shown[i]);
      }

      // 全部视图中「待我审批」始终显眼置顶；其余分桶按需出现。
      refs.list.appendChild(renderGroup('pending_approval', grouped.pending_approval));
      if (grouped.running.length) refs.list.appendChild(renderGroup('running', grouped.running));
      if (grouped.attention.length) refs.list.appendChild(renderGroup('attention', grouped.attention));
      if (grouped.history.length) refs.list.appendChild(renderGroup('history', grouped.history));
    }

    function updateBanner() {
      if (!ui.error) {
        refs.banner.hidden = true;
        clear(refs.banner);
        return;
      }
      refs.banner.hidden = false;
      clear(refs.banner);
      refs.banner.appendChild(el('span', null, ui.error));
      if (ui.project) {
        var resetBtn = el('button', 'btn-ghost', '查看全部已授权项目');
        resetBtn.type = 'button';
        resetBtn.addEventListener('click', function () {
          ui.project = '';
          ui.error = '';
          refs.projectSelect.value = '';
          if (onProjectFilterChange) onProjectFilterChange('');
        });
        refs.banner.appendChild(resetBtn);
      }
    }

    function updateMeta() {
      if (!ui.data) {
        refs.meta.textContent = ui.loading ? '正在加载…' : '';
        return;
      }
      var projs = ui.data.projects || [];
      var counts = ui.data.counts || {};
      var parts = [
        '已授权 ' + helpers.num(projs.length) + ' 个项目',
        '共 ' + helpers.num(counts.total || (ui.data.items || []).length) + ' 个工单'
      ];
      if (counts.pendingApproval > 0) {
        parts.push('待我审批 ' + helpers.num(counts.pendingApproval));
      }
      if (ui.data.generatedAt) {
        parts.push('更新于 ' + helpers.shortTime(ui.data.generatedAt));
      }
      refs.meta.textContent = parts.join(' · ');
    }

    return {
      setState: function (patch) {
        buildShell();
        if (patch.bucket !== undefined) ui.bucket = patch.bucket || 'all';
        if (patch.project !== undefined) ui.project = patch.project || '';
        if (patch.query !== undefined) {
          ui.query = patch.query || '';
          if (refs.searchInput && refs.searchInput.value !== ui.query) {
            refs.searchInput.value = ui.query;
          }
        }
        if (patch.loading !== undefined) ui.loading = !!patch.loading;
        if (patch.error !== undefined) ui.error = patch.error || '';
        if (patch.data !== undefined) ui.data = patch.data;
        syncProjectSelect();
        updateMeta();
        updateBanner();
        paintBuckets();
        paintList();
      },
      getFilters: function () {
        return { bucket: ui.bucket, project: ui.project, query: ui.query };
      }
    };
  }

  global.SayHiExternalInbox = { create: create };
})(window);
