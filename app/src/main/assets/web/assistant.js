/* 账本助手页面：明细与分析卡留在本机，模型只接收原生层核准的问题、状态和统计摘要。 */
const AssistantScreen = (() => {
  const bridge = window.LedgerNative;
  let snapshot = null;
  let composerPolicyRevision = null;
  let session = null;
  let currentId = null;
  let poller = null;
  let pollDeadline = 0;
  let busy = false;
  let visible = false;
  let progress = null;
  const insightQuestions = {only: '只看这个分类', exclude: '排除这项再算'};
  const stages = {querying: '查询账单', comparing: '对比收支', checking: '核对记录', composing: '整理说明'};
  // 已渲染过的轮数：轮询会重建整段 HTML，只有新增的轮次才播入场动画，避免反复闪烁。
  let renderedTurns = 0;
  // 用户手动切换后，轮询重建 HTML 时保留展开状态。
  const expandedStats = new Map();

  const el = (id) => document.getElementById(id);
  const money = (cents) => {
    const value = Number(cents || 0);
    const sign = value < 0 ? '−' : '';
    const abs = Math.abs(value);
    return `${sign}¥${Math.floor(abs / 100).toLocaleString()}.${String(abs % 100).padStart(2, '0')}`;
  };
  const day = (ms) => localTime(ms).slice(0, 10);
  /** 对比卡三列很窄，日期省掉年份只保留月-日。 */
  const shortDay = (value) => String(value || '').slice(5) || String(value || '');

  // 统计分析只在当前统计页驻留，独立于普通助手的历史、输入框及发送流程。
  let statistics = null;
  let analysisId = null;
  let analysisTimer = null;

  function cancelAnalysis() {
    clearTimeout(analysisTimer);
    const id = analysisId;
    analysisId = null;
    if (id) {
      try { bridge.assistantCancelAnalysis(id); } catch (_) { /* 桥断开后仍使本地轮询作废。 */ }
    }
  }

  function clearStatistics(message = '') {
    cancelAnalysis();
    statistics = null;
    const card = el('stats-analysis');
    card.textContent = message;
    card.hidden = !message;
    el('stats-analyze').setAttribute('aria-expanded', String(!card.hidden));
    if (el('sheet').open && el('sheet-content').querySelector('[data-analysis-details]')) closeSheet(false);
  }

  function refreshStatistics(invalid = false, requested = false) {
    if (!statistics && !requested) return;
    if (statistics && !statisticsScopeMatches(statistics)) {
      clearStatistics();
    } else if (invalid || (statistics && statistics.revision !== statisticsRevision())) {
      clearStatistics('数据已变化或暂不可用，请重新分析当前统计。');
    }
  }

  // 解读入口只读取独立副本，过期时拒绝复用。
  function statisticsContext() {
    refreshStatistics();
    return statistics ? JSON.parse(JSON.stringify(statistics)) : null;
  }

  function showStatistics(context) {
    cancelAnalysis();
    statistics = context;
    const {range, comparison, metric, reimbursement, period, definition, revision} = context;
    const {current, previous, change} = comparison;
    const card = el('stats-analysis');
    const metricName = statisticsMetricNames[metric];
    const periodName = {week: '周', month: '月', year: '年', custom: '自定义'}[period];
    const sources = [['range', '本期', range]];
    if (current.through !== range.through) sources.push(['current', '可比期', current]);
    sources.push(['previous', '上期', previous]);
    const delta = current.amountCents - previous.amountCents;
    const tone = !previous.count || delta === 0 ? 'neutral' : delta > 0 ? 'up' : 'down';
    const toneIcon = tone === 'up' ? 'fa-arrow-trend-up' : tone === 'down' ? 'fa-arrow-trend-down' : 'fa-scale-balanced';
    card.innerHTML = `
      <div class="sa-head">
        <div class="sa-title-wrap">
          <h2>本地统计分析</h2>
          <div class="sa-tags">
            <span class="sa-tag">${periodName} · ${metricName}</span>
            <span class="sa-tag">报销：${statisticsReimbursements[reimbursement]} · 账本版本 ${escapeHtml(revision)}</span>
          </div>
        </div>
        <button type="button" id="stats-analysis-close" class="sa-close" aria-label="收起本地分析"><i class="fa-solid fa-xmark" aria-hidden="true"></i></button>
      </div>
      <div class="sa-verdict is-${tone}">
        <i class="fa-solid ${toneIcon}" aria-hidden="true"></i>
        <strong>${escapeHtml(change)}</strong>
      </div>
      <div class="sa-periods${sources.length === 3 ? ' is-triple' : ''}">
        ${sources.map(([key, title, source]) => `
          <button type="button" class="sa-period-card${key === 'range' ? ' is-primary' : ''}" data-statistics-source="${key}">
            <div class="sa-period-top"><span class="sa-period-label">${title}</span><span class="sa-period-count">${source.count} 笔</span></div>
            <b class="sa-period-amount">${money(source.amountCents)}</b>
            <div class="sa-period-foot"><small>${StatisticsPeriod.label(source)}</small><span class="sa-period-link">明细 ›</span></div>
          </button>`).join('')}
      </div>
      <div id="stats-suggestions" class="sa-suggestions"></div>
      <div id="stats-assistant" class="sa-assistant" aria-live="polite"></div>
      <details class="sa-meta-details">
        <summary>统计口径与账本版本</summary>
        <p>${escapeHtml(definition)}</p>
        <p>账本版本 ${escapeHtml(revision)}</p>
      </details>`;
    analysisReady();
    card.hidden = false;
    el('stats-analyze').setAttribute('aria-expanded', 'true');
    const closeBtn = el('stats-analysis-close');
    if (closeBtn) {
      closeBtn.onclick = () => {
        clearStatistics();
        el('stats-analyze')?.focus({preventScroll: true});
      };
    }
    const direction = metric === 'balance' ? '' : metric.toUpperCase();
    for (const [key, title, source] of sources) {
      card.querySelector(`[data-statistics-source="${key}"]`).onclick = () => {
        refreshStatistics();
        if (statistics !== context) return;
        showStatisticsDetails(`${title}${metricName}明细`, source, direction, null, source.count, source.amountCents,
          null, context);
      };
    }
    localSuggestions(context);
  }

  // 建议与发送预览分开，商户、分类和明细筛选只保留在本地按钮中。
  function localSuggestions(context) {
    const {metric, period, reimbursement, revision, range, comparison: {current, previous}} = context;
    if (metric !== 'expense' || !bridge?.assistantLocalSuggestions) return;
    let result;
    try {
      const scope = {metric, period, reimbursement, revision, range, current, previous};
      result = JSON.parse(bridge.assistantLocalSuggestions(JSON.stringify(scope)));
    } catch (_) { return; }
    refreshStatistics();
    if (statistics !== context || result?.ok !== true || result.revision !== revision) return;
    const panel = el('stats-suggestions');
    const limit = result.budgetCents;
    if (period === 'month' && !reimbursement && Number.isSafeInteger(limit) && limit > 0 && limit <= 99999999999) {
      // 首页预算覆盖完整自然月，可比期和截至今天的统计各自保留原范围。
      const month = StatisticsPeriod.budgetMonth(range);
      let budget;
      try {
        budget = month.through === range.through ? range : statisticsSlice(month, readStatistics(month, reimbursement, revision).totals, 'expense');
      } catch (_) { /* 整月读取失败时仍可查看已核对的商户与分类。 */ }
      refreshStatistics();
      if (statistics !== context) return;
      if (Number.isSafeInteger(budget?.amountCents) && Number.isSafeInteger(budget.count) && budget.count >= 0) {
        const left = limit - Math.max(0, budget.amountCents);
        const over = left < 0;
        panel.innerHTML = `<button type="button" class="sa-budget-card${over ? ' is-over' : ''}" data-suggestion="budget">
          <div class="sa-budget-main">
            <span class="sa-budget-label">${over ? '超出预算' : '预算剩余'}</span>
            <small>月限额 ${money(limit)} · ${StatisticsPeriod.label(budget)}</small>
          </div>
          <div class="sa-budget-value">
            <b>${money(Math.abs(left))}</b>
            <span>查看明细 ›</span>
          </div>
        </button>`;
        panel.firstElementChild.onclick = () => {
          refreshStatistics();
          if (statistics !== context) return;
          showStatisticsDetails('月预算支出明细', budget, 'EXPENSE', null, budget.count, budget.amountCents, null, context);
        };
      }
    }
    for (const kind of ['merchant', 'category']) {
      const item = result[kind];
      if (typeof item?.name !== 'string' || !item.name.trim()) continue;
      const grouped = kind === 'category';
      const sides = [['current', '本期', current], ['previous', '上期', previous]];
      if (!sides.every(([side, , source]) => {
        const row = item[side], detail = row?.detail;
        return Number.isSafeInteger(row?.amount) && Number.isSafeInteger(row.count) &&
          row.count >= 0 && row.count <= source.count && (row.count > 0 || row.amount === 0) &&
          detail?.from === source.from && detail.through === source.through &&
          detail.reimbursement === reimbursement && detail.merchant === (grouped ? null : item.name);
      })) continue;
      const delta = item.current.amount - item.previous.amount;
      if (!Number.isSafeInteger(delta) || delta === 0) continue;
      const title = `${grouped ? '建议复核分类' : '变动商户'} · ${item.name}`;
      const group = document.createElement('div');
      group.className = 'sa-focus-group';
      group.innerHTML = `
        <div class="sa-focus-head">
          <strong class="sa-focus-title"><i class="fa-solid ${grouped ? 'fa-tag' : 'fa-store'}" aria-hidden="true"></i>${escapeHtml(title)}</strong>
          <span class="sa-delta-pill ${delta > 0 ? 'is-up' : 'is-down'}">${delta > 0 ? '增加' : '减少'} ${money(Math.abs(delta))}</span>
        </div>
        <div class="sa-focus-grid"></div>`;
      const grid = group.querySelector('.sa-focus-grid');
      for (const [side, label, source] of sides) {
        const row = item[side];
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'sa-focus-cell';
        button.dataset.suggestion = kind;
        button.dataset.side = side;
        button.innerHTML = `
          <div class="sa-period-top"><span class="sa-period-label">${label}</span><span class="sa-period-count">${row.count} 笔</span></div>
          <b>${money(row.amount)}</b>
          <div class="sa-period-foot"><small>${StatisticsPeriod.label(source)}</small><span class="sa-period-link">明细 ›</span></div>`;
        button.onclick = () => {
          refreshStatistics();
          if (statistics !== context) return;
          showStatisticsDetails(`${title} · ${label}`, source, 'EXPENSE', grouped ? item.name : null,
            row.count, row.amount, (at, id) => bridge.assistantReportRecords(JSON.stringify(row.detail),
              grouped, grouped ? item.name : '', at, id), context);
        };
        grid.append(button);
      }
      panel.append(group);
    }
  }

  function analysisReady(message = '') {
    const panel = el('stats-assistant');
    panel.innerHTML = `${message ? `<div class="sa-assistant-msg">${escapeHtml(message)}</div>` : ''}
      <div class="sa-assistant-bar">
        <span class="sa-assistant-hint"><i class="fa-solid fa-wand-magic-sparkles" aria-hidden="true"></i><span>仅发送两期汇总数字，由 AI 解读变化</span></span>
        <button type="button" id="stats-interpret" class="sa-interpret-btn">助手解读</button>
      </div>`;
    el('stats-interpret').onclick = previewAnalysis;
  }

  const localOnly = '解读不可用或数字未通过核对，仅显示本地分析。';
  function previewAnalysis() {
    const context = statisticsContext();
    if (!context) return;
    let config;
    try { config = JSON.parse(bridge.assistantSnapshot()); }
    catch (_) { return analysisReady(localOnly); }
    if (!config?.allowed || config.mode === 'local') return analysisReady(config?.mode === 'local'
      ? '账本助手处于仅本机模式。' : '请先在助手设置中确认模型及统计摘要授权。');
    const {baseUrl, model} = config;
    const {metric, revision, comparison: {current, previous}} = context;
    if (![current, previous].every(slice => Number.isSafeInteger(slice.amountCents) &&
        Number.isSafeInteger(slice.count) && slice.count >= 0) ||
        !Number.isSafeInteger(current.amountCents - previous.amountCents)) return analysisReady(localOnly);
    const describe = slice => `${StatisticsPeriod.label(slice)} · ${money(slice.amountCents)} · ${slice.count} 笔`;
    el('stats-assistant').innerHTML = `
      <div class="sa-consent-card">
        <strong class="sa-consent-title">确认发送给助手解读</strong>
        <p class="sa-consent-q">「请解读本期与上期的变化，建议优先复核什么？」</p>
        <div class="sa-consent-meta">
          <span>目标模型：${escapeHtml(model)} · ${escapeHtml(baseUrl)}</span>
          <span>发送范围：问句与两期${statisticsMetricNames[metric]}汇总（历史 0 条）</span>
          <span>本期：${describe(current)}</span>
          <span>上期：${describe(previous)}</span>
        </div>
        <div class="sa-consent-actions">
          <button type="button" id="stats-decline" class="sa-btn-secondary">仅看本地分析</button>
          <button type="button" id="stats-confirm" class="sa-btn-primary">同意并发送</button>
        </div>
      </div>`;
    el('stats-decline').onclick = () => analysisReady();
    const confirm = el('stats-confirm');
    confirm.onclick = () => {
      if (!confirm.isConnected || analysisId || !statisticsContext()) return;
      try {
        const latest = JSON.parse(bridge.assistantSnapshot());
        if (!latest.allowed || latest.mode === 'local' || latest.policyRevision !== config.policyRevision ||
            latest.baseUrl !== baseUrl || latest.model !== model) {
          return analysisReady('助手的设置已变化，请重新发起解读。');
        }
        const input = {baseUrl, model, metric, revision, current, previous, consent: true};
        const result = JSON.parse(bridge.assistantAnalyze(JSON.stringify(input)));
        if (!result.ok || !result.id) return analysisReady(localOnly);
        analysisId = result.id;
        el('stats-assistant').innerHTML = `<div class="sa-assistant-bar"><span class="sa-assistant-hint"><i class="fa-solid fa-spinner fa-spin" aria-hidden="true"></i><span>正在核对并解读两期数据…</span></span><button type="button" id="stats-stop" class="sa-btn-secondary">停止解读</button></div>`;
        el('stats-stop').onclick = () => {
          cancelAnalysis();
          analysisReady('已停止解读。');
        };
        pollAnalysis(result.id, context);
      } catch (_) {
        cancelAnalysis();
        analysisReady(localOnly);
      }
    };
  }

  function pollAnalysis(id, context) {
    analysisTimer = setTimeout(() => {
      if (analysisId !== id || !statisticsContext()) return;
      try {
        const result = JSON.parse(bridge.assistantAnalysisResult(id));
        if (!result.ok || result.id !== id) {
          cancelAnalysis();
          return analysisReady(localOnly);
        }
        if (result.pending) return pollAnalysis(id, context);
        analysisId = null;
        if (statisticsContext()) analysisReady(verifiedAnalysis(result.answer, context) || localOnly);
      } catch (_) {
        cancelAnalysis();
        analysisReady(localOnly);
      }
    }, 250);
  }

  // 只接受与本地两期一一对应的数字和预设复核方向，不展示模型原文。
  function verifiedAnalysis(answer, {comparison: {current, previous}, metric}) {
    const delta = current.amountCents - previous.amountCents;
    const percent = previous.amountCents > 0 && metric !== 'balance'
      ? statisticsChangePercent(delta, previous.amountCents) : null;
    if (percent !== null && !Number.isSafeInteger(percent)) return null;
    if (!answer || answer.currentCents !== current.amountCents || answer.previousCents !== previous.amountCents ||
        answer.currentCount !== current.count || answer.previousCount !== previous.count ||
        answer.changePercent !== percent) return null;
    const change = delta === 0 ? '持平' : `${delta > 0 ? '增加' : '减少'} ${money(Math.abs(delta))}`;
    const difference = current.count - previous.count;
    const frequency = difference === 0 ? '笔数持平' : `${difference > 0 ? '多' : '少'} ${Math.abs(difference)} 笔`;
    const comparison = `可比期间${statisticsMetricNames[metric]}${change}，${frequency}。`;
    if (answer.focus === 'category') return comparison + '建议对照两期明细，复核变化较大的分类。';
    if (answer.focus === 'merchant') return comparison + '建议先核对两期明细中同一商户的交易变化。';
    return null;
  }

  /* ---------- 数据 ---------- */

  function readSnapshot() {
    snapshot = JSON.parse(bridge.assistantSnapshot());
    return snapshot;
  }
  function readSession(id) {
    const raw = JSON.parse(bridge.assistantSession(id));
    return raw && raw.ok !== false ? raw : null;
  }

  function ensureSession() {
    const list = snapshot?.sessions || [];
    if (currentId && list.some((item) => item.id === currentId)) return currentId;
    currentId = list[0]?.id || null;
    if (!currentId && snapshot?.canUseLocal) {
      const created = JSON.parse(bridge.assistantNew());
      currentId = created.ok ? created.session.id : null;
      // 新建后重读列表，否则首次进入会显示「还没有对话」。
      if (currentId) readSnapshot();
    }
    return currentId;
  }

  /* ---------- 渲染 ---------- */

  function open() {
    visible = true;
    clearStatistics();
    readSnapshot();
    busy = !!snapshot.runningSession;
    if (busy) currentId = snapshot.runningSession;
    ensureSession();
    session = currentId ? readSession(currentId) : null;
    draw();
    // 内容高度在首帧后才稳定，补一次滚动，确保打开就停在最新一轮。
    scrollLatest();
    requestAnimationFrame(scrollLatest);
    setTimeout(scrollLatest, 120);
    startPolling();
  }

  function close() {
    if (visible && busy) bridge.assistantCancel();
    visible = false;
    busy = false;
    progress = null;
    if (page !== 'stats') clearStatistics();
    stopPolling();
  }

  function startPolling() {
    stopPolling();
    // 运行时复用同一次轮询读取进度和回复。
    const tick = () => {
      if (typeof page !== 'undefined' && page !== 'assistant') {
        stopPolling();
        return;
      }
      const before = busy;
      const policyRevision = snapshot?.policyRevision;
      readSnapshot();
      const running = !!snapshot.runningSession;
      busy = running;
      if (running || before || policyRevision !== snapshot.policyRevision) {
        session = currentId ? readSession(currentId) : null;
        drawList();
        drawLog();
        drawComposer();
        if (policyRevision !== snapshot.policyRevision) drawSetup();
        if (running || before) scrollLatest();
      }
      if (!running && Date.now() > pollDeadline) {
        poller = null;
        return;
      }
      poller = setTimeout(tick, running ? 300 : 900);
    };
    poller = setTimeout(tick, 200);
  }

  function stopPolling() {
    if (poller) clearTimeout(poller);
    poller = null;
  }

  function draw() {
    if (!snapshot) return;
    drawList();
    drawLog();
    drawComposer();
    drawSetup();
  }

  /** 会话按最后活动时间分组，和列表本身的时间倒序一致。 */
  function groupLabel(ms) {
    const now = new Date();
    const start = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const dayMs = 86400000;
    if (ms >= start) return '今天';
    if (ms >= start - dayMs) return '昨天';
    if (ms >= start - 7 * dayMs) return '近 7 天';
    if (ms >= start - 30 * dayMs) return '近 30 天';
    return '更早';
  }

  function drawList() {
    const box = el('asst-sessions');
    if (!box) return;
    const items = snapshot.sessions || [];
    // 按组插入小标题，同一组只出现一次。
    let lastGroup = '';
    box.innerHTML = items.length === 0
      ? '<p class="muted small">还没有对话</p>'
      : items.map((item) => {
        const group = groupLabel(item.updatedAt || 0);
        const head = group === lastGroup ? '' : `<p class="asst-group">${group}</p>`;
        lastGroup = group;
        return `${head}
        <button type="button" class="asst-session${item.id === currentId ? ' active' : ''}" data-id="${item.id}">
          <span class="asst-session-title">${escapeHtml(item.title || '新对话')}</span>
          ${item.running ? '<span class="asst-badge">进行中</span>' : ''}
          <span class="asst-session-time">${day(item.updatedAt)}</span>
        </button>`;
      }).join('');
    box.querySelectorAll('.asst-session').forEach((button) => {
      button.onclick = () => {
        if (busy && currentId !== button.dataset.id) stop();
        currentId = button.dataset.id;
        renderedTurns = 0;
        session = readSession(currentId);
        drawList();
        drawLog();
        drawComposer();
        closeHistory();
      };
    });
  }

  function updateProgress(turns) {
    const event = snapshot?.progress;
    const index = turns.length - 1;
    if (!busy || !event || snapshot.runningSession !== currentId || session?.id !== currentId || turns[index]?.state !== 'running') {
      progress = null;
      return;
    }
    if (progress?.sessionId !== currentId || progress.turnIndex !== index) progress = null;
    if (event.sessionId !== currentId || event.turnIndex !== index || !Number.isSafeInteger(event.seq) ||
        event.seq <= (progress?.seq ?? -1) || !Object.keys(stages).includes(event.stage)) return;
    progress = event;
  }

  function renderProgress() {
    const {stage, completed, unavailable} = progress;
    // 仅渲染固定文案。同一阶段缺数据时优先显示缺失提示，不能同时打勾。
    const steps = Object.keys(stages).map(key => {
      if (key === stage) return '';
      if (Array.isArray(unavailable) && unavailable.includes(key)) return `<span>${stages[key]} · 数据不足或暂不可用</span>`;
      if (Array.isArray(completed) && completed.includes(key)) return `<span>✓ ${stages[key]}</span>`;
      return '';
    });
    return `<div class="asst-progress" role="status">${steps.join('')}<strong>正在${stages[stage]}…</strong></div>`;
  }

  function drawLog() {
    const box = el('asst-log');
    if (!box) return;
    const turns = session?.turns || [];
    updateProgress(turns);
    if (turns.length === 0) {
      renderedTurns = 0;
      box.innerHTML = `<div class="asst-empty">
        <p>试试这样问：</p>
        <button type="button" data-q="这个月外卖花了多少">这个月外卖花了多少</button>
        <button type="button" data-q="和上个月比呢">和上个月比呢</button>
        <button type="button" data-q="这个月支出按分类排行">这个月支出按分类排行</button>
      </div>`;
      box.querySelectorAll('[data-q]').forEach((button) => {
        button.disabled = busy || setupRequested || !snapshot?.canUseLocal;
        button.onclick = () => send(button.dataset.q);
      });
      return;
    }
    box.innerHTML = turns.map((turn, i) => renderTurn(turn, i >= renderedTurns, `${session.id}:${i}`, i)).join('');
    renderedTurns = turns.length;
    box.querySelectorAll('[data-detail]').forEach((button) => {
      button.onclick = () => openDetail(JSON.parse(button.dataset.detail));
    });
    box.querySelectorAll('[data-stats]').forEach((button) => {
      const key = button.dataset.stats;
      const body = button.nextElementSibling;
      // 数字归属不明时，直接展示本地统计。
      const apply = (open) => {
        body.hidden = !open;
        button.setAttribute('aria-expanded', String(open));
        button.textContent = open ? '收起统计' : `查看统计 (${body.children.length})`;
      };
      apply(expandedStats.get(key) ?? button.dataset.local === 'true');
      button.onclick = () => {
        const next = body.hidden;
        expandedStats.set(key, next);
        apply(next);
      };
    });
    // 澄清候选：点选后按原问句重跑，候选由本地提交，模型不参与选择。
    box.querySelectorAll('[data-choice-value]').forEach((button) => {
      const index = Number(button.dataset.choiceIndex);
      button.disabled = index !== turns.length - 1 || busy || setupRequested || !snapshot?.canUseLocal;
      button.onclick = () => {
        if (!button.isConnected || button.disabled) return;
        const choice = {index, field: button.dataset.choiceField, value: button.dataset.choiceValue};
        previewChat(turns[index].question, {choice});
      };
    });
    box.querySelectorAll('[data-report-records]').forEach(button => {
      button.onclick = () => {
        if (!button.isConnected) return;
        openReportRecords(JSON.parse(button.dataset.reportRecords));
      };
    });
    box.querySelectorAll('[data-insight-selection]').forEach(button => {
      button.onclick = () => {
        if (!button.isConnected) return;
        const selection = JSON.parse(button.dataset.insightSelection);
        previewChat(insightQuestions[selection.action], {insightSelection: selection});
      };
    });
    // 旧卡片保留原来的账单跳转，报告使用上方的精确筛选。
    box.querySelectorAll('[data-jump-month]').forEach((node) => {
      node.onclick = () => openLedgerFiltered({
        month: node.dataset.jumpMonth,
        query: node.dataset.jumpQuery || '',
        direction: node.dataset.jumpDirection || '',
      });
    });
    box.querySelectorAll('[data-asst-retry]').forEach(button => {
      button.onclick = () => {
        if (!button.isConnected) return;
        const retryIndex = Number(button.dataset.asstRetry);
        previewChat(turns[retryIndex].question, {retryIndex});
      };
    });
    box.querySelectorAll('[data-asst-pending]').forEach(button => {
      button.onclick = () => {
        if (!button.isConnected) return;
        const pendingIndex = Number(button.dataset.asstPending);
        previewChat(turns[pendingIndex].pendingAction.question, {pendingIndex});
      };
    });
    // 建议追问：直接在当前会话里继续问，和空态推荐问句共用 data-q。
    box.querySelectorAll('[data-q]').forEach((button) => {
      button.onclick = () => { if (button.isConnected) send(button.dataset.q); };
    });
    box.querySelectorAll('[data-q],[data-insight-selection]').forEach(button => {
      button.disabled = busy || setupRequested || !snapshot?.canUseLocal;
    });
  }

  /** 长报告从最新一轮的结论开始读，其余消息跟到底部。 */
  function scrollLatest() {
    const log = el('asst-log');
    if (!log) return;
    const last = log.lastElementChild;
    if (!busy && last?.querySelector('.asst-insight')) {
      log.scrollTop += last.getBoundingClientRect().top - log.getBoundingClientRect().top;
    } else log.scrollTop = log.scrollHeight;
  }

  function renderTurn(turn, isNew, key, index) {
    const state = turn.state || 'completed';
    const status = turn.status || '';
    const cards = Array.isArray(turn.cards) ? turn.cards.slice(0, 2) : [];
    const explanation = turn.explanation || cards.find(card => card.kind === 'insight')?.explanation;
    const reports = cards.map((card, cardIndex) => {
      if (card.kind === 'report') return renderReport(card);
      if (card.kind === 'insight') return renderInsight(card, index, cardIndex, turn);
      return '';
    });
    const stats = cards.filter(card => !['report', 'insight'].includes(card.kind));
    // 每条说明带错误标记，失败文案单独着色，其余保持中性灰。
    const notes = [];
    if (state === 'completed' && turn.explanation && !turn.answerVersion) {
      notes.push({text: '历史回答，文中数字未经本地核验。'});
    }
    const progressText = state === 'running' && progress?.turnIndex === index ? renderProgress() : '';
    if (state === 'running') {
      if (!progressText && !explanation) notes.push({text: '正在处理…'});
    }
    else if (state === 'interrupted') notes.push({ text: '本轮已停止' });
    else if (state === 'failed') notes.push({ text: turn.error || '本轮处理失败，可重新提问。', error: true });
    else if (status && status !== 'ok' && !explanation) notes.push({ text: statusText(status) });
    // 澄清卡：候选来自本地查询，用户点一下就把选择带回原问句。
    const choice = turn.choice;
    const choices = choice && Array.isArray(choice.candidates) && choice.candidates.length
      ? `<div class="asst-choices">${choice.candidates.map((candidate) =>
          `<button type="button" class="asst-choice" data-choice-index="${index}" data-choice-field="${escapeHtml(choice.field)}" data-choice-value="${escapeHtml(candidate)}">${escapeHtml(candidate)}</button>`).join('')}</div>`
      : '';
    const followUps = followUpsFor(turn);
    const chatFailure = state === 'failed' && turn.errorDetail === 'ChatUnavailable';
    const latest = !busy && !setupRequested && snapshot?.canUseLocal && index === session.turns.length - 1;
    const pending = latest && state === 'completed' && turn.pendingAction?.label && turn.pendingAction?.question
      ? turn.pendingAction : null;
    const retry = latest && snapshot?.canUseChatModel && chatFailure && turn.retryable === true;
    const source = turnSource(turn, reports.some(Boolean) || stats.length > 0);
    return `<div data-turn-index="${index}" class="asst-turn${isNew ? ' is-new' : ''}">
      <div class="asst-question">${escapeHtml(turn.question || '')}</div>
      <div class="asst-answer">
        ${progressText}
        ${notes.map((note) => `<p class="asst-note${note.error ? ' is-error' : ''}">${escapeHtml(note.text)}</p>`).join('')}
        ${explanation ? `<div class="asst-note asst-md${state === 'running' ? ' is-streaming' : ''}">${renderMarkdown(explanation)}</div>` : ''}
        ${state === 'failed' && !chatFailure && turn.errorDetail ? `<p class="asst-diag">诊断码：${escapeHtml(turn.errorDetail)}</p>` : ''}
        ${choices}
        ${reports.join('')}
        ${stats.length ? `<div class="asst-stats">
          <button type="button" class="asst-stats-toggle" data-stats="${escapeHtml(key)}" data-local="${stats.some(card => card.localFallback)}" aria-expanded="false">查看统计 (${stats.length})</button>
          <div class="asst-stats-body" hidden>${stats.map(renderCard).join('')}</div>
        </div>` : ''}
        ${source ? `<div class="asst-source">${source}</div>` : ''}
        ${retry ? `<div class="asst-follow"><button type="button" data-asst-retry="${index}">再试一次</button></div>` : ''}
        ${pending ? `<div class="asst-follow"><button type="button" data-asst-pending="${index}">${escapeHtml(pending.label)}</button></div>` : ''}
        ${followUps.length ? `<div class="asst-follow">${followUps.map((q) =>
          `<button type="button" data-q="${escapeHtml(q)}">${escapeHtml(q)}</button>`).join('')}</div>` : ''}
      </div>
    </div>`;
  }

  function turnSource(turn, hasCards) {
    if (turn.state === 'running' || turn.state === 'interrupted') return '';
    if (turn.source === 'model') return hasCards ? '模型协助解读' : '模型协助';
    if (turn.source === 'local') return hasCards ? '本机计算' : '仅本机';
    if (turn.source === 'local_partial') {
      if (turn.status === 'ok') return '本机计算 · 模型解读未完成';
      return turn.status === 'no_match' ? '仅本机 · 数据不足' : '仅本机 · 部分结果';
    }
    return '';
  }

  /** 建议问句只使用通用文本，不能将本地分组名称拼进对话历史。 */
  function followUpsFor(turn) {
    if (turn.state !== 'completed' || (turn.status && turn.status !== 'ok')) return [];
    const card = turn.cards?.[0];
    if (!card || turn.cards.some(item => item.kind === 'insight')) return [];
    const word = /收入/.test(turn.question || '') ? '收入' : '支出';
    const ranking = `这个月${word}按分类排行`;
    const trend = `最近半年${word}走势`;
    const list = card.kind === 'trend' ? ['和上个月比', ranking]
      : card.kind === 'breakdown' ? [trend, '和上个月比']
      : card.kind === 'report' || card.kind === 'list' ? [ranking, '和上个月比'] : [ranking, trend];
    return list.filter(q => q !== turn.question);
  }

  function openReportRecords({detail, category, count, amount}) {
    const direction = detail.direction;
    const title = category == null ? '相关账单' : `${categoryLabel(category || '其他', direction)}账单`;
    showStatisticsDetails(title, detail, direction, category, count, amount, (beforeAt, beforeId) => {
      const page = bridge.assistantReportRecords(JSON.stringify(detail), category != null, category ?? '', beforeAt, beforeId);
      const latest = JSON.parse(page);
      const changed = latest.ok && ((Number.isFinite(amount) && latest.amount !== amount) ||
        (Number.isFinite(count) && latest.count !== count));
      if (changed || latest.stale === true) {
        // 分页组件在 loadPage 返回后同步重绘弹层，再附加原报告的过期提示。
        queueMicrotask(() => showReportUpdate(latest.stale === true));
      }
      return page;
    });
  }

  function showReportUpdate(stale) {
    const content = el('sheet-content');
    const summary = content.querySelector('.sheet-copy');
    if (!summary || !el('sheet').open) return;
    if (stale) {
      // 候选与原报告已不匹配，不能继续翻页或沿用原笔数与金额。
      summary.textContent = '原核对项已失效。';
      content.replaceChildren(summary);
    }
    summary.insertAdjacentHTML('afterend', `<div class="asst-report-update" role="status">
      <span>账本已更新，${stale ? '可返回对话重新提问。' : '当前明细与历史报告不同。'}</span>
      <button type="button">返回对话</button></div>`);
    summary.nextElementSibling.querySelector('button').onclick = () => {
      closeSheet(false);
      el('asst-question').focus();
    };
  }

  // 只有原生端能按同一口径重新核对的分类行，才提供本地追问。
  function selectableCategory(turn, card, row) {
    return turn?.state === 'completed' && turn.status === 'ok' && card?.kind === 'insight' &&
      card.schemaVersion === 1 && card.insightKind === 'attribution' && card.detail?.carry &&
      typeof row?.category === 'string' && row.category.trim() && Array.isArray(row.periods) &&
      [2, 4].includes(row.periods.length) && row.periods.every(period =>
        period?.detail && Number.isSafeInteger(period.amount) && Number.isSafeInteger(period.count));
  }

  function renderInsight(card, turnIndex, cardIndex, turn) {
    if (card.schemaVersion !== 1 || !Array.isArray(card.sections)) {
      return '<p class="asst-note">当前版本无法显示此报告，请重新查询。</p>';
    }
    // 所有增减项共用同一尺度，以中线区分方向，精确金额始终带符号。
    let peak = 1;
    for (const section of card.sections) {
      if (!Array.isArray(section?.rows)) continue;
      for (const row of section.rows) if (Number.isSafeInteger(row?.delta)) peak = Math.max(peak, Math.abs(row.delta));
    }
    const sections = card.sections.map((section, sectionIndex) => {
      if (!Array.isArray(section?.rows)) return '';
      const rows = section.rows.map((row, rowIndex) => {
        if (!row) return '';
        const target = {turnIndex, cardIndex, sectionIndex, rowIndex};
        const actions = selectableCategory(turn, card, row)
          ? Object.entries(insightQuestions).map(([action, question]) => `<button type="button" ${busy ? 'disabled' : ''}
              data-insight-selection="${escapeHtml(JSON.stringify({...target, action}))}">${question}</button>`).join('') : '';
        const delta = Number.isSafeInteger(row.delta) ? row.delta : null;
        const value = row.value || (delta === null ? '' : `${delta > 0 ? '+' : ''}${money(delta)}`);
        const bar = delta === null ? '' : `<span class="asst-trend-bar${delta < 0 ? ' is-less' : ''}" aria-hidden="true">
          <i style="width:${Math.abs(delta) / peak * 50}%"></i></span>`;
        // 月均值仅用于对比，明细只跳转到实际发生过的月份。
        const periods = Array.isArray(row.periods) ? row.periods : row.detail ? [row] : [];
        const links = periods.map(period => {
          if (!period?.detail || !Number.isSafeInteger(period.count) || !Number.isSafeInteger(period.amount)) return '';
          const {detail, count, amount} = period;
          const category = period.category ?? row.category ?? null;
          const payload = escapeHtml(JSON.stringify({detail, category, count, amount}));
          const label = period === row ? '查看明细' : `${period.label}明细`;
          return `<button type="button" data-report-records="${payload}">${escapeHtml(label)} <span aria-hidden="true">›</span></button>`;
        }).join('');
        return `<div class="asst-insight-row" role="group" aria-label="${escapeHtml(row.label)}">
          <div class="asst-insight-line"><span>${escapeHtml(row.label)}</span><strong>${escapeHtml(value)}</strong></div>
          ${bar}
          ${links ? `<div class="asst-insight-links">${links}</div>` : ''}
          ${actions ? `<div class="asst-insight-actions">${actions}</div>` : ''}
        </div>`;
      }).join('');
      return `<div class="asst-insight-section">${section.title ? `<h3>${escapeHtml(section.title)}</h3>` : ''}${rows}</div>`;
    });
    const range = card.from && card.through ? `<small>${escapeHtml(card.from)} 至 ${escapeHtml(card.through)}</small>` : '';
    const filters = Array.isArray(card.filters) ? card.filters
      .filter(item => item && !['日期', '方向'].includes(item.label))
      .map(item => `${item.label}：${item.value}`).join(' · ') : '';
    return `<section class="asst-card asst-insight"><header><h2>${escapeHtml(card.title)}</h2>${range}
      ${filters ? `<small>${escapeHtml(filters)}</small>` : ''}</header>${sections.join('')}</section>`;
  }

  function renderReport(card) {
    const income = card.direction === 'INCOME';
    const name = income ? '收入' : '支出';
    const rows = card.rows || [];
    // 后端按未取整的比例给出趋势；差额不足一分时仍显示涨跌，而不是误报持平。
    const trend = card.trend || (card.delta > 0 ? 'higher' : card.delta < 0 ? 'lower' : 'flat');
    const headline = card.base == null ? '历史记录不足，暂无法比较同期变化'
      : trend === 'flat' ? '较前三个月同期月均持平'
      : `较前三个月同期月均${trend === 'higher' ? '增加' : '减少'}`;
    const basePeriods = (card.basePeriods || []).map((period) => `${period.from} 至 ${period.through}`).join('、');
    const signed = (value) => `${value > 0 ? '+' : ''}${money(value)}`;
    const tone = trend === 'higher' ? (income ? 'is-good' : 'is-bad')
      : trend === 'lower' ? (income ? 'is-bad' : 'is-good') : '';
    const jump = (category, count, amount) => escapeHtml(JSON.stringify({ detail: card.detail, category, count, amount }));
    const label = (category) => categoryLabel(category || '其他', card.direction);
    const peak = Number(rows[0]?.delta) || 1;
    const extraFilters = (card.filters || []).filter((filter) => !['日期', '方向'].includes(filter.label));
    // 横条只表示增加额，金额标签给出精确数值，点整行核对本期账单。
    return `<section class="asst-card asst-report" aria-label="本期${name}报告">
      <div class="asst-report-total"><span>本期${name}</span><strong>${money(card.current)}</strong></div>
      <div class="asst-report-meta">${escapeHtml(card.from)} 至 ${escapeHtml(card.through)} · ${Number(card.count)} 笔</div>
      <div class="asst-report-compare"><span>${headline}</span>${card.base == null || trend === 'flat' ? '' :
        `<strong class="${tone}">${card.delta === 0 ? '' : signed(card.delta)}${card.ratio == null ? '' : `（${(Math.abs(card.ratio) * 100).toFixed(1)}%）`}</strong>`}</div>
      ${card.base == null ? '' : `<div class="asst-report-meta">同期月均 ${money(card.base)} · 较上月同期 ${signed(card.previousDelta)}</div>`}
      ${basePeriods ? `<div class="asst-report-meta">比较日期：${escapeHtml(basePeriods)}</div>` : ''}
      ${extraFilters.length ? `<div class="asst-report-meta">${escapeHtml(extraFilters.map((item) => `${item.label}：${item.value}`).join(' · '))}</div>` : ''}
      ${rows.length ? `<div class="asst-report-groups ${income ? 'is-income' : ''}">
        <h3>${name}增加最多的分类</h3>
        ${rows.map((row) => `<button type="button" class="asst-report-row" data-report-records="${jump(row.name, row.count, row.amount)}">
          <span>${escapeHtml(label(row.name))}</span><strong>${signed(row.delta)}</strong>
          <span class="asst-trend-bar" aria-hidden="true"><i style="width:${Math.round(Number(row.delta) / peak * 100)}%"></i></span>
        </button>`).join('')}
      </div>` : ''}
      ${!income && trend === 'higher' && rows.length ? `<p class="asst-report-tip">如果想控制本月支出，可以先看看增加最多的${escapeHtml(label(rows[0].name))}账单。</p>` : ''}
      <button type="button" class="asst-report-open" data-report-records="${jump(null, card.count, card.current)}">查看全部相关账单 <span aria-hidden="true">›</span></button>
    </section>`;
  }

  function renderCard(card) {
    const filters = (card.filters || []).map((f) => `${f.label}：${f.value}`).join(' · ');
    const detail = escapeHtml(JSON.stringify(card.detail || {}));
    const head = `<div class="asst-card-head">${escapeHtml(filters)}</div>`;
    // 跳账单列表只需月份、方向和关键词；完整区间仍在卡片条件里展示。
    const carry = card.detail?.carry || {};
    const month = String(carry.from || card.from || '').slice(0, 7);
    let body = '';
    let hint = '';
    if (card.kind === 'summary') {
      const t = card.totals || {};
      body = `<div class="asst-summary">
        ${stat('收入', money(t.income), `${t.incomeCount} 笔`, { month, direction: 'INCOME' })}
        ${stat('支出', money(t.expense), `${t.expenseCount} 笔`, { month, direction: 'EXPENSE' })}
        ${stat('结余', money(t.balance), '')}
      </div>`;
      hint = '点收入或支出可查看原始账单';
    } else if (card.kind === 'breakdown') {
      const direction = card.direction || carry.direction || '';
      // 分类行用统计页同一套图标，商户分组没有图标时退回首字。
      body = (card.rows || []).map((row) => `<div class="asst-row is-jump"
          data-jump-month="${escapeHtml(month)}" data-jump-query="${escapeHtml(row.name)}"
          data-jump-direction="${escapeHtml(direction)}">
        ${categoryBadge(row.name, card.direction)}
        <span class="asst-name">${escapeHtml(row.name)}</span>
        <span class="asst-amount">${money(row.amount)}</span>
        <span class="asst-count">${row.count} 笔</span>
      </div>`).join('');
      hint = '点分类或商户可查看原始账单';
    } else if (card.kind === 'compare') {
      const format = card.metric === 'count' ? value => `${value} 笔` : money;
      const ratio = card.ratio == null ? '' : `${(card.ratio * 100).toFixed(1)}%`;
      const delta = Number(card.delta || 0);
      // 颜色看「对用户是否有利」：支出少花是好事，收入多赚才是好事，不能只看正负。
      const income = card.direction === 'INCOME';
      const tone = delta === 0 ? '' : (income ? delta > 0 : delta < 0) ? ' is-good' : ' is-bad';
      // 趋势折线图标在 12px 下会糊成波浪线，改用实心箭头更清楚。
      const arrow = delta === 0 ? 'fa-minus' : delta > 0 ? 'fa-arrow-up' : 'fa-arrow-down';
      body = `<div class="asst-summary">
        ${stat('本期', format(card.current), `${shortDay(card.from)} ~ ${shortDay(card.through)}`)}
        ${stat('对比期', format(card.base), `${shortDay(card.baseFrom)} ~ ${shortDay(card.baseThrough)}`)}
        <div class="asst-stat asst-delta${tone}"><span>差额</span>
          <strong><i class="fa-solid ${arrow}" aria-hidden="true"></i>${format(Math.abs(delta))}</strong>
          <small>${ratio}</small></div>
      </div>`;
    } else if (card.kind === 'trend') {
      // 不引图表库：用按最大值归一化的浅条表达走势，空桶也保留一行，看出断档。
      const income = card.direction === 'INCOME';
      const series = card.series || [];
      const peak = Math.max(1, ...series.map((row) => Number(income ? row.income : row.expense) || 0));
      body = series.map((row) => {
        const amount = Number(income ? row.income : row.expense) || 0;
        const count = Number(income ? row.incomeCount : row.expenseCount) || 0;
        return `<div class="asst-row asst-trend">
          <span class="asst-name">${escapeHtml(row.label)}</span>
          <span class="asst-trend-bar" aria-hidden="true"><i style="width:${Math.round(amount / peak * 100)}%"></i></span>
          <span class="asst-amount">${money(amount)}</span>
          <span class="asst-count">${count} 笔</span>
        </div>`;
      }).join('');
    } else if (card.kind === 'list') {
      body = (card.rows || []).map((row) => `<div class="asst-row is-list">
        ${categoryBadge(row.category || row.merchant || '其他', row.direction)}
        <span class="asst-name">${escapeHtml(row.merchant || '未填写商户')}
          <span class="asst-sub">${escapeHtml(row.category || '')} · ${day(row.occurredAt)}</span></span>
        <span class="asst-amount">${money(row.amount)}</span>
      </div>`).join('');
    }
    return `<div class="asst-card">${head}${body}
      ${hint ? `<p class="asst-hint">${hint}</p>` : ''}
      <button type="button" class="asst-detail" data-detail="${detail}">在统计中查看明细</button>
    </div>`;
  }

  /** 只生成固定的排版标签；先转义全文，模型给的 HTML 和链接均按文本展示。 */
  function renderMarkdown(text) {
    // 同一遍识别行内语法，防止代码里的星号再次被当成强调标记。
    const inline = (line) => line.replace(
      /(`+)(.+?)\1|\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|\*([^*]+)\*/g,
      (match, ticks, code, bold, underlineBold, strike, italic) => {
        if (ticks) return `<code>${code}</code>`;
        if (bold || underlineBold) return `<strong>${bold || underlineBold}</strong>`;
        if (strike) return `<del>${strike}</del>`;
        return `<em>${italic}</em>`;
      }
    );
    const lines = escapeHtml(text || '').replace(/\r\n?/g, '\n').split('\n');
    const out = [];
    const paragraph = [];
    const lists = [];
    const closeParagraph = () => {
      if (paragraph.length) out.push(`<p>${paragraph.splice(0).map(inline).join('<br>')}</p>`);
    };
    const closeList = () => out.push(`</li></${lists.pop().tag}>`);
    const closeLists = () => { while (lists.length) closeList(); };
    let fence = null;
    let code = [];
    const closeCode = () => {
      out.push(`<pre><code>${code.join('\n')}</code></pre>`);
      code = [];
      fence = null;
    };
    for (const raw of lines) {
      // 未闭合的代码围栏也即时展示已到达的文本，下一次流式渲染会自然补齐。
      if (fence) {
        const end = raw.match(/^ {0,3}(`{3,}|~{3,})\s*$/);
        if (end && end[1][0] === fence[0] && end[1].length >= fence.length) closeCode();
        else code.push(raw);
        continue;
      }
      const start = raw.match(/^ {0,3}(`{3,}|~{3,})(.*)$/);
      if (start) {
        closeParagraph();
        closeLists();
        fence = start[1];
        continue;
      }
      if (!raw.trim()) {
        closeParagraph();
        // 列表项之间的空行不拆散编号，后续块出现时再关闭列表。
        continue;
      }
      const item = raw.match(/^(\s*)(?:([-+*])|([0-9]{1,9})[.)])\s+(.*)$/);
      if (item) {
        closeParagraph();
        const indent = item[1].replace(/\t/g, '    ').length;
        const tag = item[2] ? 'ul' : 'ol';
        while (lists.length && indent < lists[lists.length - 1].indent) closeList();
        let parent = lists[lists.length - 1];
        if (parent && indent === parent.indent && tag !== parent.tag) {
          closeList();
          parent = lists[lists.length - 1];
        }
        if (!parent || indent > parent.indent) {
          // 起始编号只来自数字匹配，正文始终不进入 HTML 属性。
          const number = tag === 'ol' ? ` start="${Number(item[3])}"` : '';
          out.push(`<${tag}${number}>`);
          lists.push({ tag, indent });
        } else out.push('</li>');
        out.push(`<li>${inline(item[4])}`);
        continue;
      }
      // 缩进续行属于当前列表项，避免模型把一条说明折行后拆成独立段落。
      if (lists.length && raw.match(/^\s*/)[0].length > lists[lists.length - 1].indent) {
        out.push(`<br>${inline(raw.trim())}`);
        continue;
      }
      closeLists();
      const heading = raw.match(/^ {0,3}(#{1,6})\s+(.+?)\s*#*\s*$/);
      if (heading) {
        closeParagraph();
        const level = heading[1].length;
        out.push(`<h${level}>${inline(heading[2])}</h${level}>`);
      } else if (/^ {0,3}(?:-\s*){3,}$|^ {0,3}(?:\*\s*){3,}$|^ {0,3}(?:_\s*){3,}$/.test(raw)) {
        closeParagraph();
        out.push('<hr>');
      } else if (/^ {0,3}&gt;(?:\s|$)/.test(raw)) {
        closeParagraph();
        const quote = inline(raw.replace(/^ {0,3}&gt;\s?/, ''));
        // 连续引用合为一个块，保留各行之间的换行。
        if (out[out.length - 1]?.endsWith('</p></blockquote>')) {
          out[out.length - 1] = out[out.length - 1].replace(/<\/p><\/blockquote>$/, `<br>${quote}</p></blockquote>`);
        } else out.push(`<blockquote><p>${quote}</p></blockquote>`);
      } else {
        paragraph.push(raw.trim());
      }
    }
    if (fence) closeCode();
    closeParagraph();
    closeLists();
    return out.join('');
  }

  function stat(label, value, sub, jump = null) {
    const attrs = jump
      ? ` data-jump-month="${escapeHtml(jump.month || '')}" data-jump-query="${escapeHtml(jump.query || '')}" data-jump-direction="${escapeHtml(jump.direction || '')}"`
      : '';
    return `<div class="asst-stat${jump ? ' is-jump' : ''}"${attrs}><span>${escapeHtml(label)}</span><strong>${value}</strong><small>${escapeHtml(sub || '')}</small></div>`;
  }

  function statusText(status) {
    return {
      running: '正在查询…',
      ok: '已为你查到，结果见下方卡片',
      no_match: '这段时间没有符合条件的账单',
      needs_clarification: '条件有歧义，请补充说明',
      invalid_filter: '条件无效，请调整后再问',
      unsupported: '这个请求超出只读查账范围',
      unavailable: '本地查询暂时不可用',
      failed: '查询失败，可重试',
    }[status] || '';
  }

  let setupRequested = false;

  function drawComposer() {
    const config = snapshot || {};
    composerPolicyRevision = config.policyRevision;
    const enabled = !!config.canUseLocal;
    const setupOpen = !enabled || setupRequested;
    const input = el('asst-question');
    const mode = el('asst-mode');
    const local = config.mode === 'local';
    mode.value = local ? 'local' : 'auto';
    mode.disabled = !enabled || setupOpen;
    mode.onchange = () => savePolicy(config, {mode: mode.value});
    const allowedData = [];
    if (config.canUseChatModel) allowedData.push('对话');
    if (config.canSendSummary) allowedData.push('统计摘要');
    el('asst-mode-note').textContent = !enabled ? '助手已关闭，可查看历史。'
      : local ? '问题与账本数据在本机处理。'
        : allowedData.length ? `${config.model || '已配置模型'} · 按需发送${allowedData.join('与')}`
          : '当前在本机处理。';
    input.disabled = setupOpen || busy;
    el('asst-send').hidden = busy;
    el('asst-stop').hidden = !busy;
    el('asst-send').disabled = input.disabled;
    el('asst-new').disabled = !enabled;
    input.placeholder = enabled ? '问一句…' : '请在设置中开启账本助手';
    el('assistant').classList.toggle('setup-open', setupOpen);
  }

  function openSharedAiSettings() {
    setupRequested = false;
    if (typeof go === 'function') go('settings');
    if (typeof openSettingsPanel === 'function') {
      if (typeof drawVisionAi === 'function') drawVisionAi();
      openSettingsPanel('vision-ai', 'AI', '管理模型服务、视觉识别和 Token 用量');
    } else if (typeof go === 'function') {
      go('vision-ai');
    }
  }

  function showSettings() {
    setupRequested = true;
    readSnapshot();
    draw();
  }

  function drawSetup() {
    const box = el('asst-setup');
    const config = snapshot || {};
    const toggle = el('asst-settings');
    box.hidden = !!config.canUseLocal && !setupRequested;
    toggle.setAttribute('aria-expanded', String(!box.hidden));
    if (box.hidden) return;

    const baseUrl = config.baseUrl || '';
    const model = config.model || '';
    const hasService = Boolean(baseUrl && model && config.hasApiKey && !config.apiKeyBroken);
    const statusText = config.apiKeyBroken ? 'API Key 已失效' : hasService ? '已配置' : '未配置';
    const historyLimit = Number.isInteger(config.historyLimit) ? config.historyLimit : 6;

    box.innerHTML = `
      <label class="asst-field"><input type="checkbox" id="asst-enabled" ${config.assistantEnabled ? 'checked' : ''}> 开启账本助手</label>
      <p class="asst-warn" id="asst-disclosure">自动模式下，常用查账在本机完成。需要模型协助时，按下方授权发送本轮问题原文，并在最近 ${historyLimit} 个已完成的对话轮次内，仅回放已向同一服务发送过的问句与状态。统计摘要仅含日期、金额、笔数、收支方向和匿名分组。商户、分类名称、备注、账户、标签、截图、逐笔记录、预算与预测留在本机，主动写入本轮问题的文字按对话授权处理。</p>
      <label class="asst-field"><input type="checkbox" id="asst-chat-consent" ${config.chatConsent ? 'checked' : ''} ${hasService || config.chatConsent ? '' : 'disabled'}> 允许向当前服务发送对话</label>
      <label class="asst-field"><input type="checkbox" id="asst-summary-consent" ${config.summaryConsent ? 'checked' : ''} ${config.chatConsent ? '' : 'disabled'}> 允许随对话发送统计摘要</label>
      <div class="asst-shared-card">
        <div class="asst-shared-head">
          <span class="asst-shared-badge">模型服务</span>
          <span class="asst-shared-state${hasService ? ' is-ready' : ''}">${statusText}</span>
        </div>
        <div class="asst-shared-meta">
          <div><span>当前模型</span><b>${escapeHtml(model || '未填写模型')}</b></div>
          <div><span>服务地址</span><small class="asst-address" id="asst-service-address">${escapeHtml(baseUrl || '未配置服务地址')}</small></div>
        </div>
        <button type="button" id="asst-open-ai" class="asst-link-btn">前往「我的 → AI」${hasService ? '管理模型' : '配置模型'}</button>
      </div>
      <div class="asst-actions">
        <button type="button" id="asst-save">保存设置</button>
        ${config.canUseChatModel ? '<button type="button" id="asst-test">测试连接</button>' : ''}
        ${config.canUseChatModel && config.canSendSummary ? '<button type="button" id="asst-probe">测试工具能力</button>' : ''}
      </div>
      <p class="muted small" id="asst-test-result" role="status">${escapeHtml(config.testResult || '')}</p>`;
    el('asst-open-ai').onclick = openSharedAiSettings;
    el('asst-chat-consent').onchange = (event) => {
      const summary = el('asst-summary-consent');
      summary.disabled = !event.currentTarget.checked;
      if (summary.disabled) summary.checked = false;
    };
    el('asst-save').onclick = () => savePolicy(config, {
      enabled: el('asst-enabled').checked,
      chatConsent: el('asst-chat-consent').checked,
      summaryConsent: el('asst-summary-consent').checked,
    }, true);
    if (el('asst-test')) el('asst-test').onclick = () => test(false);
    if (el('asst-probe')) el('asst-probe').onclick = () => test(true);
  }

  function savePolicy(config, changes, fromSetup = false) {
    const result = JSON.parse(bridge.saveAssistant(JSON.stringify({
      enabled: !!config.assistantEnabled,
      mode: config.mode || 'auto',
      chatConsent: !!config.chatConsent,
      summaryConsent: !!config.summaryConsent,
      model: config.model || '',
      baseUrl: config.baseUrl || '',
      policyRevision: config.policyRevision,
      ...changes,
    })));
    readSnapshot();
    if (result.ok === false) {
      if (result.addressChanged || config.policyRevision !== snapshot.policyRevision) draw();
      else drawComposer();
      const message = result.error || '保存失败';
      const status = fromSetup && el('asst-test-result');
      if (status) status.textContent = message;
      else notify(message);
      return;
    }
    if (fromSetup) setupRequested = false;
    busy = !!snapshot.runningSession;
    ensureSession();
    session = currentId ? readSession(currentId) : null;
    draw();
    if (!fromSetup) scrollLatest();
  }

  function test(withTools) {
    el('asst-test-result').textContent = '测试中…';
    bridge.testAssistant(withTools);
    setTimeout(() => {
      readSnapshot();
      if (el('asst-test-result')) el('asst-test-result').textContent = snapshot?.testResult || '测试中…';
    }, 1200);
    setTimeout(() => {
      readSnapshot();
      if (el('asst-test-result')) el('asst-test-result').textContent = snapshot?.testResult || '';
    }, 4000);
  }

  function send(question) {
    const text = (question ?? el('asst-question').value).trim();
    if (!text || busy || setupRequested) return;
    if (!currentId && ensureSession()) session = readSession(currentId);
    previewChat(text, {keepDraft: question !== undefined});
  }

  function chatApproval(question, {choice, insightSelection, retryIndex, pendingIndex}) {
    const config = readSnapshot();
    if (!config.canUseLocal || config.runningSession || !currentId || typeof config.policyRevision !== 'string' ||
        config.policyRevision !== composerPolicyRevision) return null;
    const current = readSession(currentId);
    if (!current || typeof current.sessionRevision !== 'string' || current.id !== session?.id ||
        current.sessionRevision !== session.sessionRevision) return null;
    const turns = current.turns || [];
    if (choice) {
      const source = turns[choice.index];
      if (choice.index !== turns.length - 1 || source?.question !== question || source.choice?.field !== choice.field ||
          !source.choice.candidates?.includes(choice.value)) return null;
    }
    if (insightSelection) {
      const {turnIndex, cardIndex, sectionIndex, rowIndex, action} = insightSelection;
      const source = turns[turnIndex];
      const card = source?.cards?.[cardIndex];
      const row = card?.sections?.[sectionIndex]?.rows?.[rowIndex];
      if (!selectableCategory(source, card, row) || question !== insightQuestions[action]) return null;
    }
    if (retryIndex !== undefined) {
      const turn = turns[retryIndex];
      if (!config.canUseChatModel || retryIndex !== turns.length - 1 || turn?.question !== question ||
          turn.state !== 'failed' || turn.errorDetail !== 'ChatUnavailable' || turn.retryable !== true) return null;
    }
    if (pendingIndex !== undefined && (pendingIndex !== turns.length - 1 ||
        turns[pendingIndex]?.pendingAction?.question !== question)) return null;
    return {sessionId: currentId, question, policyRevision: config.policyRevision, sessionRevision: current.sessionRevision,
      ...(choice ? {choiceIndex: choice.index} : {}), ...(insightSelection ? {insightSelection} : {}),
      ...(retryIndex !== undefined ? {retryIndex} : {})};
  }

  function previewChat(question, action = {}) {
    if (busy || setupRequested || !question) return;
    if (question.length > 500) return notify('问题请控制在 500 字以内');
    const payload = chatApproval(question, action);
    if (!payload) {
      busy = !!snapshot?.runningSession;
      session = currentId ? readSession(currentId) : null;
      draw();
      return notify('助手设置或当前对话已变化，请重试');
    }
    const {choice, insightSelection, retryIndex, pendingIndex, keepDraft} = action;
    const approval = JSON.stringify(payload);
    const result = JSON.parse(choice ? bridge.assistantChoose(approval, choice.field, choice.value)
      : bridge.assistantAsk(approval, question));
    if (result.ok === false) return notify(result.error || '发送失败');
    const input = el('asst-question');
    if (!keepDraft && !choice && !insightSelection && retryIndex === undefined && pendingIndex === undefined &&
        input.value.trim() === question) input.value = '';
    busy = true;
    session = readSession(currentId);
    drawLog();
    drawComposer();
    scrollLatest();
    pollDeadline = Date.now() + 90_000;
    startPolling();
  }

  function stop() {
    bridge.assistantCancel();
    busy = false;
    readSnapshot();
    session = currentId ? readSession(currentId) : null;
    drawLog();
    drawComposer();
  }

  function newSession() {
    const created = JSON.parse(bridge.assistantNew());
    if (!created.ok) return;
    if (busy) stop();
    currentId = created.session.id;
    renderedTurns = 0;
    session = readSession(currentId);
    readSnapshot();
    draw();
    closeHistory();
  }

  /** 给当前会话改名；自动标题只取首句，长对话后很难认，允许用户自己起名。 */
  function renameSession() {
    if (!currentId) return;
    const current = (snapshot.sessions || []).find((item) => item.id === currentId);
    const title = String(current?.title || '').slice(0, 24);
    showSheet('重命名对话', `<input id="asst-rename-input" class="month-input" type="text" maxlength="24"
        value="${escapeHtml(title)}" placeholder="给这段对话起个名字" />
      <div class="sheet-actions">
        <button type="button" onclick="closeSheet()">取消</button>
        <button type="button" class="primary" id="asst-rename-confirm">保存</button>
      </div>`);
    const input = el('asst-rename-input');
    input.focus();
    input.select();
    const save = () => {
      const value = input.value.trim();
      if (!value) {
        notify('请输入标题');
        return;
      }
      const result = JSON.parse(bridge.assistantRename(currentId, value));
      if (result.ok === false) {
        notify(result.error || '改名失败');
        return;
      }
      closeSheet();
      readSnapshot();
      session = readSession(currentId);
      drawList();
      notify('已重命名');
    };
    el('asst-rename-confirm').onclick = save;
    input.onkeydown = (event) => {
      // 中文输入法回车用于选词，不能当成提交。
      if (event.key === 'Enter' && !event.isComposing) {
        event.preventDefault();
        save();
      }
    };
  }

  function removeSession() {
    if (!currentId) return;
    // WebView 默认不弹 confirm()，直接返回 false 会让删除永远不执行，改用应用内确认层。
    showSheet('删除这个会话？', `<p class="sheet-copy">历史卡片会一起删除。</p>
      <div class="sheet-actions">
        <button type="button" onclick="closeSheet()">取消</button>
        <button type="button" class="primary" id="asst-remove-confirm">删除</button>
      </div>`);
    el('asst-remove-confirm').onclick = () => {
      closeSheet();
      if (busy) stop();
      bridge.assistantDelete(currentId);
      currentId = null;
      readSnapshot();
      ensureSession();
      session = currentId ? readSession(currentId) : null;
      draw();
      closeHistory();
    };
  }

  /** 跳转统计页并按卡片实际区间重算，方便核对来源记录。 */
  function openDetail(detail) {
    if (!detail || !detail.from || !detail.through) return;
    if (typeof statsType !== 'undefined' && detail.direction) {
      statsType = detail.direction === 'INCOME' ? 'income' : 'expense';
    }
    go('stats');
    StatisticsPeriod.setCustom(detail.from, detail.through);
  }

  /** 抽屉打开前重读一次列表，避免显示过期会话。 */
  function openHistory() {
    readSnapshot();
    drawList();
    const dialog = el('asst-history');
    if (dialog && !dialog.open) dialog.showModal();
  }

  function closeHistory() {
    const dialog = el('asst-history');
    if (dialog && dialog.open) dialog.close();
  }

  function bind() {
    el('asst-settings').onclick = () => {
      setupRequested = !setupRequested;
      readSnapshot();
      draw();
    };
    el('asst-send').onclick = () => send();
    el('asst-stop').onclick = stop;
    el('asst-new').onclick = newSession;
    el('asst-rename').onclick = renameSession;
    el('asst-remove').onclick = removeSession;
    el('asst-history-open').onclick = openHistory;
    el('asst-history-close').onclick = closeHistory;
    // 点遮罩关抽屉：dialog 自身是唯一的 backdrop 命中目标。
    el('asst-history').addEventListener('click', (event) => {
      if (event.target === event.currentTarget) closeHistory();
    });
    el('asst-question').addEventListener('keydown', (event) => {
      if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
        event.preventDefault();
        send();
      }
    });
  }

  function escapeHtml(value) {
    return String(value ?? '').replace(/[&<>"']/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]));
  }

  return { open, close, bind, showSettings, showStatistics, refreshStatistics, statisticsContext };
})();
