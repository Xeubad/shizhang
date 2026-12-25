/* 拾账 · 高/中/进阶扩展功能统一前端控制器 */
const LedgerFeatures = (() => {
  const state = {
    categoryBudgets: { monthlyBudgetCents: 0, alertThreshold: 80, categories: {} },
    reimbursementSettlements: {},
    recurringBills: { dueCount: 0, monthlyFixedExpenseCents: 0, monthlyFixedIncomeCents: 0, rules: [] },
    quickTemplates: [],
    privacyLock: { enabled: false, useBiometric: true, hideInRecents: false, hasPin: false, biometricAvailable: false },
    batchMode: false,
    selectedIds: new Set(),
    reimburseTab: 'pending',
    quickParsing: false,
  };

  const el = (id) => document.getElementById(id);
  const esc = (v) => (typeof escapeText === 'function' ? escapeText(String(v ?? '')) : String(v ?? ''));
  const fmt = (cents) => (typeof money === 'function' ? money(cents) : (Number(cents || 0) / 100).toFixed(2));
  const toast = (msg) => { if (typeof notify === 'function') notify(msg); };
  const bridge = () => window.LedgerNative || null;

  function sync(snapshot) {
    if (!snapshot) return;
    if (snapshot.categoryBudgets) state.categoryBudgets = snapshot.categoryBudgets;
    if (snapshot.reimbursementSettlements) state.reimbursementSettlements = snapshot.reimbursementSettlements;
    if (snapshot.recurringBills) state.recurringBills = snapshot.recurringBills;
    if (Array.isArray(snapshot.quickTemplates)) state.quickTemplates = snapshot.quickTemplates;
    if (snapshot.privacyLock) state.privacyLock = snapshot.privacyLock;
    renderHomeChrome();
    renderSettingsIndicators(snapshot.cloudBackup);
    if (typeof manualOpen !== 'undefined' && manualOpen) renderManualTemplates();
    if (state.batchMode) syncBatchUI();
  }

  function currentMonthCategorySpent() {
    const map = new Map();
    const summaryCats = typeof ledgerView !== 'undefined' && ledgerView?.summary?.categories;
    if (Array.isArray(summaryCats)) {
      for (const row of summaryCats) {
        if (row.direction === 'EXPENSE') map.set(row.name, Number(row.amount || 0));
      }
      return map;
    }
    if (typeof records !== 'undefined' && Array.isArray(records)) {
      for (const r of records) {
        if (r.state !== 'POSTED' || r.direction !== 'EXPENSE') continue;
        if (typeof month !== 'undefined' && typeof localMonth === 'function' && localMonth(r.occurredAt) !== month) continue;
        const parent = String(r.category || '其他').split('/')[0];
        map.set(parent, (map.get(parent) || 0) + Number(r.amountCents || 0));
      }
    }
    return map;
  }

  function pendingReimbursementRecords() {
    const list = (typeof records !== 'undefined' && Array.isArray(records) ? records : [])
      .filter((r) => r.state === 'POSTED' && r.requiresReimbursement);
    return {
      pending: list.filter((r) => !state.reimbursementSettlements[r.uid]),
      settled: list.filter((r) => !!state.reimbursementSettlements[r.uid]),
    };
  }

  function renderHomeChrome() {
    const tools = el('ledger-quick-tools');
    if (tools) {
      const { pending } = pendingReimbursementRecords();
      const due = Number(state.recurringBills?.dueCount || 0);
      tools.innerHTML = `
        <button type="button" class="lf-tool-btn" id="lf-open-reimburse">
          <i class="fa-solid fa-file-invoice-dollar" aria-hidden="true"></i>
          <span>报销台账</span>
          ${pending.length ? `<span class="lf-tool-badge">${pending.length}</span>` : ''}
        </button>
        <button type="button" class="lf-tool-btn" id="lf-open-recurring">
          <i class="fa-solid fa-calendar-check" aria-hidden="true"></i>
          <span>周期账单</span>
          ${due ? `<span class="lf-tool-badge">${due}</span>` : ''}
        </button>
        <button type="button" class="lf-tool-btn" id="lf-open-quick-ai">
          <i class="fa-solid fa-wand-magic-sparkles" aria-hidden="true"></i>
          <span>一句话快记</span>
        </button>`;
      el('lf-open-reimburse').onclick = openReimbursements;
      el('lf-open-recurring').onclick = openRecurringBills;
      el('lf-open-quick-ai').onclick = openQuickAiEntry;
    }

    const alerts = el('ledger-alerts');
    if (!alerts) return;
    const pills = [];
    const due = Number(state.recurringBills?.dueCount || 0);
    if (due > 0) {
      pills.push(`<button type="button" class="lf-alert-pill is-warn" data-lf-alert="recurring">
        <span><i class="fa-solid fa-bell" aria-hidden="true"></i>有 ${due} 笔周期账单已到期，点击一键入账</span>
        <i class="fa-solid fa-chevron-right" aria-hidden="true"></i>
      </button>`);
    }
    const limits = state.categoryBudgets?.categories || {};
    const threshold = Number(state.categoryBudgets?.alertThreshold || 80);
    const spent = currentMonthCategorySpent();
    const warnings = [];
    for (const [cat, limitCents] of Object.entries(limits)) {
      const used = spent.get(cat) || 0;
      const pct = limitCents > 0 ? Math.round((used / limitCents) * 100) : 0;
      if (pct >= threshold) warnings.push({ cat, used, limitCents, pct, over: used > limitCents });
    }
    warnings.sort((a, b) => b.pct - a.pct);
    if (warnings.length) {
      const top = warnings[0];
      const msg = top.over
        ? `分类预算预警：「${top.cat}」已超 ¥${fmt(top.used - top.limitCents)}${warnings.length > 1 ? ` 等 ${warnings.length} 项` : ''}`
        : `分类预算提醒：「${top.cat}」已用 ${top.pct}%${warnings.length > 1 ? ` 等 ${warnings.length} 项` : ''}`;
      pills.push(`<button type="button" class="lf-alert-pill ${top.over ? 'is-danger' : 'is-warn'}" data-lf-alert="budget">
        <span><i class="fa-solid fa-triangle-exclamation" aria-hidden="true"></i>${esc(msg)}</span>
        <i class="fa-solid fa-chevron-right" aria-hidden="true"></i>
      </button>`);
    }
    alerts.innerHTML = pills.join('');
    alerts.querySelectorAll('[data-lf-alert="recurring"]').forEach((b) => (b.onclick = openRecurringBills));
    alerts.querySelectorAll('[data-lf-alert="budget"]').forEach((b) => (b.onclick = () => MonthlyBudget.edit()));
  }

  function renderSettingsIndicators(cb) {
    const lockState = el('privacy-lock-entry-state');
    if (lockState) {
      const lock = state.privacyLock || {};
      lockState.textContent = lock.enabled ? '已开启' : (lock.hideInRecents ? '仅后台遮罩' : '未开启');
    }
    const backupBtn = el('backup');
    if (backupBtn && cb) {
      let badge = backupBtn.querySelector('.lf-stale-hint');
      if (cb.staleBackup && cb.remindDays > 0) {
        if (!badge) {
          badge = document.createElement('span');
          badge.className = 'entry-state lf-stale-hint';
          backupBtn.querySelector('.chevron')?.before(badge);
        }
        badge.textContent = cb.daysSinceBackup >= 0 ? `${cb.daysSinceBackup} 天未备份` : '尚未云备份';
      } else if (badge) {
        badge.remove();
      }
    }
  }

  /* ==================== 1.1 分类预算与预警 ==================== */
  function renderCategoryBudgetsHtml() {
    const limits = state.categoryBudgets?.categories || {};
    const threshold = Number(state.categoryBudgets?.alertThreshold || 80);
    const spent = currentMonthCategorySpent();
    const cats = typeof categoryGroups === 'function' ? categoryGroups('expense').map((g) => g.name) : ['餐饮', '交通', '购物', '住房', '娱乐', '医疗', '其他'];
    const entries = Object.entries(limits);
    const rows = entries.length
      ? entries.map(([cat, limitCents]) => {
          const used = spent.get(cat) || 0;
          const pct = limitCents > 0 ? Math.round((used / limitCents) * 100) : 0;
          const over = used > limitCents;
          const warn = !over && pct >= threshold;
          return `<div class="lf-cb-item">
            <div class="lf-cb-top">
              <b>${esc(cat)}</b>
              <span class="${over ? 'is-over' : warn ? 'is-warn' : ''}">¥${fmt(used)} / ¥${fmt(limitCents)}（${pct}%）</span>
            </div>
            <div class="lf-cb-track"><i class="${over ? 'is-over' : ''}" style="width:${Math.min(100, pct)}%"></i></div>
            <button type="button" class="lf-cb-del" data-cb-remove="${esc(cat)}">移除此分类预算</button>
          </div>`;
        }).join('')
      : '<p class="sheet-copy" style="margin:0">暂未设置分类预算，可在下方按分类添加月度限额。</p>';
    return `
      <div class="lf-cat-budgets">
        <div class="lf-subhead"><h3>分类月预算与预警</h3></div>
        <div class="lf-threshold-row">
          <span>预警提醒线</span>
          <div class="lf-threshold-pills">
            ${[70, 80, 90].map((p) => `<button type="button" data-cb-threshold="${p}" class="${threshold === p ? 'is-active' : ''}">${p}%</button>`).join('')}
          </div>
        </div>
        <div class="lf-sheet-stack">${rows}</div>
        <div class="lf-inline-form">
          <select id="lf-cb-category" aria-label="选择分类">${cats.map((c) => `<option value="${esc(c)}">${esc(c)}</option>`).join('')}</select>
          <input id="lf-cb-amount" type="text" inputmode="decimal" placeholder="月限额(元)" aria-label="分类预算金额"/>
          <button type="button" id="lf-cb-add">保存</button>
        </div>
      </div>`;
  }

  function bindCategoryBudgets() {
    document.querySelectorAll('[data-cb-threshold]').forEach((btn) => {
      btn.onclick = () => {
        const pct = Number(btn.dataset.cbThreshold);
        if (!bridge()?.setBudgetAlertThreshold) return toast('请在 Android 应用中设置');
        const res = JSON.parse(bridge().setBudgetAlertThreshold(pct));
        if (!res.ok) return toast(res.error || '保存失败');
        state.categoryBudgets.alertThreshold = res.alertThreshold;
        refresh();
        MonthlyBudget.edit();
        toast(`已设置预算预警线为 ${pct}%`);
      };
    });
    document.querySelectorAll('[data-cb-remove]').forEach((btn) => {
      btn.onclick = () => {
        if (!bridge()?.setCategoryBudget) return toast('请在 Android 应用中设置');
        const cat = btn.dataset.cbRemove;
        const res = JSON.parse(bridge().setCategoryBudget(cat, ''));
        if (!res.ok) return toast(res.error || '移除失败');
        state.categoryBudgets = res.categoryBudgets;
        refresh();
        MonthlyBudget.edit();
        toast(`已移除「${cat}」预算`);
      };
    });
    const addBtn = el('lf-cb-add');
    if (addBtn) {
      addBtn.onclick = () => {
        const cat = el('lf-cb-category')?.value || '';
        const amount = el('lf-cb-amount')?.value.trim() || '';
        if (!/^\d+(\.\d{1,2})?$/.test(amount) || Number(amount) <= 0) return toast('请输入有效的正数金额');
        if (!bridge()?.setCategoryBudget) return toast('请在 Android 应用中设置');
        const res = JSON.parse(bridge().setCategoryBudget(cat, amount));
        if (!res.ok) return toast(res.error || '保存失败');
        state.categoryBudgets = res.categoryBudgets;
        refresh();
        MonthlyBudget.edit();
        toast(`已保存「${cat}」月预算`);
      };
    }
  }

  /* ==================== 1.2 报销闭环台账 ==================== */
  function openReimbursements(tab) {
    if (tab) state.reimburseTab = tab;
    const { pending, settled } = pendingReimbursementRecords();
    const pendingSum = pending.reduce((s, r) => s + Number(r.amountCents || 0), 0);
    const settledSum = settled.reduce((s, r) => s + Number(r.amountCents || 0), 0);
    const list = state.reimburseTab === 'settled' ? settled : pending;
    const rowsHtml = list.length
      ? list.map((r) => {
          const info = state.reimbursementSettlements[r.uid];
          const settledMeta = info
            ? `已核销 · ${localTime(info.settledAt).slice(0, 10)}${info.note ? ' · ' + esc(info.note) : ''}`
            : `${localTime(r.occurredAt).slice(0, 10)} · ${esc(r.category)}`;
          return `<div class="lf-row-card">
            <div class="lf-row-top">
              <div class="lf-row-main">
                <div class="lf-row-copy">
                  <b>${esc(r.merchant || r.category || '未命名账单')}</b>
                  <small>${settledMeta}</small>
                </div>
              </div>
              <span class="lf-row-amt">¥${fmt(r.amountCents)}</span>
            </div>
            <div class="lf-row-actions">
              ${state.reimburseTab === 'pending'
                ? `<button type="button" class="is-primary" data-reimb-settle="${esc(r.uid)}">标记已报销</button>`
                : `<button type="button" data-reimb-unsettle="${esc(r.uid)}">撤回待报销</button>`}
              <button type="button" data-reimb-open="${r.id}">查看账单</button>
            </div>
          </div>`;
        }).join('')
      : `<p class="empty-state">${state.reimburseTab === 'pending' ? '当前没有待报销账单' : '还没有已核销记录'}</p>`;

    showSheet('报销台账', `
      <div class="lf-sheet-stack">
        <div class="lf-kpi-grid">
          <div class="lf-kpi-card is-highlight"><span>待报销总额</span><b>¥${fmt(pendingSum)}</b><small>${pending.length} 笔待核销</small></div>
          <div class="lf-kpi-card"><span>已报销核销</span><b>¥${fmt(settledSum)}</b><small>${settled.length} 笔已闭环</small></div>
        </div>
        <div class="lf-tabs">
          <button type="button" data-reimb-tab="pending" class="${state.reimburseTab === 'pending' ? 'is-active' : ''}">待报销 (${pending.length})</button>
          <button type="button" data-reimb-tab="settled" class="${state.reimburseTab === 'settled' ? 'is-active' : ''}">已报销 (${settled.length})</button>
        </div>
        ${state.reimburseTab === 'pending' && pending.length > 1
          ? `<button type="button" class="primary" id="lf-reimb-settle-all">一键全部核销为已报销（¥${fmt(pendingSum)}）</button>` : ''}
        <div class="lf-sheet-stack">${rowsHtml}</div>
      </div>`, { panel: true, full: true, subtitle: '待报销与已报销核销闭环管理' });

    document.querySelectorAll('[data-reimb-tab]').forEach((b) => (b.onclick = () => openReimbursements(b.dataset.reimbTab)));
    document.querySelectorAll('[data-reimb-settle]').forEach((b) => (b.onclick = () => submitReimbursement([b.dataset.reimbSettle], true)));
    document.querySelectorAll('[data-reimb-unsettle]').forEach((b) => (b.onclick = () => submitReimbursement([b.dataset.reimbUnsettle], false)));
    document.querySelectorAll('[data-reimb-open]').forEach((b) => (b.onclick = () => { closeSheet(false); openRecord(Number(b.dataset.reimbOpen)); }));
    if (el('lf-reimb-settle-all')) {
      el('lf-reimb-settle-all').onclick = () => submitReimbursement(pending.map((r) => r.uid), true, '批量核销');
    }
  }

  function submitReimbursement(uids, settled, note = '') {
    if (!bridge()?.settleReimbursements) return toast('请在 Android 应用中操作');
    const res = JSON.parse(bridge().settleReimbursements(JSON.stringify({ uids, settled, note })));
    if (!res.ok) return toast(res.error || '操作失败');
    state.reimbursementSettlements = res.reimbursementSettlements || {};
    refresh();
    openReimbursements();
    toast(settled ? `已核销 ${res.count} 笔报销` : `已撤回 ${res.count} 笔至待报销`);
  }

  /* ==================== 1.3 账单批量多选编辑 ==================== */
  function isBatchMode() { return state.batchMode; }

  function toggleBatchMode(force) {
    const next = typeof force === 'boolean' ? force : !state.batchMode;
    state.batchMode = next;
    state.selectedIds.clear();
    el('ledger')?.classList.toggle('is-batch-mode', next);
    syncBatchUI();
  }

  function toggleRecordSelection(id) {
    if (!state.batchMode) return false;
    const selected = state.selectedIds.has(id);
    if (selected) state.selectedIds.delete(id);
    else state.selectedIds.add(id);
    const node = document.querySelector(`#entries [data-record="${id}"]`);
    if (node) node.classList.toggle('is-batch-selected', !selected);
    updateBatchSummary();
    return true;
  }

  function updateBatchSummary() {
    const dock = el('ledger-batch-dock');
    const count = state.selectedIds.size;
    let sum = 0;
    if (count && typeof records !== 'undefined') {
      for (let i = 0; i < records.length; i += 1) {
        const r = records[i];
        if (state.selectedIds.has(r.id)) sum += Number(r.amountCents || 0);
      }
    }
    const label = el('lf-batch-count');
    if (label) label.textContent = count ? `已选 ${count} 笔 · ¥${fmt(sum)}` : '点击下方账单进行多选';
    if (dock) dock.querySelectorAll('button').forEach((btn) => (btn.disabled = count === 0));
  }

  function syncBatchUI() {
    const bar = el('ledger-batch-bar');
    const dock = el('ledger-batch-dock');
    const toggleBtn = el('batch-select-toggle');
    if (toggleBtn) toggleBtn.setAttribute('aria-pressed', String(state.batchMode));
    if (!bar || !dock) return;
    bar.hidden = !state.batchMode;
    dock.hidden = !state.batchMode;
    if (!state.batchMode) {
      document.querySelectorAll('#entries .is-batch-selected').forEach((node) => node.classList.remove('is-batch-selected'));
      return;
    }
    document.querySelectorAll('#entries [data-record]').forEach((node) => {
      const id = Number(node.dataset.record);
      node.classList.toggle('is-batch-selected', state.selectedIds.has(id));
    });
    updateBatchSummary();
  }

  function selectAllVisible() {
    document.querySelectorAll('#entries [data-record]').forEach((node) => {
      const id = Number(node.dataset.record);
      if (id > 0) state.selectedIds.add(id);
    });
    syncBatchUI();
  }

  function runBatchAction(kind) {
    const ids = [...state.selectedIds];
    if (!ids.length) return toast('请先选择账单');
    if (!bridge()?.batchUpdateRecords) return toast('请在 Android 应用中批量操作');
    if (kind === 'delete') {
      showSheet('批量删除账单？', `
        <p class="sheet-copy">将删除已选中的 ${ids.length} 笔账单，确认继续？</p>
        <div class="sheet-actions">
          <button type="button" onclick="closeSheet()">取消</button>
          <button type="button" class="danger" id="lf-batch-confirm">确认删除</button>
        </div>`);
      el('lf-batch-confirm').onclick = () => executeBatch({ action: 'delete', ids }, '已批量删除');
      return;
    }
    if (kind === 'category') {
      const type = (typeof filter !== 'undefined' && filter === 'income') ? 'income' : 'expense';
      const dir = type === 'income' ? 'INCOME' : 'EXPENSE';
      const paths = typeof categoryGroups === 'function'
        ? categoryGroups(type).flatMap((g) => [g.name, ...g.children.map((c) => `${g.name}/${c}`)])
        : ['餐饮', '交通', '购物', '其他'];
      showSheet('批量修改分类', `
        <div class="lf-sheet-stack">
          <p class="sheet-copy">为选中的 ${ids.length} 笔账单统一修改分类：</p>
          <select id="lf-batch-cat">${paths.map((p) => `<option value="${esc(p)}">${esc(p)}</option>`).join('')}</select>
          <div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button><button type="button" class="primary" id="lf-batch-confirm">应用分类</button></div>
        </div>`);
      el('lf-batch-confirm').onclick = () => executeBatch({ action: 'category', ids, direction: dir, category: el('lf-batch-cat').value }, '已批量更新分类');
      return;
    }
    if (kind === 'account') {
      const accs = typeof accounts !== 'undefined' && Array.isArray(accounts) ? accounts : [];
      showSheet('批量关联账户', `
        <div class="lf-sheet-stack">
          <p class="sheet-copy">为选中的 ${ids.length} 笔账单补齐或更改归属账户：</p>
          <select id="lf-batch-acc">
            <option value="">不关联账户</option>
            ${accs.map((a) => `<option value="${esc(a.uid)}">${esc(a.name)}</option>`).join('')}
          </select>
          <div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button><button type="button" class="primary" id="lf-batch-confirm">应用账户</button></div>
        </div>`);
      el('lf-batch-confirm').onclick = () => executeBatch({ action: 'account', ids, accountUid: el('lf-batch-acc').value }, '已批量更新账户');
      return;
    }
    if (kind === 'reimbursement') {
      showSheet('批量设置报销状态', `
        <div class="lf-sheet-stack">
          <p class="sheet-copy">将选中的 ${ids.length} 笔账单标记为：</p>
          <div class="sheet-actions">
            <button type="button" id="lf-batch-reimb-no">无需报销</button>
            <button type="button" class="primary" id="lf-batch-reimb-yes">需要报销</button>
          </div>
        </div>`);
      el('lf-batch-reimb-yes').onclick = () => executeBatch({ action: 'reimbursement', ids, requiresReimbursement: true }, '已批量标为需要报销');
      el('lf-batch-reimb-no').onclick = () => executeBatch({ action: 'reimbursement', ids, requiresReimbursement: false }, '已批量标为无需报销');
    }
  }

  function executeBatch(payload, successPrefix) {
    const res = JSON.parse(bridge().batchUpdateRecords(JSON.stringify(payload)));
    if (!res.ok) return toast(res.error || '批量操作失败');
    closeSheet();
    toggleBatchMode(false);
    viewKey = '';
    refresh();
    toast(`${successPrefix} ${res.updated} 笔`);
  }

  /* ==================== 1.4 周期账单 / 固定订阅 ==================== */
  function cycleLabel(rule) {
    if (rule.cycle === 'WEEKLY') return `每周${'一二三四五六日'[Math.max(0, (rule.dayOfWeek || 1) - 1)]}`;
    if (rule.cycle === 'YEARLY') return `每年 ${rule.monthOfYear} 月 ${rule.dayOfMonth} 日`;
    return `每月 ${rule.dayOfMonth} 日`;
  }

  function openRecurringBills() {
    const rb = state.recurringBills || { dueCount: 0, monthlyFixedExpenseCents: 0, rules: [] };
    const rules = rb.rules || [];
    const accs = typeof accounts !== 'undefined' && Array.isArray(accounts) ? accounts : [];
    const expCats = typeof categoryGroups === 'function' ? categoryGroups('expense').map((g) => g.name) : ['住房', '餐饮', '娱乐', '其他'];
    const rowsHtml = rules.length
      ? rules.map((r) => `
          <div class="lf-row-card${r.due ? ' is-due' : ''}">
            <div class="lf-row-top">
              <div class="lf-row-copy">
                <b>${esc(r.title)}${r.due ? ' · 已到期' : ''}</b>
                <small>${cycleLabel(r)} · ${r.direction === 'INCOME' ? '收入' : '支出'} · ${esc(r.category)}${r.enabled ? '' : ' · 已暂停'}</small>
              </div>
              <span class="lf-row-amt">${r.direction === 'INCOME' ? '+' : '−'}¥${fmt(r.amountCents)}</span>
            </div>
            <div class="lf-row-actions">
              <button type="button" class="is-primary" data-rec-post="${esc(r.id)}">${r.due ? '到期入账' : '立即入账一笔'}</button>
              <button type="button" data-rec-toggle="${esc(r.id)}">${r.enabled ? '暂停' : '启用'}</button>
              <button type="button" class="is-danger" data-rec-del="${esc(r.id)}">删除</button>
            </div>
          </div>`).join('')
      : '<p class="empty-state">还没有周期账单或订阅规则，可在下方添加房租、会员、宽带或工资。</p>';

    showSheet('周期账单与固定订阅', `
      <div class="lf-sheet-stack">
        <div class="lf-kpi-grid">
          <div class="lf-kpi-card is-highlight"><span>月均固定支出</span><b>¥${fmt(rb.monthlyFixedExpenseCents || 0)}</b><small>按周期自动折算</small></div>
          <div class="lf-kpi-card"><span>当前到期提醒</span><b>${rb.dueCount || 0} 笔</b><small>共 ${rules.length} 条规则</small></div>
        </div>
        <div class="lf-sheet-stack">${rowsHtml}</div>
        <div class="lf-row-card">
          <div class="lf-subhead"><h3>新增周期规则</h3></div>
          <div class="lf-form-grid">
            <label class="is-full">名称<input id="lf-rec-title" placeholder="例如 房租 / iCloud 会员 / 工资"/></label>
            <label>收支方向<select id="lf-rec-dir"><option value="EXPENSE">支出</option><option value="INCOME">收入</option></select></label>
            <label>金额（元）<input id="lf-rec-amount" type="text" inputmode="decimal" placeholder="0.00"/></label>
            <label>周期<select id="lf-rec-cycle"><option value="MONTHLY">每月</option><option value="WEEKLY">每周</option><option value="YEARLY">每年</option></select></label>
            <label>扣款日(1-31)<input id="lf-rec-day" type="number" min="1" max="31" value="1"/></label>
            <label>分类<select id="lf-rec-cat">${expCats.map((c) => `<option value="${esc(c)}">${esc(c)}</option>`).join('')}<option value="工资">工资</option><option value="其他收益">其他收益</option></select></label>
            <label>账户<select id="lf-rec-acc"><option value="">不指定</option>${accs.map((a) => `<option value="${esc(a.uid)}">${esc(a.name)}</option>`).join('')}</select></label>
            <button type="button" class="primary is-full" id="lf-rec-save">添加周期账单</button>
          </div>
        </div>
      </div>`, { panel: true, full: true, subtitle: '房租、会员订阅与固定工资自动提醒' });

    document.querySelectorAll('[data-rec-post]').forEach((b) => {
      b.onclick = () => {
        if (!bridge()?.postRecurringBill) return toast('请在 Android 应用中操作');
        const res = JSON.parse(bridge().postRecurringBill(b.dataset.recPost));
        if (!res.ok) return toast(res.error || '入账失败');
        state.recurringBills = res.recurringBills;
        viewKey = '';
        refresh();
        openRecurringBills();
        toast('已按周期规则生成一笔账单');
      };
    });
    document.querySelectorAll('[data-rec-toggle]').forEach((b) => {
      b.onclick = () => {
        const rule = rules.find((item) => item.id === b.dataset.recToggle);
        if (!rule || !bridge()?.saveRecurringBill) return;
        const res = JSON.parse(bridge().saveRecurringBill(JSON.stringify({ ...rule, enabled: !rule.enabled })));
        if (!res.ok) return toast(res.error || '操作失败');
        state.recurringBills = res.recurringBills;
        refresh();
        openRecurringBills();
      };
    });
    document.querySelectorAll('[data-rec-del]').forEach((b) => {
      b.onclick = () => {
        if (!bridge()?.deleteRecurringBill) return;
        const res = JSON.parse(bridge().deleteRecurringBill(b.dataset.recDel));
        if (!res.ok) return toast(res.error || '删除失败');
        state.recurringBills = res.recurringBills;
        refresh();
        openRecurringBills();
        toast('已删除周期规则');
      };
    });
    el('lf-rec-save').onclick = () => {
      const title = el('lf-rec-title').value.trim();
      const amountStr = el('lf-rec-amount').value.trim();
      if (!title) return toast('请填写名称');
      if (!/^\d+(\.\d{1,2})?$/.test(amountStr) || Number(amountStr) <= 0) return toast('请输入有效金额');
      const parts = amountStr.split('.');
      const amountCents = Number(parts[0]) * 100 + Number((parts[1] || '').padEnd(2, '0'));
      const cycle = el('lf-rec-cycle').value;
      const dayVal = Math.max(1, Math.min(31, Number(el('lf-rec-day').value || 1)));
      if (!bridge()?.saveRecurringBill) return toast('请在 Android 应用中保存');
      const res = JSON.parse(bridge().saveRecurringBill(JSON.stringify({
        title,
        direction: el('lf-rec-dir').value,
        amountCents,
        cycle,
        dayOfMonth: dayVal,
        dayOfWeek: Math.min(7, dayVal),
        monthOfYear: new Date().getMonth() + 1,
        category: el('lf-rec-cat').value,
        accountUid: el('lf-rec-acc').value,
        enabled: true,
      })));
      if (!res.ok) return toast(res.error || '保存失败');
      state.recurringBills = res.recurringBills;
      refresh();
      openRecurringBills();
      toast('已添加周期账单');
    };
  }

  /* ==================== 2.1 定时自动云备份与提醒 ==================== */
  function renderCloudScheduleHtml(cb) {
    const schedule = cb?.autoSchedule || 'OFF';
    const wifiOnly = cb?.wifiOnly !== false;
    const remindDays = Number(cb?.remindDays ?? 7);
    const lastAuto = cb?.lastAutoResult
      ? `<p class="sheet-copy" style="margin:0">${esc(cb.lastAutoResult)}${cb.lastAutoAt ? ' · ' + localTime(cb.lastAutoAt).slice(5, 16).replace('T', ' ') : ''}</p>`
      : '';
    return `
      <div class="lf-cloud-schedule">
        <h3>定时自动备份与久未备份提醒</h3>
        <div class="lf-form-grid">
          <label>自动备份频率
            <select id="lf-cloud-schedule">
              <option value="OFF" ${schedule === 'OFF' ? 'selected' : ''}>关闭</option>
              <option value="DAILY" ${schedule === 'DAILY' ? 'selected' : ''}>每天自动备份</option>
              <option value="WEEKLY" ${schedule === 'WEEKLY' ? 'selected' : ''}>每周自动备份</option>
            </select>
          </label>
          <label>久未备份提醒
            <select id="lf-cloud-remind">
              <option value="0" ${remindDays === 0 ? 'selected' : ''}>关闭提醒</option>
              <option value="3" ${remindDays === 3 ? 'selected' : ''}>超过 3 天提醒</option>
              <option value="7" ${remindDays === 7 ? 'selected' : ''}>超过 7 天提醒</option>
              <option value="14" ${remindDays === 14 ? 'selected' : ''}>超过 14 天提醒</option>
              <option value="30" ${remindDays === 30 ? 'selected' : ''}>超过 30 天提醒</option>
            </select>
          </label>
        </div>
        <label class="lf-check-row"><input id="lf-cloud-wifi" type="checkbox" ${wifiOnly ? 'checked' : ''}/> 仅在 Wi-Fi 网络下执行自动备份</label>
        ${lastAuto}
        <button type="button" id="lf-cloud-schedule-save" class="primary">保存定时与提醒设置</button>
      </div>`;
  }

  function bindCloudSchedule() {
    const btn = el('lf-cloud-schedule-save');
    if (!btn) return;
    btn.onclick = () => {
      if (!bridge()?.saveCloudBackupSchedule) return toast('请在 Android 应用中设置');
      const res = JSON.parse(bridge().saveCloudBackupSchedule(JSON.stringify({
        autoSchedule: el('lf-cloud-schedule').value,
        wifiOnly: el('lf-cloud-wifi').checked,
        remindDays: Number(el('lf-cloud-remind').value || 0),
      })));
      if (!res.ok) return toast(res.error || '保存失败');
      refresh();
      toast('定时备份与提醒已保存');
    };
  }

  /* ==================== 2.2 高频记账模板 ==================== */
  function renderManualTemplates() {
    const bar = el('manual-quick-bar');
    if (!bar) return;
    const list = state.quickTemplates || [];
    bar.innerHTML = `
      <button type="button" class="lf-tpl-chip is-ai" id="lf-manual-ai-btn"><i class="fa-solid fa-wand-magic-sparkles" aria-hidden="true"></i>一句话快记</button>
      ${list.map((t) => `<button type="button" class="lf-tpl-chip" data-tpl-id="${esc(t.id)}">
        <span>${esc(t.name || t.label || '')}</span>
        ${t.amountCents > 0 ? `<small>¥${fmt(t.amountCents)}</small>` : ''}
      </button>`).join('')}
      <button type="button" class="lf-tpl-chip is-manage" id="lf-manual-tpl-manage"><i class="fa-solid fa-sliders" aria-hidden="true"></i>管理模板</button>`;
    el('lf-manual-ai-btn').onclick = openQuickAiEntry;
    el('lf-manual-tpl-manage').onclick = openTemplateManager;
    bar.querySelectorAll('[data-tpl-id]').forEach((btn) => {
      btn.onclick = () => {
        const tpl = list.find((item) => item.id === btn.dataset.tplId);
        if (tpl) applyQuickDraftToManual(tpl);
      };
    });
  }

  function applyQuickDraftToManual(data) {
    const isIncome = String(data.direction || '').toUpperCase() === 'INCOME';
    if (typeof manualOpen !== 'undefined' && !manualOpen && typeof beginManual === 'function') {
      beginManual(true);
    }
    const targetTab = document.querySelector(`#manual-type button[data-type="${isIncome ? 'income' : 'expense'}"]`);
    if (targetTab) targetTab.click();
    if (data.amountCents > 0 && el('manual-amount')) {
      el('manual-amount').value = (Number(data.amountCents) / 100).toFixed(2).replace(/\.00$/, '');
    }
    if (el('manual-merchant')) {
      el('manual-merchant').value = data.merchant || '';
    }
    if (el('manual-note')) {
      const noteText = el('manual-merchant') ? (data.note || '') : (data.note || data.merchant || data.name || '');
      el('manual-note').value = noteText;
      if (el('manual-note-count')) el('manual-note-count').textContent = `${noteText.length}/500`;
    }
    if (data.category && typeof manualCategory !== 'undefined') {
      manualCategory = data.category;
      if (typeof drawCategories === 'function') drawCategories();
    }
    if (typeof syncManualSave === 'function') syncManualSave();
    toast(`已套用「${data.name || data.merchant || '快记'}」，核对后点保存入账`);
  }

  function openTemplateManager() {
    const list = state.quickTemplates || [];
    const expCats = typeof categoryGroups === 'function' ? categoryGroups('expense').map((g) => g.name) : ['餐饮', '交通', '购物', '其他'];
    showSheet('常用记账模板', `
      <div class="lf-sheet-stack">
        ${list.length ? list.map((t) => `<div class="lf-row-card">
          <div class="lf-row-top">
            <div class="lf-row-copy"><b>${esc(t.name)}</b><small>${t.direction === 'INCOME' ? '收入' : '支出'} · ${esc(t.category)}${t.note ? ' · ' + esc(t.note) : ''}</small></div>
            <span class="lf-row-amt">${t.amountCents > 0 ? '¥' + fmt(t.amountCents) : '不限额'}</span>
          </div>
          <div class="lf-row-actions">
            <button type="button" class="is-danger" data-tpl-del="${esc(t.id)}">删除</button>
          </div>
        </div>`).join('') : '<p class="empty-state">暂无模板，在下方新建一个吧。</p>'}
        <div class="lf-row-card">
          <div class="lf-subhead"><h3>添加常用模板</h3></div>
          <div class="lf-form-grid">
            <label>模板名称<input id="lf-tpl-name" placeholder="例如 早餐 / 咖啡"/></label>
            <label>默认金额(元)<input id="lf-tpl-amount" type="text" inputmode="decimal" placeholder="选填"/></label>
            <label>方向<select id="lf-tpl-dir"><option value="EXPENSE">支出</option><option value="INCOME">收入</option></select></label>
            <label>分类<select id="lf-tpl-cat">${expCats.map((c) => `<option value="${esc(c)}">${esc(c)}</option>`).join('')}<option value="工资">工资</option></select></label>
            <label class="is-full">默认备注<input id="lf-tpl-note" placeholder="选填"/></label>
            <button type="button" class="primary is-full" id="lf-tpl-save">保存模板</button>
          </div>
        </div>
      </div>`, { panel: true, full: true, subtitle: '在手记页一键套用常用消费' });

    document.querySelectorAll('[data-tpl-del]').forEach((b) => {
      b.onclick = () => {
        if (!bridge()?.deleteQuickTemplate) return;
        const res = JSON.parse(bridge().deleteQuickTemplate(b.dataset.tplDel));
        if (!res.ok) return toast(res.error || '删除失败');
        state.quickTemplates = res.quickTemplates || [];
        renderManualTemplates();
        openTemplateManager();
      };
    });
    el('lf-tpl-save').onclick = () => {
      const name = el('lf-tpl-name').value.trim();
      if (!name) return toast('请填写模板名称');
      const amt = el('lf-tpl-amount').value.trim();
      let amountCents = 0;
      if (amt) {
        if (!/^\d+(\.\d{1,2})?$/.test(amt)) return toast('金额格式无效');
        const p = amt.split('.');
        amountCents = Number(p[0]) * 100 + Number((p[1] || '').padEnd(2, '0'));
      }
      if (!bridge()?.saveQuickTemplate) return toast('请在 Android 应用中保存');
      const res = JSON.parse(bridge().saveQuickTemplate(JSON.stringify({
        name,
        direction: el('lf-tpl-dir').value,
        amountCents,
        category: el('lf-tpl-cat').value,
        note: el('lf-tpl-note').value.trim(),
      })));
      if (!res.ok) return toast(res.error || '保存失败');
      state.quickTemplates = res.quickTemplates || [];
      renderManualTemplates();
      openTemplateManager();
      toast('已保存模板');
    };
  }

  /* ==================== 2.4 应用隐私锁 ==================== */
  function openPrivacyLock() {
    const lock = state.privacyLock || {};
    showSheet('应用隐私锁', `
      <div class="lf-sheet-stack">
        <p class="sheet-copy" style="margin:0">开启后启动或切回后台超过 15 秒需验证身份，保护账本与资产余额隐私。</p>
        <div class="lf-row-card">
          <label class="lf-check-row"><input id="lf-lock-enabled" type="checkbox" ${lock.enabled ? 'checked' : ''}/> 开启应用隐私锁</label>
          <label class="lf-check-row"><input id="lf-lock-bio" type="checkbox" ${lock.useBiometric !== false ? 'checked' : ''} ${lock.biometricAvailable ? '' : 'disabled'}/> 优先使用指纹 / 面容 / 系统锁屏解锁${lock.biometricAvailable ? '' : '（当前设备未开启）'}</label>
          <label class="lf-check-row"><input id="lf-lock-recents" type="checkbox" ${lock.hideInRecents ? 'checked' : ''}/> 切后台时隐藏多任务预览与防截屏</label>
        </div>
        <div class="lf-row-card">
          <div class="lf-form-grid">
            <label class="is-full">${lock.hasPin ? '修改应用 PIN 码（留空保持原 PIN）' : '设置 4~6 位数字 PIN 码（备用解锁）'}
              <input id="lf-lock-pin" type="password" inputmode="numeric" maxlength="6" placeholder="输入 4~6 位数字"/>
            </label>
          </div>
        </div>
        <div class="sheet-actions">
          <button type="button" onclick="closeSheet()">取消</button>
          <button type="button" class="primary" id="lf-lock-save">保存隐私锁设置</button>
        </div>
      </div>`, { panel: true, subtitle: '生物识别、PIN 码与后台防窥遮罩' });

    el('lf-lock-save').onclick = () => {
      if (!bridge()?.savePrivacyLock) return toast('请在 Android 应用中设置');
      const res = JSON.parse(bridge().savePrivacyLock(JSON.stringify({
        enabled: el('lf-lock-enabled').checked,
        useBiometric: el('lf-lock-bio').checked,
        hideInRecents: el('lf-lock-recents').checked,
        pin: el('lf-lock-pin').value.trim(),
      })));
      if (!res.ok) return toast(res.error || '保存失败');
      state.privacyLock = res.privacyLock || state.privacyLock;
      refresh();
      closeSheet();
      toast('隐私锁设置已生效');
    };
  }

  /* ==================== 3.1 AI 费用估算与 Token 软上限 ==================== */
  let pricingDetailsOpen = false;
  function renderTokenExtras(usage) {
    const capBanner = el('ai-token-cap-banner');
    const pricingBox = el('ai-token-pricing-box');
    const u = usage || {};
    const pricing = u.pricing || { inputPer1M: 0, outputPer1M: 0, configured: false };
    const cost = u.estimatedCost || { todayYuan: 0, monthYuan: 0, totalYuan: 0 };
    const cap = Number(u.monthlyCap || 0);
    const monthTokens = Number(u.month?.tokens || 0);
    const syncing = Boolean(typeof visionAi !== 'undefined' && visionAi?.modelsDevSyncing);
    const syncMsg = (typeof visionAi !== 'undefined' && visionAi?.modelsDevMessage) || '';

    if (capBanner) {
      if (cap > 0) {
        const pct = Math.round((monthTokens / cap) * 100);
        capBanner.hidden = false;
        capBanner.classList.toggle('is-exceeded', !!u.capExceeded);
        capBanner.classList.toggle('is-warn', !u.capExceeded && !!u.capAlert);
        capBanner.innerHTML = `
          <div class="ai-cap-top">
            <span>${u.capExceeded ? '已超出本月 Token 软上限' : u.capAlert ? '接近本月 Token 软上限' : '本月 Token 限额进度'}</span>
            <span>${formatTokens(monthTokens)} / ${formatTokens(cap)}（${pct}%）</span>
          </div>
          <div class="lf-cb-track"><i class="${u.capExceeded ? 'is-over' : ''}" style="width:${Math.min(100, pct)}%"></i></div>`;
      } else {
        capBanner.hidden = true;
      }
    }

    if (pricingBox) {
      const costSummary = pricing.configured
        ? `估算花费：今日 ¥${cost.todayYuan.toFixed(4)} · 本月 ¥${cost.monthYuan.toFixed(4)} · 累计 ¥${cost.totalYuan.toFixed(4)}`
        : '配置模型单价与月度限额，自动估算人民币费用';
      const existing = pricingBox.querySelector('.ai-pricing-details');
      if (existing) pricingDetailsOpen = existing.open;
      if (syncing || syncMsg) pricingDetailsOpen = true;
      pricingBox.innerHTML = `
        <details class="ai-pricing-details"${pricingDetailsOpen ? ' open' : ''}>
          <summary>${costSummary}</summary>
          <div class="ai-pricing-form">
            <label>输入单价(元/百万)<input id="ai-price-in" type="number" step="0.01" min="0" value="${pricing.inputPer1M || ''}" placeholder="如 2.0"/></label>
            <label>输出单价(元/百万)<input id="ai-price-out" type="number" step="0.01" min="0" value="${pricing.outputPer1M || ''}" placeholder="如 8.0"/></label>
            <label class="is-full">月度 Token 提醒阈值（0 表示不限）<input id="ai-monthly-cap" type="number" min="0" step="10000" value="${cap || ''}" placeholder="例如 500000"/></label>
            <label class="lf-check-row is-full"><input id="ai-peak-offpeak" type="checkbox" ${pricing.peakOffPeakEnabled !== false ? 'checked' : ''}/> 启用 DeepSeek 峰谷计价（非高峰 5 折 · 当前：${pricing.isPeakNow ? '高峰基准价' : '低谷 5 折'}）</label>
            <button type="button" class="ai-pricing-save" id="ai-pricing-save">保存单价与提醒阈值</button>
            <button type="button" class="ai-pricing-save" id="ai-pricing-sync-modelsdev" ${syncing ? 'disabled' : ''} style="background:var(--soft);color:var(--accent);border:1px solid var(--line)">${syncing ? '正在从 models.dev 同步…' : '从 models.dev 同步当前模型单价'}</button>
            <p class="ai-inline-status is-full" id="ai-pricing-sync-status" role="status"${syncMsg ? '' : ' hidden'}>${esc(syncMsg)}</p>
          </div>
        </details>`;
      const detailsEl = pricingBox.querySelector('.ai-pricing-details');
      if (detailsEl) detailsEl.addEventListener('toggle', () => { pricingDetailsOpen = detailsEl.open; });
      el('ai-pricing-sync-modelsdev').onclick = () => {
        pricingDetailsOpen = true;
        const statusEl = el('ai-pricing-sync-status');
        if (!bridge()?.syncModelsDevPricing) {
          if (statusEl) { statusEl.hidden = false; statusEl.classList.add('is-error'); statusEl.textContent = '请在 Android 应用中同步'; }
          return toast('请在 Android 应用中同步');
        }
        const curModel = (el('vision-ai-model')?.value || (typeof visionAi !== 'undefined' ? visionAi?.model : '') || '').trim();
        if (!curModel) {
          const msg = '请先填写并保存模型名称后再同步价格';
          if (statusEl) { statusEl.hidden = false; statusEl.classList.add('is-error'); statusEl.textContent = msg; }
          return toast(msg);
        }
        const res = JSON.parse(bridge().syncModelsDevPricing());
        if (!res.ok) {
          const msg = res.error || '同步失败';
          if (statusEl) { statusEl.hidden = false; statusEl.classList.add('is-error'); statusEl.textContent = msg; }
          return toast(msg);
        }
        if (statusEl) { statusEl.hidden = false; statusEl.classList.remove('is-error'); statusEl.textContent = '正在从 models.dev 同步当前模型单价…'; }
        toast('正在从 models.dev 同步当前模型单价…');
      };
      el('ai-pricing-save').onclick = () => {
        pricingDetailsOpen = true;
        if (!bridge()?.saveAiTokenBudget) return toast('请在 Android 应用中保存');
        const res = JSON.parse(bridge().saveAiTokenBudget(JSON.stringify({
          inputPer1M: Number(el('ai-price-in').value || 0),
          outputPer1M: Number(el('ai-price-out').value || 0),
          monthlyCap: Math.max(0, Math.round(Number(el('ai-monthly-cap').value || 0))),
          peakOffPeakEnabled: el('ai-peak-offpeak') ? el('ai-peak-offpeak').checked : true,
        })));
        if (!res.ok) return toast(res.error || '保存失败');
        viewKey = '';
        refresh();
        if (typeof drawVisionAi === 'function') drawVisionAi();
        toast('已更新费用单价与月度阈值');
      };
    }
  }

  /* ==================== 3.2 一句话 AI 快记 ==================== */
  function openQuickAiEntry() {
    const aiReady = Boolean(typeof visionAi !== 'undefined' && visionAi?.enabled && visionAi?.model);
    showSheet('一句话快记', `
      <div class="lf-sheet-stack">
        <p class="sheet-copy" style="margin:0">${aiReady ? `当前将调用「${esc(visionAi.model)}」智能解析（支持输入法语音转文字），解析后可确认入账。` : '支持直接输入或使用输入法语音输入（未开启 AI 时将自动使用本地快速解析）。'}</p>
        <textarea id="lf-quick-ai-text" class="lf-ai-input" maxlength="300" placeholder="例如：午饭美团花了 28.5 微信付款，或打车去机场 65 需报销"></textarea>
        <div class="lf-ai-examples">
          <button type="button" data-quick-sample="午饭外卖花了 28.5">午饭外卖花了 28.5</button>
          <button type="button" data-quick-sample="打车去机场 65 元 需报销">打车去机场 65 元 需报销</button>
          <button type="button" data-quick-sample="收到工资 12000">收到工资 12000</button>
        </div>
        <p class="sheet-copy" id="lf-quick-ai-status" role="status" style="margin:0"></p>
        <div class="sheet-actions">
          <button type="button" onclick="closeSheet()">取消</button>
          <button type="button" class="primary" id="lf-quick-ai-run">智能解析并填单</button>
        </div>
      </div>`, { panel: true, subtitle: aiReady ? '复用我的 AI 模型' : '本地快速解析模式' });

    const input = el('lf-quick-ai-text');
    document.querySelectorAll('[data-quick-sample]').forEach((b) => {
      b.onclick = () => { input.value = b.dataset.quickSample; input.focus(); };
    });
    el('lf-quick-ai-run').onclick = () => {
      const sentence = input.value.trim();
      if (!sentence) return toast('请先输入一句话');
      if (!bridge()?.parseQuickEntry) return toast('请在 Android 应用中使用');
      state.quickParsing = true;
      el('lf-quick-ai-run').disabled = true;
      el('lf-quick-ai-status').textContent = aiReady ? 'AI 正在解析…' : '正在解析…';
      const res = JSON.parse(bridge().parseQuickEntry(sentence));
      if (!res.ok) {
        state.quickParsing = false;
        el('lf-quick-ai-run').disabled = false;
        el('lf-quick-ai-status').textContent = res.error || '解析失败';
      }
    };
  }

  function onQuickEntryParsed(raw) {
    state.quickParsing = false;
    const data = typeof raw === 'string' ? JSON.parse(raw) : raw;
    if (!data?.ok || !data.draft) {
      if (el('lf-quick-ai-run')) el('lf-quick-ai-run').disabled = false;
      if (el('lf-quick-ai-status')) el('lf-quick-ai-status').textContent = data?.error || '解析失败，请重试';
      return;
    }
    const d = data.draft;
    closeSheet(false);
    applyQuickDraftToManual({
      name: d.source === 'ai' ? 'AI 快记' : '本地快记',
      direction: d.direction,
      amountCents: d.amountCents,
      category: d.category,
      merchant: d.merchant,
      note: d.merchant && d.note && !d.note.includes(d.merchant) ? `${d.merchant} · ${d.note}` : (d.note || d.merchant),
    });
  }

  function init() {
    if (el('batch-select-toggle')) el('batch-select-toggle').onclick = () => toggleBatchMode();
    if (el('lf-batch-all')) el('lf-batch-all').onclick = selectAllVisible;
    if (el('lf-batch-cancel')) el('lf-batch-cancel').onclick = () => toggleBatchMode(false);
    document.querySelectorAll('#ledger-batch-dock [data-batch-action]').forEach((btn) => {
      btn.onclick = () => runBatchAction(btn.dataset.batchAction);
    });
    if (el('privacy-lock-entry')) el('privacy-lock-entry').onclick = openPrivacyLock;
    if (el('quick-ai-entry')) el('quick-ai-entry').onclick = openQuickAiEntry;
  }

  return {
    init,
    sync,
    isBatchMode,
    toggleBatchMode,
    toggleRecordSelection,
    syncBatchUI,
    renderCategoryBudgetsHtml,
    bindCategoryBudgets,
    openReimbursements,
    openRecurringBills,
    openPrivacyLock,
    openQuickAiEntry,
    onQuickEntryParsed,
    renderManualTemplates,
    renderCloudScheduleHtml,
    bindCloudSchedule,
    renderTokenExtras,
    isSettled: (uid) => Boolean(uid && state.reimbursementSettlements[uid]),
  };
})();
