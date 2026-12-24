/* 主页面入口：仅在外部执行启用时，向已有的 .projectViews 追加“外部执行”链接。禁用时不影响旧页面。 */
(function () {
  'use strict';

  function addLink() {
    var host = document.querySelector('.projectViews');
    if (!host) return;
    if (host.querySelector('[data-external-link]')) return;
    var link = document.createElement('a');
    link.href = '/external.html';
    link.textContent = '外部执行';
    link.className = 'externalEntry';
    link.setAttribute('data-external-link', '1');
    link.title = '外部多 Agent 执行时间线（与内部工单分开）';
    host.appendChild(link);
  }

  function start() {
    try {
      fetch('/api/external/enabled', { headers: { Accept: 'application/json' } })
        .then(function (res) {
          return res.ok ? res.json() : null;
        })
        .then(function (data) {
          if (data && data.enabled === true) addLink();
        })
        .catch(function () {
          /* 未启用或 Hub 不可用时保持旧页面不变 */
        });
    } catch (e) {
      /* 忽略 */
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', start);
  } else {
    start();
  }
})();
