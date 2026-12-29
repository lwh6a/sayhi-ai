/* 长任务顺序队列简洁只读视图（SH-03）：无依赖轻量模块；禁止 innerHTML / inline JS；绝不触发写操作或模型调用。 */
(function (global) {
  'use strict';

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

  function toneClass(tone) {
    if (tone === 'approval') return 'tone-approval';
    if (tone === 'run') return 'tone-handoff';
    if (tone === 'quota') return 'tone-quota';
    if (tone === 'fail') return 'tone-fail';
    if (tone === 'done') return 'tone-done';
    return '';
  }

  function create(opts) {
    var root = opts.container;
    var helpers = opts.helpers;
    var onOpenRun = opts.onOpenRun;

    var ui = {
      data: null,
      collapsed: false,
      visible: false,
      lastSig: ''
    };

    function renderItem(it) {
      var card = el('article', 'queue-item is-' + (it.statusTone || 'muted'));
      if (it.needsUserAction) card.classList.add('is-needs-user');

      var top = el('div', 'queue-item-top');
      var titleWrap = el('div', 'queue-item-title-wrap');
      titleWrap.appendChild(el('span', 'queue-item-title', it.title || it.taskId));
      titleWrap.appendChild(el('span', 'pill ' + toneClass(it.statusTone), it.statusLabel || it.status));
      if (it.priority && it.priority !== 'normal') {
        titleWrap.appendChild(el('span', 'chip', it.priorityLabel || it.priority));
      }
      if (it.historicalProject) {
        titleWrap.appendChild(el('span', 'pill tone-fail', '历史项目 · 禁止执行'));
      }
      if (it.needsUserAction) {
        titleWrap.appendChild(el('span', 'pill tone-approval', '需本人处理'));
      }
      top.appendChild(titleWrap);

      var metaRight = el('div', 'queue-item-meta');
      var metaParts = [it.projectName || it.projectId, '任务 ' + it.taskId];
      if (it.updatedAt) metaParts.push(helpers.shortTime(it.updatedAt));
      metaRight.textContent = metaParts.join(' · ');
      top.appendChild(metaRight);
      card.appendChild(top);

      if (it.goal) {
        card.appendChild(el('p', 'queue-item-goal', it.goal));
      }

      // 前置依赖、阻塞原因或需本人处理提示
      if (it.blockReason) {
        var blockBox = el('div', 'queue-item-reason is-' + (it.statusTone || 'quota'));
        blockBox.appendChild(el('strong', null, '当前阻塞：'));
        blockBox.appendChild(document.createTextNode(it.blockReason));
        card.appendChild(blockBox);
      } else if (it.userActionHint) {
        var hintBox = el('div', 'queue-item-reason is-approval');
        hintBox.appendChild(el('strong', null, '待你处理：'));
        hintBox.appendChild(document.createTextNode(it.userActionHint));
        card.appendChild(hintBox);
      }

      var infoRow = el('div', 'queue-item-facts');
      if (it.dependencies && it.dependencies.length) {
        var depTexts = [];
        for (var d = 0; d < it.dependencies.length; d += 1) {
          var dep = it.dependencies[d];
          var reqLabel = dep.require === 'MERGED' ? '合入' : '完成';
          depTexts.push(dep.taskId + '（需' + reqLabel + '：' + (dep.summary || (dep.satisfied ? '已满足' : '未满足')) + '）');
        }
        infoRow.appendChild(el('span', 'chip', '前置：' + depTexts.join('、')));
      }
      if (it.baseVersionLabel && it.baseVersionLabel !== '未声明') {
        infoRow.appendChild(el('span', 'chip', '基线：' + it.baseVersionLabel));
      }
      if (it.budgetSummary && it.budgetSummary.indexOf('未设上限') !== 0) {
        infoRow.appendChild(el('span', 'chip', '预算：' + it.budgetSummary));
      }
      if (it.mergeVerified) {
        infoRow.appendChild(el('span', 'chip tone-done', '已核对实际合入'));
      }
      if (infoRow.childNodes.length) {
        card.appendChild(infoRow);
      }

      // 仅对已生成真实工单的任务展示跳转链接（严格只读，不静默建单）
      if (it.runId && it.runUrl) {
        var actions = el('div', 'queue-item-actions');
        if (it.canOpenApproval && it.approvalUrl) {
          var approveLink = el('a', 'btn-approval is-xs inbox-action-link', '去原工单审批');
          approveLink.href = it.approvalUrl;
          approveLink.addEventListener('click', function (e) {
            if (!isPlainClick(e)) return;
            e.preventDefault();
            if (onOpenRun) onOpenRun({ projectId: it.projectId, runId: it.runId }, '#approval');
          });
          actions.appendChild(approveLink);
        }
        var runLink = el('a', 'btn-ghost is-xs inbox-action-link', '查看原工单（' + (it.shortRunId || helpers.short(it.runId)) + '）');
        runLink.href = it.runUrl;
        runLink.addEventListener('click', function (e) {
          if (!isPlainClick(e)) return;
          e.preventDefault();
          if (onOpenRun) onOpenRun({ projectId: it.projectId, runId: it.runId }, '');
        });
        actions.appendChild(runLink);

        if (it.usageUrl) {
          var usageLink = el('a', 'jump', '查看用量');
          usageLink.href = it.usageUrl;
          usageLink.addEventListener('click', function (e) {
            if (!isPlainClick(e)) return;
            e.preventDefault();
            if (onOpenRun) onOpenRun({ projectId: it.projectId, runId: it.runId }, '#stages');
          });
          actions.appendChild(usageLink);
        }
        card.appendChild(actions);
      }

      return card;
    }

    function paint() {
      if (!root) return;
      var data = ui.data;
      var items = (data && Array.isArray(data.items)) ? data.items : [];
      // 无任务时不挤占首屏
      if (!ui.visible || !data || items.length === 0) {
        root.hidden = true;
        ui.lastSig = '';
        clear(root);
        return;
      }

      var sig = JSON.stringify([ui.collapsed, data]);
      root.hidden = false;
      if (sig === ui.lastSig && root.firstChild) return;
      ui.lastSig = sig;
      clear(root);

      var card = el('div', 'card queue-card');
      var head = el('div', 'queue-head');
      var headLeft = el('div', 'queue-head-left');
      var titleRow = el('div', 'queue-title-row');
      titleRow.appendChild(el('h2', null, '顺序任务队列'));
      titleRow.appendChild(el('span', 'pill', '只读 · 不计入收件箱'));

      var projects = Array.isArray(data.projects) ? data.projects : [];
      for (var p = 0; p < projects.length; p += 1) {
        var ps = projects[p];
        if (!ps.primary && projects.length > 1) continue;
        var stTone = ps.paused ? 'tone-quota' : (ps.enabled ? 'tone-done' : '');
        titleRow.appendChild(el('span', 'pill ' + stTone, ps.statusLabel));
        break;
      }
      headLeft.appendChild(titleRow);

      var c = data.counts || {};
      var statParts = [];
      if (c.needsUser > 0) statParts.push('需本人处理 ' + helpers.num(c.needsUser));
      if (c.running > 0) statParts.push('执行中 ' + helpers.num(c.running));
      if (c.queued > 0) statParts.push('排队 ' + helpers.num(c.queued));
      if (c.blocked > 0) statParts.push('等待前置 ' + helpers.num(c.blocked));
      if (c.draft > 0) statParts.push('草稿 ' + helpers.num(c.draft));
      if (c.completed > 0) statParts.push('已完成/待合入 ' + helpers.num(c.completed));
      if (c.withdrawn > 0) statParts.push('已撤回 ' + helpers.num(c.withdrawn));
      headLeft.appendChild(el('p', 'queue-sub',
        (statParts.length ? statParts.join(' · ') + ' · ' : '') +
        '草稿与刷新均不触发执行，审批与合并仍由本人在原工单确认'));
      head.appendChild(headLeft);

      var toggleBtn = el('button', 'btn-ghost is-xs', ui.collapsed ? ('展开队列（' + helpers.num(items.length) + '）') : '收起队列');
      toggleBtn.type = 'button';
      toggleBtn.addEventListener('click', function () {
        ui.collapsed = !ui.collapsed;
        paint();
      });
      head.appendChild(toggleBtn);
      card.appendChild(head);

      if (!ui.collapsed) {
        var list = el('div', 'queue-list');
        for (var i = 0; i < items.length; i += 1) {
          list.appendChild(renderItem(items[i]));
        }
        card.appendChild(list);
      }

      root.appendChild(card);
    }

    return {
      setData: function (data, visible) {
        ui.data = data || null;
        if (visible !== undefined) ui.visible = !!visible;
        paint();
      },
      setVisible: function (visible) {
        ui.visible = !!visible;
        paint();
      }
    };
  }

  global.SayHiExternalQueue = { create: create };
})(window);
