/* 外部工作台动态运行图 · 控制器、共用时间轴与三视图只读 SVG 渲染层。
 * 严格零 innerHTML / 零 SVG 字符串拼接 / 零外网与写请求 / 零持久存储。 */
(function (global) {
  'use strict';

  var SVG_NS = 'http://www.w3.org/2000/svg';
  var PAGE_SIZE = 32;
  var SPEEDS = [0.5, 1, 2, 4];

  var ICON_PATHS = {
    prev: 'M16 5l-7 7 7 7M5 5v14',
    next: 'M8 5l7 7-7 7M19 5v14',
    play: 'M7 4l13 8-13 8z',
    pause: 'M6 5h3v14H6zm9 0h3v14h-3z',
    replay: 'M3 4v6h6M3.5 10a9 9 0 1 1 .7 6',
    lane: 'M3 3h6v5H3zM15 16h6v5h-6zM11 5.5h7V13m-3-3 3 3 3-3M6 11v8h6',
    map: 'M8 3h8v5H8zM2 16h7v5H2zM15 16h7v5h-7zM12 8v4M5.5 16v-4h13v4',
    grid: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
    user: 'M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0M4 21v-2a8 6 0 0 1 16 0v2z',
    hub: 'M9 3h6v5H9zM3 15h6v6H3zM15 15h6v6h-6zM12 8v3M6 15v-4h12v4',
    plan: 'M5 3h10l4 4v14H5zM14 3v5h5M8 12h8m-8 4h5',
    dev: 'M7 6l-5 6 5 6m10-12 5 6-5 6M14 3l-4 18',
    tool: 'M3 4h18v16H3zM6 8l4 4-4 4m7 0h5',
    review: 'M12 2l9 4v6Q21 18 12 22 3 18 3 12V6zM8 12l3 3 5-6',
    warn: 'M12 3L2 21h20zM12 9v5m0 3v.5',
    check: 'M4 12l5 5 11-11',
    time: 'M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 7v5l4 2',
    db: 'M3 6c0-5 18-5 18 0S3 11 3 6v12c0 5 18 5 18 0V6M3 12c0 5 18 5 18 0',
    branch: 'M8 6a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M8 18a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M5.5 8.5v7M21 6a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M18.5 8.5q0 8-11 8',
    live: 'M12 12m-4 0a4 4 0 1 0 8 0a4 4 0 1 0-8 0',
    left: 'M15 6l-6 6 6 6',
    right: 'M9 6l6 6-6 6'
  };

  /* ---------- 安全 DOM / SVG 构造器（严禁 innerHTML 与字符串拼接） ---------- */

  function h(tag, cls, text, attrs) {
    var node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined && text !== null && text !== '') {
      node.textContent = String(text);
    }
    if (attrs) {
      var keys = Object.keys(attrs);
      for (var i = 0; i < keys.length; i += 1) {
        var k = keys[i];
        var val = attrs[k];
        if (val === undefined || val === null || val === false) continue;
        if (val === true) node.setAttribute(k, '');
        else node.setAttribute(k, String(val));
      }
    }
    return node;
  }

  function svgEl(tag, attrs, text) {
    var node = document.createElementNS(SVG_NS, tag);
    if (attrs) {
      var keys = Object.keys(attrs);
      for (var i = 0; i < keys.length; i += 1) {
        var k = keys[i];
        var val = attrs[k];
        if (val === undefined || val === null) continue;
        node.setAttribute(k, String(val));
      }
    }
    if (text !== undefined && text !== null) {
      node.textContent = String(text);
    }
    return node;
  }

  function clearNode(node) {
    while (node && node.firstChild) node.removeChild(node.firstChild);
  }

  function makeIcon(name, cls) {
    var d = ICON_PATHS[name] || ICON_PATHS.time;
    var filled = name === 'play' || name === 'pause' || name === 'live';
    var svg = svgEl('svg', {
      'class': cls || 'at-ico',
      viewBox: '0 0 24 24',
      fill: filled ? 'currentColor' : 'none',
      stroke: filled ? 'none' : 'currentColor',
      'stroke-width': '1.85',
      'stroke-linecap': 'round',
      'stroke-linejoin': 'round',
      'aria-hidden': 'true'
    });
    svg.appendChild(svgEl('path', { d: d }));
    return svg;
  }

  function makeBrandMark() {
    var svg = svgEl('svg', {
      'class': 'at-brand-svg',
      viewBox: '0 0 30 20',
      fill: 'none',
      'aria-hidden': 'true'
    });
    svg.appendChild(svgEl('path', {
      d: 'M2 16L8 4L14 16L20 4L27 16',
      stroke: 'currentColor',
      'stroke-width': '2.2',
      'stroke-linecap': 'round',
      'stroke-linejoin': 'round'
    }));
    svg.appendChild(svgEl('circle', { cx: '20', cy: '4', r: '3', fill: 'var(--at-aqua)' }));
    svg.appendChild(svgEl('circle', { cx: '14', cy: '16', r: '3', fill: 'var(--at-gold)' }));
    return svg;
  }

  function fmtNum(n) {
    if (n === null || n === undefined || !isFinite(Number(n))) return '—';
    return String(Math.round(Number(n))).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  }

  function fmtMini(n) {
    var x = Number(n || 0);
    if (!isFinite(x)) return '—';
    if (x >= 1e6) return (x / 1e6).toFixed(2) + 'M';
    if (x >= 1e3) return (x / 1e3).toFixed(1) + 'k';
    return String(Math.round(x));
  }

  function fmtDur(sec) {
    if (sec === null || sec === undefined || !isFinite(sec)) return '无耗时记录';
    var s = Math.max(0, Math.round(sec));
    if (s >= 3600) return Math.floor(s / 3600) + '时' + Math.floor((s % 3600) / 60) + '分';
    if (s >= 60) return Math.floor(s / 60) + '分' + (s % 60 ? (s % 60) + '秒' : '');
    return s + '秒';
  }

  function fmtTimeFull(iso) {
    if (!iso) return '无时间戳';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return String(iso);
    var y = d.getFullYear();
    var mo = String(d.getMonth() + 1).padStart(2, '0');
    var da = String(d.getDate()).padStart(2, '0');
    return y + '-' + mo + '-' + da + ' ' + d.toTimeString().slice(0, 8);
  }

  function fmtTimeShort(iso) {
    if (!iso) return '—';
    var d = new Date(iso);
    if (isNaN(d.getTime())) return String(iso).slice(0, 16);
    var mo = String(d.getMonth() + 1).padStart(2, '0');
    var da = String(d.getDate()).padStart(2, '0');
    return mo + '-' + da + ' ' + d.toTimeString().slice(0, 8);
  }

  function fmtClock(ms) {
    if (ms === null || ms === undefined || !isFinite(ms)) return '—';
    var d = new Date(ms);
    if (isNaN(d.getTime())) return '—';
    return d.toTimeString().slice(0, 5);
  }

  function toneVar(tone) {
    var map = {
      lilac: 'var(--at-lilac)',
      amber: 'var(--at-amber)',
      blue: 'var(--at-blue)',
      aqua: 'var(--at-aqua)',
      purple: 'var(--at-purple)',
      mint: 'var(--at-mint)',
      bad: 'var(--at-bad)',
      gold: 'var(--at-gold)',
      mut: 'var(--at-mut)'
    };
    return map[tone] || 'var(--at-aqua)';
  }

  function stepTone(st, lanes) {
    if (!st) return 'aqua';
    if (st.statusKind === 'return' || st.statusKind === 'fail' || st.statusKind === 'quota') return 'bad';
    if (st.statusKind === 'approval' || st.isApproval && st.kind === 'awaiting_approval') return 'gold';
    if (st.statusKind === 'done' || st.isSuccess) return 'mint';
    if (st.statusKind === 'resume') return 'aqua';
    if (st.statusKind === 'paused') return 'amber';
    var lane = lanes && lanes[st.laneIndex];
    return lane ? lane.tone : 'aqua';
  }

  function statusToneClass(tone) {
    if (tone === 'done') return 'is-done';
    if (tone === 'approval') return 'is-gold';
    if (tone === 'fail' || tone === 'quota') return 'is-bad';
    if (tone === 'run') return 'is-run';
    return 'is-neutral';
  }

  function clipLabel(text, maxLen) {
    var s = String(text || '').trim();
    if (!s) return '';
    return s.length > maxLen ? (s.slice(0, maxLen - 1) + '…') : s;
  }

  /* ---------- SVG 方向箭头与流动光点辅助 ---------- */

  function appendArrowPath(svg, d, endX, endY, angleDeg, colorVar, opts) {
    var o = opts || {};
    var g = svgEl('g', { 'class': 'at-edge' + (o.active ? ' is-active' : '') + (o.dim ? ' is-dim' : '') });
    if (o.active) {
      g.appendChild(svgEl('path', {
        d: d,
        fill: 'none',
        stroke: colorVar,
        'stroke-opacity': '0.24',
        'stroke-width': '6',
        'stroke-linecap': 'round',
        'stroke-linejoin': 'round'
      }));
    }
    var mainPath = svgEl('path', {
      d: d,
      fill: 'none',
      stroke: colorVar,
      'stroke-opacity': o.dim ? '0.42' : (o.active ? '1' : '0.82'),
      'stroke-width': o.active ? '2.1' : (o.width || '1.45'),
      'stroke-linecap': 'round',
      'stroke-linejoin': 'round'
    });
    if (o.dash) mainPath.setAttribute('stroke-dasharray', o.dash);
    g.appendChild(mainPath);

    var tip = svgEl('g', {
      transform: 'translate(' + endX + ' ' + endY + ') rotate(' + angleDeg + ')'
    });
    tip.appendChild(svgEl('path', {
      d: 'M-5.5 -3.2 L0 0 L-5.5 3.2',
      fill: 'none',
      stroke: colorVar,
      'stroke-opacity': o.dim ? '0.45' : '0.96',
      'stroke-width': o.active ? '1.9' : '1.5',
      'stroke-linecap': 'round',
      'stroke-linejoin': 'round'
    }));
    g.appendChild(tip);

    if (o.spark && !o.reducedMotion) {
      var sg = svgEl('g', { 'class': 'at-spark' });
      sg.appendChild(svgEl('circle', { cx: '0', cy: '0', r: '6', fill: colorVar, 'fill-opacity': '0.26' }));
      sg.appendChild(svgEl('circle', { cx: '0', cy: '0', r: '3.2', fill: colorVar }));
      sg.appendChild(svgEl('circle', { cx: '0', cy: '0', r: '1.4', fill: 'var(--at-ink)' }));
      sg.appendChild(svgEl('animateMotion', {
        dur: (o.period || 1.65) + 's',
        repeatCount: 'indefinite',
        path: d
      }));
      g.appendChild(sg);
    }
    svg.appendChild(g);
  }

  /* ---------- 控制器主状态（纯内存，零持久存储） ---------- */

  var ctx = {
    mount: null,
    generation: 0,
    scopeKey: '',
    model: null,
    bridges: {},
    activeView: 'flow', // 'flow' | 'map' | 'scope'
    cursor: 0,
    followLive: false,
    unseenLiveSteps: 0,
    playing: false,
    speedIdx: 1, // SPEEDS[1] = 1x
    playTimer: null,
    rafId: 0,
    resizeObserver: null,
    containerWidth: 880,
    reducedMotion: false,
    mediaQuery: null,
    mediaListener: null,
    keyListener: null,
    manualPage: null,
    expandedGroups: Object.create(null),
    goalExpanded: false,
    techOpen: false,
    lastSig: '',
    mapSelectedNote: null,
    userDetached: false,
    ui: null,
    wantSceneFocus: false,
    pendingFocusKey: ''
  };

  function getSpeed() {
    return SPEEDS[ctx.speedIdx] || 1;
  }

  function stopPlayback() {
    ctx.playing = false;
    if (ctx.playTimer) {
      clearInterval(ctx.playTimer);
      ctx.playTimer = null;
    }
  }

  function cancelPendingFrame() {
    if (ctx.rafId) {
      cancelAnimationFrame(ctx.rafId);
      ctx.rafId = 0;
    }
  }

  function detachGlobalListeners() {
    if (ctx.resizeObserver) {
      ctx.resizeObserver.disconnect();
      ctx.resizeObserver = null;
    }
    if (ctx.keyListener) {
      document.removeEventListener('keydown', ctx.keyListener);
      ctx.keyListener = null;
    }
    if (ctx.mediaQuery && ctx.mediaListener) {
      if (ctx.mediaQuery.removeEventListener) ctx.mediaQuery.removeEventListener('change', ctx.mediaListener);
      else if (ctx.mediaQuery.removeListener) ctx.mediaQuery.removeListener(ctx.mediaListener);
      ctx.mediaQuery = null;
      ctx.mediaListener = null;
    }
  }

  function ensureListeners() {
    if (!ctx.mount) return;
    if (!ctx.mediaQuery && typeof window.matchMedia === 'function') {
      var mq = window.matchMedia('(prefers-reduced-motion: reduce)');
      ctx.reducedMotion = !!mq.matches;
      var genRef = ctx.generation;
      ctx.mediaListener = function (e) {
        if (genRef !== ctx.generation || !ctx.model) return;
        ctx.reducedMotion = !!e.matches;
        scheduleRender();
      };
      if (mq.addEventListener) mq.addEventListener('change', ctx.mediaListener);
      else if (mq.addListener) mq.addListener(ctx.mediaListener);
      ctx.mediaQuery = mq;
    }
    if (!ctx.resizeObserver && typeof window.ResizeObserver === 'function') {
      var roGen = ctx.generation;
      ctx.resizeObserver = new ResizeObserver(function (entries) {
        if (roGen !== ctx.generation || !ctx.model || !ctx.mount || ctx.mount.hidden) return;
        var rect = entries && entries[0] && entries[0].contentRect;
        var nextW = rect ? Math.floor(rect.width) : Math.floor(ctx.mount.clientWidth || 880);
        if (nextW > 120 && Math.abs(nextW - ctx.containerWidth) >= 12) {
          ctx.containerWidth = nextW;
          scheduleRender();
        }
      });
      ctx.resizeObserver.observe(ctx.mount);
    }
    if (!ctx.keyListener) {
      var kGen = ctx.generation;
      ctx.keyListener = function (e) {
        if (kGen !== ctx.generation || !ctx.model || !ctx.mount || ctx.mount.hidden) return;
        var active = document.activeElement;
        if (e.defaultPrevented || !active || !ctx.mount.contains(active)) return;
        if (e.key !== 'Escape' && active.getAttribute && active.getAttribute('role') === 'tab') return;
        var tag = active.tagName;
        if (tag === 'INPUT' && active.type !== 'range') return;
        if (tag === 'TEXTAREA' || tag === 'SELECT') return;
        if (e.metaKey || e.ctrlKey || e.altKey) return;
        if (e.key === ' ' || e.code === 'Space') {
          var fk = active.getAttribute ? (active.getAttribute('data-at-focus') || '') : '';
          var isCur = tag === 'BUTTON' && /^(step|dot|note):/.test(fk) && active.getAttribute('aria-pressed') === 'true';
          if (!isCur && (tag === 'BUTTON' || tag === 'A' || tag === 'SUMMARY')) return;
          e.preventDefault();
          togglePlay();
        } else if (e.key === 'ArrowLeft') {
          if (tag === 'INPUT' && active.type === 'range') return;
          e.preventDefault();
          stepBy(-1);
        } else if (e.key === 'ArrowRight') {
          if (tag === 'INPUT' && active.type === 'range') return;
          e.preventDefault();
          stepBy(1);
        } else if (e.key === 'Home') {
          e.preventDefault();
          jumpToStep(0, true);
        } else if (e.key === 'End') {
          e.preventDefault();
          if (ctx.model.steps.length > 0) jumpToStep(ctx.model.steps.length - 1, true);
        } else if (e.key === 'Escape') {
          if (ctx.techOpen || ctx.goalExpanded || ctx.mapSelectedNote) {
            ctx.techOpen = false;
            ctx.goalExpanded = false;
            ctx.mapSelectedNote = null;
            renderAll();
          }
        }
      };
      document.addEventListener('keydown', ctx.keyListener);
    }
  }

  function scheduleRender() {
    cancelPendingFrame();
    var capturedGen = ctx.generation;
    ctx.rafId = requestAnimationFrame(function () {
      ctx.rafId = 0;
      if (capturedGen !== ctx.generation || !ctx.model) return;
      renderAll();
    });
  }

  /* ---------- 时间轴交互操作（任何人工回看操作立即脱离实时跟随） ---------- */

  function disengageFollow() {
    ctx.userDetached = true;
    if (ctx.followLive) {
      ctx.followLive = false;
    }
  }

  function jumpToStep(index, userInitiated) {
    if (!ctx.model || !ctx.model.steps.length) return;
    var maxIdx = ctx.model.steps.length - 1;
    var next = Math.max(0, Math.min(maxIdx, Number(index) || 0));
    if (userInitiated) {
      stopPlayback();
      disengageFollow();
    }
    ctx.cursor = next;
    ctx.manualPage = null;
    if (!ctx.followLive && ctx.model.isLive) {
      ctx.unseenLiveSteps = Math.max(0, maxIdx - ctx.cursor);
    } else {
      ctx.unseenLiveSteps = 0;
    }
    renderAll();
  }

  function stepBy(delta) {
    if (!ctx.model || !ctx.model.steps.length) return;
    jumpToStep(ctx.cursor + delta, true);
  }

  function togglePlay() {
    if (!ctx.model || ctx.model.steps.length <= 1) return;
    if (ctx.playing) {
      stopPlayback();
      disengageFollow();
      renderAll();
      return;
    }
    disengageFollow();
    var maxIdx = ctx.model.steps.length - 1;
    if (ctx.cursor >= maxIdx) {
      ctx.cursor = 0;
      ctx.manualPage = null;
    }
    ctx.playing = true;
    startPlayTimer();
    renderAll();
  }

  function startPlayTimer() {
    if (ctx.playTimer) {
      clearInterval(ctx.playTimer);
      ctx.playTimer = null;
    }
    var capturedGen = ctx.generation;
    var interval = Math.max(220, Math.round(1150 / getSpeed()));
    ctx.playTimer = setInterval(function () {
      if (capturedGen !== ctx.generation || !ctx.model || !ctx.playing) {
        stopPlayback();
        return;
      }
      var maxIdx = ctx.model.steps.length - 1;
      if (ctx.cursor >= maxIdx) {
        stopPlayback();
        renderAll();
        return;
      }
      ctx.cursor += 1;
      ctx.manualPage = null;
      if (ctx.model.isLive) ctx.unseenLiveSteps = Math.max(0, maxIdx - ctx.cursor);
      renderAll();
    }, interval);
  }

  function cycleSpeed() {
    ctx.speedIdx = (ctx.speedIdx + 1) % SPEEDS.length;
    if (ctx.playing) startPlayTimer();
    renderAll();
  }

  function jumpNextAnomaly() {
    if (!ctx.model || !ctx.model.anomalyIndices.length) return;
    var list = ctx.model.anomalyIndices;
    var target = list[0];
    for (var i = 0; i < list.length; i += 1) {
      if (list[i] > ctx.cursor) {
        target = list[i];
        break;
      }
    }
    jumpToStep(target, true);
  }

  function returnToLive() {
    if (!ctx.model) return;
    stopPlayback();
    ctx.userDetached = false;
    ctx.followLive = !!ctx.model.isLive;
    ctx.cursor = Math.max(0, ctx.model.steps.length - 1);
    ctx.manualPage = null;
    ctx.unseenLiveSteps = 0;
    renderAll();
  }

  function switchView(viewId) {
    if (viewId !== 'flow' && viewId !== 'map' && viewId !== 'scope') return;
    if (ctx.activeView === viewId) return;
    ctx.activeView = viewId;
    ctx.mapSelectedNote = null;
    renderAll();
  }

  /* ---------- 顶栏 + 视图切换 + 共用时间轴 ---------- */

  function buildTopHeader(model, slice) {
    var top = h('div', 'at-top');

    var left = h('div', 'at-top-left');
    var brandRow = h('div', 'at-brand');
    brandRow.appendChild(makeBrandMark());
    brandRow.appendChild(h('span', 'at-brand-name', 'SAYHI AI'));
    brandRow.appendChild(h('span', 'at-brand-mode', model.isLive ? '实时运行图' : '历史回放图'));
    brandRow.appendChild(h('span', 'at-pill is-mono', '项目 ' + model.projectId + ' · 工单 ' + model.shortRunId));
    var stBadge = h('span', 'at-pill at-status-badge ' + statusToneClass(model.statusTone));
    stBadge.appendChild(h('i', 'at-dot'));
    stBadge.appendChild(h('span', null, model.statusLabel));
    brandRow.appendChild(stBadge);
    if (model.isArchived) {
      brandRow.appendChild(h('span', 'at-pill is-muted', '已归档'));
    }
    if (model.isDiscussion) {
      brandRow.appendChild(h('span', 'at-pill is-info', '纯讨论'));
    }
    left.appendChild(brandRow);

    var titleRow = h('div', 'at-goal-block');
    titleRow.appendChild(h('h2', 'at-title', model.title));
    if (model.goal && model.goal !== model.title) {
      var goalP = h('p', 'at-goal', ctx.goalExpanded && model.brief ? model.brief : model.goal);
      titleRow.appendChild(goalP);
      if (model.brief && model.brief.length > model.goal.length + 12) {
        var gBtn = h('button', 'at-link-btn', ctx.goalExpanded ? '收起完整目标' : '展开完整目标', { type: 'button' });
        gBtn.addEventListener('click', function () {
          ctx.goalExpanded = !ctx.goalExpanded;
          renderAll();
        });
        titleRow.appendChild(gBtn);
      }
    }
    left.appendChild(titleRow);
    top.appendChild(left);

    var right = h('div', 'at-top-meta');
    var modeText = model.isLive
      ? (ctx.followLive ? '实时跟随中' : '手动回看中')
      : (slice.isAtEnd ? '全程总览' : '历史回放中');
    var progressText = slice.totalSteps > 0
      ? ('第 ' + (slice.cursor + 1) + ' / ' + slice.totalSteps + ' 步')
      : '0 / 0 步';
    var progRow = h('div', 'at-meta-row');
    progRow.appendChild(h('span', 'at-meta-k', '进度'));
    progRow.appendChild(h('strong', 'at-meta-v at-mono', progressText));
    progRow.appendChild(h('span', 'at-pill ' + (ctx.followLive ? 'is-run' : 'is-neutral'), modeText));
    right.appendChild(progRow);

    var timeRow = h('div', 'at-meta-row');
    timeRow.appendChild(h('span', 'at-meta-k', '选中时间'));
    timeRow.appendChild(h('span', 'at-meta-v at-mono', slice.currentStep ? fmtTimeFull(slice.currentStep.time) : '暂无事件'));
    right.appendChild(timeRow);
    top.appendChild(right);

    return top;
  }

  function buildNavBar(model) {
    var nav = h('div', 'at-nav');
    var tabs = h('div', 'at-tabs', null, { role: 'tablist', 'aria-label': '动态运行图视图' });
    var defs = [
      { id: 'flow', label: '执行泳道', icon: 'lane' },
      { id: 'map', label: '协作架构', icon: 'map' },
      { id: 'scope', label: '八图总览', icon: 'grid' }
    ];
    for (var i = 0; i < defs.length; i += 1) {
      (function (def, idx) {
        var selected = ctx.activeView === def.id;
        var btn = h('button', 'at-tab', null, {
          type: 'button',
          role: 'tab',
          'aria-selected': selected ? 'true' : 'false',
          tabindex: selected ? '0' : '-1',
          'data-at-focus': 'tab:' + def.id
        });
        btn.appendChild(makeIcon(def.icon, 'at-ico'));
        btn.appendChild(h('span', null, def.label));
        btn.addEventListener('click', function () { switchView(def.id); });
        btn.addEventListener('keydown', function (e) {
          if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
            e.preventDefault();
            e.stopPropagation();
            var nextId = defs[(idx + (e.key === 'ArrowRight' ? 1 : defs.length - 1)) % defs.length].id;
            switchView(nextId);
            focusByKey('tab:' + nextId);
          }
        });
        tabs.appendChild(btn);
      })(defs[i], i);
    }
    nav.appendChild(tabs);

    var hint = h('div', 'at-nav-hint');
    hint.appendChild(h('span', null, model.hasAggregate ? ('主/子关联 ' + model.relatedRuns.length + ' 单 · 只读') : '只读实时视图'));
    nav.appendChild(hint);
    return nav;
  }

  function buildTimelineBar(model, slice) {
    var bar = h('div', 'at-player', null, { role: 'region', 'aria-label': '共用时间轴控制' });
    var hasSteps = slice.totalSteps > 0;
    var maxIdx = Math.max(0, slice.totalSteps - 1);

    var playIcon = ctx.playing ? 'pause' : (hasSteps && slice.cursor >= maxIdx ? 'replay' : 'play');
    var playLabel = ctx.playing ? '暂停播放' : (hasSteps && slice.cursor >= maxIdx ? '从头播放' : '播放');
    var btnPlay = h('button', 'at-play-btn', null, {
      type: 'button',
      'aria-label': playLabel,
      title: playLabel + '（Space）',
      disabled: slice.totalSteps <= 1,
      'data-at-focus': 'ctrl:play'
    });
    btnPlay.appendChild(makeIcon(playIcon, 'at-ico'));
    btnPlay.addEventListener('click', togglePlay);
    bar.appendChild(btnPlay);

    var btnPrev = h('button', 'at-ctrl-btn', null, {
      type: 'button',
      'aria-label': '上一步',
      title: '上一步（←）',
      disabled: !hasSteps || slice.cursor <= 0,
      'data-at-focus': 'ctrl:prev'
    });
    btnPrev.appendChild(makeIcon('prev', 'at-ico'));
    btnPrev.addEventListener('click', function () { stepBy(-1); });
    bar.appendChild(btnPrev);

    var btnNext = h('button', 'at-ctrl-btn', null, {
      type: 'button',
      'aria-label': '下一步',
      title: '下一步（→）',
      disabled: !hasSteps || slice.cursor >= maxIdx,
      'data-at-focus': 'ctrl:next'
    });
    btnNext.appendChild(makeIcon('next', 'at-ico'));
    btnNext.addEventListener('click', function () { stepBy(1); });
    bar.appendChild(btnNext);

    var counter = h('span', 'at-counter at-mono');
    counter.appendChild(h('strong', null, hasSteps ? String(slice.cursor + 1) : '0'));
    counter.appendChild(document.createTextNode(' / ' + slice.totalSteps));
    bar.appendChild(counter);

    /* 滑块轨道 + 异常红点与审批金点刻度 */
    var seek = h('div', 'at-seek');
    var notches = h('div', 'at-notches', null, { 'aria-hidden': 'true' });
    if (slice.totalSteps > 1) {
      for (var i = 0; i < model.steps.length; i += 1) {
        var st = model.steps[i];
        if (!st.isAnomaly && !st.isApproval && st.type !== 'review') continue;
        var pct = (i / maxIdx) * 100;
        var cls = 'at-notch';
        if (st.isAnomaly) cls += ' is-bad';
        else if (st.isApproval) cls += ' is-gold';
        else cls += ' is-mint';
        var notch = h('i', cls);
        notch.style.left = pct.toFixed(2) + '%';
        notches.appendChild(notch);
      }
    }
    seek.appendChild(notches);

    var pctNow = slice.totalSteps > 1 ? ((slice.cursor / maxIdx) * 100).toFixed(2) + '%' : '100%';
    var slider = h('input', 'at-slider', null, {
      type: 'range',
      min: '0',
      max: String(maxIdx),
      step: '1',
      value: String(Math.max(0, slice.cursor)),
      'aria-label': '拖动回放进度',
      disabled: slice.totalSteps <= 1,
      'data-at-focus': 'ctrl:slider'
    });
    slider.style.setProperty('--at-pos', pctNow);
    slider.addEventListener('input', function () {
      jumpToStep(Number(slider.value), true);
    });
    seek.appendChild(slider);
    bar.appendChild(seek);

    var btnSpeed = h('button', 'at-speed-btn at-mono', getSpeed() + '×', {
      type: 'button',
      'aria-label': '切换回放倍速，当前 ' + getSpeed() + ' 倍',
      title: '切换回放速度',
      'data-at-focus': 'ctrl:speed'
    });
    btnSpeed.addEventListener('click', cycleSpeed);
    bar.appendChild(btnSpeed);

    var anomCount = model.anomalyIndices.length;
    var btnAnom = h('button', 'at-anom-btn', null, {
      type: 'button',
      disabled: anomCount === 0,
      'aria-label': anomCount > 0 ? ('定位下一个异常（共 ' + anomCount + ' 处）') : '当前工单无异常记录',
      title: anomCount > 0 ? ('定位异常（共 ' + anomCount + ' 处）') : '无异常记录',
      'data-at-focus': 'ctrl:anom'
    });
    btnAnom.appendChild(makeIcon('warn', 'at-ico'));
    btnAnom.appendChild(h('span', null, anomCount > 0 ? ('异常 ' + anomCount) : '无异常'));
    btnAnom.addEventListener('click', jumpNextAnomaly);
    bar.appendChild(btnAnom);

    if (model.isLive && !ctx.followLive) {
      var liveLabel = ctx.unseenLiveSteps > 0 ? ('回到实时 +' + ctx.unseenLiveSteps) : '回到实时';
      var btnLive = h('button', 'at-live-btn', null, {
        type: 'button',
        'aria-label': '一键回到实时最新步骤',
        'data-at-focus': 'ctrl:live'
      });
      btnLive.appendChild(makeIcon('live', 'at-ico'));
      btnLive.appendChild(h('span', null, liveLabel));
      btnLive.addEventListener('click', returnToLive);
      bar.appendChild(btnLive);
    }

    bar._ico = playIcon;
    bar._sig = model.signature;
    return bar;
  }

  function syncTimelineBar(bar, model, slice) {
    var q = function (s) { return bar.querySelector(s); };
    var has = slice.totalSteps > 0, max = Math.max(0, slice.totalSteps - 1);
    var atEnd = has && slice.cursor >= max;
    var pIco = ctx.playing ? 'pause' : (atEnd ? 'replay' : 'play');
    var pLbl = ctx.playing ? '暂停播放' : (atEnd ? '从头播放' : '播放');
    var play = q('.at-play-btn');
    if (play) {
      if (bar._ico !== pIco) { bar._ico = pIco; clearNode(play); play.appendChild(makeIcon(pIco, 'at-ico')); }
      play.setAttribute('aria-label', pLbl);
      play.title = pLbl + '（Space）';
      play.disabled = slice.totalSteps <= 1;
    }
    var ctrls = bar.querySelectorAll('.at-ctrl-btn');
    if (ctrls[0]) ctrls[0].disabled = !has || slice.cursor <= 0;
    if (ctrls[1]) ctrls[1].disabled = !has || atEnd;
    var cnt = q('.at-counter');
    if (cnt && cnt.firstChild) {
      cnt.firstChild.textContent = has ? String(slice.cursor + 1) : '0';
      if (cnt.lastChild && cnt.lastChild.nodeType === 3) cnt.lastChild.nodeValue = ' / ' + slice.totalSteps;
    }
    var notches = q('.at-notches');
    if (notches && bar._sig !== model.signature) {
      bar._sig = model.signature;
      clearNode(notches);
      if (slice.totalSteps > 1) model.steps.forEach(function (st, i) {
        if (!st.isAnomaly && !st.isApproval && st.type !== 'review') return;
        var n = h('i', 'at-notch' + (st.isAnomaly ? ' is-bad' : (st.isApproval ? ' is-gold' : ' is-mint')));
        n.style.left = ((i / max) * 100).toFixed(2) + '%';
        notches.appendChild(n);
      });
    }
    var sl = q('.at-slider');
    if (sl) {
      var v = String(Math.max(0, slice.cursor));
      sl.max = String(max);
      sl.disabled = slice.totalSteps <= 1;
      if (sl.value !== v) sl.value = v;
      sl.style.setProperty('--at-pos', slice.totalSteps > 1 ? ((slice.cursor / max) * 100).toFixed(2) + '%' : '100%');
    }
    var spd = q('.at-speed-btn'), sp = getSpeed();
    if (spd) { spd.textContent = sp + '×'; spd.setAttribute('aria-label', '切换回放倍速，当前 ' + sp + ' 倍'); }
    var anom = q('.at-anom-btn'), ac = model.anomalyIndices.length;
    if (anom) {
      var aLbl = ac ? ('定位异常（共 ' + ac + ' 处）') : '无异常记录';
      anom.disabled = !ac;
      anom.setAttribute('aria-label', aLbl);
      anom.title = aLbl;
      if (anom.lastChild) anom.lastChild.textContent = ac ? ('异常 ' + ac) : '无异常';
    }
    var live = q('.at-live-btn');
    if (model.isLive && !ctx.followLive) {
      var lTxt = ctx.unseenLiveSteps > 0 ? ('回到实时 +' + ctx.unseenLiveSteps) : '回到实时';
      if (!live) {
        live = h('button', 'at-live-btn', null, { type: 'button', 'aria-label': '一键回到实时最新步骤', 'data-at-focus': 'ctrl:live' });
        live.appendChild(makeIcon('live', 'at-ico'));
        live.appendChild(h('span', null, lTxt));
        live.addEventListener('click', returnToLive);
        bar.appendChild(live);
      } else if (live.lastChild) live.lastChild.textContent = lTxt;
    } else if (live) live.parentNode.removeChild(live);
  }

  /* ========================================================================
   * 视图一：执行泳道（深蓝主题 · 正交防穿字路由 · 长单聚合与分页 · 窄屏双轨）
   * ======================================================================== */

  function renderFlowView(container, model, slice, width) {
    if (!model.steps.length) {
      var empty = h('div', 'at-empty-stage');
      empty.appendChild(makeIcon('lane', 'at-empty-ico'));
      empty.appendChild(h('strong', null, '当前工单暂无已登记的执行事件'));
      empty.appendChild(h('p', null, '上方已展示真实目标与状态；当收到真实事件或审批记录后，泳道将自动按时间序呈现。'));
      container.appendChild(empty);
      return;
    }

    var lanes = model.lanes;
    var rows = global.SayHiExternalAtlasData.buildSwimlaneRows(model.steps, slice.cursor, ctx.expandedGroups);
    var totalPages = Math.max(1, Math.ceil(rows.length / PAGE_SIZE));

    /* 找出当前选中步所在页 */
    var cursorRowIdx = 0;
    for (var r = 0; r < rows.length; r += 1) {
      var rowObj = rows[r];
      if (rowObj.kind === 'step' && rowObj.stepIndex === slice.cursor) {
        cursorRowIdx = r;
        break;
      }
      if (rowObj.kind === 'group' && slice.cursor >= rowObj.startIndex && slice.cursor <= rowObj.endIndex) {
        cursorRowIdx = r;
        break;
      }
    }
    var cursorPage = Math.floor(cursorRowIdx / PAGE_SIZE);
    var page = (ctx.manualPage !== null && ctx.manualPage >= 0 && ctx.manualPage < totalPages)
      ? ctx.manualPage : cursorPage;
    var pageStart = page * PAGE_SIZE;
    var pageEnd = Math.min(rows.length, pageStart + PAGE_SIZE);
    var pageRows = rows.slice(pageStart, pageEnd);

    /* 每列计数与模型摘要 */
    var laneStats = lanes.map(function () { return { count: 0, models: Object.create(null), modelList: [] }; });
    for (var s = 0; s < model.steps.length; s += 1) {
      var st = model.steps[s];
      var ls = laneStats[st.laneIndex];
      if (!ls) continue;
      ls.count += 1;
      if (st.model && !ls.models[st.model]) {
        ls.models[st.model] = true;
        ls.modelList.push(st.model);
      }
    }

    var narrow = width < 600;
    var activeLaneIdx = slice.currentStep ? slice.currentStep.laneIndex : -1;

    /* 粘性列头 */
    var sticky = h('div', 'at-sticky-heads' + (narrow ? ' is-narrow' : ''));
    var loopGutter = narrow ? 0 : (model.loops.length ? 48 : 16);
    var tracksW = narrow
      ? Math.max(108, Math.min(240, Math.floor(width * 0.46), width - 116))
      : Math.max(220, width - loopGutter);
    var rightColW = narrow ? Math.max(0, width - tracksW) : 0;
    var colW = tracksW / lanes.length;

    if (!narrow) {
      sticky.style.paddingRight = loopGutter + 'px';
      var headGrid = h('div', 'at-head-grid');
      headGrid.style.gridTemplateColumns = 'repeat(' + lanes.length + ', minmax(0, 1fr))';
      for (var c = 0; c < lanes.length; c += 1) {
        var ln = lanes[c];
        var lstat = laneStats[c];
        var hd = h('div', 'at-col-head' + (activeLaneIdx === c ? ' is-active' : ''));
        hd.style.setProperty('--tone', toneVar(ln.tone));
        var hTitle = h('div', 'at-col-head-title');
        hTitle.appendChild(makeIcon(ln.icon, 'at-ico'));
        hTitle.appendChild(h('b', null, ln.label));
        hTitle.appendChild(h('span', 'at-col-cnt at-mono', String(lstat.count)));
        hd.appendChild(hTitle);
        var modelHint = lstat.modelList.length > 1
          ? (lstat.modelList.length + ' 种模型')
          : (lstat.modelList[0] ? clipLabel(lstat.modelList[0], 18) : (lstat.count ? '已参与' : '无记录'));
        hd.appendChild(h('small', null, modelHint));
        headGrid.appendChild(hd);
      }
      sticky.appendChild(headGrid);
    } else {
      var nRow = h('div', 'at-narrow-head');
      var nTracks = h('div', 'at-narrow-tracks');
      nTracks.style.width = tracksW + 'px';
      for (var nc = 0; nc < lanes.length; nc += 1) {
        var nCell = h('span', 'at-tiny-head', clipLabel(lanes[nc].label, colW < 34 ? 2 : 4), { title: lanes[nc].label });
        nCell.style.setProperty('--tone', toneVar(lanes[nc].tone));
        nCell.style.width = colW + 'px';
        nTracks.appendChild(nCell);
      }
      nRow.appendChild(nTracks);
      nRow.appendChild(h('span', 'at-narrow-label', '步骤 · 执行人 / 时间'));
      sticky.appendChild(nRow);
    }
    container.appendChild(sticky);

    /* 主画布区域：严格确定性行高 + 走廊间隙，连线永不穿字 */
    var ROW_H = narrow ? 54 : 74;
    var NODE_H = narrow ? 22 : 44;
    var NODE_W = narrow ? 22 : Math.min(156, Math.max(92, colW - 18));
    var TOP_PAD = page > 0 ? 28 : 14;
    var BOT_PAD = page < totalPages - 1 ? 28 : 14;
    var canvasH = TOP_PAD + pageRows.length * ROW_H + BOT_PAD;

    var stage = h('div', 'at-flow-stage');
    stage.style.height = canvasH + 'px';

    function colCenterX(laneIdx) {
      return (laneIdx + 0.5) * colW;
    }
    function rowCenterY(localIdx) {
      return TOP_PAD + (localIdx + 0.5) * ROW_H;
    }

    /* 背景泳道条 */
    for (var b = 0; b < lanes.length; b += 1) {
      var bLane = h('div', 'at-lane-bg' + (activeLaneIdx === b ? ' is-active' : ''));
      bLane.style.setProperty('--tone', toneVar(lanes[b].tone));
      bLane.style.left = (b * colW + 2) + 'px';
      bLane.style.top = '0px';
      bLane.style.width = Math.max(12, colW - 4) + 'px';
      bLane.style.height = canvasH + 'px';
      stage.appendChild(bLane);
    }

    /* SVG 连线层（先绘制，位于节点下层，且走水平走廊与右侧专用轨道，几何零穿字） */
    var svg = svgEl('svg', {
      'class': 'at-flow-svg',
      width: String(width),
      height: String(canvasH),
      viewBox: '0 0 ' + width + ' ' + canvasH,
      'aria-hidden': 'true'
    });

    /* 泳道竖向导引虚线 */
    for (var g = 0; g < lanes.length; g += 1) {
      var gx = colCenterX(g);
      svg.appendChild(svgEl('path', {
        d: 'M' + gx + ' 6 V' + (canvasH - 6),
        stroke: toneVar(lanes[g].tone),
        'stroke-opacity': '0.22',
        'stroke-width': '1',
        'stroke-dasharray': '2 5',
        fill: 'none'
      }));
    }

    /* 跨页接续虚线标 */
    if (page > 0 && pageRows.length) {
      var firstX = colCenterX(pageRows[0].laneIndex);
      var firstTopY = rowCenterY(0) - NODE_H / 2 - 3;
      appendArrowPath(svg, 'M' + firstX + ' 4 V' + firstTopY, firstX, firstTopY, 90, 'var(--at-mut)', {
        dash: '4 4', dim: true
      });
    }
    if (page < totalPages - 1 && pageRows.length) {
      var lastLocal = pageRows.length - 1;
      var lastX = colCenterX(pageRows[lastLocal].laneIndex);
      var lastBotY = rowCenterY(lastLocal) + NODE_H / 2 + 2;
      appendArrowPath(svg, 'M' + lastX + ' ' + lastBotY + ' V' + (canvasH - 4), lastX, canvasH - 4, 90, 'var(--at-mut)', {
        dash: '4 4', dim: true
      });
    }

    /* 相邻行正交箭头：严格经由两行间 30px 水平走廊，绝不穿过任何节点卡片与文字 */
    var rowIdxByStepIndex = Object.create(null);
    for (var p = 0; p < pageRows.length; p += 1) {
      var pr = pageRows[p];
      if (pr.kind === 'step') {
        rowIdxByStepIndex[pr.stepIndex] = p;
      } else {
        for (var gs = pr.startIndex; gs <= pr.endIndex; gs += 1) rowIdxByStepIndex[gs] = p;
      }
      if (p === 0) continue;
      var prev = pageRows[p - 1];
      var x1 = colCenterX(prev.laneIndex);
      var y1 = rowCenterY(p - 1) + NODE_H / 2 + 2;
      var x2 = colCenterX(pr.laneIndex);
      var y2 = rowCenterY(p) - NODE_H / 2 - 3;
      var my = Math.round((y1 + y2) / 2);
      var dir = x2 > x1 ? 1 : (x2 < x1 ? -1 : 0);
      var rad = Math.min(7, Math.abs(x2 - x1) / 2, Math.abs(my - y1));
      var dPath;
      if (dir === 0) {
        dPath = 'M' + x1 + ' ' + y1 + ' V' + y2;
      } else {
        dPath = 'M' + x1 + ' ' + y1 +
          ' V' + (my - rad) +
          ' Q' + x1 + ' ' + my + ' ' + (x1 + dir * rad) + ' ' + my +
          ' H' + (x2 - dir * rad) +
          ' Q' + x2 + ' ' + my + ' ' + x2 + ' ' + (my + rad) +
          ' V' + y2;
      }

      var curSt = pr.kind === 'step' ? pr.step : pr.steps[0];
      var prevSt = prev.kind === 'step' ? prev.step : prev.steps[prev.steps.length - 1];
      var isAfter = pr.stepIndex > slice.cursor;
      var isCurEdge = !isAfter && (
        (pr.kind === 'step' && pr.stepIndex === slice.cursor) ||
        (pr.kind === 'group' && slice.cursor >= pr.startIndex && slice.cursor <= pr.endIndex)
      );
      var edgeToneKey = (curSt.isAnomaly || prevSt.isAnomaly) ? 'bad' : stepTone(curSt, lanes);
      var showSpark = !isAfter && (isCurEdge || (ctx.playing && pr.stepIndex >= slice.cursor - 1) || (model.isLive && curSt.isLiveActive));
      appendArrowPath(svg, dPath, x2, y2, 90, toneVar(edgeToneKey), {
        active: isCurEdge,
        dim: isAfter,
        dash: isAfter ? '4 4' : '',
        spark: showSpark && (ctx.playing || model.isLive || isCurEdge),
        reducedMotion: ctx.reducedMotion
      });
    }

    /* 红色退回 / 限额 / 接续回路（宽屏走右侧专用 loopGutter 轨道，永不压节点文字） */
    if (!narrow && model.loops.length) {
      var loopSlot = 0;
      for (var lp = 0; lp < model.loops.length; lp += 1) {
        var loop = model.loops[lp];
        var fromRow = rowIdxByStepIndex[loop.fromIndex];
        var toRow = rowIdxByStepIndex[loop.toIndex];
        if (fromRow === undefined || toRow === undefined || fromRow === toRow) continue;
        var fx = colCenterX(pageRows[fromRow].laneIndex) + NODE_W / 2 + 2;
        var fy = rowCenterY(fromRow);
        var tx = colCenterX(pageRows[toRow].laneIndex) + NODE_W / 2 + 2;
        var ty = rowCenterY(toRow);
        var gutterX = tracksW + 10 + (loopSlot % 3) * 12;
        loopSlot += 1;
        var ld = 'M' + fx + ' ' + fy +
          ' H' + (gutterX - 6) +
          ' Q' + gutterX + ' ' + fy + ' ' + gutterX + ' ' + (fy + (ty > fy ? 6 : -6)) +
          ' V' + (ty + (ty > fy ? -6 : 6)) +
          ' Q' + gutterX + ' ' + ty + ' ' + (gutterX - 6) + ' ' + ty +
          ' H' + (tx + 3);
        var loopAfter = loop.fromIndex > slice.cursor;
        var loopHot = !loopAfter && slice.cursor >= loop.fromIndex && slice.cursor <= loop.toIndex;
        appendArrowPath(svg, ld, tx + 3, ty, 180, 'var(--at-bad)', {
          active: loopHot,
          dim: loopAfter,
          dash: '5 3',
          spark: loopHot && !ctx.reducedMotion,
          reducedMotion: ctx.reducedMotion
        });
      }
    }

    stage.appendChild(svg);

    /* 节点按钮层 */
    for (var n = 0; n < pageRows.length; n += 1) {
      (function (rowItem, localIdx) {
        var cx = colCenterX(rowItem.laneIndex);
        var cy = rowCenterY(localIdx);

        if (rowItem.kind === 'group') {
          var gTone = toneVar(lanes[rowItem.laneIndex].tone);
          if (narrow) {
            var gDot = h('button', 'at-dot-node is-group', '+' + rowItem.count, {
              type: 'button',
              'aria-label': rowItem.label + '，点击展开'
            });
            gDot.style.setProperty('--tone', gTone);
            gDot.style.left = Math.max(0, Math.min(tracksW - 22, cx - 11)) + 'px';
            gDot.style.top = (cy - 11) + 'px';
            gDot.addEventListener('click', function () {
              ctx.expandedGroups[rowItem.groupId] = true;
              disengageFollow();
              renderAll();
            });
            stage.appendChild(gDot);

            var gNote = h('button', 'at-narrow-note is-group', null, { type: 'button' });
            gNote.style.setProperty('--tone', gTone);
            gNote.style.left = (tracksW + 6) + 'px';
            gNote.style.top = (cy - 22) + 'px';
            gNote.style.width = (rightColW - 10) + 'px';
            gNote.appendChild(h('b', null, rowItem.label + '（展开）'));
            gNote.appendChild(h('small', null, rowItem.subLabel || ('第 ' + (rowItem.startIndex + 1) + '–' + (rowItem.endIndex + 1) + ' 步')));
            gNote.addEventListener('click', function () {
              ctx.expandedGroups[rowItem.groupId] = true;
              disengageFollow();
              renderAll();
            });
            stage.appendChild(gNote);
          } else {
            var gCard = h('button', 'at-node is-group' + (rowItem.isAfterCursor ? ' is-after' : ''), null, {
              type: 'button',
              'aria-label': rowItem.label + '，点击展开全部 ' + rowItem.count + ' 步'
            });
            gCard.style.setProperty('--tone', gTone);
            gCard.style.left = (cx - NODE_W / 2) + 'px';
            gCard.style.top = (cy - NODE_H / 2) + 'px';
            gCard.style.width = NODE_W + 'px';
            gCard.style.height = NODE_H + 'px';
            gCard.appendChild(h('span', 'at-node-ord at-mono', (rowItem.startIndex + 1) + '–' + (rowItem.endIndex + 1)));
            gCard.appendChild(h('b', null, clipLabel(rowItem.label, 12)));
            gCard.appendChild(h('em', null, '点击展开 · ' + clipLabel(rowItem.subLabel || rowItem.actor, 14)));
            gCard.addEventListener('click', function () {
              ctx.expandedGroups[rowItem.groupId] = true;
              disengageFollow();
              renderAll();
            });
            stage.appendChild(gCard);
          }
          return;
        }

        var st = rowItem.step;
        var isSelected = st.index === slice.cursor;
        var isAfter = st.index > slice.cursor;
        var tKey = stepTone(st, lanes);
        var toneCss = toneVar(tKey);
        var clsExtra = (isAfter ? ' is-after' : '') +
          (st.isLiveActive ? ' is-live' : '') +
          (st.isAnomaly ? ' is-anom' : '') +
          (st.statusKind === 'approval' ? ' is-gold' : '') +
          (st.statusKind === 'done' ? ' is-done' : '');

        var aria = '第 ' + (st.index + 1) + ' 步 · ' + lanes[st.laneIndex].label + ' · ' + st.verb + ' · ' + st.actor +
          (st.model ? (' ' + st.model) : '');

        if (narrow) {
          var dot = h('button', 'at-dot-node' + clsExtra, String(st.index + 1), {
            type: 'button',
            'aria-pressed': isSelected ? 'true' : 'false',
            'aria-label': aria,
            'data-at-focus': 'dot:' + st.index
          });
          dot.style.setProperty('--tone', toneCss);
          dot.style.left = Math.max(0, Math.min(tracksW - 22, cx - 11)) + 'px';
          dot.style.top = (cy - 11) + 'px';
          dot.addEventListener('click', function () { jumpToStep(st.index, true); });
          stage.appendChild(dot);

          var note = h('button', 'at-narrow-note' + clsExtra, null, {
            type: 'button',
            'aria-pressed': isSelected ? 'true' : 'false',
            'aria-label': aria,
            'data-at-focus': 'note:' + st.index
          });
          note.style.setProperty('--tone', toneCss);
          note.style.left = (tracksW + 6) + 'px';
          note.style.top = (cy - 23) + 'px';
          note.style.width = (rightColW - 10) + 'px';
          note.appendChild(h('b', null, clipLabel(st.verb + (st.isChild ? ' · 子单' : ''), 16)));
          var metaLine = [st.model || st.actor, st.time ? fmtTimeShort(st.time).slice(6) : ''].filter(Boolean).join(' · ');
          note.appendChild(h('small', null, clipLabel(metaLine, 24)));
          note.addEventListener('click', function () { jumpToStep(st.index, true); });
          stage.appendChild(note);
        } else {
          var btn = h('button', 'at-node' + clsExtra, null, {
            type: 'button',
            'aria-pressed': isSelected ? 'true' : 'false',
            'aria-label': aria,
            'data-at-focus': 'step:' + st.index
          });
          btn.style.setProperty('--tone', toneCss);
          btn.style.left = (cx - NODE_W / 2) + 'px';
          btn.style.top = (cy - NODE_H / 2) + 'px';
          btn.style.width = NODE_W + 'px';
          btn.style.height = NODE_H + 'px';

          btn.appendChild(h('span', 'at-node-ord at-mono', String(st.index + 1)));
          if (st.isChild) {
            btn.appendChild(h('span', 'at-node-sub', '子'));
          }
          btn.appendChild(h('b', null, clipLabel(st.verb, NODE_W < 115 ? 7 : 10)));
          var subTxt = st.model ? clipLabel(st.model, NODE_W < 115 ? 11 : 16) : clipLabel(st.actor, 12);
          btn.appendChild(h('em', null, subTxt));
          btn.addEventListener('click', function () { jumpToStep(st.index, true); });
          stage.appendChild(btn);

          /* 展开后的连续聚合组在游标未落入组内时提供一键收起入口 */
          if (rowItem.isGroupStart && rowItem.fromGroupId && ctx.expandedGroups[rowItem.fromGroupId] &&
              (slice.cursor < rowItem.stepIndex || slice.cursor >= rowItem.stepIndex + rowItem.groupCount)) {
            var colBtn = h('button', 'at-collapse-tag', '收起 ×' + rowItem.groupCount, {
              type: 'button',
              title: '重新折叠该段连续工具步骤'
            });
            colBtn.style.left = (cx + NODE_W / 2 + 4) + 'px';
            colBtn.style.top = (cy - 11) + 'px';
            colBtn.addEventListener('click', function (ev) {
              ev.stopPropagation();
              delete ctx.expandedGroups[rowItem.fromGroupId];
              renderAll();
            });
            stage.appendChild(colBtn);
          }
        }
      })(pageRows[n], n);
    }

    container.appendChild(stage);

    /* 分页栏 */
    if (totalPages > 1) {
      var pager = h('div', 'at-pager');
      var prevP = h('button', 'at-pager-btn', null, { type: 'button', disabled: page <= 0 });
      prevP.appendChild(makeIcon('left', 'at-ico'));
      prevP.appendChild(h('span', null, '上一页'));
      prevP.addEventListener('click', function () {
        disengageFollow();
        ctx.manualPage = Math.max(0, page - 1);
        renderAll();
      });
      pager.appendChild(prevP);

      pager.appendChild(h('span', 'at-pager-info at-mono',
        '第 ' + (page + 1) + ' / ' + totalPages + ' 页（第 ' + (pageStart + 1) + '–' + pageEnd + ' 行 / 共 ' + rows.length + ' 行）'));

      if (page !== cursorPage) {
        var jumpCur = h('button', 'at-pager-btn is-accent', '跳至当前步所在页', { type: 'button' });
        jumpCur.addEventListener('click', function () {
          ctx.manualPage = null;
          renderAll();
        });
        pager.appendChild(jumpCur);
      }

      var nextP = h('button', 'at-pager-btn', null, { type: 'button', disabled: page >= totalPages - 1 });
      nextP.appendChild(h('span', null, '下一页'));
      nextP.appendChild(makeIcon('right', 'at-ico'));
      nextP.addEventListener('click', function () {
        disengageFollow();
        ctx.manualPage = Math.min(totalPages - 1, page + 1);
        renderAll();
      });
      pager.appendChild(nextP);
      container.appendChild(pager);
    }

    /* 图例条 */
    var legend = h('div', 'at-legend');
    var legItems = [
      ['aqua', '当前处理 / 活跃路径'],
      ['mint', '成功 / 复核通过 / 已同意'],
      ['gold', '待人工审批'],
      ['bad', '退回 / 限额 / 失败回路']
    ];
    for (var lg = 0; lg < legItems.length; lg += 1) {
      var sp = h('span', 'at-leg-item');
      var dotEl = h('i', null);
      dotEl.style.background = toneVar(legItems[lg][0]);
      sp.appendChild(dotEl);
      sp.appendChild(document.createTextNode(legItems[lg][1]));
      legend.appendChild(sp);
    }
    legend.appendChild(h('span', 'at-leg-right', '点击任意节点查看详情 · 键盘 ←/→/Space 操作'));
    container.appendChild(legend);
  }

  /* ========================================================================
   * 视图二：协作架构（暖白主题 · 中轴拓扑 + 两侧会话/子单/工具/版本 · 不伪造）
   * ======================================================================== */

  function renderMapView(container, model, slice, width) {
    var slim = width < 640;
    var roleStages = model.isDiscussion
      ? model.lanes.filter(function (l) { return l.id !== 'workbench' && l.id !== 'dispatch' && l.id !== 'tool'; })
      : [
        { id: 'design', label: '设计方案', icon: 'plan', tone: 'blue' },
        { id: 'develop', label: '开发执行', icon: 'dev', tone: 'aqua' },
        { id: 'review', label: '独立复核', icon: 'review', tone: 'mint' }
      ];

    function stepsForRole(roleId) {
      return model.steps.filter(function (st) { return st.laneId === roleId || st.stage === roleId; });
    }

    function latestReachedStep(list) {
      var found = null;
      for (var i = 0; i < list.length; i += 1) {
        if (list[i].index <= slice.cursor) found = list[i];
      }
      return found;
    }

    var curStep = slice.currentStep;
    var hasTools = slice.tools.total > 0;
    var hasChildren = model.relatedRuns.length > 1;
    var hasReturnLoop = slice.reachedLoops.some(function (lp) { return lp.kind === 'return'; });
    var hasRetryLoop = slice.reachedLoops.some(function (lp) { return lp.kind === 'quota' || lp.kind === 'resume'; });

    var grid = h('div', 'at-map-grid' + (slim ? ' is-slim' : ''));

    /* 左侧翼：原生会话 + 关联子单 */
    var leftCol = h('div', 'at-map-wing');

    var sessBox = h('section', 'at-map-panel');
    sessBox.style.setProperty('--tone', 'var(--at-lilac)');
    var sessH = h('h3', 'at-map-panel-title');
    sessH.appendChild(makeIcon('db', 'at-ico'));
    sessH.appendChild(h('span', null, '原生会话'));
    sessH.appendChild(h('em', 'at-mono', slice.sessions.length + ' 个'));
    sessBox.appendChild(sessH);
    if (slice.sessions.length) {
      for (var si = 0; si < Math.min(4, slice.sessions.length); si += 1) {
        (function (sItem) {
          var chip = h('button', 'at-map-chip', null, { type: 'button' });
          chip.appendChild(h('b', null, clipLabel(sItem.actor + (sItem.model ? ' · ' + sItem.model : ''), 22)));
          chip.appendChild(h('small', 'at-mono', '会话 ' + sItem.shortId));
          chip.addEventListener('click', function () { jumpToStep(sItem.stepIndex, true); });
          sessBox.appendChild(chip);
        })(slice.sessions[si]);
      }
      if (slice.sessions.length > 4) {
        sessBox.appendChild(h('div', 'at-map-note', '另有 ' + (slice.sessions.length - 4) + ' 个会话'));
      }
    } else {
      sessBox.appendChild(h('div', 'at-map-empty', '截至当前步无原生会话记录'));
    }
    leftCol.appendChild(sessBox);

    var childBox = h('section', 'at-map-panel');
    childBox.style.setProperty('--tone', 'var(--at-blue)');
    var childH = h('h3', 'at-map-panel-title');
    childH.appendChild(makeIcon('branch', 'at-ico'));
    childH.appendChild(h('span', null, '主单与子单'));
    childH.appendChild(h('em', 'at-mono', hasChildren ? (model.relatedRuns.length + ' 单') : '单工单'));
    childBox.appendChild(childH);
    if (hasChildren) {
      for (var ri = 0; ri < model.relatedRuns.length; ri += 1) {
        (function (rItem) {
          var chip = h('button', 'at-map-chip' + (!rItem.isMain && !rItem.hasValidReceipt ? ' is-warn' : ''), null, { type: 'button' });
          chip.appendChild(h('b', null, (rItem.isMain ? '主单 · ' : '子单 · ') + clipLabel(rItem.title, 16)));
          chip.appendChild(h('small', null, rItem.receiptStatus));
          chip.addEventListener('click', function () {
            if (!rItem.isMain && ctx.bridges.openRun) {
              ctx.bridges.openRun(model.projectId, rItem.runId, '#externalAtlasMount');
            } else if (ctx.bridges.openAggregate) {
              ctx.bridges.openAggregate();
            }
          });
          childBox.appendChild(chip);
        })(model.relatedRuns[ri]);
      }
    } else {
      childBox.appendChild(h('div', 'at-map-empty', '当前为独立工单，无关联子单'));
    }
    leftCol.appendChild(childBox);

    /* 中轴：目标 → 调度 → Agent 角色群 → 产物交付 / 人工审批（显式分离） */
    var spine = h('div', 'at-map-spine');

    function makeSpineCard(tone, icon, title, sub, active, disabled, onClick) {
      var btn = h('button', 'at-map-node' + (active ? ' is-current' : '') + (disabled ? ' is-inactive' : ''), null, {
        type: 'button'
      });
      btn.style.setProperty('--tone', toneVar(tone));
      var icWrap = h('span', 'at-map-node-ico');
      icWrap.appendChild(makeIcon(icon, 'at-ico'));
      btn.appendChild(icWrap);
      var txtWrap = h('span', 'at-map-node-txt');
      txtWrap.appendChild(h('b', null, title));
      txtWrap.appendChild(h('small', null, sub));
      btn.appendChild(txtWrap);
      if (active) btn.appendChild(h('i', 'at-map-pin'));
      if (onClick) btn.addEventListener('click', onClick);
      return btn;
    }

    function makeSpineArrow(labelText, active, tone, muted) {
      var wrap = h('div', 'at-spine-arrow' + (active ? ' is-active' : '') + (muted ? ' is-muted' : ''));
      var col = toneVar(tone || 'blue');
      var svg = svgEl('svg', { width: '160', height: '28', viewBox: '0 0 160 28', 'aria-hidden': 'true' });
      appendArrowPath(svg, 'M80 2 V24', 80, 24, 90, col, {
        active: active,
        dim: muted,
        dash: muted ? '4 4' : '',
        spark: active && !ctx.reducedMotion,
        reducedMotion: ctx.reducedMotion
      });
      wrap.appendChild(svg);
      if (labelText) wrap.appendChild(h('span', 'at-spine-arrow-label', labelText));
      return wrap;
    }

    /* 1. 目标 */
    spine.appendChild(makeSpineCard(
      'mint', 'user', '任务目标',
      clipLabel(model.goal, 42),
      curStep && curStep.laneId === 'workbench' && !curStep.isApproval,
      false,
      function () { if (model.steps.length) jumpToStep(0, true); }
    ));

    var dispatchSteps = model.steps.filter(function (st) { return st.laneId === 'dispatch'; });
    var latestDisp = latestReachedStep(dispatchSteps);
    spine.appendChild(makeSpineArrow('输入公开简报', curStep && curStep.laneId === 'dispatch', 'amber', !dispatchSteps.length));

    /* 2. 调度 */
    spine.appendChild(makeSpineCard(
      'amber', 'hub', model.dispatcherLabel,
      dispatchSteps.length
        ? (latestDisp ? ('已调度 ' + dispatchSteps.filter(function (x) { return x.index <= slice.cursor; }).length + ' / ' + dispatchSteps.length + ' 次 · ' + latestDisp.verb) : '待进入调度')
        : '本单无独立调度事件',
      curStep && curStep.laneId === 'dispatch',
      !dispatchSteps.length,
      function () {
        if (latestDisp) jumpToStep(latestDisp.index, true);
        else if (dispatchSteps.length) jumpToStep(dispatchSteps[0].index, true);
      }
    ));

    spine.appendChild(makeSpineArrow('按阶段分派', curStep && (curStep.laneId === 'design' || curStep.laneId === 'develop' || curStep.laneId === 'review' || curStep.laneId.indexOf('role:') === 0), 'blue', false));

    /* 3. Agent 角色执行框 + 真实退回/接续标注（仅真实发生时绘制） */
    var rolesWrap = h('div', 'at-map-roles-box');
    var rolesHead = h('div', 'at-map-roles-head');
    rolesHead.appendChild(h('span', null, model.isDiscussion ? '讨论角色协作' : 'Agent 角色执行与独立复核'));
    if (hasReturnLoop) rolesHead.appendChild(h('span', 'at-pill is-bad', '真实发生复核退回'));
    if (hasRetryLoop) rolesHead.appendChild(h('span', 'at-pill is-bad', '真实发生限额/接续'));
    rolesWrap.appendChild(rolesHead);

    var rolesInner = h('div', 'at-map-roles-list');
    for (var rs = 0; rs < roleStages.length; rs += 1) {
      (function (roleDef, rIdx) {
        var rSteps = stepsForRole(roleDef.id);
        var rReached = latestReachedStep(rSteps);
        var isCur = curStep && (curStep.laneId === roleDef.id || curStep.stage === roleDef.id);
        var rTone = (isCur && curStep.isAnomaly) ? 'bad' : (rReached && rReached.isAnomaly ? 'bad' : roleDef.tone);
        var subLine;
        if (!rSteps.length) {
          subLine = '本单未发生此角色记录';
        } else if (!rReached) {
          subLine = '截至当前步尚未进入（整单共 ' + rSteps.length + ' 步）';
        } else {
          subLine = [rReached.verb, rReached.model || rReached.actor].filter(Boolean).join(' · ');
        }
        if (rIdx > 0) {
          rolesInner.appendChild(makeSpineArrow('', isCur, rTone, !rReached));
        }
        rolesInner.appendChild(makeSpineCard(
          rTone, roleDef.icon, roleDef.label, subLine,
          isCur, !rSteps.length || !rReached,
          function () {
            if (rReached) jumpToStep(rReached.index, true);
            else if (rSteps.length) jumpToStep(rSteps[0].index, true);
          }
        ));
      })(roleStages[rs], rs);
    }

    /* 真实回路条（绝不伪造未发生的退回或接续） */
    if (slice.reachedLoops.length) {
      var loopStrip = h('div', 'at-map-loops');
      for (var rl = 0; rl < slice.reachedLoops.length; rl += 1) {
        (function (lp) {
          var lBtn = h('button', 'at-loop-chip', null, { type: 'button' });
          lBtn.appendChild(makeIcon('warn', 'at-ico'));
          lBtn.appendChild(h('span', null, lp.label + '（第 ' + (lp.fromIndex + 1) + ' → ' + (lp.toIndex + 1) + ' 步）'));
          lBtn.addEventListener('click', function () { jumpToStep(lp.fromIndex, true); });
          loopStrip.appendChild(lBtn);
        })(slice.reachedLoops[rl]);
      }
      rolesWrap.appendChild(rolesInner);
      rolesWrap.appendChild(loopStrip);
    } else {
      rolesWrap.appendChild(rolesInner);
    }
    spine.appendChild(rolesWrap);

    spine.appendChild(makeSpineArrow('产物与审批严格分离', curStep && curStep.isApproval, 'gold', false));

    /* 4. 交付物与人工审批双卡并排（复核与人工同意严格分离） */
    var bottomSplit = h('div', 'at-map-bottom-split');

    var delivSub;
    var delivTone = 'mut';
    if (!model.patch.registered) {
      delivSub = '补丁未登记';
    } else if (!slice.patchVisible) {
      delivSub = '截至当前步尚未登记补丁';
    } else {
      delivTone = 'aqua';
      delivSub = model.patch.fileCount + ' 文件 · +' + fmtNum(model.patch.totalAdds) + ' / −' + fmtNum(model.patch.totalDels) +
        (model.patch.shortPatch ? (' · ' + model.patch.shortPatch.slice(0, 8)) : '');
    }
    bottomSplit.appendChild(makeSpineCard(
      delivTone, 'branch', '补丁与交付', delivSub,
      false, !slice.patchVisible,
      function () {
        if (slice.patchVisible && ctx.bridges.openDiff) ctx.bridges.openDiff('');
      }
    ));

    var appTone = 'mut';
    var appSub = '暂不可审批';
    var ap = model.approvalSummary;
    var reachedDec = slice.reachedApprovals.length ? slice.reachedApprovals[slice.reachedApprovals.length - 1] : null, appTarget = null;
    if (ap.isDiscussion) {
      appTone = 'mint';
      appSub = '纯讨论 · 无需人工审批';
    } else if (slice.isAtEnd) {
      if (ap.gateReady) {
        appTone = 'gold';
        appSub = '待本人人工审批';
        if (reachedDec && reachedDec.kind === 'awaiting_approval') appTarget = reachedDec;
      } else if (ap.decided) {
        var ok = ap.decided.decision === 'approve';
        appTone = ok ? 'mint' : 'bad';
        appSub = (ok ? '已同意' : '已驳回') + (ap.decided.createdAt ? ' · ' + fmtTimeShort(ap.decided.createdAt) : '');
        if (reachedDec && reachedDec.kind === 'decision' && reachedDec.decisionValid !== false) appTarget = reachedDec;
      } else if (ap.problems.length) {
        appSub = clipLabel(ap.problems[0], 22);
      } else if (ap.decisions && ap.decisions.length) {
        appSub = '历史决定已失效 · 暂不可审批';
      }
    } else if (reachedDec && reachedDec.kind === 'decision') {
      var hv = reachedDec.decisionValid !== false, hOk = reachedDec.decisionType === 'approve';
      appTone = hv ? (hOk ? 'mint' : 'bad') : 'mut';
      appSub = (hOk ? '已同意' : '已驳回') + (hv ? '' : '（已失效）') + (reachedDec.time ? ' · ' + fmtTimeShort(reachedDec.time) : '');
      appTarget = reachedDec;
    } else if (reachedDec && reachedDec.kind === 'awaiting_approval') {
      appTone = 'gold';
      appSub = '待本人人工审批';
      appTarget = reachedDec;
    } else if (ap.gateReady || ap.decided || (ap.decisions && ap.decisions.length)) {
      appSub = '截至当前步尚未进入人工审批';
    } else if (ap.problems.length) {
      appSub = clipLabel(ap.problems[0], 22);
    }
    bottomSplit.appendChild(makeSpineCard(
      appTone, appTone === 'mint' ? 'check' : (appTone === 'bad' ? 'warn' : 'time'),
      '人工审批', appSub,
      curStep && curStep.isApproval, appTone === 'mut',
      function () {
        if (appTarget) jumpToStep(appTarget.index, true);
        else if (ctx.bridges.openApproval) ctx.bridges.openApproval();
      }
    ));

    spine.appendChild(bottomSplit);

    /* 右侧翼：工具回执 + 版本与补丁 */
    var rightCol = h('div', 'at-map-wing');

    var toolBox = h('section', 'at-map-panel' + (curStep && curStep.laneId === 'tool' ? ' is-current' : ''));
    toolBox.style.setProperty('--tone', 'var(--at-purple)');
    var toolH = h('h3', 'at-map-panel-title');
    toolH.appendChild(makeIcon('tool', 'at-ico'));
    toolH.appendChild(h('span', null, '工具回执'));
    toolH.appendChild(h('em', 'at-mono', hasTools ? (slice.tools.reached + ' / ' + slice.tools.total) : '0 条'));
    toolBox.appendChild(toolH);
    if (hasTools) {
      var tItems = slice.tools.items.slice(0, 5);
      for (var ti = 0; ti < tItems.length; ti += 1) {
        (function (tRec) {
          var tBtn = h('button', 'at-map-chip', null, { type: 'button' });
          var row = h('span', 'at-map-chip-row');
          row.appendChild(h('b', null, tRec.name));
          row.appendChild(h('em', 'at-mono', tRec.reached + ' / ' + tRec.total));
          tBtn.appendChild(row);
          var bar = h('span', 'at-mini-bar');
          var fill = h('span', null);
          fill.style.width = (tRec.total ? Math.round((tRec.reached / tRec.total) * 100) : 0) + '%';
          bar.appendChild(fill);
          tBtn.appendChild(bar);
          tBtn.addEventListener('click', function () {
            jumpToStep(tRec.latestReachedIdx >= 0 ? tRec.latestReachedIdx : tRec.firstStepIdx, true);
          });
          toolBox.appendChild(tBtn);
        })(tItems[ti]);
      }
    } else {
      toolBox.appendChild(h('div', 'at-map-empty', '本单未记录工具调用事件'));
    }
    rightCol.appendChild(toolBox);

    var verBox = h('section', 'at-map-panel');
    verBox.style.setProperty('--tone', 'var(--at-amber)');
    var verH = h('h3', 'at-map-panel-title');
    verH.appendChild(makeIcon('branch', 'at-ico'));
    verH.appendChild(h('span', null, '版本与补丁'));
    verBox.appendChild(verH);
    if (!model.patch.registered) {
      verBox.appendChild(h('div', 'at-map-empty', '补丁未登记（不据工具数估算变更）'));
    } else if (!slice.patchVisible) {
      verBox.appendChild(h('div', 'at-map-empty', '截至第 ' + (slice.cursor + 1) + ' 步尚未登记补丁'));
    } else {
      var vCard = h('button', 'at-map-chip', null, { type: 'button' });
      vCard.appendChild(h('b', null, model.patch.label + ' · ' + model.patch.fileCount + ' 文件'));
      vCard.appendChild(h('small', 'at-mono', '+' + fmtNum(model.patch.totalAdds) + ' / −' + fmtNum(model.patch.totalDels) +
        (model.patch.shortPatch ? (' · ' + model.patch.shortPatch) : '')));
      vCard.addEventListener('click', function () {
        if (ctx.bridges.openDiff) ctx.bridges.openDiff('');
      });
      verBox.appendChild(vCard);
      var diffAction = h('button', 'at-map-action', '打开原代码差异入口 →', { type: 'button' });
      diffAction.addEventListener('click', function () {
        if (ctx.bridges.openDiff) ctx.bridges.openDiff('');
      });
      verBox.appendChild(diffAction);
    }
    rightCol.appendChild(verBox);

    if (slim) {
      grid.appendChild(spine);
      grid.appendChild(leftCol);
      grid.appendChild(rightCol);
    } else {
      /* 宽屏三列间补充真实横向有向连接器（未发生的关系不画假箭头） */
      function makeBridgeColumn(links) {
        var col = h('div', 'at-map-bridge');
        for (var bi = 0; bi < links.length; bi += 1) {
          var lk = links[bi];
          if (!lk.visible) continue;
          var item = h('div', 'at-bridge-item');
          item.style.marginTop = lk.topPx + 'px';
          item.appendChild(h('span', 'at-bridge-label', lk.label));
          var bSvg = svgEl('svg', { width: '36', height: '16', viewBox: '0 0 36 16', 'aria-hidden': 'true' });
          if (lk.dir === 'right') {
            appendArrowPath(bSvg, 'M2 8 H32', 32, 8, 0, toneVar(lk.tone), {
              active: lk.active, spark: lk.active && !ctx.reducedMotion, reducedMotion: ctx.reducedMotion
            });
          } else if (lk.dir === 'left') {
            appendArrowPath(bSvg, 'M34 8 H4', 4, 8, 180, toneVar(lk.tone), {
              active: lk.active, spark: lk.active && !ctx.reducedMotion, reducedMotion: ctx.reducedMotion
            });
          } else {
            appendArrowPath(bSvg, 'M2 5 H32', 32, 5, 0, toneVar(lk.tone), { active: lk.active });
            appendArrowPath(bSvg, 'M34 12 H4', 4, 12, 180, toneVar(lk.tone), { active: lk.active });
          }
          item.appendChild(bSvg);
          col.appendChild(item);
        }
        return col;
      }

      var leftBridge = makeBridgeColumn([
        { visible: slice.sessions.length > 0, topPx: 86, label: '会话上下文', dir: 'right', tone: 'lilac', active: !!(curStep && curStep.tech && curStep.tech.sessionId) },
        { visible: hasChildren, topPx: 140, label: '主子关联', dir: 'both', tone: 'blue', active: !!(curStep && curStep.isChild) }
      ]);
      var rightBridge = makeBridgeColumn([
        { visible: hasTools, topPx: 120, label: '工具调用', dir: 'both', tone: 'purple', active: !!(curStep && curStep.laneId === 'tool') },
        { visible: slice.patchVisible, topPx: 150, label: '登记补丁', dir: 'right', tone: 'amber', active: false }
      ]);

      grid.appendChild(leftCol);
      grid.appendChild(leftBridge);
      grid.appendChild(spine);
      grid.appendChild(rightBridge);
      grid.appendChild(rightCol);
    }
    container.appendChild(grid);
  }

  /* ========================================================================
   * 视图三：八图总览（深青主题 · 宽屏 2×4 / 窄屏 1 列 · 区分整单与当前进度）
   * ======================================================================== */

  function makeScopeCard(idxNum, title, en, tone, badgeText, svgNode, headline, footText, onClick, actionBtn) {
    var card = h('article', 'at-card');
    card.style.setProperty('--hue', toneVar(tone));

    var head = h('div', 'at-card-head');
    head.appendChild(h('span', 'at-card-idx at-mono', String(idxNum).padStart(2, '0')));
    var titles = h('div', 'at-card-titles');
    titles.appendChild(h('b', null, title));
    titles.appendChild(h('em', 'at-mono', en));
    head.appendChild(titles);
    head.appendChild(h('span', 'at-card-badge', badgeText));
    card.appendChild(head);

    var bodyBtn = h('button', 'at-card-viz', null, {
      type: 'button',
      'aria-label': title + ' · ' + headline
    });
    bodyBtn.appendChild(svgNode);
    if (onClick) bodyBtn.addEventListener('click', onClick);
    card.appendChild(bodyBtn);

    card.appendChild(h('div', 'at-card-headline', headline));
    var foot = h('div', 'at-card-foot');
    foot.appendChild(h('span', null, footText));
    if (actionBtn) foot.appendChild(actionBtn);
    card.appendChild(foot);
    return card;
  }

  function makeEmptySvg(w, hVal, iconName, msg) {
    var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + w + ' ' + hVal, role: 'img', 'aria-label': msg });
    var g = svgEl('g', { transform: 'translate(' + (w / 2 - 12) + ' ' + (hVal / 2 - 22) + ')' });
    g.appendChild(svgEl('path', {
      d: ICON_PATHS[iconName] || ICON_PATHS.time,
      fill: 'none', stroke: 'var(--at-mut)', 'stroke-width': '1.6',
      'stroke-linecap': 'round', 'stroke-linejoin': 'round'
    }));
    svg.appendChild(g);
    svg.appendChild(svgEl('text', {
      x: String(w / 2), y: String(hVal / 2 + 22),
      fill: 'var(--at-sub)', 'text-anchor': 'middle', 'font-size': '12'
    }, msg));
    return svg;
  }

  function renderScopeView(container, model, slice, width) {
    /* 顶部双口径提示条：整单统计 vs 当前进度 */
    var bar = h('div', 'at-scope-bar');
    bar.appendChild(h('span', 'at-pill is-run',
      slice.totalSteps > 0 ? ('当前进度：截至第 ' + (slice.cursor + 1) + ' / ' + slice.totalSteps + ' 步') : '当前进度：0 / 0 步'));
    bar.appendChild(h('span', 'at-pill is-neutral',
      '整单统计：共 ' + model.steps.length + ' 步' + (model.hasAggregate ? (' · 关联 ' + model.relatedRuns.length + ' 单') : '')));
    bar.appendChild(h('span', 'at-scope-note', '高亮前景为截至当前步进度，淡色轮廓与副标为整单统计'));
    container.appendChild(bar);

    var wall = h('div', 'at-wall');
    var W = 380;
    var H = 114;

    /* 01 任务分派关系网 */
    (function build01() {
      var roles = model.isDiscussion
        ? model.lanes.filter(function (l) { return l.id !== 'workbench' && l.id !== 'dispatch' && l.id !== 'tool'; })
        : [
          { id: 'design', label: '设计', tone: 'blue' },
          { id: 'develop', label: '开发', tone: 'aqua' },
          { id: 'review', label: '复核', tone: 'mint' }
        ];
      if (!model.steps.length) {
        wall.appendChild(makeScopeCard(1, '任务分派关系网', 'Dispatch', 'aqua', '0 步',
          makeEmptySvg(W, H, 'hub', '暂无任务分派与交接记录'),
          '暂无交接关系', '等待真实事件写入', null));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '任务分派关系网' });
      var cx = W / 2;
      /* 顶部调度节点 */
      svg.appendChild(svgEl('rect', {
        x: String(cx - 66), y: '6', width: '132', height: '26', rx: '7',
        fill: 'var(--at-plate)', stroke: 'var(--at-amber)', 'stroke-width': '1.4'
      }));
      svg.appendChild(svgEl('text', {
        x: String(cx), y: '23', fill: 'var(--at-ink)', 'text-anchor': 'middle', 'font-size': '12', 'font-weight': '600'
      }, clipLabel(model.dispatcherLabel, 12)));

      var nRoles = Math.max(1, roles.length);
      var slotW = (W - 24) / nRoles;
      var activeRoles = 0;
      for (var i = 0; i < roles.length; i += 1) {
        var rl = roles[i];
        var rx = 12 + i * slotW;
        var rcx = rx + slotW / 2;
        var allS = model.steps.filter(function (s) { return s.laneId === rl.id || s.stage === rl.id; });
        var curS = allS.filter(function (s) { return s.index <= slice.cursor; });
        if (allS.length) activeRoles += 1;
        var col = allS.length ? toneVar(rl.tone) : 'var(--at-mut)';
        var isLit = curS.length > 0;
        var pathD = 'M' + cx + ' 32 V45 H' + rcx + ' V56';
        appendArrowPath(svg, pathD, rcx, 56, 90, col, {
          active: slice.currentStep && (slice.currentStep.laneId === rl.id || slice.currentStep.stage === rl.id),
          dim: !isLit,
          dash: !allS.length ? '3 3' : ''
        });
        svg.appendChild(svgEl('rect', {
          x: String(rx + 4), y: '58', width: String(slotW - 8), height: '48', rx: '8',
          fill: 'var(--at-plate)', stroke: col, 'stroke-opacity': isLit ? '0.95' : '0.38', 'stroke-width': isLit ? '1.5' : '1'
        }));
        svg.appendChild(svgEl('text', {
          x: String(rcx), y: '77', fill: col, 'text-anchor': 'middle', 'font-size': '12.5', 'font-weight': '650'
        }, rl.label));
        svg.appendChild(svgEl('text', {
          x: String(rcx), y: '96', fill: 'var(--at-sub)', 'text-anchor': 'middle', 'font-size': '11'
        }, allS.length ? (curS.length + ' / ' + allS.length + ' 步') : '未发生'));
      }
      wall.appendChild(makeScopeCard(1, '任务分派关系网', 'Dispatch', 'aqua',
        activeRoles + ' 个活跃角色', svg,
        model.hasAggregate ? ('关联 ' + model.relatedRuns.length + ' 单 · 回路 ' + model.loops.length + ' 次') : (model.dispatcherLabel + ' · ' + activeRoles + ' 个阶段参与'),
        '进度/整单按各角色真实步数统计',
        function () { jumpToStep(0, true); }));
    })();

    /* 02 阶段耗时条 */
    (function build02() {
      var st = model.stageTimings;
      if (!st.hasTimestamps || !st.items.length) {
        wall.appendChild(makeScopeCard(2, '阶段耗时条', 'Timing', 'amber', '缺时间戳',
          makeEmptySvg(W, H, 'time', '缺少真实阶段时间戳，不编造耗时'),
          '暂无可核算耗时', '旧数据无时间戳时不推算时长', null));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '阶段耗时条' });
      var leftX = 48;
      var rightX = W - 10;
      var spanMs = Math.max(1000, st.maxMs - st.minMs);
      function plotX(ms) {
        return leftX + (rightX - leftX) * Math.max(0, Math.min(1, (ms - st.minMs) / spanMs));
      }
      svg.appendChild(svgEl('text', { x: String(leftX), y: '14', fill: 'var(--at-sub)', 'font-size': '10.5' }, fmtClock(st.minMs)));
      svg.appendChild(svgEl('text', { x: String(rightX), y: '14', fill: 'var(--at-sub)', 'text-anchor': 'end', 'font-size': '10.5' }, fmtClock(st.maxMs)));

      var rowsT = st.items.slice(0, 3);
      var longestIdx = 0;
      var longestDur = -1;
      for (var i = 0; i < rowsT.length; i += 1) {
        var it = rowsT[i];
        var y = 26 + i * 28;
        var col = toneVar(it.tone);
        svg.appendChild(svgEl('text', { x: '4', y: String(y + 12), fill: col, 'font-size': '11.5', 'font-weight': '600' }, clipLabel(it.label, 4)));
        svg.appendChild(svgEl('rect', { x: String(leftX), y: String(y), width: String(rightX - leftX), height: '15', rx: '4', fill: 'var(--at-line)', 'fill-opacity': '0.45' }));
        if (it.startMs !== null && it.endMs !== null) {
          var sx = plotX(it.startMs);
          var ex = plotX(it.endMs);
          var fullW = Math.max(4, ex - sx);
          /* 整单淡色条 */
          svg.appendChild(svgEl('rect', { x: String(sx), y: String(y + 1), width: String(fullW), height: '13', rx: '3', fill: col, 'fill-opacity': '0.32' }));
          /* 截至当前游标前景条 */
          if (slice.cursorMs !== null && slice.cursorMs >= it.startMs) {
            var curEx = plotX(Math.min(it.endMs, slice.cursorMs));
            var curW = Math.max(3, curEx - sx);
            svg.appendChild(svgEl('rect', { x: String(sx), y: String(y + 1), width: String(curW), height: '13', rx: '3', fill: col }));
          }
          if (it.durationSec > longestDur && it.firstStepIdx >= 0) {
            longestDur = it.durationSec;
            longestIdx = it.firstStepIdx;
          }
          if (fullW > 46) {
            svg.appendChild(svgEl('text', {
              x: String(sx + fullW / 2), y: String(y + 11.5),
              fill: 'var(--at-darkink)', 'text-anchor': 'middle', 'font-size': '10', 'font-weight': '700'
            }, fmtDur(it.durationSec)));
          }
        }
      }
      if (slice.cursorMs !== null) {
        var px = plotX(slice.cursorMs);
        svg.appendChild(svgEl('path', { d: 'M' + px + ' 20 V108', stroke: 'var(--at-gold)', 'stroke-width': '1.6' }));
        svg.appendChild(svgEl('circle', { cx: String(px), cy: '20', r: '3', fill: 'var(--at-gold)' }));
      }
      wall.appendChild(makeScopeCard(2, '阶段耗时条', 'Timing', 'amber',
        '跨度 ' + fmtDur(st.spanSec), svg,
        slice.cursorMs !== null ? ('当前游标 ' + fmtClock(slice.cursorMs) + ' · 整单跨 ' + fmtDur(st.spanSec)) : ('整单跨 ' + fmtDur(st.spanSec)),
        '仅据真实事件与阶段起止时间计算',
        function () { jumpToStep(longestIdx, true); }));
    })();

    /* 03 工具调用分布 */
    (function build03() {
      var tools = slice.tools;
      if (!tools.total) {
        wall.appendChild(makeScopeCard(3, '工具调用分布', 'Tools', 'purple', '0 次',
          makeEmptySvg(W, H, 'tool', '当前工单未记录工具事件'),
          '暂无工具调用记录', '缺失记录不推断为工具调用成功', null));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '工具调用分布' });
      var list = tools.items.slice(0, 4);
      var maxCnt = Math.max(1, list[0].total);
      var barX = 110;
      var barW = W - 168;
      var palette = ['purple', 'blue', 'aqua', 'amber'];
      for (var i = 0; i < list.length; i += 1) {
        var item = list[i];
        var y = 12 + i * 25;
        var col = toneVar(palette[i % palette.length]);
        svg.appendChild(svgEl('text', { x: '4', y: String(y + 12), fill: 'var(--at-ink)', 'font-size': '11.5' }, clipLabel(item.name, 9)));
        svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(barW), height: '12', rx: '4', fill: 'var(--at-line)', 'fill-opacity': '0.45' }));
        var fullW = Math.max(4, (item.total / maxCnt) * barW);
        var reachW = item.reached ? Math.max(3, (item.reached / maxCnt) * barW) : 0;
        svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(fullW), height: '12', rx: '4', fill: col, 'fill-opacity': '0.30' }));
        if (reachW) {
          svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(reachW), height: '12', rx: '4', fill: col }));
        }
        if (item.failed > 0) {
          var failW = Math.max(3, (item.failed / maxCnt) * barW);
          svg.appendChild(svgEl('rect', { x: String(barX + Math.max(0, fullW - failW)), y: String(y + 2), width: String(failW), height: '12', rx: '2', fill: 'var(--at-bad)' }));
        }
        svg.appendChild(svgEl('text', { x: String(W - 4), y: String(y + 12), fill: 'var(--at-sub)', 'text-anchor': 'end', 'font-size': '11' }, item.reached + '/' + item.total));
      }
      wall.appendChild(makeScopeCard(3, '工具调用分布', 'Tools', 'purple',
        tools.reached + ' / ' + tools.total + ' 次', svg,
        '截至当前 ' + tools.reached + ' 次 · 整单 ' + tools.total + ' 次',
        '红色尾段代表失败工具调用 · 点击定位',
        function () {
          var first = list[0];
          jumpToStep(first.latestReachedIdx >= 0 ? first.latestReachedIdx : first.firstStepIdx, true);
        }));
    })();

    /* 04 模型用量图（缓存属总量不重复累加 · 区分 Codex 调度与执行小计 · 未上报不标 0） */
    (function build04() {
      var wU = model.wholeUsage;
      var cU = slice.usage;
      if (!wU.hasAnyKnown) {
        var emptyMsg = wU.unreportedCount > 0
          ? ('有 ' + wU.unreportedCount + ' 条终态/计量未上报（非 0）')
          : '当前工单暂无已知用量回执';
        wall.appendChild(makeScopeCard(4, '模型用量图', 'Tokens', 'aqua',
          wU.unreportedCount > 0 ? ('未上报 ' + wU.unreportedCount) : '暂无回执',
          makeEmptySvg(W, H, 'time', emptyMsg),
          '未上报（非 0）',
          'Codex 调度：' + (wU.schedulingMissing ? '未上报' : '未调用') + ' · 执行：' + (wU.executionMissing ? '未上报' : '暂无'),
          function () { if (ctx.bridges.openStages) ctx.bridges.openStages(); }));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '模型用量图' });
      var agents = wU.byAgent.slice(0, 4);
      var curMap = Object.create(null);
      for (var ci = 0; ci < cU.byAgent.length; ci += 1) curMap[cU.byAgent[ci].key] = cU.byAgent[ci];
      var maxTok = 1;
      for (var m = 0; m < agents.length; m += 1) {
        if (agents[m].total > maxTok) maxTok = agents[m].total;
      }
      var barX = 128;
      var barW = W - 196;
      for (var i = 0; i < agents.length; i += 1) {
        var ag = agents[i];
        var curAg = curMap[ag.key] || null;
        var y = 10 + i * 25;
        var col = ag.isScheduling ? 'var(--at-amber)' : (i === 0 ? 'var(--at-aqua)' : (i === 1 ? 'var(--at-blue)' : 'var(--at-mint)'));
        var labelTxt = (ag.isScheduling ? '[调度] ' : '') + (ag.model || ag.agentName);
        svg.appendChild(svgEl('text', { x: '4', y: String(y + 12), fill: 'var(--at-ink)', 'font-size': '11' }, clipLabel(labelTxt, 14)));
        svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(barW), height: '12', rx: '4', fill: 'var(--at-line)', 'fill-opacity': '0.45' }));
        if (ag.knownRows > 0) {
          var fullW = Math.max(4, (ag.total / maxTok) * barW);
          svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(fullW), height: '12', rx: '4', fill: col, 'fill-opacity': '0.28' }));
          var curTot = curAg ? curAg.total : 0;
          var curCache = curAg ? curAg.cacheTotal : 0;
          if (curTot > 0) {
            var curW = Math.max(3, (curTot / maxTok) * barW);
            svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(curW), height: '12', rx: '4', fill: col }));
            /* 缓存绘制在总量条内部，绝不外加叠加 */
            if (curCache > 0) {
              var cacheW = Math.min(curW, Math.max(2, (curCache / maxTok) * barW));
              svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 8), width: String(cacheW), height: '6', rx: '2', fill: 'var(--at-ink)', 'fill-opacity': '0.35' }));
            }
          }
          svg.appendChild(svgEl('text', { x: String(W - 4), y: String(y + 12), fill: 'var(--at-ink)', 'text-anchor': 'end', 'font-size': '10.5' }, fmtMini(curTot) + '/' + fmtMini(ag.total)));
        } else {
          svg.appendChild(svgEl('text', { x: String(barX + 6), y: String(y + 12), fill: 'var(--at-amber)', 'font-size': '10.5' }, '未上报（非 0）'));
        }
      }
      var scopeTag = wU.scopeLabel || (model.hasAggregate ? '整组' : '整单');
      var execText;
      var schedText;
      if (!slice.isAtEnd) {
        var curStepPart = cU.executionKnown
          ? ('截至第 ' + (slice.cursor + 1) + ' 步执行 ' + fmtNum(cU.executionTotal))
          : (cU.executionMissing ? ('截至第 ' + (slice.cursor + 1) + ' 步执行未上报（非 0）') : ('截至第 ' + (slice.cursor + 1) + ' 步暂无独立执行回执'));
        execText = curStepPart + ' · ' + scopeTag + '执行 ' + (wU.executionKnown ? fmtNum(wU.executionTotal) : (wU.executionMissing ? '未上报' : '无调用'));
        var scCur = cU.schedulingKnown ? fmtNum(cU.schedulingTotal) : (cU.schedulingMissing ? '未上报' : '暂无');
        var scWhole = wU.schedulingKnown ? fmtNum(wU.schedulingTotal) : (wU.schedulingMissing ? '未上报' : '无调用');
        schedText = '回放步调度 ' + scCur + ' · ' + scopeTag + '调度 ' + scWhole;
      } else {
        execText = wU.executionKnown
          ? (scopeTag + '执行 ' + fmtNum(wU.executionTotal) + (wU.executionCache > 0 ? ('（可信缓存 ' + fmtNum(wU.executionCache) + '）') : ''))
          : (wU.executionMissing ? (scopeTag + '执行未上报（非 0）') : (scopeTag + '执行无调用'));
        schedText = wU.schedulingKnown
          ? (scopeTag + ' Codex 调度 ' + fmtNum(wU.schedulingTotal))
          : (wU.schedulingMissing ? (scopeTag + ' Codex 调度未上报（非 0）') : 'Codex 调度无调用');
      }
      var missText = wU.unreportedCount > 0 ? (' · 未知 ' + wU.unreportedCount + ' 项') : '';
      wall.appendChild(makeScopeCard(4, '模型用量图', 'Tokens', 'aqua',
        !slice.isAtEnd ? ('回放第 ' + (slice.cursor + 1) + ' 步 / ' + scopeTag) : (wU.unreportedCount > 0 ? ('含 ' + wU.unreportedCount + ' 未知') : (scopeTag + '回执')), svg,
        execText,
        schedText + missText,
        function () { if (ctx.bridges.openStages) ctx.bridges.openStages(); }));
    })();

    /* 05 文件与增删行对比（严格同单补丁 + 防历史剧透 + 原差异入口） */
    (function build05() {
      var p = model.patch;
      if (!p.registered) {
        wall.appendChild(makeScopeCard(5, '文件与增删行对比', 'Diff', 'blue', '未登记',
          makeEmptySvg(W, H, 'branch', '补丁未登记（不据工具数估算变更）'),
          '补丁未登记', '仅展示同一工单已登记补丁与增删行', null));
        return;
      }
      if (!slice.patchVisible) {
        wall.appendChild(makeScopeCard(5, '文件与增删行对比', 'Diff', 'blue', '尚未生成',
          makeEmptySvg(W, H, 'time', '截至第 ' + (slice.cursor + 1) + ' 步尚未产生登记补丁'),
          '当前回放步尚未登记补丁',
          '为避免提前剧透，推进至第 ' + (p.introducedAtStep + 1) + ' 步后展示补丁明细',
          function () { if (p.introducedAtStep >= 0) jumpToStep(p.introducedAtStep, true); }));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '文件与增删行对比' });
      var files = p.files.slice(0, 4);
      var maxCh = 1;
      for (var f = 0; f < files.length; f += 1) {
        var tot = files[f].adds + files[f].dels;
        if (tot > maxCh) maxCh = tot;
      }
      var barX = 136;
      var barW = W - 216;
      for (var i = 0; i < files.length; i += 1) {
        var fi = files[i];
        var y = 10 + i * 25;
        var base = fi.path.split('/').pop() || fi.path;
        svg.appendChild(svgEl('text', { x: '4', y: String(y + 12), fill: 'var(--at-ink)', 'font-size': '11' }, clipLabel(base, 16)));
        svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(barW), height: '12', rx: '4', fill: 'var(--at-line)', 'fill-opacity': '0.45' }));
        var aw = fi.adds ? Math.max(3, (fi.adds / maxCh) * barW) : 0;
        var dw = fi.dels ? Math.max(3, (fi.dels / maxCh) * barW) : 0;
        if (aw) svg.appendChild(svgEl('rect', { x: String(barX), y: String(y + 2), width: String(aw), height: '12', rx: '3', fill: 'var(--at-mint)' }));
        if (dw) svg.appendChild(svgEl('rect', { x: String(barX + aw), y: String(y + 2), width: String(Math.min(barW - aw, dw)), height: '12', rx: '2', fill: 'var(--at-bad)' }));
        svg.appendChild(svgEl('text', { x: String(W - 42), y: String(y + 12), fill: 'var(--at-mint)', 'text-anchor': 'end', 'font-size': '10.5' }, '+' + fi.adds));
        svg.appendChild(svgEl('text', { x: String(W - 4), y: String(y + 12), fill: 'var(--at-bad)', 'text-anchor': 'end', 'font-size': '10.5' }, '−' + fi.dels));
      }
      var diffBtn = h('button', 'at-card-link', '看原差异 →', { type: 'button' });
      diffBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        if (ctx.bridges.openDiff) ctx.bridges.openDiff('');
      });
      wall.appendChild(makeScopeCard(5, '文件与增删行对比', 'Diff', 'blue',
        p.fileCount + ' 文件', svg,
        '+' + fmtNum(p.totalAdds) + ' / −' + fmtNum(p.totalDels) + (p.shortPatch ? (' · #' + p.shortPatch.slice(0, 8)) : ''),
        p.timingMode === 'whole_ticket' ? '整单登记补丁' : '同一工单已登记补丁',
        function () { if (ctx.bridges.openDiff) ctx.bridges.openDiff(''); }, diffBtn));
    })();

    /* 06 复核过程（与人工审批严格分离；子单无回执明确标注） */
    (function build06() {
      var allRevs = model.steps.filter(function (s) { return s.type === 'review' || s.isReviewPart; });
      if (!allRevs.length && !model.reviewSummary.present) {
        wall.appendChild(makeScopeCard(6, '复核过程', 'Review', 'mint', '无回执',
          makeEmptySvg(W, H, 'review', model.isDiscussion ? '纯讨论单无代码复核回执' : '暂无独立复核记录'),
          '尚未收到独立复核回执',
          model.reviewSummary.unconfirmedChildren > 0
            ? ('注意：' + model.reviewSummary.unconfirmedChildren + ' 张子单无回执，不冒充主单通过')
            : '复核结论与人工审批严格分离',
          function () { if (ctx.bridges.openReview) ctx.bridges.openReview(); }));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '复核过程' });
      var shown = allRevs.slice(0, 5);
      if (!shown.length && model.reviewSummary.present) {
        /* 旧数据仅有顶部 review 摘要而无事件行 */
        var colR = model.reviewSummary.verdict === 'PASS' ? 'var(--at-mint)' : 'var(--at-bad)';
        svg.appendChild(svgEl('rect', { x: '70', y: '34', width: String(W - 140), height: '42', rx: '10', fill: 'var(--at-plate)', stroke: colR, 'stroke-width': '1.6' }));
        svg.appendChild(svgEl('text', { x: String(W / 2), y: '59', fill: colR, 'text-anchor': 'middle', 'font-size': '13', 'font-weight': '650' },
          '原生复核：' + (model.reviewSummary.verdictLabel || '已记录')));
      } else {
        var stepW = (W - 36) / Math.max(1, shown.length);
        for (var i = 0; i < shown.length; i += 1) {
          var rv = shown[i];
          var cx = 18 + (i + 0.5) * stepW;
          var reached = rv.index <= slice.cursor;
          var rCol = rv.isReturn || rv.isFail ? 'var(--at-bad)' : (rv.verdict === 'PASS' && !rv.isReviewPart ? 'var(--at-mint)' : 'var(--at-aqua)');
          if (i > 0) {
            var prevCx = 18 + (i - 0.5) * stepW;
            appendArrowPath(svg, 'M' + (prevCx + 15) + ' 48 H' + (cx - 17), cx - 17, 48, 0, rCol, { dim: !reached });
          }
          svg.appendChild(svgEl('circle', {
            cx: String(cx), cy: '48', r: '14',
            fill: reached ? rCol : 'var(--at-plate)', 'fill-opacity': reached ? '0.2' : '1',
            stroke: rCol, 'stroke-width': reached ? '1.8' : '1'
          }));
          svg.appendChild(svgEl('text', { x: String(cx), y: '52', fill: rCol, 'text-anchor': 'middle', 'font-size': '11', 'font-weight': '700' }, '#' + (rv.index + 1)));
          svg.appendChild(svgEl('text', { x: String(cx), y: '80', fill: 'var(--at-ink)', 'text-anchor': 'middle', 'font-size': '11' }, clipLabel(rv.verb, 7)));
          svg.appendChild(svgEl('text', { x: String(cx), y: '96', fill: 'var(--at-sub)', 'text-anchor': 'middle', 'font-size': '10' }, rv.isReviewPart ? '分片非终判' : clipLabel(rv.model || rv.actor, 10)));
        }
      }
      var lastRev = slice.reachedReviews.length ? slice.reachedReviews[slice.reachedReviews.length - 1] : (allRevs[0] || null);
      var childWarn = model.reviewSummary.unconfirmedChildren > 0
        ? (' · ' + model.reviewSummary.unconfirmedChildren + ' 子单无回执不冒充主单通过')
        : ' · 独立于人工审批';
      wall.appendChild(makeScopeCard(6, '复核过程', 'Review', 'mint',
        slice.reachedReviews.length + ' / ' + allRevs.length + ' 次', svg,
        lastRev ? ('最近：' + lastRev.verb + (lastRev.model ? ' · ' + lastRev.model : '')) : (model.reviewSummary.verdictLabel || '复核已登记'),
        '仅 Agent 只读复核' + childWarn,
        function () {
          if (lastRev) jumpToStep(lastRev.index, true);
          else if (ctx.bridges.openReview) ctx.bridges.openReview();
        }));
    })();

    /* 07 异常与接续 */
    (function build07() {
      var anoms = model.anomalyIndices;
      var resumes = model.steps.filter(function (s) { return s.isAutoResume; });
      if (!anoms.length && !resumes.length) {
        wall.appendChild(makeScopeCard(7, '异常与接续', 'Recovery', 'mint', '0 异常',
          makeEmptySvg(W, H, 'check', '全程未记录失败、限额或退回异常'),
          '运行平稳 · 无异常中断', '未触发限额切换、只读被拒或退回', null));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '异常与接续' });
      var railY = 50;
      svg.appendChild(svgEl('path', { d: 'M18 ' + railY + ' H' + (W - 18), stroke: 'var(--at-line)', 'stroke-width': '2' }));
      var maxIdx = Math.max(1, model.steps.length - 1);
      var points = [];
      for (var a = 0; a < anoms.length; a += 1) points.push({ idx: anoms[a], kind: 'anom' });
      for (var r = 0; r < resumes.length; r += 1) points.push({ idx: resumes[r].index, kind: 'resume' });
      points.sort(function (x, y) { return x.idx - y.idx; });

      for (var i = 0; i < Math.min(8, points.length); i += 1) {
        var pt = points[i];
        var st = model.steps[pt.idx];
        var px = 24 + (W - 48) * (pt.idx / maxIdx);
        var reached = pt.idx <= slice.cursor;
        var pCol = pt.kind === 'resume' ? 'var(--at-aqua)' : 'var(--at-bad)';
        svg.appendChild(svgEl('circle', {
          cx: String(px), cy: String(railY), r: reached ? '7' : '5.5',
          fill: pCol, 'fill-opacity': reached ? '0.92' : '0.35',
          stroke: 'var(--at-base)', 'stroke-width': '2'
        }));
        var ly = (i % 2 === 0) ? 26 : 80;
        svg.appendChild(svgEl('text', { x: String(px), y: String(ly), fill: pCol, 'text-anchor': 'middle', 'font-size': '10.5', 'font-weight': '600' },
          '#' + (pt.idx + 1) + ' ' + clipLabel(st.verb, 6)));
      }
      if (slice.totalSteps > 1) {
        var curX = 24 + (W - 48) * (slice.cursor / maxIdx);
        svg.appendChild(svgEl('path', { d: 'M' + curX + ' 34 V66', stroke: 'var(--at-gold)', 'stroke-width': '1.6' }));
      }
      var fallbackIdx = anoms.length ? anoms[0] : resumes[0].index;
      wall.appendChild(makeScopeCard(7, '异常与接续', 'Recovery', 'bad',
        anoms.length + ' 异常 · ' + resumes.length + ' 接续', svg,
        '截至当前 ' + slice.reachedAnomalies.length + ' / ' + anoms.length + ' 处异常',
        model.designResume ? clipLabel(model.designResume.dispatchBadge, 32) : '点击直接定位至异常步骤',
        function () {
          if (anoms.length) jumpNextAnomaly();
          else jumpToStep(fallbackIdx, true);
        }));
    })();

    /* 08 审批留痕（严格独立于 06 复核，只读跳转原审批区） */
    (function build08() {
      var ap = model.approvalSummary;
      var appBtn = h('button', 'at-card-link', '定位审批区 →', { type: 'button' });
      appBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        if (ctx.bridges.openApproval) ctx.bridges.openApproval();
      });

      if (ap.isDiscussion) {
        wall.appendChild(makeScopeCard(8, '审批留痕', 'Approval', 'mint', '无需审批',
          makeEmptySvg(W, H, 'check', '纯讨论工单无代码补丁，无需人工审批'),
          '纯讨论 · 无需审批', '不涉及代码改动与审批写入', null));
        return;
      }
      var decs = ap.decisions || [];
      if (!decs.length && !ap.gateReady && !ap.decided) {
        wall.appendChild(makeScopeCard(8, '审批留痕', 'Approval', 'gold', '暂不可审批',
          makeEmptySvg(W, H, 'time', ap.problems.length ? clipLabel(ap.problems[0], 26) : '暂无人工审批记录'),
          '暂无人工审批决定',
          '复核通过不等于人工同意 · 图表只读',
          function () { if (ctx.bridges.openApproval) ctx.bridges.openApproval(); }, appBtn));
        return;
      }
      if (!slice.isAtEnd && !slice.reachedApprovals.length) {
        wall.appendChild(makeScopeCard(8, '审批留痕', 'Approval', 'mut', '历史回看',
          makeEmptySvg(W, H, 'time', '截至第 ' + (slice.cursor + 1) + ' 步尚未进入人工审批'),
          '截至当前步尚未进入人工审批', '切回末步查看最新审批状态 · 图表只读',
          function () { if (ctx.bridges.openApproval) ctx.bridges.openApproval(); }, appBtn));
        return;
      }
      var svg = svgEl('svg', { 'class': 'at-mini-svg', viewBox: '0 0 ' + W + ' ' + H, role: 'img', 'aria-label': '审批留痕' });
      var src8 = !slice.isAtEnd ? slice.reachedApprovals : (decs.length ? decs : (ap.decided ? [ap.decided] : []));
      var nodes = src8.map(function (it) {
        if (it.kind === 'awaiting_approval') return { label: '待人工', sub: '等待本人', tone: 'gold', time: '' };
        var dec = it.decision || it.decisionType, ok = it.kind ? it.decisionValid !== false : it.valid !== false;
        return {
          label: dec === 'approve' ? '同意' : '驳回',
          sub: ok ? '有效' : '已失效',
          tone: ok ? (dec === 'approve' ? 'mint' : 'bad') : 'mut',
          time: it.createdAt || it.time
        };
      });
      if (slice.isAtEnd && ap.gateReady) {
        nodes.push({ label: '待人工', sub: '等待本人', tone: 'gold', time: '' });
      }
      var showN = nodes.slice(-4);
      var slot = (W - 36) / Math.max(1, showN.length);
      for (var i = 0; i < showN.length; i += 1) {
        var nd = showN[i];
        var nx = 18 + (i + 0.5) * slot;
        var col = toneVar(nd.tone);
        if (i > 0) {
          appendArrowPath(svg, 'M' + (18 + (i - 0.5) * slot + 28) + ' 46 H' + (nx - 30), nx - 30, 46, 0, col, {});
        }
        svg.appendChild(svgEl('rect', {
          x: String(nx - 28), y: '30', width: '56', height: '32', rx: '8',
          fill: 'var(--at-plate)', stroke: col, 'stroke-width': '1.6'
        }));
        svg.appendChild(svgEl('text', { x: String(nx), y: '50', fill: col, 'text-anchor': 'middle', 'font-size': '12', 'font-weight': '650' }, nd.label));
        svg.appendChild(svgEl('text', { x: String(nx), y: '80', fill: 'var(--at-ink)', 'text-anchor': 'middle', 'font-size': '11' }, nd.sub));
        svg.appendChild(svgEl('text', { x: String(nx), y: '96', fill: 'var(--at-sub)', 'text-anchor': 'middle', 'font-size': '10' }, nd.time ? fmtTimeShort(nd.time).slice(0, 11) : '当前门控'));
      }
      var lastR = !slice.isAtEnd && slice.reachedApprovals.length ? slice.reachedApprovals[slice.reachedApprovals.length - 1] : null;
      var isWait = lastR ? lastR.kind === 'awaiting_approval' : ap.gateReady;
      var decObj = lastR ? (!isWait ? { decision: lastR.decisionType, valid: lastR.decisionValid !== false } : null) : (ap.decided ? { decision: ap.decided.decision, valid: true } : null);
      var t8 = isWait ? 'gold' : (decObj && decObj.valid ? (decObj.decision === 'approve' ? 'mint' : 'bad') : 'mut');
      var b8 = isWait ? '待人工' : (lastR ? '历史回看' : (ap.decided ? (ap.decided.decision === 'approve' ? '已同意' : '已驳回') : (decs.length + ' 条历史')));
      var h8 = isWait
        ? (lastR ? '历史回看 · 当前步等待本人审批' : '当前补丁等待本人审批')
        : (decObj ? ((lastR ? '截至当前步已记录' : '已记录本人') + (decObj.decision === 'approve' ? '同意' : '驳回') + (decObj.valid ? '' : '（已失效）')) : ('共 ' + decs.length + ' 条历史决定（暂不可审批）'));
      wall.appendChild(makeScopeCard(8, '审批留痕', 'Approval', t8, b8, svg, h8,
        lastR ? '历史回看 · 切回末步查看最新审批状态' : '严格独立于复核 · 审批请在下方原审批区提交',
        function () {
          var idx = lastR ? lastR.index : (model.approvalIndices.length ? model.approvalIndices[model.approvalIndices.length - 1] : -1);
          var st = idx >= 0 ? model.steps[idx] : null;
          if (slice.isAtEnd && ((ap.gateReady && (!st || st.kind !== 'awaiting_approval')) || (ap.decided && (!st || st.kind !== 'decision' || st.decisionValid === false)))) idx = -1;
          if (idx >= 0) jumpToStep(idx, true);
          else if (ctx.bridges.openApproval) ctx.bridges.openApproval();
        }, appBtn));
    })();

    container.appendChild(wall);
  }

  /* ========================================================================
   * 节点详情抽屉（时间 / 角色模型 / 指令与公开回复 / 工具记录 / 本步消耗 / 内部细节折叠）
   * ======================================================================== */

  function buildDetailDrawer(model, slice) {
    var box = h('div', 'at-detail');
    var st = slice.currentStep;
    if (!st) {
      box.appendChild(h('div', 'at-detail-empty', '选中时间轴任意节点后，可在此查看时间、角色/模型、公开摘要、工具记录与本步消耗。'));
      return box;
    }

    var tKey = stepTone(st, model.lanes);
    box.style.setProperty('--focus', toneVar(tKey));

    var head = h('div', 'at-detail-head');
    head.appendChild(h('strong', null, '#' + (st.index + 1) + ' ' + st.verb));
    head.appendChild(h('span', 'at-pill is-neutral', model.lanes[st.laneIndex] ? model.lanes[st.laneIndex].label : st.role));
    head.appendChild(h('span', 'at-detail-actor', st.actor + (st.model ? (' · ' + st.model) : '')));
    if (st.isChild) {
      var childTag = h('button', 'at-pill is-info', '子单 ' + global.SayHiExternalAtlasData.shortId(st.runId, 8) + ' →', { type: 'button' });
      childTag.addEventListener('click', function () {
        if (ctx.bridges.openRun) ctx.bridges.openRun(model.projectId, st.runId, '#externalAtlasMount');
      });
      head.appendChild(childTag);
    }
    head.appendChild(h('span', 'at-detail-time at-mono', fmtTimeFull(st.time)));

    /* 本步消耗（区分已知含缓存、未上报与非终态） */
    var usageText;
    if (st.usageStatus === 'reported' && st.tokens && st.tokens.known) {
      var cacheSum = st.tokens.cacheRead + st.tokens.cacheCreation;
      usageText = '本步消耗 ' + fmtNum(st.tokens.total) + ' Token' +
        (cacheSum > 0 ? ('（含缓存 ' + fmtNum(cacheSum) + '）') : '');
    } else if (st.usageStatus === 'unreported') {
      usageText = '本步消耗：未上报（非 0）';
    } else if (st.coveredByReview) {
      usageText = '同源复核回执已计量（不重复）';
    } else {
      usageText = '本步无独立终态计量';
    }
    head.appendChild(h('span', 'at-detail-usage at-mono', usageText));
    box.appendChild(head);

    /* 指令 / 公开回复摘要（已清洗，不含不可见推理） */
    if (st.title && st.title !== st.verb) {
      box.appendChild(h('div', 'at-detail-title', st.title));
    }
    if (st.summary) {
      box.appendChild(h('p', 'at-detail-summary', st.summary));
    } else if (st.toolCategory) {
      box.appendChild(h('p', 'at-detail-summary', '工具记录：' + st.toolCategory + '（仅展示公开脱敏摘要，不展示原始敏感参数）'));
    }

    /* 只读快捷桥接按钮 + 整单/当前回放步用量汇总（清晰区分） */
    var foot = h('div', 'at-detail-foot');
    var sumInfo = h('div', 'at-detail-totals');
    var cU = slice.usage;
    var wU = model.wholeUsage;
    var wScope = wU.scopeLabel || (model.hasAggregate ? '整组' : '整单');
    var wholeSummary = wScope + '总量：执行 ' +
      (wU.executionKnown ? fmtNum(wU.executionTotal) : (wU.executionMissing ? '未上报' : '无调用')) +
      ' · 调度 ' +
      (wU.schedulingKnown ? fmtNum(wU.schedulingTotal) : (wU.schedulingMissing ? '未上报' : '无调用')) +
      (wU.unreportedCount > 0 ? (' · 未知 ' + wU.unreportedCount + ' 项') : '');
    if (!slice.isAtEnd) {
      var curStepSummary = '回放截至第 ' + (slice.cursor + 1) + '/' + slice.totalSteps + ' 步：' +
        (cU.executionKnown ? ('执行 ' + fmtNum(cU.executionTotal)) : (cU.executionMissing ? '执行未上报' : '无独立执行回执')) +
        (cU.schedulingKnown ? (' · 调度 ' + fmtNum(cU.schedulingTotal)) : '');
      sumInfo.appendChild(h('span', 'at-mono', curStepSummary + ' ｜ ' + wholeSummary));
    } else {
      sumInfo.appendChild(h('span', 'at-mono', wholeSummary));
    }
    foot.appendChild(sumInfo);

    var links = h('div', 'at-detail-links');
    function addLink(label, fn) {
      if (!fn) return;
      var b = h('button', 'at-link-btn', label, { type: 'button' });
      b.addEventListener('click', fn);
      links.appendChild(b);
    }
    addLink('看文本时间线', ctx.bridges.openTimeline);
    if (slice.patchVisible) addLink('看代码改动', function () { if (ctx.bridges.openDiff) ctx.bridges.openDiff(''); });
    if (model.reviewSummary.present || st.type === 'review') addLink('看独立复核', ctx.bridges.openReview);
    if (model.approvalSummary.gateReady || model.approvalSummary.decisions.length) addLink('定位人工审批', ctx.bridges.openApproval);
    addLink('看用量明细', ctx.bridges.openStages);
    foot.appendChild(links);
    box.appendChild(foot);

    /* 内部细节默认折叠（不显示不可见推理） */
    var techDet = h('details', 'at-tech-fold');
    techDet.open = !!ctx.techOpen;
    techDet.appendChild(h('summary', null, '内部技术细节（事件 ID、会话、来源 · 不含不可见推理）'));
    techDet.addEventListener('toggle', function () { ctx.techOpen = techDet.open; });

    var dl = h('dl', 'at-tech-dl');
    var techPairs = [
      ['事件标识', st.tech.eventId],
      ['类型 / 阶段', st.tech.type + ' / ' + st.tech.stage],
      ['来源 / 采集', st.tech.source + ' (' + st.tech.provenance + ')'],
      ['尝试 ID', st.tech.attemptId],
      ['原生会话', st.tech.sessionId || '无原生会话']
    ];
    if (st.tech.exitCode !== null && st.tech.exitCode !== undefined) techPairs.push(['退出码', String(st.tech.exitCode)]);
    if (st.tech.reasonCode) techPairs.push(['原因码', st.tech.reasonCode]);
    if (st.tech.patchSha256) techPairs.push(['补丁摘要', st.tech.patchSha256]);
    if (st.tech.reviewSha256) techPairs.push(['复核摘要', st.tech.reviewSha256]);
    for (var tp = 0; tp < techPairs.length; tp += 1) {
      dl.appendChild(h('dt', null, techPairs[tp][0]));
      dl.appendChild(h('dd', 'at-mono', techPairs[tp][1]));
    }
    techDet.appendChild(dl);
    box.appendChild(techDet);

    return box;
  }

  /* ---------- 主渲染入口 ---------- */

  function focusEl(el) {
    if (!el || el.disabled || typeof el.focus !== 'function') return false;
    try { el.focus({ preventScroll: true }); } catch (e) { el.focus(); }
    return document.activeElement === el;
  }

  function focusByKey(key) {
    return !!(ctx.mount && key && focusEl(ctx.mount.querySelector('[data-at-focus="' + key + '"]')));
  }

  function renderAll() {
    if (!ctx.mount || !ctx.model) return;
    var ae = document.activeElement;
    var had = !!(ae && ctx.mount.contains(ae));
    var prevKey = (had && ae.getAttribute) ? (ae.getAttribute('data-at-focus') || '') : '';
    var wasStep = !!(had && ae.getAttribute && ae.getAttribute('aria-pressed') === 'true' && /^(step|dot|note):/.test(prevKey));
    var fromScene = ctx.wantSceneFocus, wantFocus = had || fromScene;
    var focusKey = fromScene ? ctx.pendingFocusKey : prevKey;
    ctx.wantSceneFocus = false;
    ctx.pendingFocusKey = '';

    var model = ctx.model;
    var slice = global.SayHiExternalAtlasData.sliceAtCursor(model, ctx.cursor);
    ctx.mount.hidden = false;
    ctx.mount.setAttribute('data-mode', ctx.activeView);
    ctx.mount.setAttribute('data-play', ctx.playing ? 'on' : 'off');
    var rw = Math.floor(ctx.mount.clientWidth || ctx.containerWidth || 880);
    if (rw > 120) ctx.containerWidth = rw;
    var innerW = Math.max(240, ctx.containerWidth - 32);

    var ui = (ctx.ui && ctx.mount.contains(ctx.ui.board)) ? ctx.ui : null;
    var top = buildTopHeader(model, slice), nav = buildNavBar(model), detail = buildDetailDrawer(model, slice);
    if (!ui) {
      var board = h('div', 'at-board');
      var player = buildTimelineBar(model, slice);
      var scene = h('div', 'at-scene', null, { role: 'tabpanel', tabindex: '-1' });
      scene.addEventListener('click', function (e) {
        var hit = e.target && e.target.closest ? e.target.closest('button,[role="button"],a,summary') : null;
        if (!hit || !scene.contains(hit)) return;
        ctx.wantSceneFocus = true;
        ctx.pendingFocusKey = hit.getAttribute('data-at-focus') || '';
        Promise.resolve().then(function () { ctx.wantSceneFocus = false; ctx.pendingFocusKey = ''; });
      }, true);
      [top, nav, player, scene, detail].forEach(function (el) { board.appendChild(el); });
      clearNode(ctx.mount);
      ctx.mount.appendChild(board);
      ui = ctx.ui = { board: board, top: top, nav: nav, player: player, scene: scene, detail: detail };
    } else {
      ui.board.replaceChild(top, ui.top); ui.top = top;
      ui.board.replaceChild(nav, ui.nav); ui.nav = nav;
      syncTimelineBar(ui.player, model, slice);
      ui.board.replaceChild(detail, ui.detail); ui.detail = detail;
    }

    ui.scene.setAttribute('aria-label', ctx.activeView === 'flow' ? '执行泳道' : (ctx.activeView === 'map' ? '协作架构' : '八图总览'));
    clearNode(ui.scene);
    if (ctx.activeView === 'flow') renderFlowView(ui.scene, model, slice, innerW);
    else if (ctx.activeView === 'map') renderMapView(ui.scene, model, slice, innerW);
    else renderScopeView(ui.scene, model, slice, innerW);

    if (wantFocus && (fromScene || !ctx.mount.contains(document.activeElement))) {
      var k = (!fromScene && wasStep) ? (prevKey.slice(0, prevKey.indexOf(':') + 1) + slice.cursor) : focusKey;
      var ok = focusByKey(k) || (/^(step|dot|note):/.test(k) && (focusByKey('step:' + slice.cursor) || focusByKey('dot:' + slice.cursor)));
      if (!ok) focusEl(ui.scene);
    }
  }

  /* ---------- 对外只读生命周期 API ---------- */

  function resetScope(nextScopeKey) {
    ctx.generation += 1;
    stopPlayback();
    cancelPendingFrame();
    detachGlobalListeners();
    ctx.scopeKey = String(nextScopeKey || '');
    ctx.model = null;
    ctx.activeView = 'flow';
    ctx.cursor = 0;
    ctx.followLive = false;
    ctx.unseenLiveSteps = 0;
    ctx.manualPage = null;
    ctx.expandedGroups = Object.create(null);
    ctx.goalExpanded = false;
    ctx.techOpen = false;
    ctx.lastSig = '';
    ctx.mapSelectedNote = null;
    ctx.userDetached = ctx.wantSceneFocus = false;
    ctx.ui = null;
    ctx.pendingFocusKey = '';
    if (ctx.mount) {
      clearNode(ctx.mount);
      ctx.mount.hidden = true;
    }
  }

  function destroy() {
    ctx.bridges = {};
    resetScope('');
  }

  function update(payload) {
    if (!global.SayHiExternalAtlasData || !payload || !payload.detail) return;
    if (!ctx.mount) {
      ctx.mount = document.getElementById('externalAtlasMount');
    }
    if (!ctx.mount) return;

    var nextScopeKey = String(payload.scopeKey || '');
    var isNewScope = !ctx.model || nextScopeKey !== ctx.scopeKey;
    var prevStepId = (!isNewScope && ctx.model && ctx.model.steps[ctx.cursor])
      ? ctx.model.steps[ctx.cursor].id : '';
    var prevWasLive = !isNewScope && ctx.model && ctx.model.isLive;

    if (isNewScope) {
      resetScope(nextScopeKey);
    }

    ctx.bridges = payload.bridges || {};
    var nextModel = global.SayHiExternalAtlasData.buildModel(payload);

    /* 增量轮询无结构变化时跳过重绘，保持用户阅读位置与键盘焦点 */
    if (!isNewScope && nextModel.signature === ctx.lastSig) {
      return;
    }
    ctx.lastSig = nextModel.signature;
    ctx.model = nextModel;

    var maxIdx = Math.max(0, nextModel.steps.length - 1);
    if (isNewScope) {
      ctx.cursor = maxIdx;
      ctx.userDetached = false;
      ctx.followLive = !!nextModel.isLive;
      ctx.unseenLiveSteps = 0;
      ctx.activeView = 'flow';
    } else if (!ctx.userDetached) {
      ctx.cursor = maxIdx;
      ctx.followLive = !!nextModel.isLive;
      ctx.unseenLiveSteps = 0;
    } else {
      /* 人工回看中：轮询绝不拉回游标，尽量锚定原选中步骤 ID */
      ctx.followLive = false;
      var anchored = -1;
      if (prevStepId) {
        for (var i = 0; i < nextModel.steps.length; i += 1) {
          if (nextModel.steps[i].id === prevStepId) {
            anchored = i;
            break;
          }
        }
      }
      if (anchored >= 0) ctx.cursor = anchored;
      else ctx.cursor = Math.min(ctx.cursor, maxIdx);
      ctx.unseenLiveSteps = nextModel.isLive ? Math.max(0, maxIdx - ctx.cursor) : 0;
    }

    ensureListeners();
    renderAll();
  }

  global.SayHiExternalAtlas = {
    update: update,
    resetScope: resetScope,
    destroy: destroy
  };
})(window);
