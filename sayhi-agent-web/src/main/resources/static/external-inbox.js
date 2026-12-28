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
      sub: '已同意、已驳回、已完成、已归档异常单或历史记录',
      tone: 'done'
    }
  };

  var MAX_ARCHIVE_REASON = 300;

  function normalizeReason(raw) {
    return String(raw === null || raw === undefined ? '' : raw)
      .replace(/[\r\n\t]+/g, ' ')
      .trim();
  }

  function hasIllegalControlChars(raw) {
    var s = String(raw === null || raw === undefined ? '' : raw);
    for (var i = 0; i < s.length; i += 1) {
      var code = s.charCodeAt(i);
      if (code === 9 || code === 10 || code === 13) continue;
      if (code < 32 || (code >= 127 && code <= 159)) return true;
    }
    return false;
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
    var onArchiveAction = opts.onArchiveAction;
    var onStatus = opts.onStatus;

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
    var dlg = null;
    var activeAction = null;
    var submitting = false;
    var built = false;

    function ensureDialog() {
      if (dlg) return dlg;
      var dialogEl = document.getElementById('inboxArchiveDialog');
      if (!dialogEl) return null;
      dlg = {
        dialog: dialogEl,
        form: document.getElementById('inboxArchiveForm'),
        title: document.getElementById('inboxArchiveTitle'),
        target: document.getElementById('inboxArchiveTarget'),
        hint: document.getElementById('inboxArchiveHint'),
        reasonWrap: document.getElementById('inboxArchiveReasonWrap'),
        reasonInput: document.getElementById('inboxArchiveReason'),
        reasonMeta: document.getElementById('inboxArchiveReasonMeta'),
        error: document.getElementById('inboxArchiveError'),
        cancelBtn: document.getElementById('inboxArchiveCancel'),
        submitBtn: document.getElementById('inboxArchiveSubmit')
      };
      if (dlg.form) {
        dlg.form.addEventListener('submit', function (e) {
          e.preventDefault();
        });
      }
      if (dlg.reasonInput) {
        dlg.reasonInput.addEventListener('input', function () {
          syncArchiveDialogControls();
        });
      }
      if (dlg.cancelBtn) {
        dlg.cancelBtn.addEventListener('click', function () {
          if (submitting) return;
          closeArchiveDialog();
        });
      }
      if (dlg.submitBtn) {
        dlg.submitBtn.addEventListener('click', function () {
          submitArchiveDialog();
        });
      }
      dialogEl.addEventListener('cancel', function (e) {
        if (submitting) e.preventDefault();
      });
      dialogEl.addEventListener('close', function () {
        activeAction = null;
        submitting = false;
        if (dlg && dlg.cancelBtn) dlg.cancelBtn.disabled = false;
        if (dlg && dlg.submitBtn) dlg.submitBtn.disabled = false;
      });
      return dlg;
    }

    function syncArchiveDialogControls() {
      var d = ensureDialog();
      if (!d || !activeAction) return;
      if (activeAction.mode === 'archive') {
        var raw = d.reasonInput ? d.reasonInput.value : '';
        var normalized = normalizeReason(raw);
        if (d.reasonMeta) {
          d.reasonMeta.textContent = normalized.length + ' / ' + MAX_ARCHIVE_REASON;
        }
        var illegal = hasIllegalControlChars(raw);
        var tooLong = normalized.length > MAX_ARCHIVE_REASON;
        if (!activeAction.stale && !submitting) {
          if (illegal) {
            d.error.textContent = '归档原因包含非法控制字符，请清理后再提交';
          } else if (tooLong) {
            d.error.textContent = '归档原因不能超过 ' + MAX_ARCHIVE_REASON + ' 字';
          } else if (normalized && d.error.textContent) {
            d.error.textContent = '';
          }
        }
        d.submitBtn.disabled = submitting || activeAction.stale || !normalized || illegal || tooLong;
      } else {
        d.submitBtn.disabled = submitting || activeAction.stale;
      }
    }

    function closeArchiveDialog() {
      activeAction = null;
      submitting = false;
      var d = dlg || (document.getElementById('inboxArchiveDialog') ? ensureDialog() : null);
      if (!d) return;
      if (d.cancelBtn) d.cancelBtn.disabled = false;
      if (d.submitBtn) d.submitBtn.disabled = false;
      if (d.dialog.close && d.dialog.open) d.dialog.close();
      else d.dialog.removeAttribute('open');
    }

    function openArchiveDialog(mode, item, statusLabel) {
      if (!item || !onArchiveAction || submitting) return;
      var d = ensureDialog();
      if (!d) return;
      if (d.dialog.open) return;

      var projLabel = item.projectName && item.projectName !== item.projectId
        ? item.projectName + ' (' + item.projectId + ')'
        : item.projectId;
      activeAction = {
        mode: mode,
        projectId: item.projectId,
        projectLabel: projLabel,
        runId: item.runId,
        shortRunId: item.shortRunId || helpers.short(item.runId),
        title: item.title || '未命名任务',
        statusLabel: statusLabel || helpers.statusText(item.state),
        stateVersion: item.stateVersion || '',
        archiveReason: item.archiveReason || '',
        archivedAt: item.archivedAt || '',
        stale: false
      };

      var isArchive = mode === 'archive';
      d.title.textContent = isArchive ? '确认归档异常工单' : '确认恢复已归档工单';
      clear(d.target);
      var rows = [
        ['任务标题', activeAction.title],
        ['所属项目', activeAction.projectLabel],
        ['工单号', activeAction.shortRunId + (activeAction.runId ? '（完整：' + activeAction.runId + '）' : '')],
        ['原始状态', activeAction.statusLabel]
      ];
      if (isArchive) {
        rows.push(['当前分类', '异常与待处理 → 将移至「已处理 / 历史」']);
      } else {
        rows.push(['当前归档原因', activeAction.archiveReason || '—']);
        if (activeAction.archivedAt) {
          rows.push(['归档时间', helpers.timeOf(activeAction.archivedAt)]);
        }
        rows.push(['恢复目标', '异常与待处理（仅撤销归档标记）']);
      }
      for (var i = 0; i < rows.length; i += 1) {
        d.target.appendChild(el('dt', null, rows[i][0]));
        d.target.appendChild(el('dd', null, rows[i][1]));
      }

      d.hint.textContent = isArchive
        ? '归档仅保存独立可撤销标记，将工单移入「已处理 / 历史」，不修改原始记录、审批决定、调度状态或原始失败状态；绝不伪装为已审批、不重试也不删除。若工单后续有新尝试、状态变化或新补丁，旧归档会自动失效。'
        : '恢复仅撤销归档标记，该工单将回到「异常与待处理」，不会触发重试或调度，也不改写任何历史运行、会话或用量记录。';

      d.reasonWrap.hidden = !isArchive;
      if (d.reasonInput) {
        d.reasonInput.value = '';
        d.reasonInput.disabled = false;
      }
      d.error.textContent = '';
      d.cancelBtn.disabled = false;
      d.submitBtn.textContent = isArchive ? '确认归档' : '确认恢复';
      syncArchiveDialogControls();

      if (d.dialog.showModal) d.dialog.showModal();
      else d.dialog.setAttribute('open', '');
      if (isArchive && d.reasonInput) {
        try { d.reasonInput.focus(); } catch (e) { /* 忽略 */ }
      }
    }

    function checkActiveActionFresh(data) {
      if (!activeAction || submitting || !data || !Array.isArray(data.items)) return;
      if (ui.project && ui.project !== activeAction.projectId) return;
      var found = null;
      for (var i = 0; i < data.items.length; i += 1) {
        var it = data.items[i];
        if (it && it.projectId === activeAction.projectId && it.runId === activeAction.runId) {
          found = it;
          break;
        }
      }
      var invalid = !found ||
        (found.stateVersion || '') !== (activeAction.stateVersion || '') ||
        (activeAction.mode === 'archive' ? !found.archivable : !found.restorable);
      if (invalid) {
        activeAction.stale = true;
        var d = ensureDialog();
        if (d) {
          d.submitBtn.disabled = true;
          d.error.textContent = '后台刷新检测到该工单状态已变化，已锁定当前弹窗禁止提交。请点击「取消」关闭并核对最新状态。';
        }
      }
    }

    function applyUpdatedItemLocally(updated) {
      if (!updated || !ui.data || !Array.isArray(ui.data.items)) return;
      var items = ui.data.items.slice();
      var replaced = false;
      for (var i = 0; i < items.length; i += 1) {
        if (items[i].projectId === updated.projectId && items[i].runId === updated.runId) {
          items[i] = updated;
          replaced = true;
          break;
        }
      }
      if (!replaced) return;
      var pendingApproval = 0;
      var running = 0;
      var attention = 0;
      var history = 0;
      var archivedCount = 0;
      for (var j = 0; j < items.length; j += 1) {
        var b = items[j].bucket || 'history';
        if (b === 'pending_approval') pendingApproval += 1;
        else if (b === 'running') running += 1;
        else if (b === 'attention') attention += 1;
        else history += 1;
        if (items[j].archived) archivedCount += 1;
      }
      ui.data = Object.assign({}, ui.data, {
        items: items,
        counts: {
          pendingApproval: pendingApproval,
          running: running,
          attention: attention,
          history: history,
          total: items.length,
          archivedCount: archivedCount
        }
      });
      ui.lastRenderSig = '';
      updateMeta();
      paintBuckets();
      paintList();
    }

    async function submitArchiveDialog() {
      var d = ensureDialog();
      if (!d || !activeAction || submitting) return;
      if (activeAction.stale) {
        d.submitBtn.disabled = true;
        d.error.textContent = '工单状态已变化，请取消关闭弹窗并核对最新状态。';
        return;
      }
      var frozen = Object.assign({}, activeAction);
      var reason = '';
      if (frozen.mode === 'archive') {
        var raw = d.reasonInput ? d.reasonInput.value : '';
        if (hasIllegalControlChars(raw)) {
          d.error.textContent = '归档原因包含非法控制字符，请清理后再提交';
          return;
        }
        reason = normalizeReason(raw);
        if (!reason) {
          d.error.textContent = '请填写非空归档原因';
          return;
        }
        if (reason.length > MAX_ARCHIVE_REASON) {
          d.error.textContent = '归档原因不能超过 ' + MAX_ARCHIVE_REASON + ' 字';
          return;
        }
      }
      if (!frozen.stateVersion) {
        activeAction.stale = true;
        d.submitBtn.disabled = true;
        d.error.textContent = '缺少工单状态版本，请关闭弹窗并刷新页面后重试';
        return;
      }

      submitting = true;
      d.error.textContent = '';
      d.submitBtn.disabled = true;
      d.submitBtn.textContent = '提交中…';
      d.cancelBtn.disabled = true;
      if (d.reasonInput) d.reasonInput.disabled = true;

      try {
        var updated = await onArchiveAction(frozen.mode, {
          projectId: frozen.projectId,
          runId: frozen.runId,
          stateVersion: frozen.stateVersion,
          reason: reason
        });
        var stillActive = activeAction &&
          activeAction.projectId === frozen.projectId &&
          activeAction.runId === frozen.runId;
        submitting = false;
        closeArchiveDialog();
        applyUpdatedItemLocally(updated);
        if (stillActive) {
          if (onStatus) {
            onStatus(
              frozen.mode === 'archive'
                ? ('已归档异常工单 ' + frozen.shortRunId + '，已移入「已处理 / 历史」')
                : ('已恢复工单 ' + frozen.shortRunId + '，已回到「异常与待处理」'),
              false
            );
          }
          if (onRefresh) onRefresh(true);
        }
      } catch (e) {
        submitting = false;
        if (!activeAction || activeAction.projectId !== frozen.projectId || activeAction.runId !== frozen.runId) {
          return;
        }
        d.cancelBtn.disabled = false;
        if (d.reasonInput) d.reasonInput.disabled = false;
        d.submitBtn.textContent = frozen.mode === 'archive' ? '确认归档' : '确认恢复';
        if (e && (e.status === 409 || e.status === 403 || e.status === 404)) {
          activeAction.stale = true;
          d.submitBtn.disabled = true;
          d.error.textContent = '提交被服务端拒绝：' + (e.detail || e.message) + '。请点击「取消」关闭并刷新核对最新状态。';
          if (onRefresh) onRefresh(true);
        } else {
          d.error.textContent = '操作失败：' + ((e && (e.detail || e.message)) || '未知错误');
          syncArchiveDialogControls();
        }
      }
    }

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
      if (item.bucket === 'attention' || (item.archived && item.originalBucket === 'attention')) {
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
        item.reasonCode,
        item.archived ? '已归档 archived' : '',
        item.archiveReason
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
      var card = el('article', 'inbox-item is-' + (item.bucket || 'history') + (item.archived ? ' is-archived' : ''));

      var top = el('div', 'inbox-item-top');
      var pill = el('span', 'pill tone-' + stMeta.tone);
      pill.appendChild(el('span', stMeta.dot));
      pill.appendChild(el('span', null, stMeta.text));
      top.appendChild(pill);

      if (item.archived) {
        var archBadge = el('span', 'pill tone-archived', '已归档');
        archBadge.title = '该异常工单已由人工填写原因归档，原始状态仍保留，可随时恢复';
        top.appendChild(archBadge);
      }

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

      if (item.archived) {
        var archBox = el('div', 'inbox-archive-box');
        var archHead = el('div', 'inbox-archive-head');
        archHead.appendChild(el('span', null, '已归档异常单 · 原分类：异常与待处理'));
        if (item.archivedAt) {
          var archTime = el('span', 'inbox-archive-time', '归档于 ' + helpers.shortTime(item.archivedAt));
          archTime.title = '归档时间：' + helpers.timeOf(item.archivedAt);
          archHead.appendChild(archTime);
        }
        archBox.appendChild(archHead);
        if (item.archiveReason) {
          archBox.appendChild(el('div', 'inbox-archive-reason', '归档原因：' + item.archiveReason));
        }
        card.appendChild(archBox);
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
        if (item.archivable && !item.archived && onArchiveAction) {
          var archiveBtn = el('button', 'btn-ghost inbox-archive-btn', '归档');
          archiveBtn.type = 'button';
          archiveBtn.title = '填写原因将此已解决的异常工单归档至历史（可撤销）';
          (function (targetItem, statusTextVal) {
            archiveBtn.addEventListener('click', function () {
              openArchiveDialog('archive', targetItem, statusTextVal);
            });
          })(item, stMeta.text);
          act.appendChild(archiveBtn);
        } else if (item.restorable && item.archived && onArchiveAction) {
          var restoreBtn = el('button', 'btn-ghost inbox-restore-btn', '恢复原分类');
          restoreBtn.type = 'button';
          restoreBtn.title = '撤销归档标记，恢复回异常与待处理（不重试、不调度）';
          (function (targetItem, statusTextVal) {
            restoreBtn.addEventListener('click', function () {
              openArchiveDialog('unarchive', targetItem, statusTextVal);
            });
          })(item, stMeta.text);
          act.appendChild(restoreBtn);
        }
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
          return [
            it.projectId, it.runId, it.state, it.bucket, it.canApprove, it.approvalState,
            it.updatedAt, it.patchSha256, it.reviewSha256, it.approvalSummary,
            it.archived, it.archivable, it.restorable, it.archiveReason, it.archivedAt, it.stateVersion
          ];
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
      if (counts.archivedCount > 0) {
        parts.push('已归档 ' + helpers.num(counts.archivedCount));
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
        if (patch.data !== undefined) {
          ui.data = patch.data;
          checkActiveActionFresh(ui.data);
        }
        syncProjectSelect();
        updateMeta();
        updateBanner();
        paintBuckets();
        paintList();
      },
      getFilters: function () {
        return { bucket: ui.bucket, project: ui.project, query: ui.query };
      },
      closeDialog: closeArchiveDialog
    };
  }

  global.SayHiExternalInbox = { create: create };
})(window);
