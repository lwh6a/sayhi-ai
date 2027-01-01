/* 跨已授权项目统一收件箱：按需求归组 + 平铺切换 + 严格归档隔离（无依赖轻量模块；禁止 innerHTML / inline JS）。 */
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
      sub: '已通过独立复核与审批闸门校验，请在对应原工单核对差异后人工确认',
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
      sub: '已同意、已驳回、已完成或历史等待记录（已归档工单在「已归档」分区独立查看）',
      tone: 'done'
    }
  };

  var MAX_ARCHIVE_REASON = 300;
  var MAX_TREE_INDENT = 4;
  var MAX_INLINE_ATTENTION = 3;
  var MAX_BATCH_PATCH_LEN = 60;
  var BATCH_PREFS_KEY = 'sayhi.external.inbox.batch';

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

  function nodeKeyOf(projectId, runId) {
    return String(projectId || '') + '::' + String(runId || '');
  }

  function safeHashOf(hash) {
    var h = String(hash || '').trim();
    return /^#[A-Za-z0-9_-]{1,64}$/.test(h) ? h : '';
  }

  function safeRunHref(item, hash) {
    var h = safeHashOf(hash);
    if (!item || !item.projectId || !item.runId) return '/external.html';
    return '/external.html?project=' + encodeURIComponent(String(item.projectId)) +
      '&run=' + encodeURIComponent(String(item.runId)) + h;
  }

  function compareTimeAsc(a, b) {
    var ta = String((a && (a.createdAt || a.updatedAt)) || '');
    var tb = String((b && (b.createdAt || b.updatedAt)) || '');
    if (ta !== tb) return ta < tb ? -1 : 1;
    var ua = String((a && a.updatedAt) || '');
    var ub = String((b && b.updatedAt) || '');
    if (ua !== ub) return ua < ub ? -1 : 1;
    var ra = String((a && a.runId) || '');
    var rb = String((b && b.runId) || '');
    return ra === rb ? 0 : (ra < rb ? -1 : 1);
  }

  function sortTimeOf(item) {
    return String((item && (item.updatedAt || item.createdAt)) || '');
  }

  function isRawWaitingItem(item) {
    if (!item) return false;
    var st = String(item.state || '').trim().toLowerCase();
    return st === 'waiting' && !item.canApprove && item.bucket !== 'running' && item.bucket !== 'attention';
  }

  function isActionableItem(item) {
    if (!item || item.archived) return false;
    return !!item.canApprove || item.bucket === 'attention';
  }

  function mapWaitingOnLabel(raw, agentNameFn, canApprove) {
    var s = String(raw || '').trim();
    if (!s) return '';
    var low = s.toLowerCase();
    if (low === 'user' || low === 'human' || low === 'approval' ||
      low === 'awaiting_user' || low === 'awaiting_approval' || low === 'awaiting-approval') {
      return canApprove === false ? '' : '待你本人审批';
    }
    var map = {
      'human-check': '待人工核查',
      hub: '本机 Hub 自动调度',
      codex: 'Codex 调度者',
      claude: 'Claude Code',
      'claude-code': 'Claude Code',
      antigravity: 'Antigravity',
      agy: 'Antigravity',
      mcode: 'MiniMax Code',
      kimi: 'Kimi',
      glm: 'GLM 独立复核',
      review: '独立复核环节',
      develop: '开发环节',
      design: '设计环节',
      none: '当前无需等待',
      done: '当前无需等待',
      completed: '当前无需等待',
      finished: '当前无需等待'
    };
    if (Object.prototype.hasOwnProperty.call(map, low)) return map[low];
    if (agentNameFn) {
      var mapped = agentNameFn(s);
      if (mapped && mapped !== s) return mapped;
    }
    return s;
  }

  function mapAutonomyActionLabel(raw) {
    var low = String(raw || '').trim().toLowerCase();
    var map = {
      design: '设计',
      prepare: '准备工作区',
      develop: '开发',
      collect: '采集补丁',
      review: '独立复核'
    };
    return map[low] || '';
  }

  function clipText(raw, maxLen) {
    var s = String(raw || '').replace(/\s+/g, ' ').trim();
    if (!s) return '';
    return s.length > maxLen ? (s.slice(0, maxLen - 2) + ' …') : s;
  }

  function bucketRank(b) {
    if (b === 'pending_approval') return 0;
    if (b === 'running') return 1;
    if (b === 'attention') return 2;
    return 3;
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
      viewMode: 'grouped',
      archiveScope: 'active',
      focusRunKey: '',
      pendingFocusScroll: false,
      data: null,
      error: '',
      loading: false,
      lastRenderSig: '',
      batchExpanded: true,
      batchCursorKey: '',
      batchCursorIndex: 0,
      batchRenderSig: '',
      pendingBatchFocusSync: false
    };

    var manualExpand = Object.create(null);
    var refs = {};
    var preflight = createPreflight();
    var dlg = null;
    var activeAction = null;
    var submitting = false;
    var built = false;
    var treeSeq = 0;

    loadBatchPrefs();

    function notifyFilterChange() {
      if (onFilterStateChange) {
        onFilterStateChange({
          bucket: ui.bucket,
          project: ui.project,
          query: ui.query,
          viewMode: ui.viewMode,
          archiveScope: ui.archiveScope
        });
      }
    }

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
        rows.push(['当前分类', '异常与待处理 → 将移至「已归档」分区']);
      } else {
        rows.push(['当前归档原因', activeAction.archiveReason || '—']);
        if (activeAction.archivedAt) {
          rows.push(['归档时间', helpers.timeOf(activeAction.archivedAt)]);
        }
        rows.push(['恢复目标', '未归档 · 异常与待处理（仅撤销归档标记）']);
      }
      for (var i = 0; i < rows.length; i += 1) {
        d.target.appendChild(el('dt', null, rows[i][0]));
        d.target.appendChild(el('dd', null, rows[i][1]));
      }

      d.hint.textContent = isArchive
        ? '归档仅保存独立可撤销标记，将工单移入「已归档」分区（与未归档严格隔离），不修改原始记录、审批决定、调度状态或原始失败状态；绝不伪装为已审批、不重试也不删除。若工单后续有新尝试、状态变化或新补丁，旧归档会自动失效。'
        : '恢复仅撤销归档标记，该工单将回到「未归档 · 异常与待处理」，不会触发重试或调度，也不改写任何历史运行、会话或用量记录。';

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
      renderAll();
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
                ? ('已归档异常工单 ' + frozen.shortRunId + '，已移至「已归档」分区（可随时恢复）')
                : ('已恢复工单 ' + frozen.shortRunId + '，已回到「未归档 · 异常与待处理」'),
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
      refs.subtitle = el('p', 'inbox-sub', '同一需求的开发与修订按项目自动归组 · 默认折叠历史辅助步骤 · 待批与异常直达原单');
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

      // 视图模式（按需求分组 / 平铺清单）+ 归档分区隔离（未归档 / 已归档）
      var modeBar = el('div', 'inbox-mode-bar');

      var viewSwitch = el('div', 'inbox-seg-group');
      viewSwitch.setAttribute('role', 'group');
      viewSwitch.setAttribute('aria-label', '收件箱展示方式');
      refs.btnGrouped = el('button', 'inbox-seg-btn is-active', '按需求分组');
      refs.btnGrouped.type = 'button';
      refs.btnGrouped.setAttribute('aria-pressed', 'true');
      refs.btnGrouped.addEventListener('click', function () {
        if (ui.viewMode === 'grouped') return;
        ui.viewMode = 'grouped';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
      });
      refs.btnFlat = el('button', 'inbox-seg-btn', '平铺清单');
      refs.btnFlat.type = 'button';
      refs.btnFlat.setAttribute('aria-pressed', 'false');
      refs.btnFlat.addEventListener('click', function () {
        if (ui.viewMode === 'flat') return;
        ui.viewMode = 'flat';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
      });
      viewSwitch.appendChild(refs.btnGrouped);
      viewSwitch.appendChild(refs.btnFlat);
      modeBar.appendChild(viewSwitch);

      var archiveSwitch = el('div', 'inbox-seg-group');
      archiveSwitch.setAttribute('role', 'group');
      archiveSwitch.setAttribute('aria-label', '归档状态隔离切换');
      refs.btnActiveZone = el('button', 'inbox-seg-btn is-active', '未归档');
      refs.btnActiveZone.type = 'button';
      refs.btnActiveZone.setAttribute('aria-pressed', 'true');
      refs.btnActiveZone.addEventListener('click', function () {
        if (ui.archiveScope === 'active') return;
        ui.archiveScope = 'active';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
      });
      refs.btnArchivedZone = el('button', 'inbox-seg-btn', '已归档');
      refs.btnArchivedZone.type = 'button';
      refs.btnArchivedZone.setAttribute('aria-pressed', 'false');
      refs.btnArchivedZone.addEventListener('click', function () {
        if (ui.archiveScope === 'archived') return;
        ui.archiveScope = 'archived';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
      });
      archiveSwitch.appendChild(refs.btnActiveZone);
      archiveSwitch.appendChild(refs.btnArchivedZone);
      modeBar.appendChild(archiveSwitch);

      refs.statsBar = el('div', 'inbox-stats-bar');
      refs.statsBar.setAttribute('role', 'status');
      modeBar.appendChild(refs.statsBar);

      headCard.appendChild(modeBar);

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
        preflight.reset();
        ui.lastRenderSig = '';
        if (onProjectFilterChange) {
          onProjectFilterChange(ui.project, {
            bucket: ui.bucket,
            query: ui.query,
            viewMode: ui.viewMode,
            archiveScope: ui.archiveScope
          });
        } else {
          renderAll();
        }
      });
      projLabel.appendChild(refs.projectSelect);
      controls.appendChild(projLabel);

      var searchLabel = el('label', 'inbox-control inbox-control-search');
      searchLabel.appendChild(el('span', null, '搜索'));
      refs.searchInput = el('input');
      refs.searchInput.type = 'search';
      refs.searchInput.id = 'inboxSearch';
      refs.searchInput.placeholder = '按需求标题、短工单号、项目、归档原因或补丁摘要定位…';
      refs.searchInput.autocomplete = 'off';
      refs.searchInput.addEventListener('input', function () {
        ui.query = refs.searchInput.value || '';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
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
        ui.archiveScope = 'active';
        refs.searchInput.value = '';
        refs.projectSelect.value = '';
        ui.lastRenderSig = '';
        renderAll();
        if (projChanged && onProjectFilterChange) {
          onProjectFilterChange('', {
            bucket: ui.bucket,
            query: ui.query,
            viewMode: ui.viewMode,
            archiveScope: ui.archiveScope
          });
        } else {
          notifyFilterChange();
        }
      });
      controls.appendChild(refs.clearBtn);
      headCard.appendChild(controls);

      refs.banner = el('div', 'inbox-banner', '');
      refs.banner.hidden = true;
      headCard.appendChild(refs.banner);

      root.appendChild(headCard);
      root.appendChild(preflight.panel);

      refs.batch = el('section', 'card inbox-batch');
      refs.batch.setAttribute('aria-label', '本批待审批清单');
      refs.batch.hidden = true;
      root.appendChild(refs.batch);

      refs.actionGuard = el('div', 'inbox-action-guard');
      refs.actionGuard.hidden = true;
      root.appendChild(refs.actionGuard);

      refs.list = el('div', 'inbox-sections');
      root.appendChild(refs.list);
    }

    function itemStatusMeta(item) {
      var stLow = String(item.state || '').toLowerCase();
      var autoLow = String(item.autonomyStatus || '').toLowerCase();
      var decided = item.approvalState === 'approved' || item.approvalState === 'rejected'
        || stLow === 'approved' || stLow === 'rejected';
      if (!decided && autoLow === 'paused' && String(item.reasonCode || '').toUpperCase() === 'BUDGET_PAUSED') {
        return { text: '预算暂停', tone: 'quota', dot: 'dot warn', isBudgetPaused: true };
      }
      if (item.canApprove && !item.archived) {
        return { text: '待本人审批', tone: 'approval', dot: 'dot approval-blue', isPendingApproval: true };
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
        var st = item.currentStage ? helpers.stageLabel(item.currentStage) + '进行中' : '执行中';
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
      if (isRawWaitingItem(item)) {
        return { text: 'waiting · 等待后续安排', tone: 'handoff', dot: 'dot warn', isWaiting: true };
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
        item.goalSummary,
        item.runId,
        item.shortRunId,
        item.parentRunId,
        item.projectId,
        item.projectName,
        item.patchSummary,
        item.shortPatchSha,
        item.patchSha256,
        item.changeStat,
        item.approvalSummary,
        item.reviewVerdict,
        item.reviewModel,
        item.activeClient,
        item.activeModel,
        item.waitingOn,
        item.state,
        stMeta.text,
        item.currentStage ? helpers.stageLabel(item.currentStage) : '',
        item.reasonCode,
        item.archived ? '已归档 archived' : '',
        item.archiveReason,
        item.supersededByRunId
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

    function dedupeItems(rawItems) {
      var list = Array.isArray(rawItems) ? rawItems : [];
      var seen = Object.create(null);
      var out = [];
      for (var i = 0; i < list.length; i += 1) {
        var it = list[i];
        if (!it || !it.projectId || !it.runId) continue;
        var k = nodeKeyOf(it.projectId, it.runId);
        if (seen[k]) continue;
        seen[k] = true;
        out.push(it);
      }
      return out;
    }

    function scopedAllItems() {
      var all = dedupeItems(ui.data && ui.data.items);
      if (!ui.project) return all;
      return all.filter(function (it) { return it.projectId === ui.project; });
    }

    // 严格按同项目 parentRunId 构建多层需求树，处理缺失父单、跨项目指向与循环引用，永不丢单。
    function buildProjectForest(scopedItems, fullDataItems) {
      var byKey = Object.create(null);
      var byProject = Object.create(null);
      var globalRunProjects = Object.create(null);
      var fullList = Array.isArray(fullDataItems) ? fullDataItems : scopedItems;
      for (var g = 0; g < fullList.length; g += 1) {
        var git = fullList[g];
        if (!git || !git.projectId || !git.runId) continue;
        if (!globalRunProjects[git.runId]) globalRunProjects[git.runId] = Object.create(null);
        globalRunProjects[git.runId][git.projectId] = true;
      }

      var nodes = [];
      for (var i = 0; i < scopedItems.length; i += 1) {
        var it = scopedItems[i];
        var key = nodeKeyOf(it.projectId, it.runId);
        var node = {
          key: key,
          item: it,
          parentKey: '',
          children: [],
          depth: 0,
          rootKey: key,
          relation: 'root',
          relationNote: '',
          unlinkedWaiting: false
        };
        byKey[key] = node;
        nodes.push(node);
        if (!byProject[it.projectId]) byProject[it.projectId] = [];
        byProject[it.projectId].push(node);
      }

      // 1. 解析同项目明确 parentRunId
      for (var j = 0; j < nodes.length; j += 1) {
        var n = nodes[j];
        var rawParent = String(n.item.parentRunId || '').trim();
        if (!rawParent) {
          n.relation = 'independent';
          if (isRawWaitingItem(n.item)) {
            n.unlinkedWaiting = true;
          }
          continue;
        }
        if (rawParent === n.item.runId) {
          n.relation = 'self_cycle';
          n.relationNote = '父单指向自身（' + helpers.short(rawParent) + '），已断开并按独立单展示';
          continue;
        }
        var pKey = nodeKeyOf(n.item.projectId, rawParent);
        if (byKey[pKey]) {
          n.parentKey = pKey;
          n.relation = 'child';
        } else {
          var projMap = globalRunProjects[rawParent];
          var hasOtherProject = false;
          if (projMap) {
            for (var p in projMap) {
              if (p !== n.item.projectId) {
                hasOtherProject = true;
                break;
              }
            }
          }
          if (hasOtherProject) {
            n.relation = 'cross_project';
            n.relationNote = '父单 ' + helpers.short(rawParent) + ' 属于其他项目，已断开跨项目关联并独立展示';
          } else {
            n.relation = 'missing_parent';
            n.relationNote = '父单 ' + helpers.short(rawParent) + ' 不在当前清单中，已按独立单展示';
          }
        }
      }

      // 2. 检测并断开循环引用（A->B->A 或多跳环）；保留非环分支节点不丢单
      for (var c = 0; c < nodes.length; c += 1) {
        var cur = nodes[c];
        if (!cur.parentKey) continue;
        var pathIdx = Object.create(null);
        var path = [];
        var walk = cur;
        while (walk && walk.parentKey) {
          if (pathIdx[walk.key] !== undefined) {
            var startAt = pathIdx[walk.key];
            for (var k = startAt; k < path.length; k += 1) {
              var cyc = path[k];
              cyc.parentKey = '';
              cyc.relation = 'cycle';
              cyc.relationNote = '检测到 parentRunId 循环引用（涉及 ' + helpers.short(cyc.item.parentRunId) + '），已断开并独立展示';
            }
            break;
          }
          pathIdx[walk.key] = path.length;
          path.push(walk);
          walk = byKey[walk.parentKey];
        }
      }

      // 3. 挂载父子边并计算层级深度
      var roots = [];
      for (var m = 0; m < nodes.length; m += 1) {
        var nd = nodes[m];
        if (nd.parentKey && byKey[nd.parentKey]) {
          byKey[nd.parentKey].children.push(nd);
        } else {
          nd.parentKey = '';
          roots.push(nd);
        }
      }

      var visited = Object.create(null);
      function finalizeTree(node, depth, rootKey) {
        if (visited[node.key]) return;
        visited[node.key] = true;
        node.depth = depth;
        node.rootKey = rootKey;
        if (node.children.length > 1) {
          node.children.sort(function (a, b) {
            return compareTimeAsc(a.item, b.item);
          });
        }
        for (var ch = 0; ch < node.children.length; ch += 1) {
          finalizeTree(node.children[ch], depth + 1, rootKey);
        }
      }
      for (var r = 0; r < roots.length; r += 1) {
        finalizeTree(roots[r], 0, roots[r].key);
      }

      return {
        nodes: nodes,
        byKey: byKey,
        roots: roots,
        byProject: byProject
      };
    }

    // 仅从有明确依据的字段（清单 supersededByRunId 或归档原因中精确/唯一同项目工单号）提取后继链接，绝不猜测。
    function findEvidencedSuccessors(item, projectNodes) {
      if (!item || !projectNodes || !projectNodes.length) return [];
      var out = [];
      var seen = Object.create(null);

      function addTarget(target, sourceLabel) {
        if (!target || !target.item || target.item.runId === item.runId) return;
        if (target.item.projectId !== item.projectId) return;
        if (seen[target.key]) return;
        seen[target.key] = true;
        out.push({ item: target.item, sourceLabel: sourceLabel });
      }

      var explicit = String(item.supersededByRunId || '').trim();
      if (explicit) {
        for (var i = 0; i < projectNodes.length; i += 1) {
          if (projectNodes[i].item.runId === explicit) {
            addTarget(projectNodes[i], '清单标注后继');
            break;
          }
        }
      }

      var reason = String(item.archiveReason || '').trim();
      var parentId = String(item.parentRunId || '').trim();
      if (reason) {
        var tokenRe = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{8}-[0-9a-f]{3,4}|[A-Za-z0-9][A-Za-z0-9._-]{7,63}/gi;
        var m;
        while ((m = tokenRe.exec(reason)) !== null) {
          var tok = m[0];
          if (!tok || !/\d/.test(tok)) continue;
          var low = tok.toLowerCase();
          var exactMatch = null;
          for (var j = 0; j < projectNodes.length; j += 1) {
            var cand = projectNodes[j];
            if (cand.item.runId === item.runId || (parentId && cand.item.runId === parentId)) continue;
            if (cand.item.runId === tok || cand.item.runId.toLowerCase() === low) {
              exactMatch = cand;
              break;
            }
          }
          if (exactMatch) {
            addTarget(exactMatch, '归档说明提及工单');
            continue;
          }
          if (/^[0-9a-f]{8}(?:-[0-9a-f]{1,4}){0,4}$/i.test(tok)) {
            var prefixMatches = [];
            for (var p = 0; p < projectNodes.length; p += 1) {
              var pc = projectNodes[p];
              if (pc.item.runId === item.runId || (parentId && pc.item.runId === parentId)) continue;
              if (pc.item.runId.toLowerCase().indexOf(low) === 0) {
                prefixMatches.push(pc);
              }
            }
            if (prefixMatches.length === 1) {
              addTarget(prefixMatches[0], '归档说明提及工单');
            }
          }
        }
      }
      return out;
    }

    // 统计同一原始需求家族在另一归档分区中的未归档待审批/异常单（仅只读提醒，不混算计数）。
    function findFamilyUnarchivedActionables(rootNode) {
      var list = [];
      if (!rootNode) return list;
      var seen = Object.create(null);
      function walk(nd) {
        if (!nd || seen[nd.key]) return;
        seen[nd.key] = true;
        if (isActionableItem(nd.item)) list.push(nd.item);
        for (var i = 0; i < nd.children.length; i += 1) walk(nd.children[i]);
      }
      walk(rootNode);
      list.sort(function (a, b) {
        var r = bucketRank(a.bucket) - bucketRank(b.bucket);
        if (r !== 0) return r;
        var ta = sortTimeOf(a);
        var tb = sortTimeOf(b);
        return ta === tb ? 0 : (ta < tb ? 1 : -1);
      });
      return list;
    }

    // 未归档与已归档严格分区，跨归档边界的子单通过只读上下文头提升展示，绝不隐藏也不重复计数。
    function buildPartitionGroups(forest, archiveScope) {
      var wantArchived = archiveScope === 'archived';
      var groups = [];

      function buildSubtree(node, baseDepth, metaOut) {
        var inZone = (!!node.item.archived === wantArchived);
        var viewNode = {
          key: node.key,
          node: node,
          item: node.item,
          depth: node.depth - baseDepth,
          contextOnly: !inZone,
          crossArchiveBridge: !inZone,
          children: [],
          matched: false,
          hasMatchedDescendant: false
        };
        if (inZone) {
          metaOut.realNodes.push(viewNode);
        } else {
          metaOut.otherZoneCount += 1;
        }
        for (var i = 0; i < node.children.length; i += 1) {
          var sub = buildSubtree(node.children[i], baseDepth, metaOut);
          if (sub) {
            viewNode.children.push(sub);
          }
        }
        if (!inZone && !viewNode.children.length) {
          return null;
        }
        return viewNode;
      }

      function collect(node, ancestorChain) {
        var inZone = (!!node.item.archived === wantArchived);
        if (inZone) {
          var metaOut = { realNodes: [], otherZoneCount: 0 };
          var rootView = buildSubtree(node, node.depth, metaOut);
          var contextParent = ancestorChain.length ? ancestorChain[ancestorChain.length - 1] : null;
          var contextRoot = ancestorChain.length ? ancestorChain[0] : null;
          var familyUnarchivedActionables = wantArchived
            ? findFamilyUnarchivedActionables(contextRoot || node)
            : [];
          groups.push({
            groupKey: archiveScope + '::' + node.key,
            rootKey: node.key,
            rootView: rootView,
            realNodes: metaOut.realNodes,
            descendantCount: Math.max(0, metaOut.realNodes.length - 1),
            otherZoneCount: metaOut.otherZoneCount,
            contextParent: contextParent,
            contextRoot: contextRoot,
            familyUnarchivedActionables: familyUnarchivedActionables,
            matchedRunCount: 0,
            hasUnmatchedRootWithMatchedDescendant: false,
            priorityBucket: 'history',
            sortTime: ''
          });
          return;
        }
        var nextChain = ancestorChain.concat([node]);
        for (var i = 0; i < node.children.length; i += 1) {
          collect(node.children[i], nextChain);
        }
      }

      for (var r = 0; r < forest.roots.length; r += 1) {
        collect(forest.roots[r], []);
      }

      return groups;
    }

    function evaluateGroups(groups, bucket, tokens, archiveScope) {
      var filterActive = (archiveScope === 'active' && bucket !== 'all') || tokens.length > 0;
      var visible = [];
      var visibleMatchedRuns = 0;

      function evalNode(vNode) {
        var hit = false;
        if (!vNode.contextOnly) {
          var bucketOk = (archiveScope === 'archived' || bucket === 'all' || vNode.item.bucket === bucket);
          hit = bucketOk && matchesQuery(vNode.item, tokens);
        }
        vNode.matched = hit;
        var childHit = false;
        for (var i = 0; i < vNode.children.length; i += 1) {
          if (evalNode(vNode.children[i])) childHit = true;
        }
        vNode.hasMatchedDescendant = childHit;
        return hit || childHit;
      }

      for (var i = 0; i < groups.length; i += 1) {
        var g = groups[i];
        evalNode(g.rootView);
        var mCount = 0;
        var bestBucket = 'history';
        var bestRank = 3;
        var latestTime = '';
        for (var j = 0; j < g.realNodes.length; j += 1) {
          var rn = g.realNodes[j];
          var t = sortTimeOf(rn.item);
          if (t > latestTime) latestTime = t;
          if (rn.matched) {
            mCount += 1;
            var r = bucketRank(rn.item.bucket);
            if (r < bestRank) {
              bestRank = r;
              bestBucket = rn.item.bucket || 'history';
            }
          }
        }
        g.matchedRunCount = mCount;
        g.hasUnmatchedRootWithMatchedDescendant = filterActive && !g.rootView.matched && g.rootView.hasMatchedDescendant;
        g.priorityBucket = bestBucket;
        g.sortTime = latestTime;
        if (mCount > 0) {
          visible.push(g);
          visibleMatchedRuns += mCount;
        }
      }

      visible.sort(function (a, b) {
        var r = bucketRank(a.priorityBucket) - bucketRank(b.priorityBucket);
        if (r !== 0) return r;
        if (a.sortTime !== b.sortTime) return a.sortTime < b.sortTime ? 1 : -1;
        var pa = a.rootView.item.projectId || '';
        var pb = b.rootView.item.projectId || '';
        if (pa !== pb) return pa < pb ? -1 : 1;
        var ra = a.rootView.item.runId || '';
        var rb = b.rootView.item.runId || '';
        return ra === rb ? 0 : (ra < rb ? -1 : 1);
      });

      return {
        visibleGroups: visible,
        visibleMatchedRuns: visibleMatchedRuns,
        filterActive: filterActive
      };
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

    function makeRunLink(item, hash, cls, text) {
      var a = el('a', cls, text);
      a.href = safeRunHref(item, hash);
      a.addEventListener('click', function (e) {
        if (!isPlainClick(e) || !onOpenRun) return;
        e.preventDefault();
        onOpenRun(item, safeHashOf(hash));
      });
      return a;
    }

    function stageAndActorText(item) {
      var parts = [];
      var st = item.currentStage ? helpers.stageLabel(item.currentStage) : mapAutonomyActionLabel(item.autonomyAction);
      if (st) parts.push(st + '阶段');
      var client = item.activeClient ? (helpers.agentName ? helpers.agentName(item.activeClient) : item.activeClient) : '';
      if (client) parts.push(client);
      if (item.activeModel) parts.push(item.activeModel);
      return parts.join(' · ');
    }

    // 仅基于真实字段计算需求卡片 5 要素，绝不编造责任人、接替关系或完成结论。
    function deriveRequirementSummary(group) {
      var rootItem = group.rootView.item;
      var members = group.realNodes.map(function (rn) { return rn.item; });
      var actionables = [];
      var runningList = [];
      var waitingChildCount = 0;
      var pendingChildCount = 0;
      var attentionChildCount = 0;
      var runningChildCount = 0;

      for (var i = 0; i < members.length; i += 1) {
        var m = members[i];
        var isChild = i > 0;
        if (isActionableItem(m)) actionables.push({ item: m, isChild: isChild });
        if (!m.archived && m.bucket === 'running') runningList.push({ item: m, isChild: isChild });
        if (isChild) {
          if (m.canApprove) pendingChildCount += 1;
          else if (!m.archived && m.bucket === 'attention') attentionChildCount += 1;
          else if (!m.archived && m.bucket === 'running') runningChildCount += 1;
          else if (isRawWaitingItem(m)) waitingChildCount += 1;
        }
      }

      actionables.sort(function (a, b) {
        var r = bucketRank(a.item.bucket) - bucketRank(b.item.bucket);
        if (r !== 0) return r;
        var ta = sortTimeOf(a.item);
        var tb = sortTimeOf(b.item);
        return ta === tb ? 0 : (ta < tb ? 1 : -1);
      });

      // 2. 当前责任人或正在处理的环节
      var currentOwner = '';
      if (runningList.length) {
        runningList.sort(function (a, b) {
          var ta = sortTimeOf(a.item);
          var tb = sortTimeOf(b.item);
          return ta === tb ? 0 : (ta < tb ? 1 : -1);
        });
        var act = runningList[0];
        var detail = stageAndActorText(act.item) || '执行进行中';
        currentOwner = (act.isChild ? ('子单 ' + (act.item.shortRunId || helpers.short(act.item.runId)) + ' · ') : '') +
          detail + (runningList.length > 1 ? ('（共 ' + helpers.num(runningList.length) + ' 单进行中）') : '');
      } else if (actionables.length && actionables[0].item.canApprove) {
        var ap = actionables[0];
        var apCnt = actionables.filter(function (x) { return x.item.canApprove; }).length;
        currentOwner = '待你人工审批' +
          (ap.isChild ? ('（子单 ' + (ap.item.shortRunId || helpers.short(ap.item.runId)) + '）') : '') +
          (apCnt > 1 ? (' · 共 ' + helpers.num(apCnt) + ' 单待批') : '');
      } else if (actionables.length) {
        var att = actionables[0];
        var attMeta = itemStatusMeta(att.item);
        var attParts = [];
        if (att.isChild) attParts.push('子单 ' + (att.item.shortRunId || helpers.short(att.item.runId)));
        if (att.item.currentStage) attParts.push(helpers.stageLabel(att.item.currentStage) + '环节');
        attParts.push(attMeta.text);
        if (att.item.approvalState === 'changes_requested' && att.item.reviewModel) {
          attParts.push('复核模型 ' + att.item.reviewModel);
        }
        currentOwner = attParts.join(' · ');
      } else if (rootItem.archived) {
        currentOwner = '已归档（原始状态：' + helpers.statusText(rootItem.state) + '）';
      } else if (rootItem.approvalState === 'approved' || rootItem.approvalState === 'rejected') {
        currentOwner = '无进行中环节（' + (rootItem.approvalState === 'approved' ? '已同意' : '已驳回') + '）';
      } else if (rootItem.state === 'completed' || rootItem.state === 'discussion-complete') {
        currentOwner = '无进行中环节（' + helpers.statusText(rootItem.state) + '）';
      } else if (rootItem.waitingOn && mapWaitingOnLabel(rootItem.waitingOn, helpers.agentName, !!rootItem.canApprove)) {
        currentOwner = mapWaitingOnLabel(rootItem.waitingOn, helpers.agentName, !!rootItem.canApprove);
      } else if (isRawWaitingItem(rootItem)) {
        currentOwner = '当前无进行中环节（原始状态：waiting）';
      } else {
        var rMeta = itemStatusMeta(rootItem);
        currentOwner = (rootItem.currentStage ? (helpers.stageLabel(rootItem.currentStage) + '环节 · ') : '') + rMeta.text;
      }

      // 3. 最近完成（严格依据审批记录、已验证复核、已登记补丁或已完成阶段）
      var recentCompleted = '';
      var bestComp = null;
      for (var k = 0; k < members.length; k += 1) {
        var it = members[k];
        var childTag = k > 0 ? ('（子单 ' + (it.shortRunId || helpers.short(it.runId)) + '）') : '';
        var compText = '';
        var compPriority = 0;
        var compTime = it.decidedAt || it.updatedAt || it.createdAt || '';
        if (it.approvalState === 'approved' || it.approvalState === 'rejected') {
          compPriority = 4;
          compText = (it.approvalSummary || (it.approvalState === 'approved' ? '已同意' : '已驳回')) + childTag;
        } else if (it.canApprove || (it.approvalState !== 'review_invalid' && String(it.reviewVerdict || '').toUpperCase() === 'PASS')) {
          compPriority = 3;
          compText = '独立复核通过' + (it.reviewModel ? ('（' + it.reviewModel + '）') : '') +
            (it.changeStat ? (' · ' + it.changeStat) : '') + childTag;
        } else if (it.patchSha256) {
          compPriority = 2;
          compText = '已登记补丁 ' + (it.patchSummary || it.shortPatchSha) +
            (it.changeStat ? ('（' + it.changeStat + '）') : '') + childTag;
        } else if (it.lastCompletedStage) {
          compPriority = 1;
          var lcClient = it.lastCompletedClient ? (helpers.agentName ? helpers.agentName(it.lastCompletedClient) : it.lastCompletedClient) : '';
          compText = '已完成' + helpers.stageLabel(it.lastCompletedStage) + '阶段' +
            (lcClient ? ('（' + lcClient + '）') : '') + childTag;
        } else if (it.state === 'completed' || it.state === 'discussion-complete') {
          compPriority = 1;
          compText = helpers.statusText(it.state) + childTag;
        }
        if (compText) {
          if (!bestComp || compTime > bestComp.time || (compTime === bestComp.time && compPriority > bestComp.priority)) {
            bestComp = { text: compText, time: compTime, priority: compPriority };
          }
        }
      }
      if (bestComp) recentCompleted = bestComp.text;

      // 4. 下一步（严格基于真实状态与调度字段，无依据时不编造）
      var nextStep = '';
      if (actionables.length && actionables[0].item.canApprove) {
        nextStep = '在对应原工单核对代码改动与独立复核结论后进行人工审批';
      } else if (runningList.length) {
        nextStep = '等待当前执行阶段返回终态';
      } else if (actionables.length) {
        var firstAtt = actionables[0].item;
        if (String(firstAtt.reasonCode || '').toUpperCase() === 'BUDGET_PAUSED') {
          nextStep = firstAtt.autonomyDetail
            ? clipText(firstAtt.autonomyDetail, 120)
            : '本单预算余额不足已暂停，请打开原工单查看差额并调整本单预算后确认恢复';
        } else if (firstAtt.approvalState === 'changes_requested') {
          nextStep = '查看独立复核修改意见，修改补丁后重新复核';
        } else if (firstAtt.approvalState === 'review_invalid') {
          nextStep = '当前补丁缺少有效独立复核，需完成独立复核后再审批';
        } else if (String(firstAtt.reasonCode || '').toUpperCase() === 'QUOTA_5H') {
          nextStep = '遇到五小时限额已暂停，等待重置或切换模型继续';
        } else if (firstAtt.autonomyStatus === 'paused' && firstAtt.autonomyDetail) {
          nextStep = clipText(firstAtt.autonomyDetail, 120);
        } else {
          nextStep = '打开异常工单查看停下原因，或确认已解决后可撤销归档';
        }
      } else if (rootItem.archived) {
        nextStep = '已归档历史单，可随时打开回看或在需要时恢复原分类';
      } else if (rootItem.approvalState === 'approved' || rootItem.approvalState === 'rejected' ||
        rootItem.state === 'completed' || rootItem.state === 'discussion-complete') {
        nextStep = '当前无待推进步骤';
      } else if (rootItem.waitingOn && mapWaitingOnLabel(rootItem.waitingOn, helpers.agentName, !!rootItem.canApprove)) {
        nextStep = mapWaitingOnLabel(rootItem.waitingOn, helpers.agentName, !!rootItem.canApprove);
      } else if (isRawWaitingItem(rootItem)) {
        nextStep = '等待后续安排（原始状态：waiting）';
      }

      return {
        currentOwner: currentOwner,
        recentCompleted: recentCompleted,
        nextStep: nextStep,
        actionables: actionables,
        waitingChildCount: waitingChildCount,
        pendingChildCount: pendingChildCount,
        attentionChildCount: attentionChildCount,
        runningChildCount: runningChildCount
      };
    }

    function renderRelationBadge(node) {
      if (!node) return null;
      if (node.unlinkedWaiting) {
        var wBadge = el('span', 'pill tone-quota', '未关联父需求 · 请核对');
        wBadge.title = '该等待单未提供 parentRunId，系统不按标题或时间猜测归属，保持独立展示';
        return wBadge;
      }
      if (node.relation === 'missing_parent') {
        var mBadge = el('span', 'pill tone-quota', '父单不在当前清单');
        mBadge.title = node.relationNote;
        return mBadge;
      }
      if (node.relation === 'cross_project') {
        var xBadge = el('span', 'pill tone-quota', '父单跨项目已断开');
        xBadge.title = node.relationNote;
        return xBadge;
      }
      if (node.relation === 'cycle' || node.relation === 'self_cycle') {
        var cBadge = el('span', 'pill tone-fail', '关联循环已断开');
        cBadge.title = node.relationNote;
        return cBadge;
      }
      return null;
    }

    function renderSuccessorLinks(item, projectNodes) {
      var list = findEvidencedSuccessors(item, projectNodes);
      if (!list.length) return null;
      var wrap = el('div', 'inbox-successor-row');
      for (var i = 0; i < list.length; i += 1) {
        var entry = list[i];
        var target = entry.item;
        var link = makeRunLink(
          target,
          target.canApprove ? '#approval' : '',
          'jump inbox-successor-link',
          entry.sourceLabel + '：' + (target.shortRunId || helpers.short(target.runId)) +
            (target.title ? (' · ' + clipText(target.title, 36)) : '') + ' →'
        );
        link.title = '跳转至同项目关联工单 ' + target.runId;
        wrap.appendChild(link);
      }
      return wrap;
    }

    function renderActionButtonSet(item, stMeta, compact) {
      var act = el('div', compact ? 'inbox-child-actions' : 'inbox-item-actions');
      var hasPatch = !!item.patchSha256;
      if (item.canApprove) {
        act.appendChild(makeRunLink(item, '#approval', 'btn-approval inbox-action-link', compact ? '审批该子单 →' : '进入核对与审批 →'));
        act.appendChild(makeRunLink(item, '#diff', 'jump', '代码改动'));
        act.appendChild(makeRunLink(item, '#review', 'jump', '独立复核'));
        act.appendChild(makeRunLink(item, '#tokenUsagePanel', 'jump', '用量明细'));
        act.appendChild(makeRunLink(item, '#timeline', 'jump', '执行经过'));
      } else {
        act.appendChild(makeRunLink(item, '', 'btn-ghost inbox-action-link', compact ? '打开子单' : '打开工单详情'));
        if (hasPatch) act.appendChild(makeRunLink(item, '#diff', 'jump', '代码改动'));
        if (item.approvalState === 'approved' || item.approvalState === 'rejected') {
          act.appendChild(makeRunLink(item, '#approval', 'jump', '审批记录'));
        }
        act.appendChild(makeRunLink(item, '#tokenUsagePanel', 'jump', '用量明细'));
        act.appendChild(makeRunLink(item, '#timeline', 'jump', '执行经过'));
        if (item.archivable && !item.archived && onArchiveAction) {
          var archiveBtn = el('button', 'btn-ghost inbox-archive-btn', '归档');
          archiveBtn.type = 'button';
          archiveBtn.title = '填写原因将此已停机的异常工单归档至「已归档」分区（可撤销）';
          (function (targetItem, statusTextVal) {
            archiveBtn.addEventListener('click', function () {
              openArchiveDialog('archive', targetItem, statusTextVal);
            });
          })(item, stMeta.text);
          act.appendChild(archiveBtn);
        } else if (item.restorable && item.archived && onArchiveAction) {
          var restoreBtn = el('button', 'btn-ghost inbox-restore-btn', '恢复原分类');
          restoreBtn.type = 'button';
          restoreBtn.title = '撤销归档标记，恢复回「未归档 · 异常与待处理」（不重试、不调度）';
          (function (targetItem, statusTextVal) {
            restoreBtn.addEventListener('click', function () {
              openArchiveDialog('unarchive', targetItem, statusTextVal);
            });
          })(item, stMeta.text);
          act.appendChild(restoreBtn);
        }
      }
      return act;
    }

    function renderChildTreeNode(vNode, forest, filterActive) {
      var item = vNode.item;
      var stMeta = itemStatusMeta(item);
      var clampedDepth = Math.min(Math.max(vNode.depth, 1), MAX_TREE_INDENT);
      var isFocused = ui.focusRunKey && ui.focusRunKey === vNode.key;

      var liCls = 'inbox-tree-node is-depth-' + clampedDepth;
      if (vNode.contextOnly) liCls += ' is-context-only';
      else if (item.canApprove) liCls += ' is-pending_approval';
      else if (!item.archived && item.bucket === 'attention') liCls += ' is-attention';
      else if (!item.archived && item.bucket === 'running') liCls += ' is-running';
      else if (item.archived) liCls += ' is-archived';
      else if (stMeta.isWaiting) liCls += ' is-waiting-aux';
      if (filterActive && vNode.matched) liCls += ' is-filter-hit';
      if (filterActive && !vNode.matched && !vNode.contextOnly) liCls += ' is-filter-dim';
      if (isFocused) liCls += ' is-focused';

      var li = el('li', liCls);
      li.setAttribute('data-run-key', vNode.key);

      var rowCard = el('div', 'inbox-child-card');
      var top = el('div', 'inbox-child-top');

      var pill = el('span', 'pill tone-' + stMeta.tone);
      pill.appendChild(el('span', stMeta.dot));
      pill.appendChild(el('span', null, stMeta.text));
      top.appendChild(pill);

      if (vNode.contextOnly) {
        var ctxTag = el('span', 'chip', item.archived ? '路径上下文（已归档 · 不计入本区计数）' : '路径上下文（未归档 · 不计入本区计数）');
        top.appendChild(ctxTag);
      } else if (stMeta.isWaiting) {
        top.appendChild(el('span', 'chip', '关联辅助步骤'));
      }

      if (item.archived) {
        top.appendChild(el('span', 'pill tone-archived', '已归档'));
      }
      if (vNode.depth > MAX_TREE_INDENT) {
        top.appendChild(el('span', 'chip', '第 ' + helpers.num(vNode.depth) + ' 层'));
      }
      if (filterActive && vNode.matched) {
        top.appendChild(el('span', 'chip is-hit-chip', '命中筛选'));
      }

      var shortPill = el('span', 'pill is-mono', item.shortRunId || helpers.short(item.runId));
      shortPill.title = '完整工单号：' + item.runId;
      top.appendChild(shortPill);

      var titleLink = makeRunLink(
        item,
        item.canApprove ? '#approval' : '',
        'inbox-child-title',
        item.title || '未命名子工单'
      );
      top.appendChild(titleLink);

      var timeStr = item.updatedAt || item.createdAt || '';
      if (timeStr) {
        var tEl = el('span', 'inbox-item-time', helpers.shortTime(timeStr));
        tEl.title = '更新时间：' + helpers.timeOf(item.updatedAt || item.createdAt) +
          (item.createdAt ? ' · 创建于：' + helpers.timeOf(item.createdAt) : '');
        top.appendChild(tEl);
      }
      rowCard.appendChild(top);

      // 紧凑事实摘要行（仅展示有依据信息）
      var metaBits = [];
      if (item.currentStage) {
        metaBits.push('阶段 ' + helpers.stageLabel(item.currentStage) +
          (item.activeClient ? (' · ' + (helpers.agentName ? helpers.agentName(item.activeClient) : item.activeClient)) : ''));
      }
      if (item.patchSha256) {
        metaBits.push('补丁 ' + (item.shortPatchSha || helpers.short(item.patchSha256)) +
          (item.changeStat ? ('（' + item.changeStat + '）') : ''));
      }
      if (item.approvalSummary) {
        metaBits.push('审批：' + item.approvalSummary);
      } else if (item.approvalState === 'review_invalid') {
        metaBits.push(item.reviewVerdict ? '复核已失效 · 不可审批' : '无有效复核回执 · 不可审批');
      } else if (item.reviewVerdict) {
        metaBits.push('复核：' + helpers.verdictLabel(item.reviewVerdict) +
          (item.reviewBlocking > 0 ? ('（阻断 ' + helpers.num(item.reviewBlocking) + ' 条）') : '') +
          (item.reviewModel ? (' · ' + item.reviewModel) : ''));
      }
      if (metaBits.length) {
        rowCard.appendChild(el('div', 'inbox-child-meta', metaBits.join(' · ')));
      }

      if (item.archived) {
        var archLine = '已归档（原分类：异常与待处理' +
          (item.archivedAt ? (' · 归档于 ' + helpers.shortTime(item.archivedAt)) : '') + '）' +
          (item.archiveReason ? (' · 原因：' + item.archiveReason) : '');
        rowCard.appendChild(el('div', 'inbox-child-archive', archLine));
      }

      var succRow = renderSuccessorLinks(item, forest.byProject[item.projectId]);
      if (succRow) rowCard.appendChild(succRow);

      rowCard.appendChild(renderActionButtonSet(item, stMeta, true));
      li.appendChild(rowCard);

      if (vNode.children.length) {
        var subUl = el('ul', 'inbox-tree-sublist');
        for (var i = 0; i < vNode.children.length; i += 1) {
          subUl.appendChild(renderChildTreeNode(vNode.children[i], forest, filterActive));
        }
        li.appendChild(subUl);
      }

      return li;
    }

    function isGroupExpanded(group, filterActive) {
      var explicit = manualExpand[group.groupKey];
      if (explicit === true || explicit === false) return explicit;
      if (group.hasUnmatchedRootWithMatchedDescendant) return true;
      if (group.contextParent) return true;
      if (ui.focusRunKey && group.realNodes.some(function (rn, idx) { return idx > 0 && rn.key === ui.focusRunKey; })) {
        return true;
      }
      if (filterActive && group.rootView.hasMatchedDescendant) return true;
      return false;
    }

    function renderRequirementGroupCard(group, forest, filterActive) {
      var rootItem = group.rootView.item;
      var rootNode = group.rootView.node;
      var stMeta = itemStatusMeta(rootItem);
      var summary = deriveRequirementSummary(group);
      var hasPending = summary.actionables.some(function (a) { return a.item.canApprove; });
      var hasAttention = summary.actionables.some(function (a) { return !a.item.canApprove && a.item.bucket === 'attention'; });
      var isFocusedRoot = ui.focusRunKey && ui.focusRunKey === group.rootKey;

      var cardCls = 'inbox-item inbox-req-card is-' + (group.priorityBucket || 'history');
      if (rootItem.archived) cardCls += ' is-archived';
      if (hasPending) cardCls += ' has-group-pending';
      else if (hasAttention) cardCls += ' has-group-attention';
      if (isFocusedRoot) cardCls += ' is-focused';

      var card = el('article', cardCls);
      card.setAttribute('data-run-key', group.rootKey);

      // 跨归档父需求只读上下文头（不计入本区工单数）
      if (group.contextParent) {
        var cpItem = group.contextParent.item;
        var ctxBar = el('div', 'inbox-cross-archive-head');
        var ctxLeft = el('div', 'inbox-cross-archive-text');
        var ctxBadgeText = cpItem.archived ? '所属父需求已归档' : '所属父需求未归档';
        ctxLeft.appendChild(el('span', 'pill ' + (cpItem.archived ? 'tone-archived' : 'tone-handoff'), ctxBadgeText));
        ctxLeft.appendChild(el('span', null,
          (cpItem.title || '未命名父需求') + '（' + (cpItem.shortRunId || helpers.short(cpItem.runId)) + '）· 仅上下文，不计入本区计数'));
        ctxBar.appendChild(ctxLeft);

        var ctxActions = el('div', 'inbox-cross-archive-actions');
        ctxActions.appendChild(makeRunLink(cpItem, '', 'jump', '查看父单'));
        var jumpZoneBtn = el('button', 'btn-ghost', cpItem.archived ? '去已归档查看' : '切回未归档');
        jumpZoneBtn.type = 'button';
        (function (targetScope, targetKey) {
          jumpZoneBtn.addEventListener('click', function () {
            ui.archiveScope = targetScope;
            ui.focusRunKey = targetKey;
            ui.pendingFocusScroll = true;
            ui.lastRenderSig = '';
            renderAll();
            notifyFilterChange();
          });
        })(cpItem.archived ? 'archived' : 'active', group.contextParent.key);
        ctxActions.appendChild(jumpZoneBtn);
        ctxBar.appendChild(ctxActions);
        card.appendChild(ctxBar);
      }

      if (ui.archiveScope === 'archived' && group.familyUnarchivedActionables.length) {
        var famWarn = el('div', 'inbox-family-alert');
        famWarn.appendChild(el('span', null,
          '同需求下仍有 ' + helpers.num(group.familyUnarchivedActionables.length) + ' 条未归档待审批/异常单（不计入已归档数）：'));
        var famAttShown = 0;
        var famExtraAtt = 0;
        var famJumpTarget = null;
        for (var fa = 0; fa < group.familyUnarchivedActionables.length; fa += 1) {
          var faItem = group.familyUnarchivedActionables[fa];
          if (!famJumpTarget) famJumpTarget = faItem;
          if (faItem.canApprove) {
            famWarn.appendChild(makeRunLink(
              faItem,
              '#approval',
              'btn-approval inbox-action-link is-xs',
              '审批 ' + (faItem.shortRunId || helpers.short(faItem.runId))
            ));
          } else if (famAttShown < 3) {
            famAttShown += 1;
            famWarn.appendChild(makeRunLink(
              faItem,
              '',
              'jump',
              '查看 ' + (faItem.shortRunId || helpers.short(faItem.runId))
            ));
          } else {
            if (famExtraAtt === 0) famJumpTarget = faItem;
            famExtraAtt += 1;
          }
        }
        if (famExtraAtt > 0) {
          famWarn.appendChild(el('span', 'chip', '另有 ' + helpers.num(famExtraAtt) + ' 条未归档异常单'));
        }
        if (famJumpTarget && (famExtraAtt > 0 || !group.contextParent)) {
          var famJumpBtn = el('button', 'btn-ghost', famExtraAtt > 0 ? '切回未归档查看全部' : '切回未归档定位');
          famJumpBtn.type = 'button';
          (function (targetItem) {
            famJumpBtn.addEventListener('click', function () {
              ui.archiveScope = 'active';
              if (ui.bucket && ui.bucket !== 'all' && ui.bucket !== targetItem.bucket) ui.bucket = 'all';
              ui.focusRunKey = nodeKeyOf(targetItem.projectId, targetItem.runId);
              ui.pendingFocusScroll = true;
              ui.lastRenderSig = '';
              renderAll();
              notifyFilterChange();
            });
          })(famJumpTarget);
          famWarn.appendChild(famJumpBtn);
        }
        card.appendChild(famWarn);
      }

      // 1. 目标（标题 + 简明目标 + 真实身份与异常关联提示）
      var top = el('div', 'inbox-item-top');
      var pill = el('span', 'pill tone-' + stMeta.tone);
      pill.appendChild(el('span', stMeta.dot));
      pill.appendChild(el('span', null, stMeta.text));
      top.appendChild(pill);

      if (rootItem.archived) {
        var archBadge = el('span', 'pill tone-archived', '已归档');
        archBadge.title = '该异常工单已由人工填写原因归档，原始状态仍保留，可随时恢复';
        top.appendChild(archBadge);
      }

      if (group.hasUnmatchedRootWithMatchedDescendant) {
        var ctxOnlyPill = el('span', 'chip', '路径上下文 · 命中的是子工单');
        ctxOnlyPill.title = '根需求本身未命中当前筛选，因其下有命中的子工单而保留路径上下文，不计入筛选命中工单数';
        top.appendChild(ctxOnlyPill);
      }

      var titleLink = makeRunLink(
        rootItem,
        rootItem.canApprove ? '#approval' : '',
        'inbox-item-title',
        rootItem.title || '未命名任务'
      );
      top.appendChild(titleLink);

      var timeStr = group.sortTime || rootItem.updatedAt || rootItem.createdAt || '';
      if (timeStr) {
        var tEl = el('span', 'inbox-item-time', helpers.shortTime(timeStr));
        tEl.title = '最新活动：' + helpers.timeOf(timeStr) +
          (rootItem.createdAt ? ' · 创建于：' + helpers.timeOf(rootItem.createdAt) : '');
        top.appendChild(tEl);
      }
      card.appendChild(top);

      if (rootItem.goalSummary) {
        card.appendChild(el('p', 'inbox-req-goal', '目标：' + rootItem.goalSummary));
      }

      var idRow = el('div', 'inbox-item-ids');
      var projLabel = rootItem.projectName && rootItem.projectName !== rootItem.projectId
        ? rootItem.projectName + ' (' + rootItem.projectId + ')'
        : rootItem.projectId;
      idRow.appendChild(el('span', 'pill', '项目 ' + projLabel));
      var runPill = el('span', 'pill is-mono', '工单 ' + (rootItem.shortRunId || helpers.short(rootItem.runId)));
      runPill.title = '完整工单号：' + rootItem.runId;
      idRow.appendChild(runPill);
      if (group.descendantCount > 0) {
        idRow.appendChild(el('span', 'chip', '本区共 ' + helpers.num(group.realNodes.length) + ' 单（1 主 + ' + helpers.num(group.descendantCount) + ' 子）'));
      } else if (rootNode.unlinkedWaiting) {
        idRow.appendChild(el('span', 'chip', '独立等待单'));
      }
      var relBadge = renderRelationBadge(rootNode);
      if (relBadge) idRow.appendChild(relBadge);
      card.appendChild(idRow);

      if (rootNode.relationNote) {
        card.appendChild(el('div', 'inbox-relation-note', rootNode.relationNote));
      } else if (rootNode.unlinkedWaiting) {
        card.appendChild(el('div', 'inbox-relation-note', '未标注 parentRunId（原始状态 waiting），不按标题或时间猜测归属，请核对后决定是否独立跟进或关联。'));
      }

      // 核心 3 项状态栅格：当前责任人/环节 · 最近完成 · 下一步（只渲染有真实依据的数据）
      var infoGrid = el('dl', 'inbox-req-grid');
      if (summary.currentOwner) {
        infoGrid.appendChild(el('dt', null, '当前处理'));
        infoGrid.appendChild(el('dd', null, summary.currentOwner));
      }
      if (summary.recentCompleted) {
        infoGrid.appendChild(el('dt', null, '最近完成'));
        infoGrid.appendChild(el('dd', null, summary.recentCompleted));
      }
      if (summary.nextStep) {
        infoGrid.appendChild(el('dt', null, '下一步'));
        infoGrid.appendChild(el('dd', null, summary.nextStep));
      }
      if (infoGrid.childNodes.length) {
        card.appendChild(infoGrid);
      }

      // 5. 待你处理（最高优先级：即便折叠、根单已批或筛选，均直达具体子单/根单本身，严禁根单代批）
      if (summary.actionables.length) {
        var actBox = el('div', 'inbox-req-action-box' + (hasPending ? ' is-pending' : ' is-attention'));
        var actHead = el('div', 'inbox-req-action-head');
        actHead.appendChild(el('span', 'inbox-req-action-title', '待你处理（共 ' + helpers.num(summary.actionables.length) + ' 项 · 操作直达对应原工单）'));
        if (filterActive && summary.actionables.some(function (a) {
          return !group.realNodes.some(function (rn) { return rn.item.runId === a.item.runId && rn.matched; });
        })) {
          actHead.appendChild(el('span', 'chip', '含同组未命中筛选的待处理子单，未重复计入筛选命中数'));
        }
        actBox.appendChild(actHead);

        var shownActionables = [];
        var extraAttentionCount = 0;
        var attShown = 0;
        for (var ai = 0; ai < summary.actionables.length; ai += 1) {
          var ae = summary.actionables[ai];
          if (ae.item.canApprove) {
            shownActionables.push(ae); // 待审批项全部展示，绝不截断隐藏
          } else if (attShown < MAX_INLINE_ATTENTION) {
            shownActionables.push(ae);
            attShown += 1;
          } else {
            extraAttentionCount += 1;
          }
        }

        for (var si = 0; si < shownActionables.length; si += 1) {
          var entry = shownActionables[si];
          var target = entry.item;
          var tMeta = itemStatusMeta(target);
          var row = el('div', 'inbox-req-action-row');
          var info = el('div', 'inbox-req-action-info');
          info.appendChild(el('span', 'pill tone-' + tMeta.tone, tMeta.text));
          info.appendChild(el('span', 'pill is-mono',
            (entry.isChild ? '子单 ' : '根单 ') + (target.shortRunId || helpers.short(target.runId))));
          var nameSpan = el('span', 'inbox-req-action-name', target.title || '未命名任务');
          info.appendChild(nameSpan);
          if (target.changeStat) {
            info.appendChild(el('span', 'inbox-req-action-stat', target.changeStat));
          }
          row.appendChild(info);

          var btns = el('div', 'inbox-req-action-btns');
          if (target.canApprove) {
            btns.appendChild(makeRunLink(
              target,
              '#approval',
              'btn-approval inbox-action-link is-xs',
              entry.isChild ? '审批该子单 →' : '进入核对与审批 →'
            ));
            if (target.patchSha256) btns.appendChild(makeRunLink(target, '#diff', 'jump', '代码改动'));
            btns.appendChild(makeRunLink(target, '#review', 'jump', '独立复核'));
          } else {
            btns.appendChild(makeRunLink(
              target,
              '',
              'btn-ghost inbox-action-link is-xs',
              entry.isChild ? '打开该子单' : '打开该工单'
            ));
            if (target.patchSha256) btns.appendChild(makeRunLink(target, '#diff', 'jump', '代码改动'));
            if (target.archivable && !target.archived && onArchiveAction) {
              var abtn = el('button', 'btn-ghost is-xs', '归档');
              abtn.type = 'button';
              (function (tItem, tStatus) {
                abtn.addEventListener('click', function () {
                  openArchiveDialog('archive', tItem, tStatus);
                });
              })(target, tMeta.text);
              btns.appendChild(abtn);
            }
          }
          row.appendChild(btns);
          actBox.appendChild(row);
        }

        if (extraAttentionCount > 0 && group.descendantCount > 0) {
          var moreBtn = el('button', 'btn-ghost is-xs', '另有 ' + helpers.num(extraAttentionCount) + ' 条异常子单 · 展开全部子单查看');
          moreBtn.type = 'button';
          (function (gKey) {
            moreBtn.addEventListener('click', function () {
              manualExpand[gKey] = true;
              ui.lastRenderSig = '';
              paintList();
            });
          })(group.groupKey);
          actBox.appendChild(moreBtn);
        }
        card.appendChild(actBox);
      }

      // 根单归档说明与有依据的后继链接
      if (rootItem.archived) {
        var archBox = el('div', 'inbox-archive-box');
        var archHead = el('div', 'inbox-archive-head');
        archHead.appendChild(el('span', null, '已归档异常单 · 原分类：异常与待处理'));
        if (rootItem.archivedAt) {
          var archTime = el('span', 'inbox-archive-time', '归档于 ' + helpers.shortTime(rootItem.archivedAt));
          archTime.title = '归档时间：' + helpers.timeOf(rootItem.archivedAt);
          archHead.appendChild(archTime);
        }
        archBox.appendChild(archHead);
        if (rootItem.archiveReason) {
          archBox.appendChild(el('div', 'inbox-archive-reason', '归档原因：' + rootItem.archiveReason));
        }
        card.appendChild(archBox);
      }

      var rootSucc = renderSuccessorLinks(rootItem, forest.byProject[rootItem.projectId]);
      if (rootSucc) card.appendChild(rootSucc);

      // 另一归档分区存在关联子单时的只读隔离提示
      if (group.otherZoneCount > 0) {
        var isoNote = el('div', 'inbox-iso-note');
        var targetScope = ui.archiveScope === 'active' ? 'archived' : 'active';
        isoNote.appendChild(el('span', null,
          ui.archiveScope === 'active'
            ? ('另有 ' + helpers.num(group.otherZoneCount) + ' 条关联子单已归档（未计入当前未归档视图）')
            : ('同需求另有 ' + helpers.num(group.otherZoneCount) + ' 条关联工单处于未归档区')));
        var swBtn = el('button', 'btn-ghost is-xs', ui.archiveScope === 'active' ? '切至已归档查看' : '切回未归档查看');
        swBtn.type = 'button';
        (function (nextScope) {
          swBtn.addEventListener('click', function () {
            ui.archiveScope = nextScope;
            ui.lastRenderSig = '';
            renderAll();
            notifyFilterChange();
          });
        })(targetScope);
        isoNote.appendChild(swBtn);
        card.appendChild(isoNote);
      }

      // 操作栏 + 折叠/展开关联子工单树
      var foot = el('div', 'inbox-req-foot');
      foot.appendChild(renderActionButtonSet(rootItem, stMeta, false));

      if (group.rootView.children.length) {
        var expanded = isGroupExpanded(group, filterActive);
        treeSeq += 1;
        var treeId = 'inboxTree_' + treeSeq;
        var summaryParts = [];
        if (summary.pendingChildCount > 0) summaryParts.push(helpers.num(summary.pendingChildCount) + ' 待批');
        if (summary.runningChildCount > 0) summaryParts.push(helpers.num(summary.runningChildCount) + ' 进行中');
        if (summary.attentionChildCount > 0) summaryParts.push(helpers.num(summary.attentionChildCount) + ' 异常');
        if (summary.waitingChildCount > 0) summaryParts.push(helpers.num(summary.waitingChildCount) + ' 等待中');
        var subNote = summaryParts.length ? ('（' + summaryParts.join(' · ') + '）') : '';
        var toggleLabel = expanded
          ? ('收起关联子单（共 ' + helpers.num(group.descendantCount) + ' 条）')
          : ('展开 ' + helpers.num(group.descendantCount) + ' 条关联子单' + subNote);

        var toggleBtn = el('button', 'btn-ghost inbox-tree-toggle' + (expanded ? ' is-open' : ''), toggleLabel);
        toggleBtn.type = 'button';
        toggleBtn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
        toggleBtn.setAttribute('aria-controls', treeId);
        (function (gKey, curExpanded) {
          toggleBtn.addEventListener('click', function () {
            manualExpand[gKey] = !curExpanded;
            ui.lastRenderSig = '';
            paintList();
          });
        })(group.groupKey, expanded);
        foot.appendChild(toggleBtn);
        card.appendChild(foot);

        if (expanded) {
          var treeWrap = el('div', 'inbox-tree-wrap');
          treeWrap.id = treeId;
          var treeUl = el('ul', 'inbox-tree-list');
          for (var ch = 0; ch < group.rootView.children.length; ch += 1) {
            treeUl.appendChild(renderChildTreeNode(group.rootView.children[ch], forest, filterActive));
          }
          treeWrap.appendChild(treeUl);
          card.appendChild(treeWrap);
        }
      } else {
        card.appendChild(foot);
      }

      return card;
    }

    // 平铺清单视图卡片（完整保留既有平铺清单能力，并补充父单/异常关系/后继线索）
    function renderFlatItemCard(item, forest) {
      var stMeta = itemStatusMeta(item);
      var key = nodeKeyOf(item.projectId, item.runId);
      var node = forest.byKey[key];
      var isFocused = ui.focusRunKey && ui.focusRunKey === key;
      var card = el('article', 'inbox-item is-' + (item.bucket || 'history') +
        (item.archived ? ' is-archived' : '') + (isFocused ? ' is-focused' : ''));
      card.setAttribute('data-run-key', key);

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
        var pNode = node && node.parentKey ? forest.byKey[node.parentKey] : null;
        if (pNode) {
          idRow.appendChild(makeRunLink(
            pNode.item,
            '',
            'chip inbox-parent-chip',
            '父需求 ' + (pNode.item.shortRunId || helpers.short(pNode.item.runId))
          ));
        } else {
          idRow.appendChild(el('span', 'chip', '父单 ' + helpers.short(item.parentRunId)));
        }
      }
      var relBadge = renderRelationBadge(node);
      if (relBadge) idRow.appendChild(relBadge);
      card.appendChild(idRow);

      if (node && node.relationNote) {
        card.appendChild(el('div', 'inbox-relation-note', node.relationNote));
      }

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
        var rcUp = String(item.reasonCode || '').toUpperCase();
        var noteText = rcUp === 'BUDGET_PAUSED'
          ? (item.autonomyDetail ? clipText(item.autonomyDetail, 140) : '本单预算余额不足，已暂停下一次调用')
          : (rcUp === 'QUOTA_5H'
            ? '遇到五小时限额，已暂停自动推进'
            : (item.autonomyDetail ? clipText(item.autonomyDetail, 120) : (item.autonomyStatus === 'paused' ? '自主调度已暂停，请打开工单查看原因' : '')));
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

      var flatSucc = renderSuccessorLinks(item, forest.byProject[item.projectId]);
      if (flatSucc) card.appendChild(flatSucc);

      card.appendChild(renderActionButtonSet(item, stMeta, false));
      return card;
    }

    function renderGroupedSection(bucketKey, groups, forest, filterActive) {
      var meta = SECTION_META[bucketKey] || SECTION_META.history;
      var sec = el('section', 'card inbox-group is-' + bucketKey);
      var head = el('div', 'inbox-group-head');
      var h2 = el('h2', null, meta.title);
      var runCount = 0;
      for (var r = 0; r < groups.length; r += 1) runCount += groups[r].matchedRunCount;
      h2.appendChild(el('span', 'pill tone-' + meta.tone,
        helpers.num(groups.length) + ' 组需求 · ' + helpers.num(runCount) + ' 单'));
      head.appendChild(h2);
      head.appendChild(el('span', 'inbox-group-sub', meta.sub));
      sec.appendChild(head);

      if (!groups.length) {
        sec.appendChild(el('p', 'empty', bucketKey === 'pending_approval' ? '当前没有待我审批的需求或子单' : '该分类下暂无需求'));
        return sec;
      }
      var list = el('div', 'inbox-list');
      for (var i = 0; i < groups.length; i += 1) {
        list.appendChild(renderRequirementGroupCard(groups[i], forest, filterActive));
      }
      sec.appendChild(list);
      return sec;
    }

    function renderFlatSection(bucketKey, items, forest) {
      var meta = SECTION_META[bucketKey] || SECTION_META.history;
      var sec = el('section', 'card inbox-group is-' + bucketKey);
      var head = el('div', 'inbox-group-head');
      var h2 = el('h2', null, meta.title);
      h2.appendChild(el('span', 'pill tone-' + meta.tone, helpers.num(items.length) + ' 单'));
      head.appendChild(h2);
      head.appendChild(el('span', 'inbox-group-sub', meta.sub));
      sec.appendChild(head);

      if (!items.length) {
        sec.appendChild(el('p', 'empty', bucketKey === 'pending_approval' ? '当前没有待我审批的工单' : '该分类下暂无工单'));
        return sec;
      }
      var list = el('div', 'inbox-list');
      for (var i = 0; i < items.length; i += 1) {
        list.appendChild(renderFlatItemCard(items[i], forest));
      }
      sec.appendChild(list);
      return sec;
    }

    // 防止筛选/归档切换隐藏真实待批或异常工单：始终在顶部提示并提供直达原工单的入口。
    function paintActionGuard(unarchivedItems, surfacedKeys) {
      var hiddenPending = [];
      var hiddenAttention = [];
      for (var i = 0; i < unarchivedItems.length; i += 1) {
        var it = unarchivedItems[i];
        var k = nodeKeyOf(it.projectId, it.runId);
        if (surfacedKeys[k]) continue;
        if (it.canApprove) hiddenPending.push(it);
        else if (it.bucket === 'attention') hiddenAttention.push(it);
      }
      if (!hiddenPending.length && !hiddenAttention.length) {
        refs.actionGuard.hidden = true;
        clear(refs.actionGuard);
        return;
      }

      refs.actionGuard.hidden = false;
      clear(refs.actionGuard);
      var card = el('div', 'card inbox-guard-card' + (hiddenPending.length ? ' is-pending' : ' is-attention'));
      var top = el('div', 'inbox-guard-top');
      var msgParts = [];
      if (hiddenPending.length) msgParts.push(helpers.num(hiddenPending.length) + ' 条待我审批');
      if (hiddenAttention.length) msgParts.push(helpers.num(hiddenAttention.length) + ' 条异常待处理');
      var childCnt = hiddenPending.concat(hiddenAttention).filter(function (x) { return !!x.parentRunId; }).length;
      var msg = '当前视图/筛选下未显示 ' + msgParts.join('、') + ' 的未归档工单' +
        (childCnt > 0 ? ('（含 ' + helpers.num(childCnt) + ' 条子工单）') : '') +
        '；所有审批与异常处理均直达原工单本身：';
      top.appendChild(el('span', 'inbox-guard-msg', msg));

      var resetBtn = el('button', 'btn-ghost is-xs', hiddenPending.length ? '切到未归档·待我审批' : '查看全部未归档');
      resetBtn.type = 'button';
      resetBtn.addEventListener('click', function () {
        ui.archiveScope = 'active';
        ui.bucket = hiddenPending.length ? 'pending_approval' : 'all';
        ui.query = '';
        if (refs.searchInput) refs.searchInput.value = '';
        ui.lastRenderSig = '';
        renderAll();
        notifyFilterChange();
      });
      top.appendChild(resetBtn);
      card.appendChild(top);

      var links = el('div', 'inbox-guard-links');
      var directList = hiddenPending.concat(hiddenAttention.slice(0, 4));
      for (var d = 0; d < directList.length; d += 1) {
        var t = directList[d];
        var labelText = (t.canApprove ? '审批 ' : '处理 ') +
          (t.parentRunId ? '子单 ' : '') +
          (t.shortRunId || helpers.short(t.runId)) +
          (t.title ? (' · ' + clipText(t.title, 24)) : '');
        links.appendChild(makeRunLink(
          t,
          t.canApprove ? '#approval' : '',
          t.canApprove ? 'btn-approval inbox-action-link is-xs' : 'btn-ghost inbox-action-link is-xs',
          labelText
        ));
      }
      card.appendChild(links);
      refs.actionGuard.appendChild(card);
    }

    // ---------- 本批待审批清单（只读集中核对 · 逐项跳转 · 跨组导航；不含任何写操作） ----------
    var BATCH_USAGE_MISSING = '收件箱接口未提供（本清单不额外拉取工单产物）';
    var batchRowsCache = [];
    var batchModelCache = null;

    function isFiniteNum(v) {
      return typeof v === 'number' && isFinite(v);
    }

    function loadBatchPrefs() {
      try {
        var raw = global.sessionStorage.getItem(BATCH_PREFS_KEY);
        if (!raw) return;
        var parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object') return;
        if (typeof parsed.expanded === 'boolean') ui.batchExpanded = parsed.expanded;
        if (typeof parsed.cursorKey === 'string') ui.batchCursorKey = parsed.cursorKey;
        if (isFiniteNum(parsed.cursorIndex) && parsed.cursorIndex >= 0) {
          ui.batchCursorIndex = Math.floor(parsed.cursorIndex);
        }
      } catch (e) { /* 忽略：存储不可用时仅保留本次页面内记忆 */ }
    }

    function saveBatchPrefs() {
      try {
        global.sessionStorage.setItem(BATCH_PREFS_KEY, JSON.stringify({
          expanded: !!ui.batchExpanded,
          cursorKey: ui.batchCursorKey || '',
          cursorIndex: isFiniteNum(ui.batchCursorIndex) && ui.batchCursorIndex >= 0 ? Math.floor(ui.batchCursorIndex) : 0
        }));
      } catch (e) { /* 忽略 */ }
    }

    // 仅采纳接口明确判定的版本：可审批、仍待决定、未归档；判定字段缺失一律不纳入，绝不猜测。
    function batchJudgement(item) {
      if (!item || !item.projectId || !item.runId) return { included: false, unknown: false };
      if (item.canApprove !== true) {
        return { included: false, unknown: item.canApprove === undefined || item.canApprove === null };
      }
      if (item.archived === true) return { included: false, unknown: false };
      var ap = String(item.approvalState || '').trim().toLowerCase();
      var st = String(item.state || '').trim().toLowerCase();
      if (ap === 'approved' || ap === 'rejected' || st === 'approved' || st === 'rejected') {
        return { included: false, unknown: false };
      }
      if (typeof item.archived !== 'boolean') return { included: false, unknown: true };
      return { included: true, unknown: false };
    }

    function batchChangeInfo(item) {
      var stat = item && item.changeStat ? String(item.changeStat).trim() : '';
      if (stat) return { text: stat, missing: [] };
      var hasFiles = isFiniteNum(item && item.changedFileCount);
      var hasAdded = isFiniteNum(item && item.linesAdded);
      var hasDeleted = isFiniteNum(item && item.linesDeleted);
      if (!hasFiles && !hasAdded && !hasDeleted) {
        return { text: '', missing: ['文件变化'] };
      }
      var parts = [];
      var missing = [];
      if (hasFiles) parts.push(helpers.num(item.changedFileCount) + ' 个文件');
      else missing.push('变更文件数');
      if (hasAdded && hasDeleted) {
        parts.push('+' + helpers.num(item.linesAdded) + ' / −' + helpers.num(item.linesDeleted));
      } else if (hasAdded) {
        parts.push('+' + helpers.num(item.linesAdded) + '（删行未提供）');
        missing.push('删行数');
      } else if (hasDeleted) {
        parts.push('−' + helpers.num(item.linesDeleted) + '（增行未提供）');
        missing.push('增行数');
      } else {
        missing.push('增删行数');
      }
      return { text: parts.join(' · '), missing: missing };
    }

    function batchPatchText(item) {
      if (item.patchSummary) return clipText(item.patchSummary, MAX_BATCH_PATCH_LEN);
      if (item.shortPatchSha) return '补丁 ' + item.shortPatchSha + '（接口未提供摘要）';
      if (item.patchSha256) return '补丁 ' + helpers.short(item.patchSha256) + '（接口未提供摘要）';
      return '';
    }

    // 按「项目 + 原始工单」归组；同组每份真正待批的版本各占一行，不合并、不去重丢失。
    function collectBatch(model) {
      var out = { rows: [], groups: [], groupCount: 0, unknownSkipped: 0 };
      if (!ui.data || !model || !Array.isArray(model.scoped)) return out;
      var byKey = (model.forest && model.forest.byKey) || Object.create(null);
      var groupMap = Object.create(null);
      var groupOrder = [];
      for (var i = 0; i < model.scoped.length; i += 1) {
        var it = model.scoped[i];
        var judge = batchJudgement(it);
        if (!judge.included) {
          if (judge.unknown) out.unknownSkipped += 1;
          continue;
        }
        var key = nodeKeyOf(it.projectId, it.runId);
        var node = byKey[key];
        var rootNode = node && node.rootKey ? byKey[node.rootKey] : null;
        var rootItem = rootNode && rootNode.item ? rootNode.item : it;
        var rootRel = rootNode ? (rootNode.relation || '') : '';
        var rootRawParent = String(rootItem.parentRunId || '').trim();
        var groupDetached = !!rootRawParent;
        var groupSortId = (groupDetached && rootRel === 'missing_parent') ? rootRawParent : String(rootItem.runId || '');
        var gKey = nodeKeyOf(it.projectId, groupSortId);
        var group = groupMap[gKey];
        if (!group) {
          group = {
            key: gKey,
            projectId: it.projectId,
            sortRootId: groupSortId,
            rootItem: rootItem,
            parentRunId: rootRawParent,
            detachedParent: groupDetached,
            relation: rootRel,
            relationNote: rootNode ? (rootNode.relationNote || '') : '',
            rows: []
          };
          groupMap[gKey] = group;
          groupOrder.push(group);
        }
        var itemRawParent = String(it.parentRunId || '').trim();
        var itemRel = node ? (node.relation || '') : '';
        var rowDetached = !!itemRawParent && itemRel !== 'child';
        var row = {
          key: key,
          item: it,
          rootItem: rootItem,
          groupKey: gKey,
          parentRunId: itemRawParent,
          detachedParent: rowDetached,
          relation: itemRel,
          relationNote: node ? (node.relationNote || '') : '',
          index: 0
        };
        group.rows.push(row);
      }

      // 稳定排序：组按项目与原始工单号，组内按时间先后，保证刷新后顺序不跳动。
      groupOrder.sort(function (a, b) {
        if (a.projectId !== b.projectId) return a.projectId < b.projectId ? -1 : 1;
        var ra = String(a.sortRootId || '');
        var rb = String(b.sortRootId || '');
        return ra === rb ? 0 : (ra < rb ? -1 : 1);
      });
      var ordered = [];
      for (var g = 0; g < groupOrder.length; g += 1) {
        groupOrder[g].rows.sort(function (a, b) { return compareTimeAsc(a.item, b.item); });
        for (var r = 0; r < groupOrder[g].rows.length; r += 1) ordered.push(groupOrder[g].rows[r]);
      }
      for (var o = 0; o < ordered.length; o += 1) ordered[o].index = o;

      out.rows = ordered;
      out.groups = groupOrder;
      out.groupCount = groupOrder.length;
      return out;
    }

    // 当前项仍待批则保持指向；已被处理移出清单时按原位置指向紧随其后的下一张。
    function resolveBatchCursor(rows) {
      var prevKey = ui.batchCursorKey;
      var prevIdx = ui.batchCursorIndex;
      if (!rows.length) {
        ui.batchCursorKey = '';
        ui.batchCursorIndex = 0;
        if (prevKey !== ui.batchCursorKey || prevIdx !== ui.batchCursorIndex) saveBatchPrefs();
        return -1;
      }
      var idx = -1;
      if (ui.batchCursorKey) {
        for (var i = 0; i < rows.length; i += 1) {
          if (rows[i].key === ui.batchCursorKey) { idx = i; break; }
        }
      }
      if (idx < 0) {
        idx = Math.min(Math.max(ui.batchCursorIndex, 0), rows.length - 1);
        ui.batchCursorKey = rows[idx].key;
      }
      ui.batchCursorIndex = idx;
      if (prevKey !== ui.batchCursorKey || prevIdx !== ui.batchCursorIndex) saveBatchPrefs();
      return idx;
    }

    function setBatchCursor(rowKey, rowIndex, skipPaint) {
      ui.batchCursorKey = rowKey || '';
      ui.batchCursorIndex = isFiniteNum(rowIndex) && rowIndex >= 0 ? Math.floor(rowIndex) : 0;
      saveBatchPrefs();
      ui.batchRenderSig = '';
      if (!skipPaint && batchModelCache) {
        paintBatch(batchModelCache);
      }
    }

    function goBatchOffset(offset) {
      var rows = batchRowsCache;
      if (!rows.length) return;
      var cur = resolveBatchCursor(rows);
      var next = cur + offset;
      if (next < 0 || next >= rows.length) return;
      var target = rows[next];
      setBatchCursor(target.key, next);
      if (onOpenRun) onOpenRun(target.item, '#approval');
    }

    // 在下方既有清单中展开并滚动到该工单（沿用现有聚焦机制，仅在点击时触发，不自动滚动）。
    function focusBatchItemInList(item, rowKey, rowIndex) {
      if (!item) return;
      if (rowKey) setBatchCursor(rowKey, rowIndex, true);
      ui.archiveScope = 'active';
      if (ui.bucket !== 'all' && ui.bucket !== item.bucket) ui.bucket = 'all';
      ui.query = '';
      if (refs.searchInput) refs.searchInput.value = '';
      ui.focusRunKey = nodeKeyOf(item.projectId, item.runId);
      ui.pendingFocusScroll = true;
      ui.lastRenderSig = '';
      renderAll();
      notifyFilterChange();
    }

    function batchUnknownNote(count) {
      return el('p', 'inbox-batch-unknown',
        '另有 ' + helpers.num(count) + ' 条工单缺少可审批或归档判定字段，未纳入本清单（不做猜测）。');
    }

    function renderBatchRow(row, cursor) {
      var item = row.item;
      var isCurrent = row.index === cursor;
      var wrap = el('div', 'inbox-batch-row' + (isCurrent ? ' is-current' : ''));

      var main = el('div', 'inbox-batch-row-main');
      var titleLink = makeRunLink(item, '#approval', 'inbox-batch-row-title', item.title ? String(item.title) : '未命名任务');
      (function (rowKey, rowIndex) {
        titleLink.addEventListener('click', function () { setBatchCursor(rowKey, rowIndex); });
      })(row.key, row.index);
      main.appendChild(titleLink);

      var isAssociated = !!row.parentRunId || String(row.rootItem.runId || '') !== String(item.runId || '');
      var idPill = el('span', 'pill is-mono',
        (isAssociated ? '关联修订单 ' : '主单 ') + (item.shortRunId || helpers.short(item.runId)));
      idPill.title = '完整工单号：' + item.runId;
      main.appendChild(idPill);
      if (row.detachedParent) {
        var relLabel = row.relation === 'cross_project'
          ? ('父单 ' + helpers.short(row.parentRunId) + ' 属其他项目')
          : ((row.relation === 'cycle' || row.relation === 'self_cycle')
            ? '父单关联异常已断开'
            : ('父单 ' + helpers.short(row.parentRunId) + ' 未在当前列表'));
        var relPill = el('span', 'pill tone-quota', relLabel);
        if (row.relationNote) relPill.title = row.relationNote;
        main.appendChild(relPill);
      }
      if (isCurrent) main.appendChild(el('span', 'chip', '当前项'));
      wrap.appendChild(main);

      var changeInfo = batchChangeInfo(item);
      var patchText = batchPatchText(item);
      var unknown = [];
      var facts = el('dl', 'inbox-batch-facts');
      facts.appendChild(el('dt', null, '文件变化'));
      facts.appendChild(el('dd', null, changeInfo.text || '未提供'));
      for (var mi = 0; mi < changeInfo.missing.length; mi += 1) {
        unknown.push(changeInfo.missing[mi]);
      }
      facts.appendChild(el('dt', null, '补丁摘要'));
      facts.appendChild(el('dd', null, patchText || '未提供'));
      if (!patchText) unknown.push('补丁摘要');
      facts.appendChild(el('dt', null, '已上报执行量'));
      facts.appendChild(el('dd', null, BATCH_USAGE_MISSING));
      unknown.push('已上报执行量');
      if (!item.title) unknown.push('标题');
      wrap.appendChild(facts);

      wrap.appendChild(el('div', 'inbox-batch-unknown',
        '未提供字段：' + unknown.join('、') + '（收件箱接口未返回，本清单不额外拉取完整对话或工单产物）'));

      var actions = el('div', 'inbox-batch-row-actions');
      var approveLink = makeRunLink(item, '#approval', 'btn-approval inbox-action-link is-xs', '进入核对与审批 →');
      (function (rowKey, rowIndex) {
        approveLink.addEventListener('click', function () { setBatchCursor(rowKey, rowIndex); });
      })(row.key, row.index);
      actions.appendChild(approveLink);
      var locateBtn = el('button', 'btn-ghost is-xs', '在收件箱中定位');
      locateBtn.type = 'button';
      (function (targetItem, rowKey, rowIndex) {
        locateBtn.addEventListener('click', function () { focusBatchItemInList(targetItem, rowKey, rowIndex); });
      })(item, row.key, row.index);
      actions.appendChild(locateBtn);
      wrap.appendChild(actions);

      return wrap;
    }

    function paintBatch(model) {
      if (!refs.batch) return;
      if (model) batchModelCache = model;
      if (!ui.data) {
        refs.batch.hidden = true;
        clear(refs.batch);
        ui.batchRenderSig = '';
        batchRowsCache = [];
        return;
      }

      var batch = collectBatch(batchModelCache);
      if (ui.pendingBatchFocusSync) {
        ui.pendingBatchFocusSync = false;
        if (ui.focusRunKey) {
          for (var fi = 0; fi < batch.rows.length; fi += 1) {
            if (batch.rows[fi].key === ui.focusRunKey) {
              ui.batchCursorKey = batch.rows[fi].key;
              ui.batchCursorIndex = fi;
              saveBatchPrefs();
              break;
            }
          }
        }
      }
      var cursor = resolveBatchCursor(batch.rows);
      batchRowsCache = batch.rows;

      var sig = JSON.stringify([
        ui.batchExpanded,
        ui.batchCursorKey,
        cursor,
        ui.project,
        batch.unknownSkipped,
        batch.groupCount,
        batch.groups.map(function (grp) {
          var rt = grp.rootItem;
          return [
            grp.key, grp.projectId, grp.detachedParent, grp.relation, grp.parentRunId,
            rt.runId, rt.shortRunId, rt.title, rt.projectName
          ];
        }),
        batch.rows.map(function (row) {
          var it = row.item;
          return [
            row.key, row.groupKey, row.detachedParent, row.relation, row.parentRunId,
            it.stateVersion, it.state, it.approvalState, it.shortRunId, it.title, it.updatedAt,
            it.changeStat, it.changedFileCount, it.linesAdded, it.linesDeleted,
            it.patchSummary, it.shortPatchSha, it.patchSha256
          ];
        })
      ]);
      if (ui.batchRenderSig === sig && refs.batch.firstChild) return;
      ui.batchRenderSig = sig;

      refs.batch.hidden = false;
      clear(refs.batch);

      var head = el('div', 'inbox-batch-head');
      var toggle = el('button', 'inbox-batch-toggle');
      toggle.type = 'button';
      toggle.setAttribute('aria-expanded', ui.batchExpanded ? 'true' : 'false');
      toggle.setAttribute('aria-controls', 'inboxBatchBody');
      var caret = el('span', 'inbox-batch-caret', ui.batchExpanded ? '▾' : '▸');
      caret.setAttribute('aria-hidden', 'true');
      toggle.appendChild(caret);
      toggle.appendChild(el('span', 'inbox-batch-title', '本批待审批'));
      toggle.appendChild(el('span', 'pill tone-approval',
        helpers.num(batch.rows.length) + ' 项 · ' + helpers.num(batch.groupCount) + ' 组'));
      toggle.appendChild(el('span', 'inbox-batch-toggle-state', ui.batchExpanded ? '收起' : '展开'));
      toggle.addEventListener('click', function () {
        ui.batchExpanded = !ui.batchExpanded;
        saveBatchPrefs();
        ui.batchRenderSig = '';
        paintBatch(null);
      });
      head.appendChild(toggle);

      var nav = el('div', 'inbox-batch-nav');
      nav.appendChild(el('span', 'inbox-batch-counter',
        batch.rows.length
          ? ('第 ' + helpers.num(cursor + 1) + ' / 共 ' + helpers.num(batch.rows.length) + ' 项')
          : '共 0 项'));
      if (batch.rows.length) {
        var prevBtn = el('button', 'btn-ghost is-xs', '上一张');
        prevBtn.type = 'button';
        prevBtn.disabled = cursor <= 0;
        prevBtn.addEventListener('click', function () { goBatchOffset(-1); });
        var nextBtn = el('button', 'btn-ghost is-xs', '下一张');
        nextBtn.type = 'button';
        nextBtn.disabled = cursor >= batch.rows.length - 1;
        nextBtn.addEventListener('click', function () { goBatchOffset(1); });
        nav.appendChild(prevBtn);
        nav.appendChild(nextBtn);
      }
      head.appendChild(nav);
      refs.batch.appendChild(head);

      refs.batch.appendChild(el('p', 'inbox-batch-note',
        '只列出接口明确判定为可审批、仍待决定且未归档的版本，按项目与原始工单归组，同组每份待批版本各占一行。' +
        '范围：' + (ui.project ? ('项目 ' + ui.project) : '全部已授权项目') +
        '，不受下方状态分桶与搜索影响。逐项跳转仅打开对应工单的人工审批区，审批仍需逐项人工确认。'));

      var body = el('div', 'inbox-batch-body');
      body.id = 'inboxBatchBody';
      if (!ui.batchExpanded) {
        body.hidden = true;
        refs.batch.appendChild(body);
        return;
      }

      if (!batch.rows.length) {
        body.appendChild(el('p', 'empty', '当前没有待审批的版本'));
        if (batch.unknownSkipped > 0) body.appendChild(batchUnknownNote(batch.unknownSkipped));
        refs.batch.appendChild(body);
        return;
      }

      for (var g = 0; g < batch.groups.length; g += 1) {
        var group = batch.groups[g];
        var rootItem = group.rootItem;
        var gWrap = el('div', 'inbox-batch-group');
        var gHead = el('div', 'inbox-batch-group-head');
        var projLabel = rootItem.projectName && rootItem.projectName !== rootItem.projectId
          ? rootItem.projectName + ' (' + rootItem.projectId + ')'
          : rootItem.projectId;
        gHead.appendChild(el('span', 'pill', '项目 ' + projLabel));
        if (group.detachedParent && group.relation === 'missing_parent') {
          var missPill = el('span', 'pill is-mono', '父单 ' + helpers.short(group.parentRunId));
          missPill.title = '完整父工单号：' + group.parentRunId + '（未在当前收件箱列表中）';
          gHead.appendChild(missPill);
          gHead.appendChild(el('span', 'inbox-batch-group-title', '父单未在当前列表'));
        } else if (group.detachedParent) {
          var detPill = el('span', 'pill is-mono', '关联修订单 ' + (rootItem.shortRunId || helpers.short(rootItem.runId)));
          detPill.title = '完整工单号：' + rootItem.runId;
          gHead.appendChild(detPill);
          gHead.appendChild(el('span', 'inbox-batch-group-title', rootItem.title || '未命名任务'));
        } else {
          var rootPill = el('span', 'pill is-mono',
            '原始工单 ' + (rootItem.shortRunId || helpers.short(rootItem.runId)));
          rootPill.title = '完整原始工单号：' + rootItem.runId;
          gHead.appendChild(rootPill);
          gHead.appendChild(el('span', 'inbox-batch-group-title', rootItem.title || '未命名原始工单'));
        }
        gHead.appendChild(el('span', 'chip', '本组 ' + helpers.num(group.rows.length) + ' 份待批'));
        gWrap.appendChild(gHead);
        for (var r = 0; r < group.rows.length; r += 1) {
          gWrap.appendChild(renderBatchRow(group.rows[r], cursor));
        }
        body.appendChild(gWrap);
      }
      if (batch.unknownSkipped > 0) body.appendChild(batchUnknownNote(batch.unknownSkipped));
      refs.batch.appendChild(body);
    }

    function syncModeControls(unarchivedCount, archivedCount, visibleGroupsCount, visibleRunsCount, zoneTotalRuns, pendingCount) {
      var isGrouped = ui.viewMode === 'grouped';
      var isArchived = ui.archiveScope === 'archived';

      refs.btnGrouped.classList.toggle('is-active', isGrouped);
      refs.btnGrouped.setAttribute('aria-pressed', isGrouped ? 'true' : 'false');
      refs.btnFlat.classList.toggle('is-active', !isGrouped);
      refs.btnFlat.setAttribute('aria-pressed', !isGrouped ? 'true' : 'false');

      refs.btnActiveZone.classList.toggle('is-active', !isArchived);
      refs.btnActiveZone.setAttribute('aria-pressed', !isArchived ? 'true' : 'false');
      refs.btnActiveZone.textContent = '未归档（' + helpers.num(unarchivedCount) + '）';

      refs.btnArchivedZone.classList.toggle('is-active', isArchived);
      refs.btnArchivedZone.setAttribute('aria-pressed', isArchived ? 'true' : 'false');
      refs.btnArchivedZone.textContent = '已归档（' + helpers.num(archivedCount) + '）';

      clear(refs.statsBar);
      if (!ui.data) return;

      var zoneName = isArchived ? '已归档' : '未归档';
      var totalChip = el('span', 'inbox-stat-chip', zoneName + '总工单 ' + helpers.num(zoneTotalRuns) + ' 单');
      totalChip.title = '当前归档分区内去重后的工单总数（不含另一分区，不重复计数）';
      refs.statsBar.appendChild(totalChip);

      if (isGrouped) {
        var reqChip = el('span', 'inbox-stat-chip is-accent', '可见需求 ' + helpers.num(visibleGroupsCount) + ' 组');
        reqChip.title = '当前筛选下可见的顶层需求与独立项组数（按同项目关联关系归组，不含仅作上下文展示的父单）';
        refs.statsBar.appendChild(reqChip);
      }

      var runChip = el('span', 'inbox-stat-chip', '可见工单 ' + helpers.num(visibleRunsCount) + ' 单');
      runChip.title = '当前筛选命中的去重工单数，与平铺清单计数完全一致';
      refs.statsBar.appendChild(runChip);

      if (pendingCount > 0) {
        var pChip = el('span', 'inbox-stat-chip is-approval', '待我审批 ' + helpers.num(pendingCount) + ' 单');
        pChip.title = '未归档分区中处于待人工审批状态的去重工单数（含子工单）';
        refs.statsBar.appendChild(pChip);
      }
    }

    function paintBuckets(unarchivedItems) {
      if (ui.archiveScope === 'archived') {
        refs.buckets.hidden = true;
        clear(refs.buckets);
        refs.clearBtn.hidden = !(ui.project || String(ui.query || '').trim() || ui.archiveScope === 'archived');
        return;
      }
      refs.buckets.hidden = false;
      var tokens = queryTokens();
      var matched = tokens.length
        ? unarchivedItems.filter(function (it) { return matchesQuery(it, tokens); })
        : unarchivedItems;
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
            renderAll();
            notifyFilterChange();
          });
        })(b.key);
        refs.buckets.appendChild(btn);
      }

      refs.clearBtn.hidden = !(ui.bucket !== 'all' || ui.project || String(ui.query || '').trim());
    }

    function computeRenderModel() {
      var scoped = scopedAllItems();
      var unarchived = [];
      var archived = [];
      var pendingCount = 0;
      for (var i = 0; i < scoped.length; i += 1) {
        if (scoped[i].archived) archived.push(scoped[i]);
        else {
          unarchived.push(scoped[i]);
          if (scoped[i].canApprove) pendingCount += 1;
        }
      }
      var forest = buildProjectForest(scoped, ui.data && ui.data.items);
      var tokens = queryTokens();
      var zoneItems = ui.archiveScope === 'archived' ? archived : unarchived;

      var groups = buildPartitionGroups(forest, ui.archiveScope);
      var evalRes = evaluateGroups(groups, ui.bucket, tokens, ui.archiveScope);

      var flatMatched = tokens.length
        ? zoneItems.filter(function (it) { return matchesQuery(it, tokens); })
        : zoneItems;
      var flatShown = (ui.archiveScope === 'active' && ui.bucket !== 'all')
        ? flatMatched.filter(function (it) { return it.bucket === ui.bucket; })
        : flatMatched;

      return {
        scoped: scoped,
        unarchived: unarchived,
        archived: archived,
        pendingCount: pendingCount,
        zoneItems: zoneItems,
        forest: forest,
        tokens: tokens,
        visibleGroups: evalRes.visibleGroups,
        visibleMatchedRuns: evalRes.visibleMatchedRuns,
        filterActive: evalRes.filterActive,
        flatShown: flatShown
      };
    }

    function paintList(model) {
      var m = model || computeRenderModel();
      var expandSig = [];
      for (var ek in manualExpand) {
        if (manualExpand[ek] === true || manualExpand[ek] === false) {
          expandSig.push(ek + '=' + (manualExpand[ek] ? '1' : '0'));
        }
      }
      expandSig.sort();

      var sig = JSON.stringify([
        ui.loading,
        ui.error,
        ui.viewMode,
        ui.archiveScope,
        ui.bucket,
        ui.project,
        ui.query,
        ui.focusRunKey,
        expandSig,
        ui.data ? ui.data.generatedAt : '',
        m.scoped.map(function (it) {
          return [
            it.projectId, it.runId, it.parentRunId, it.state, it.bucket, it.canApprove,
            it.approvalState, it.updatedAt, it.patchSha256, it.reviewSha256, it.approvalSummary,
            it.archived, it.archivable, it.restorable, it.archiveReason, it.archivedAt, it.stateVersion,
            it.activeClient, it.waitingOn, it.lastCompletedStage
          ];
        })
      ]);

      // 统计哪些未归档待批/异常工单已在当前列表卡片中直接露出入口
      var surfacedKeys = Object.create(null);
      if (ui.archiveScope === 'active') {
        if (ui.viewMode === 'grouped') {
          for (var sg = 0; sg < m.visibleGroups.length; sg += 1) {
            var grp = m.visibleGroups[sg];
            for (var sn = 0; sn < grp.realNodes.length; sn += 1) {
              var sItem = grp.realNodes[sn].item;
              if (isActionableItem(sItem)) {
                surfacedKeys[nodeKeyOf(sItem.projectId, sItem.runId)] = true;
              }
            }
          }
        } else {
          for (var sf = 0; sf < m.flatShown.length; sf += 1) {
            var fItem = m.flatShown[sf];
            if (isActionableItem(fItem)) {
              surfacedKeys[nodeKeyOf(fItem.projectId, fItem.runId)] = true;
            }
          }
        }
      }
      paintActionGuard(m.unarchived, surfacedKeys);

      if (ui.lastRenderSig === sig && refs.list.firstChild) return;
      ui.lastRenderSig = sig;
      treeSeq = 0;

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

      if (ui.archiveScope === 'archived') {
        var zoneNote = el('div', 'card inbox-archived-zone-note');
        zoneNote.appendChild(el('span', null,
          '已归档分区：共 ' + helpers.num(m.archived.length) + ' 条已归档异常单，与未归档工单严格隔离；可展开核对原状态、归档原因及后继链接，或单张恢复。'));
        var backActiveBtn = el('button', 'btn-ghost is-xs', '返回未归档');
        backActiveBtn.type = 'button';
        backActiveBtn.addEventListener('click', function () {
          ui.archiveScope = 'active';
          ui.lastRenderSig = '';
          renderAll();
          notifyFilterChange();
        });
        zoneNote.appendChild(backActiveBtn);
        refs.list.appendChild(zoneNote);
      }

      if (ui.viewMode === 'grouped') {
        if (!m.visibleGroups.length) {
          var noGroupCard = el('div', 'card');
          var emptyMsg = ui.archiveScope === 'archived'
            ? (m.archived.length ? '当前筛选条件下没有匹配的已归档工单。' : '当前项目范围内暂无已归档工单。')
            : ((m.tokens.length || ui.project || ui.bucket !== 'all')
              ? '当前筛选条件下没有匹配的需求或工单。'
              : '已授权项目中暂无未归档工单记录。');
          noGroupCard.appendChild(el('p', 'empty', emptyMsg));
          refs.list.appendChild(noGroupCard);
          return;
        }

        if (ui.archiveScope === 'archived') {
          var archSec = el('section', 'card inbox-group is-history');
          var archHead = el('div', 'inbox-group-head');
          var archH2 = el('h2', null, '已归档工单（按需求归组）');
          archH2.appendChild(el('span', 'pill tone-archived',
            helpers.num(m.visibleGroups.length) + ' 组 · ' + helpers.num(m.visibleMatchedRuns) + ' 单'));
          archHead.appendChild(archH2);
          archHead.appendChild(el('span', 'inbox-group-sub', '仅包含已归档异常单；跨归档父需求以只读上下文头呈现，不计入计数'));
          archSec.appendChild(archHead);
          var archList = el('div', 'inbox-list');
          for (var ag = 0; ag < m.visibleGroups.length; ag += 1) {
            archList.appendChild(renderRequirementGroupCard(m.visibleGroups[ag], m.forest, m.filterActive));
          }
          archSec.appendChild(archList);
          refs.list.appendChild(archSec);
        } else if (ui.bucket !== 'all') {
          refs.list.appendChild(renderGroupedSection(ui.bucket, m.visibleGroups, m.forest, m.filterActive));
        } else {
          var bySec = { pending_approval: [], running: [], attention: [], history: [] };
          for (var gi = 0; gi < m.visibleGroups.length; gi += 1) {
            var pb = m.visibleGroups[gi].priorityBucket || 'history';
            if (!bySec[pb]) bySec.history.push(m.visibleGroups[gi]);
            else bySec[pb].push(m.visibleGroups[gi]);
          }
          refs.list.appendChild(renderGroupedSection('pending_approval', bySec.pending_approval, m.forest, m.filterActive));
          if (bySec.running.length) refs.list.appendChild(renderGroupedSection('running', bySec.running, m.forest, m.filterActive));
          if (bySec.attention.length) refs.list.appendChild(renderGroupedSection('attention', bySec.attention, m.forest, m.filterActive));
          if (bySec.history.length) refs.list.appendChild(renderGroupedSection('history', bySec.history, m.forest, m.filterActive));
        }
      } else {
        // 平铺清单模式
        if (!m.flatShown.length) {
          var noFlatCard = el('div', 'card');
          var flatEmptyMsg = ui.archiveScope === 'archived'
            ? (m.archived.length ? '当前筛选条件下没有匹配的已归档工单。' : '当前项目范围内暂无已归档工单。')
            : ((m.tokens.length || ui.project || ui.bucket !== 'all')
              ? '当前筛选条件下没有匹配的工单。'
              : '已授权项目中暂无未归档工单记录。');
          noFlatCard.appendChild(el('p', 'empty', flatEmptyMsg));
          refs.list.appendChild(noFlatCard);
          return;
        }

        if (ui.archiveScope === 'archived') {
          var flatArchSec = el('section', 'card inbox-group is-history');
          var faHead = el('div', 'inbox-group-head');
          var faH2 = el('h2', null, '已归档工单（平铺清单）');
          faH2.appendChild(el('span', 'pill tone-archived', helpers.num(m.flatShown.length) + ' 单'));
          faHead.appendChild(faH2);
          faHead.appendChild(el('span', 'inbox-group-sub', '仅展示已归档异常单，与未归档严格隔离'));
          flatArchSec.appendChild(faHead);
          var faList = el('div', 'inbox-list');
          for (var af = 0; af < m.flatShown.length; af += 1) {
            faList.appendChild(renderFlatItemCard(m.flatShown[af], m.forest));
          }
          flatArchSec.appendChild(faList);
          refs.list.appendChild(flatArchSec);
        } else if (ui.bucket !== 'all') {
          refs.list.appendChild(renderFlatSection(ui.bucket, m.flatShown, m.forest));
        } else {
          var groupedFlat = { pending_approval: [], running: [], attention: [], history: [] };
          for (var fi = 0; fi < m.flatShown.length; fi += 1) {
            var fb = m.flatShown[fi].bucket || 'history';
            if (!groupedFlat[fb]) groupedFlat.history.push(m.flatShown[fi]);
            else groupedFlat[fb].push(m.flatShown[fi]);
          }
          refs.list.appendChild(renderFlatSection('pending_approval', groupedFlat.pending_approval, m.forest));
          if (groupedFlat.running.length) refs.list.appendChild(renderFlatSection('running', groupedFlat.running, m.forest));
          if (groupedFlat.attention.length) refs.list.appendChild(renderFlatSection('attention', groupedFlat.attention, m.forest));
          if (groupedFlat.history.length) refs.list.appendChild(renderFlatSection('history', groupedFlat.history, m.forest));
        }
      }

      if (ui.pendingFocusScroll && ui.focusRunKey) {
        ui.pendingFocusScroll = false;
        var nodes = refs.list.querySelectorAll('[data-run-key]');
        for (var fn = 0; fn < nodes.length; fn += 1) {
          if (nodes[fn].getAttribute('data-run-key') === ui.focusRunKey) {
            try {
              nodes[fn].scrollIntoView({ behavior: 'smooth', block: 'center' });
            } catch (err) {
              nodes[fn].scrollIntoView();
            }
            break;
          }
        }
      }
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
          if (onProjectFilterChange) {
            onProjectFilterChange('', {
              bucket: ui.bucket,
              query: ui.query,
              viewMode: ui.viewMode,
              archiveScope: ui.archiveScope
            });
          }
        });
        refs.banner.appendChild(resetBtn);
      }
    }

    function updateMeta(model) {
      if (!ui.data) {
        refs.meta.textContent = ui.loading ? '正在加载…' : '';
        return;
      }
      var projs = ui.data.projects || [];
      var m = model || computeRenderModel();
      var parts = [
        '已授权 ' + helpers.num(projs.length) + ' 个项目',
        '全部去重 ' + helpers.num(m.scoped.length) + ' 单（未归档 ' + helpers.num(m.unarchived.length) + ' / 已归档 ' + helpers.num(m.archived.length) + '）'
      ];
      if (ui.data.generatedAt) {
        parts.push('更新于 ' + helpers.shortTime(ui.data.generatedAt));
      }
      refs.meta.textContent = parts.join(' · ');
    }

    function renderAll() {
      var model = computeRenderModel();
      var visibleRunsCount = ui.viewMode === 'grouped' ? model.visibleMatchedRuns : model.flatShown.length;
      syncProjectSelect();
      updateMeta(model);
      syncModeControls(
        model.unarchived.length,
        model.archived.length,
        model.visibleGroups.length,
        visibleRunsCount,
        model.zoneItems.length,
        model.pendingCount
      );
      updateBanner();
      paintBuckets(model.unarchived);
      preflight.render(model);
      paintBatch(model);
      paintList(model);
    }

    // 独立于待审批清单，按实际版本的完整 runId 预检，不沿用需求组或短编号。
    function createPreflight() {
      var panel = el('details', 'card inbox-preflight');
      var summary = el('summary');
      var list = el('div', 'inbox-preflight-list');
      var actions = el('div', 'inbox-preflight-actions');
      var check = el('button', 'btn-primary', '开始只读预检');
      var deselect = el('button', 'btn-ghost', '清空选择');
      var hint = el('span', 'inbox-batch-note');
      var output = el('div', 'inbox-preflight-output');
      var selected = new Map();
      var rows = [];
      var scope = '';
      var listSignature = '';
      var sequence = 0;
      var pending = false;

      panel.hidden = true;
      check.type = 'button';
      deselect.type = 'button';
      output.setAttribute('aria-live', 'polite');
      actions.append(check, deselect, hint);
      panel.append(summary, el('p', 'inbox-batch-note',
        '从当前分区的待审批和已批准工单中选择同一项目的 2～8 个版本。仅做只读检查，不代表已编译或可自动合入。'),
        list, actions, output);
      check.addEventListener('click', request);
      deselect.addEventListener('click', function () {
        selected.clear();
        invalidate();
        syncControls();
      });

      function invalidate() {
        sequence += 1;
        pending = false;
        clear(output);
      }

      function reset() {
        selected.clear();
        invalidate();
        panel.hidden = true;
      }

      function syncControls() {
        var choices = Array.from(selected.values());
        var project = choices.length ? choices[0].projectId : '';
        var count = choices.length;
        var visible = 0;
        rows.forEach(function (row) {
          row.box.checked = selected.has(row.key);
          row.box.disabled = !row.box.checked && (count >= 8 || (!!project && row.projectId !== project));
          row.label.hidden = !row.matches && !row.box.checked;
          if (!row.label.hidden) visible += 1;
        });
        summary.textContent = '批量合入预检 · 已选 ' + count + ' / 8';
        check.disabled = pending || count < 2 || count > 8;
        deselect.disabled = !count;
        if (!visible) hint.textContent = '当前项目和搜索条件下没有可选版本。';
        else if (!project) hint.textContent = '勾选首个版本后，只能选择该项目的工单。';
        else if (count === 1) hint.textContent = project + ' · 请再选一个版本。';
        else if (count === 8) hint.textContent = project + ' · 已选 8 个版本，已达上限。';
        else hint.textContent = project + ' · 已选 ' + count + ' 个版本';
      }

      function render(model) {
        if (!ui.data || ui.error || ui.loading) {
          reset();
          return;
        }
        var nextScope = ui.project + '|' + ui.archiveScope;
        if (scope !== nextScope) reset();
        scope = nextScope;
        panel.hidden = false;
        var candidates = model.zoneItems.filter(function (item) {
          return item.approvalState === 'approved' || item.canApprove === true;
        }).map(function (item) {
          return {
            key: nodeKeyOf(item.projectId, item.runId),
            projectId: item.projectId,
            runId: item.runId,
            shortPatchSha: item.shortPatchSha,
            version: JSON.stringify([item.stateVersion, item.state, item.bucket, item.approvalState, item.canApprove,
              item.patchSha256, item.shortPatchSha, item.reviewSha256, item.updatedAt]),
            matches: matchesQuery(item, model.tokens),
            text: [item.projectId, item.runId, item.canApprove ? '待审批' : '已批准',
              item.shortPatchSha && '补丁 ' + item.shortPatchSha, item.title].filter(Boolean).join(' · ')
          };
        });
        var signature = JSON.stringify(candidates);
        if (signature !== listSignature) {
          listSignature = signature;
          rows = candidates;
          clear(list);
          rows.forEach(function (row) {
            row.box = el('input');
            row.box.type = 'checkbox';
            row.label = el('label');
            row.label.append(row.box, el('span', null, row.text));
            list.appendChild(row.label);
            row.box.addEventListener('change', function () {
              if (row.box.checked) {
                selected.set(row.key, {
                  projectId: row.projectId, runId: row.runId, version: row.version, shortPatchSha: row.shortPatchSha
                });
              } else {
                selected.delete(row.key);
              }
              invalidate();
              syncControls();
            });
          });
          selected.forEach(function (choice, key) {
            if (rows.some(function (row) { return row.key === key && row.version === choice.version; })) return;
            selected.delete(key);
            invalidate();
            output.textContent = '部分工单已变更或移出当前分区，已取消相应勾选。请核对后重新预检。';
          });
        }
        syncControls();
      }

      async function request() {
        // 每次改选或版本失效都会递增序号，即使随后选回同一批也丢弃先前的响应。
        var choices = Array.from(selected.values());
        if (pending || choices.length < 2 || choices.length > 8) return;
        var project = choices[0].projectId;
        var ids = new Set(choices.map(function (row) { return row.runId; }));
        if (ids.size !== choices.length || choices.some(function (row) { return row.projectId !== project; })) return;
        var params = new URLSearchParams({ project: project });
        ids.forEach(function (id) { params.append('ticketId', id); });
        var current = ++sequence;
        pending = true;
        syncControls();
        output.textContent = '正在预检…';
        try {
          var response = await global.fetch('/api/external/batch-preflight?' + params.toString(), {
            method: 'GET', mode: 'same-origin', cache: 'no-store', redirect: 'error'
          });
          if (current !== sequence) return;
          if (response.status === 403) {
            output.textContent = '无法预检，请核对外部工作台和项目的本机授权。';
            return;
          }
          var report = await response.json();
          if (current !== sequence) return;
          var issues = report.inputIssues || [];
          if (!response.ok || issues.length) {
            output.textContent = issues.join('；') || '预检失败，请核对选择后重试。';
            return;
          }
          var returned = new Map(report.tickets.map(function (ticket) { return [ticket.ticketId, ticket.shortPatch]; }));
          var foreignCombo = report.combos.some(function (combo) {
            return combo.ticketIds.some(function (id) { return !ids.has(id); });
          });
          if (report.project !== project || report.tickets.length !== ids.size ||
              choices.some(function (row) { return !returned.has(row.runId); }) || foreignCombo) {
            output.textContent = '返回的项目或工单与所选版本不符，请重新预检。';
            return;
          }
          // 两次列表刷新之间可能已换补丁。只有双方都有有效摘要才比较，保留“未知”时的阻断原因。
          var shortSha = /^[0-9a-f]{12}$/i;
          var patchChanged = choices.some(function (row) {
            var patch = returned.get(row.runId);
            return shortSha.test(row.shortPatchSha) && shortSha.test(patch) &&
              row.shortPatchSha.toLowerCase() !== patch.toLowerCase();
          });
          if (patchChanged) {
            output.textContent = '所选工单的补丁已变化，本次结果已失效。请刷新列表后重新预检。';
            return;
          }
          showReport(report);
        } catch (e) {
          if (current === sequence) output.textContent = '未能读取预检结果，请稍后重试。';
        } finally {
          if (current === sequence) {
            pending = false;
            syncControls();
          }
        }
      }

      function showReport(report) {
        clear(output);
        output.appendChild(el('strong', report.blocked ? 'error' : '', report.conclusion));
        report.tickets.forEach(function (ticket) {
          var card = el('div');
          card.append(el('strong', null, ticket.ticketId + ' · ' + ticket.conclusion),
            el('div', 'inbox-batch-note', '补丁 ' + ticket.shortPatch + ' · 基线 ' + ticket.baseline + ' · 主线 ' + ticket.mainline));
          ticket.blockingReasons.forEach(function (reason) {
            card.appendChild(el('div', 'error', reason));
          });
          output.appendChild(card);
        });
        report.combos.forEach(function (combo) {
          var card = el('div');
          card.appendChild(el('strong', null, combo.ticketIds.join('、') + ' · ' + combo.kind));
          combo.details.forEach(function (detail) { card.appendChild(el('div', null, detail)); });
          card.appendChild(el('div', 'inbox-batch-note', combo.nextStep));
          output.appendChild(card);
        });
        report.nextSteps.forEach(function (step) { output.appendChild(el('div', null, step)); });
      }

      return { panel: panel, render: render, reset: reset };
    }

    return {
      setState: function (patch) {
        buildShell();
        if (patch.bucket !== undefined) ui.bucket = patch.bucket || 'all';
        if (patch.project !== undefined) ui.project = patch.project || '';
        if (patch.viewMode !== undefined) {
          ui.viewMode = patch.viewMode === 'flat' ? 'flat' : 'grouped';
        }
        if (patch.archiveScope !== undefined) {
          ui.archiveScope = patch.archiveScope === 'archived' ? 'archived' : 'active';
        }
        if (patch.focusRunKey !== undefined) {
          var nextFocus = String(patch.focusRunKey || '');
          if (nextFocus && nextFocus !== ui.focusRunKey) {
            ui.pendingFocusScroll = true;
          }
          ui.focusRunKey = nextFocus;
          if (nextFocus) ui.pendingBatchFocusSync = true;
        }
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
        renderAll();
      },
      getFilters: function () {
        return {
          bucket: ui.bucket,
          project: ui.project,
          query: ui.query,
          viewMode: ui.viewMode,
          archiveScope: ui.archiveScope
        };
      },
      closeDialog: closeArchiveDialog
    };
  }

  global.SayHiExternalInbox = { create: create };
})(window);
