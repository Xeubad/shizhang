'use strict';
// 模块化 UI 质感增强层：封装离线引入的 Number Flow、anime.js v5 与 Floating UI。
// 所有能力均尊重 html.motion-off（减弱动效）并在依赖缺失时平滑降级为原生渲染。
window.UiPolish = (() => {
  const moneyFormat = { minimumFractionDigits: 2, maximumFractionDigits: 2 };
  const motionOff = () => document.documentElement.classList.contains('motion-off');
  const getAnime = () => window.anime || null;
  const getFloating = () => window.FloatingUIDOM || null;
  const hasNumberFlow = () => typeof customElements !== 'undefined' && Boolean(customElements.get('number-flow'));

  function formatCents(cents) {
    const num = Number.isFinite(Number(cents)) ? Number(cents) : 0;
    return (num / 100).toLocaleString('zh-CN', moneyFormat);
  }

  /**
   * 金额滚动过渡（Number Flow）。
   * 若组件未就绪或用户开启了减弱动效，则退回纯文本金额显示。
   */
  function setAmount(container, cents, options = {}) {
    if (!container) return;
    const prefix = options.prefix ?? '¥';
    const numValue = (Number.isFinite(Number(cents)) ? Number(cents) : 0) / 100;
    const label = `${prefix} ${formatCents(cents)}`;
    container.setAttribute('aria-label', label);

    if (!hasNumberFlow() || motionOff()) {
      container.innerHTML = `<small>${prefix}</small> ${formatCents(cents)}`;
      container._numberFlow = null;
      container._lastCents = Number(cents);
      return;
    }

    let flow = container._numberFlow;
    if (!flow || !container.contains(flow)) {
      container.innerHTML = `<small>${prefix}</small> `;
      flow = document.createElement('number-flow');
      flow.className = 'ui-amount-flow';
      flow.locales = 'zh-CN';
      flow.format = moneyFormat;
      flow.animated = true;
      flow.respectMotionPreference = true;
      flow.transformTiming = { duration: 420, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' };
      flow.spinTiming = { duration: 420, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' };
      flow.opacityTiming = { duration: 240, easing: 'ease-out' };
      container.appendChild(flow);
      container._numberFlow = flow;
      container._lastCents = null;
    }

    if (container._lastCents !== Number(cents)) {
      container._lastCents = Number(cents);
      if (typeof flow.update === 'function') {
        flow.update(numValue);
      }
    }
  }

  /**
   * 首页迷你柱状图交错生长动效（anime.js）。
   */
  let lastBarsKey = '';
  function animateBars(container, key) {
    if (!container) return;
    const bars = container.querySelectorAll('i');
    if (!bars.length) return;
    if (key && key === lastBarsKey) return;
    lastBarsKey = key || '';
    const anime = getAnime();
    if (!anime || motionOff()) return;
    anime.animate(bars, {
      scaleY: [0, 1],
      opacity: [0.35, 1],
      duration: 460,
      delay: anime.stagger(28, { start: 40 }),
      ease: 'outCubic',
    });
  }

  /**
   * 统计趋势图入场动效（柱状交错生长 / 折线节点柔和浮现）。
   */
  function animateStatsChart(root, isBar) {
    if (!root) return;
    const anime = getAnime();
    if (!anime || motionOff()) return;
    if (isBar) {
      const marks = root.querySelectorAll('.stats-bar-mark');
      if (!marks.length) return;
      anime.animate(marks, {
        scaleY: [0, 1],
        opacity: [0.3, 1],
        duration: 420,
        delay: anime.stagger(Math.max(10, Math.min(26, Math.floor(260 / marks.length)))),
        ease: 'outCubic',
      });
      return;
    }
    const line = root.querySelector('.stats-line-path polyline');
    if (line) {
      anime.animate(line, {
        opacity: [0, 1],
        scaleY: [0.85, 1],
        duration: 380,
        ease: 'outQuad',
      });
    }
    const dots = root.querySelectorAll('.stats-line-mark');
    if (dots.length) {
      anime.animate(dots, {
        scale: [0.2, 1],
        opacity: [0, 1],
        duration: 320,
        delay: anime.stagger(18, { start: 60 }),
        ease: 'outBack(1.4)',
      });
    }
  }

  // ---- Floating UI 碰撞避让浮层 ----
  let popoverEl = null;
  let arrowEl = null;
  let cleanupAutoUpdate = null;
  let hideTimer = null;
  let boundDismiss = false;

  function ensurePopover() {
    if (popoverEl) return popoverEl;
    popoverEl = document.createElement('div');
    popoverEl.className = 'ui-popover';
    popoverEl.id = 'ui-floating-popover';
    popoverEl.setAttribute('role', 'tooltip');
    popoverEl.hidden = true;
    popoverEl.innerHTML = '<div class="ui-popover-title"></div><div class="ui-popover-body"></div><div class="ui-popover-arrow" aria-hidden="true"></div>';
    arrowEl = popoverEl.querySelector('.ui-popover-arrow');
    document.body.appendChild(popoverEl);

    if (!boundDismiss) {
      boundDismiss = true;
      document.addEventListener('pointerdown', (event) => {
        if (!popoverEl || popoverEl.hidden) return;
        if (event.target.closest?.('.stats-chart-point')) return;
        hidePopover();
      }, true);
      document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') hidePopover();
      });
      window.addEventListener('scroll', hidePopover, true);
    }
    return popoverEl;
  }

  function hidePopover() {
    clearTimeout(hideTimer);
    hideTimer = null;
    if (cleanupAutoUpdate) {
      cleanupAutoUpdate();
      cleanupAutoUpdate = null;
    }
    if (!popoverEl || popoverEl.hidden) return;
    popoverEl.dataset.open = 'false';
    const el = popoverEl;
    setTimeout(() => {
      if (el.dataset.open === 'false') el.hidden = true;
    }, motionOff() ? 0 : 160);
  }

  function showPopover(anchor, title, body, options = {}) {
    const floating = getFloating();
    if (!floating || !anchor || !document.contains(anchor)) return;
    const el = ensurePopover();
    const titleEl = el.querySelector('.ui-popover-title');
    const bodyEl = el.querySelector('.ui-popover-body');
    titleEl.textContent = title || '';
    titleEl.hidden = !title;
    bodyEl.textContent = body || '';

    clearTimeout(hideTimer);
    if (cleanupAutoUpdate) {
      cleanupAutoUpdate();
      cleanupAutoUpdate = null;
    }

    el.hidden = false;
    const placement = options.placement || 'top';

    const update = () => {
      if (!document.contains(anchor) || el.hidden) {
        hidePopover();
        return;
      }
      floating.computePosition(anchor, el, {
        strategy: 'fixed',
        placement,
        middleware: [
          floating.offset(10),
          floating.flip({ padding: 12 }),
          floating.shift({ padding: 12 }),
          floating.arrow({ element: arrowEl, padding: 8 }),
        ],
      }).then(({ x, y, placement: finalPlacement, middlewareData }) => {
        el.style.left = `${Math.round(x)}px`;
        el.style.top = `${Math.round(y)}px`;
        const side = finalPlacement.split('-')[0];
        const staticSide = { top: 'bottom', right: 'left', bottom: 'top', left: 'right' }[side];
        const arrowData = middlewareData.arrow || {};
        Object.assign(arrowEl.style, {
          left: arrowData.x != null ? `${Math.round(arrowData.x)}px` : '',
          top: arrowData.y != null ? `${Math.round(arrowData.y)}px` : '',
          right: '',
          bottom: '',
          [staticSide]: '-5px',
        });
        arrowEl.style.transform = {
          top: 'rotate(45deg)',
          bottom: 'rotate(225deg)',
          left: 'rotate(315deg)',
          right: 'rotate(135deg)',
        }[side] || 'rotate(45deg)';
        el.dataset.open = 'true';
      });
    };

    cleanupAutoUpdate = floating.autoUpdate(anchor, el, update);
    if (options.autoHideMs > 0) {
      hideTimer = setTimeout(hidePopover, options.autoHideMs);
    }
  }

  function clearInlineStyles(targets) {
    for (const el of targets) {
      if (!el?.style) continue;
      el.style.removeProperty('transform');
      el.style.removeProperty('opacity');
    }
  }

  /**
   * 分类占比条与图例微动效（anime.js）。
   */
  let lastRankingKey = '';
  let activeRankingAnims = [];
  function animateRanking(rankingRoot, legendRoot, key) {
    if (!rankingRoot) return;
    if (key && key === lastRankingKey) return;
    lastRankingKey = key || '';
    for (const a of activeRankingAnims) a?.cancel?.();
    activeRankingAnims = [];
    const anime = getAnime();
    if (!anime || motionOff()) return;

    const bars = Array.from(rankingRoot.querySelectorAll('.ranking-bar i')).slice(0, 14);
    if (bars.length) {
      activeRankingAnims.push(anime.animate(bars, {
        scaleX: [0, 1],
        duration: 460,
        delay: anime.stagger(24, { start: 30 }),
        ease: 'outCubic',
      }));
    }

    const rows = Array.from(rankingRoot.querySelectorAll('.ranking-row')).slice(0, 10);
    if (rows.length) {
      activeRankingAnims.push(anime.animate(rows, {
        translateY: [6, 0],
        opacity: [0.4, 1],
        duration: 320,
        delay: anime.stagger(22),
        ease: 'outCubic',
        onComplete: () => clearInlineStyles(rows),
      }));
    }

    if (legendRoot) {
      const legendRows = Array.from(legendRoot.querySelectorAll('.legend-row')).slice(0, 8);
      if (legendRows.length) {
        activeRankingAnims.push(anime.animate(legendRows, {
          translateX: [6, 0],
          opacity: [0.4, 1],
          duration: 300,
          delay: anime.stagger(20),
          ease: 'outCubic',
          onComplete: () => clearInlineStyles(legendRows),
        }));
      }
    }
  }

  /**
   * 账本列表切换微动效：仅在月份 / 收支筛选 / 搜索词变化时触发。
   */
  let lastListKey = '';
  let activeListAnim = null;
  function animateListTransition(container, key) {
    if (!container) return;
    if (key && key === lastListKey) return;
    const isInitial = lastListKey === '';
    lastListKey = key || '';
    if (isInitial) return;
    if (activeListAnim) {
      activeListAnim.cancel?.();
      activeListAnim = null;
    }
    const anime = getAnime();
    if (!anime || motionOff()) return;
    const targets = Array.from(container.querySelectorAll(':scope > .day-header, :scope > .card.transactions, :scope > .empty-state')).slice(0, 8);
    if (!targets.length) return;
    activeListAnim = anime.animate(targets, {
      translateY: [8, 0],
      opacity: [0.35, 1],
      duration: 300,
      delay: anime.stagger(24),
      ease: 'outCubic',
      onComplete: () => {
        clearInlineStyles(targets);
        activeListAnim = null;
      },
    });
  }

  /**
   * 汇总副标题轻柔淡入（切换月份 / 收支筛选时与 Number Flow 协调）。
   */
  let lastSummaryKey = '';
  function animateSummaryMeta(elements, key) {
    if (key && key === lastSummaryKey) return;
    const isInitial = lastSummaryKey === '';
    lastSummaryKey = key || '';
    if (isInitial) return;
    const anime = getAnime();
    if (!anime || motionOff()) return;
    const targets = elements.filter(Boolean);
    if (!targets.length) return;
    anime.animate(targets, {
      opacity: [0.4, 1],
      translateY: [3, 0],
      duration: 240,
      ease: 'outQuad',
      onComplete: () => clearInlineStyles(targets),
    });
  }

  return {
    setAmount,
    animateBars,
    animateStatsChart,
    animateRanking,
    animateListTransition,
    animateSummaryMeta,
    showPopover,
    hidePopover,
  };
})();
