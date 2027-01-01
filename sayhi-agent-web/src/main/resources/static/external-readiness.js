/* SH-26 · 只读查看常驻 Hub 的派单配置。独立于队列和收件箱的请求、刷新与状态。 */
(function () {
  'use strict';

  var root = document.getElementById('readinessView');
  var host = document.getElementById('inboxView');
  if (!root || !host) return;

  var ENDPOINT = '/api/external/autonomy/readiness';
  var STAGES = { design: '设计', develop: '开发', revision: '修订', review: '独立复核' };
  var currentRequest = null;

  function el(tag, cls, text) {
    var node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined && text !== null) node.textContent = text;
    return node;
  }

  function kv(label, value) {
    var row = el('div', 'readiness-kv');
    row.appendChild(el('span', 'readiness-kv-label', label));
    row.appendChild(el('span', 'readiness-kv-value', value));
    return row;
  }

  // 只展示 Hub 提供的短中文提示和脱敏名称，不拼接错误响应或任意配置字段。
  function notice(value) {
    if (typeof value !== 'string' || !/[\u4e00-\u9fff]/.test(value)) return '';
    if (value.length > 220 || /[\\/<>=@\x00-\x1f]|(?:bearer |sk-|api[_-]?key|token|password)/i.test(value)) return '';
    return value.trim();
  }

  function displayName(value) {
    if (typeof value !== 'string' || !/^[\p{L}\p{N}][\p{L}\p{N} ._+\/()（）·-]{0,63}$/u.test(value)) return '';
    // 模型可含一个厂商分隔符，不能包含目录、脚本路径或密钥。
    if (/\/.*\/|(^|\/)(\.{1,2}|bin|sbin|usr|opt|home|var|etc|tmp|local|lib|node_modules|scripts?)(\/|$)/i.test(value)) return '';
    if (/\.(sh|bash|zsh|[mc]?js|py|exe|cmd|bat|app|dll|so|dylib)$|(^|[ /])(sk-|bearer )/i.test(value)) return '';
    return value.trim();
  }

  function formatCheckedAt(raw) {
    var date = typeof raw === 'string' ? new Date(raw) : null;
    if (!date || !Number.isFinite(date.getTime())) return '';
    return date.toLocaleString('zh-CN', { hour12: false }) + '（本地时间）';
  }

  function validSnapshot(data) {
    if (!data || typeof data.dispatchable !== 'boolean' || !formatCheckedAt(data.checkedAt) ||
        typeof data.hubEnabled !== 'boolean' || typeof data.autonomyEnabled !== 'boolean' ||
        !Array.isArray(data.issues) || !data.revisionInheritance) return false;
    var info = data.revisionInheritance;
    if (typeof info.inherited !== 'boolean' || typeof info.overridden !== 'boolean') return false;
    if (data.dispatchable) {
      if (!data.hubEnabled || !data.autonomyEnabled || data.issues.length) return false;
      if (!['mixed', 'neon-only', 'default'].includes(data.mode) || !notice(data.modeLabel)) return false;
      var inherited = info.source === 'develop' && info.inherited && !info.overridden;
      var overridden = info.source === 'stage-revision' && info.overridden && !info.inherited;
      if (!inherited && !overridden) return false;
    }

    return Object.keys(STAGES).every(function (key) {
      var stage = data[key];
      if (!stage || stage.stage !== key || typeof stage.enabled !== 'boolean' ||
          typeof stage.dispatchable !== 'boolean' || stage.routeResolved !== stage.dispatchable) return false;
      if (!stage.routeResolved) return !data.dispatchable;
      return stage.enabled && data.hubEnabled && data.autonomyEnabled &&
        displayName(stage.client) && displayName(stage.model);
    });
  }

  function renderStage(key, stage) {
    var box = el('div', 'readiness-stage');
    var head = el('div', 'readiness-stage-head');
    head.appendChild(el('strong', null, STAGES[key]));
    head.appendChild(el('span', stage.dispatchable ? 'pill tone-done' : 'pill tone-fail',
      stage.dispatchable ? '配置已解析' : '暂不可派发'));
    box.appendChild(head);
    if (stage.routeResolved) {
      box.appendChild(kv('客户端', displayName(stage.client)));
      box.appendChild(kv('模型', displayName(stage.model)));
    } else {
      box.appendChild(el('p', 'readiness-hint', notice(stage.note) || '未提供有效配置'));
    }
    return box;
  }

  function revisionText(info, revision) {
    if (info.source === 'stage-revision-incomplete') return '修订配置不完整，无法生效';
    if (info.source === 'develop') {
      return info.inherited && revision.dispatchable ? '继承开发阶段配置' : '来源为开发阶段，当前未生效';
    }
    if (info.source === 'stage-revision') {
      return info.overridden && revision.dispatchable ? '修订单独配置，覆盖开发阶段' : '修订单独配置，当前未生效';
    }
    return '未提供';
  }

  function renderIssues(issues) {
    var box = el('section', 'readiness-issues');
    box.appendChild(el('h3', null, '依赖异常与下一步'));
    if (!issues.length) {
      box.appendChild(el('p', null, '暂未提供异常详情，请稍后手动刷新。'));
      return box;
    }
    issues.forEach(function (issue) {
      box.appendChild(el('strong', null, notice(issue.categoryLabel) || '配置检查未通过'));
      box.appendChild(el('p', null, notice(issue.reason) || '未提供可显示的原因'));
      box.appendChild(kv('下一步', notice(issue.nextStep) || '请稍后手动刷新'));
    });
    return box;
  }

  function renderData(data) {
    var summary = el('div', 'readiness-summary');
    summary.appendChild(kv('常驻 Hub 模式', notice(data.modeLabel) || '未提供'));
    summary.appendChild(kv('外部数据服务', data.hubEnabled ? '已启用' : '未启用'));
    summary.appendChild(kv('自主调度', data.autonomyEnabled ? '已启用' : '未启用'));
    var grid = el('div', 'readiness-stage-grid');
    Object.keys(STAGES).forEach(function (key) {
      grid.appendChild(renderStage(key, data[key]));
    });
    body.replaceChildren(summary, grid, kv('修订来源', revisionText(data.revisionInheritance, data.revision)));
    if (!data.dispatchable || data.issues.length) body.appendChild(renderIssues(data.issues));
  }

  var head = el('div', 'readiness-head');
  var title = el('h2', null, '8206 模型配置');
  var badge = el('span', 'pill');
  title.appendChild(badge);
  var actions = el('div', 'readiness-actions');
  var toggle = el('button', 'btn-ghost');
  toggle.type = 'button';
  toggle.setAttribute('aria-controls', 'readinessBody');
  var refreshButton = el('button', 'btn-ghost', '刷新配置');
  refreshButton.type = 'button';
  actions.append(toggle, refreshButton);
  head.append(title, actions);
  var status = el('p', 'readiness-status');
  status.setAttribute('role', 'status');
  var body = el('div', 'readiness-body');
  body.id = 'readinessBody';
  root.append(head, status, body, el('p', 'readiness-hint',
    '仅检查常驻 Hub 的静态配置，无法判断登录、额度或忙闲情况。工单实际使用的模型请以执行回执为准。'));

  function setExpanded(expanded) {
    body.hidden = !expanded;
    toggle.textContent = expanded ? '收起' : '展开';
    toggle.setAttribute('aria-label', toggle.textContent + '模型配置');
    toggle.setAttribute('aria-expanded', String(expanded));
  }

  function showStatus(label, tone, message) {
    badge.className = 'pill ' + tone;
    badge.textContent = label;
    status.textContent = message;
    refreshButton.disabled = !!currentRequest;
    body.setAttribute('aria-busy', String(!!currentRequest));
  }

  async function refresh() {
    if (currentRequest || host.hidden) return;
    var request = new AbortController();
    currentRequest = request;
    body.replaceChildren(el('p', 'readiness-hint', '等待 Hub 返回检查结果…'));
    setExpanded(true);
    showStatus('查询中', 'tone-run', '正在读取本机配置…');
    var timeout = setTimeout(function () { request.abort(); }, 15000);
    try {
      var response = await fetch(ENDPOINT, {
        method: 'GET',
        mode: 'same-origin',
        credentials: 'same-origin',
        redirect: 'error',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
        signal: request.signal
      });
      if (!response.ok) throw new Error();
      var data = await response.json();
      if (currentRequest !== request || host.hidden) return;
      if (request.signal.aborted || !validSnapshot(data)) throw new Error();
      renderData(data);
      showStatus(data.dispatchable ? '配置有效' : '暂不可派发',
        data.dispatchable ? 'tone-done' : 'tone-fail',
        (notice(data.conclusion) || '静态检查已完成。') + ' 检查时间 ' + formatCheckedAt(data.checkedAt));
    } catch (error) {
      if (currentRequest !== request || host.hidden) return;
      body.replaceChildren(el('p', 'readiness-hint', '请检查本机 Hub 是否可用，再点击「刷新配置」。'));
      showStatus('配置不可用', 'tone-fail', '本次未能确认四个阶段的配置。');
    } finally {
      clearTimeout(timeout);
      if (currentRequest === request) {
        currentRequest = null;
        refreshButton.disabled = false;
        body.setAttribute('aria-busy', 'false');
      }
    }
  }

  // 队列为空时仍可查看配置。离开列表时作废在途请求及旧快照，不参与队列轮询。
  function reset() {
    if (currentRequest) currentRequest.abort();
    currentRequest = null;
    root.hidden = host.hidden;
    setExpanded(false);
    body.replaceChildren(el('p', 'readiness-hint', '点击「刷新配置」读取四个阶段的配置，不会触发派单。'));
    showStatus('尚未查询', '', '');
  }

  toggle.addEventListener('click', function () { setExpanded(body.hidden); });
  refreshButton.addEventListener('click', refresh);
  new MutationObserver(reset).observe(host, { attributes: true, attributeFilter: ['hidden'] });
  window.addEventListener('pagehide', reset);
  reset();
})();
