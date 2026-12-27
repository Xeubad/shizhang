'use strict';
// 真实 Web 入口，桥、账本和解读响应全部在浏览器内合成。
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const entry = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

function installNative() {
  Date.now = () => new Date(2024, 2, 30, 12).getTime();
  const json = data => JSON.stringify({ok: true, ...data});
  const summary = (expense = 0, expenseCount = 0) => ({totals: {expense, expenseCount, income: 0, incomeCount: 0},
    categories: [], buckets: [], subcategories: [], top: [], days: [], previous: {}});
  window.LedgerNative = {
    revision: '1', calls: [], stops: [], asks: [], saves: [], allowed: true, assistantEnabled: true,
    mode: 'auto', policyRevision: 'policy-1', sessionRevision: 'session-1', remember() {},
    snapshotFirst(month) {
      if (this.listUnchanged) return json({unchanged: true});
      return json({month, records: [], ledgerView: {hasMore: false, summary: summary()},
        dataRevision: this.revision, viewKey: 'k', channels: {ocr: {enabled: true, permitted: true}},
        accounts: [], recognitionTasks: [], automatic: {enabled: false, applications: []}, captureHealth: {ready: true}});
    },
    statistics: () => json({summary: summary()}),
    statisticsRevision() { return this.revision; },
    statisticsRange(from, through) {
      if (this.half) return json({summary: from === '2024-02-01' ? summary(200, 2) : summary(this.half, 3)});
      if (through === '2024-03-31') return json({summary: summary(10999, 5)});
      if (from === '2024-02-01') return json({summary: this.emptyBase ? summary() : summary(1000, 2)});
      return json({summary: through === '2024-03-29' ? summary(1250, 3) : summary(9999, 4)});
    },
    statisticsRangeRecords(...args) { this.rangeArgs = args; return json({records: [], hasMore: false}); },
    assistantLocalSuggestions(input) {
      const scope = JSON.parse(input);
      this.localScope = scope;
      if (this.localFailure) throw Error('unavailable');
      const change = (name, merchant, amount, prior) => {
        const side = (period, value) => ({amount: value, count: value ? 1 : 0,
          detail: {from: period.from, through: period.through, merchant, reimbursement: scope.reimbursement}});
        return {name, current: side(scope.current, amount), previous: side(scope.previous, this.emptyBase ? 0 : prior)};
      };
      const merchant = change('合成<店>', '合成<店>', 850, 300);
      if (this.badSource) merchant.current.detail.from = scope.previous.from;
      return json({revision: this.staleLocal ? 'old' : scope.revision, budgetCents: this.budget ?? 12000,
        merchant, category: change('餐饮', null, 400, 700)});
    },
    assistantReportRecords(input, grouped, category, beforeAt, beforeId) {
      const detail = JSON.parse(input);
      this.detailArgs = {detail, grouped, category};
      this.cursor = [beforeAt, beforeId];
      if (this.detailPages) return json(this.detailPages[beforeId]);
      const prior = detail.from === '2024-02-01';
      const amount = grouped ? (prior ? 700 : 400) : (prior ? 300 : 850);
      return json({records: [{id: 42, merchant: detail.merchant || '合成分类店', direction: 'EXPENSE',
        occurredAt: Date.parse(detail.from), statisticalAmountCents: amount}], count: 1, amount, hasMore: false});
    },
    assistantSnapshot() {
      this.snapshots = (this.snapshots || 0) + 1;
      return json({allowed: this.allowed, assistantEnabled: this.assistantEnabled, canUseLocal: this.assistantEnabled,
        canUseChatModel: this.mode === 'auto' && (this.chatConsent ?? true) && this.hasApiKey !== false && this.assistantEnabled,
        canSendSummary: this.mode === 'auto' && (this.chatConsent ?? true) && (this.summaryConsent ?? true) &&
          this.hasApiKey !== false && this.assistantEnabled,
        chatConsent: this.chatConsent ?? true, summaryConsent: this.summaryConsent ?? true, mode: this.mode,
        hasApiKey: this.hasApiKey !== false, historyLimit: 6, progress: this.progress, policyRevision: this.policyRevision,
        runningSession: this.runningSession, model: this.model ?? 'fake-model', baseUrl: this.baseUrl ?? 'https://fake.invalid/v1',
        sessions: (this.sessionIds || ['original', 'other']).filter(id => id !== this.deleted)
          .map(id => ({id, title: this.names?.[id] || id, updatedAt: Date.now()}))});
    },
    assistantNew() {
      this.sessionIds = ['original'];
      this.created = (this.created || 0) + 1;
      return json({session: {id: 'original'}});
    },
    assistantRename(id, title) { this.names = {[id]: title}; return json({}); },
    assistantDelete(id) { this.deleted = id; this.turns = []; return json({}); },
    assistantSession(id) { return json({id, sessionRevision: this.sessionRevision, turns: this.turns || []}); },
    saveAssistant(input) {
      const value = JSON.parse(input);
      this.saves.push(value);
      if (value.policyRevision !== this.policyRevision) return json({ok: false, addressChanged: true, error: '授权已变化，请重试'});
      this.mode = value.mode;
      this.assistantEnabled = value.enabled;
      this.chatConsent = value.chatConsent;
      this.summaryConsent = value.summaryConsent;
      this.policyRevision = `policy-${this.saves.length + 1}`;
      this.runningSession = null;
      return json({});
    },
    assistantAsk(input, question) {
      this.asks.push([input, question]);
      if (this.rejectAsk) return json({ok: false, error: '授权已变化，请重试'});
      this.runningSession = input.startsWith('{') ? JSON.parse(input).sessionId : input;
      return json({});
    },
    assistantChoose(...args) { this.choices = args; return json({}); },
    assistantCancel() {
      this.cancelled = this.runningSession;
      this.runningSession = null;
      if (this.turns?.at(-1)?.state === 'running') this.turns.at(-1).state = 'interrupted';
      return json({});
    },
    assistantAnalyze(input) {
      if (this.unavailable) throw Error('offline');
      this.calls.push(JSON.parse(input));
      return json({id: String(this.calls.length)});
    },
    assistantAnalysisResult(id) { return json(this.reply || {id, pending: true}); },
    assistantCancelAnalysis(id) { this.stops.push(id); return json({}); }
  };
}

async function check(browser, scenario) {
  const page = await browser.newPage({viewport: {width: 320, height: 740}, timezoneId: 'Asia/Shanghai',
    offline: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
  page.setDefaultTimeout(2500);
  await page.addInitScript(installNative);
  await page.goto(entry);
  const click = selector => page.locator(selector).click();
  const run = patch => page.evaluate(patch => { Object.assign(LedgerNative, patch); }, patch);
  const calls = () => page.evaluate(() => LedgerNative.calls);
  const asks = () => page.evaluate(() => LedgerNative.asks);
  const log = page.locator('#asst-log');
  const shot = async name => {
    if (process.env.ASSISTANT_SCREENSHOT_DIR) {
      await page.evaluate(() => document.fonts.ready);
      await log.evaluate(node => { node.scrollTop = 0; });
      await page.screenshot({path: path.join(process.env.ASSISTANT_SCREENSHOT_DIR, `assistant-${name}.png`), animations: 'disabled'});
    }
  };
  const panel = page.locator('#stats-assistant');
  const start = async () => {
    await click('#stats-interpret');
    await click('#stats-confirm');
  };
  await click('#ledger [aria-label="统计"]');
  if (scenario === 'revision') {
    await run({revision: 'snapshot-a:9', listUnchanged: true});
    await page.evaluate(() => drawStats());
    await click('#stats-analyze');
    await click('#stats-interpret');
    const oldConfirm = await page.locator('#stats-confirm').elementHandle();
    assert.deepEqual(await calls(), []);
    await run({revision: 'snapshot-b:1'});
    await page.evaluate(() => LedgerUI.event('refresh'));
    assert.equal(await page.locator('#stats-confirm').count(), 0, '独立统计版本变化应立即清除旧授权预览');
    assert.match(await page.locator('#stats-analysis').innerText(), /重新分析/);
    await oldConfirm.evaluate(button => button.click());
    assert.deepEqual(await calls(), []);
    await click('#stats-analyze');
    await click('[data-statistics-source="range"]');
    await run({revision: 'snapshot-c:1'});
    await page.evaluate(() => LedgerUI.event('refresh'));
    await page.locator('#sheet').waitFor({state: 'hidden'});
    await click('#stats-analyze');
    await start();
    assert.deepEqual(await calls(), [{baseUrl: 'https://fake.invalid/v1', model: 'fake-model', consent: true,
      revision: 'snapshot-c:1', metric: 'expense',
      current: {from: '2024-03-01', through: '2024-03-29', amountCents: 1250, count: 3},
      previous: {from: '2024-02-01', through: '2024-02-29', amountCents: 1000, count: 2}}]);
    await run({revision: null});
    await page.evaluate(() => LedgerUI.event('refresh'));
    assert.equal(await page.locator('#stats-analyze').isDisabled(), true);
    assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['1']);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'rounding') {
    for (const [half, percent] of [[229, 15], [171, -15]]) {
      await run({half});
      await page.evaluate(() => drawStats());
      await page.waitForFunction(() => document.getElementById('stats-page-status').hidden);
      assert.match(await page.locator('#stats-change').innerText(), /15%/);
      await click('#stats-analyze');
      for (const correct of [false, true]) {
        const id = String((await calls()).length + 1);
        await run({reply: {id, answer: {currentCents: half, previousCents: 200, currentCount: 3,
          previousCount: 2, changePercent: correct ? percent : Math.sign(percent) * 14, focus: 'category'}}});
        await start();
        await panel.getByText(correct ? /分类/ : /仅显示本地/).waitFor();
      }
    }
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'local') {
    await run({allowed: false, hasApiKey: false, chatConsent: false, summaryConsent: false, baseUrl: '', model: '', sessionIds: []});
    await click('#stats .assistant-entry');
    assert.equal(await page.evaluate(() => LedgerNative.created), 1);
    const assistantFits = () => page.locator('#assistant').evaluate(node => node.scrollWidth <= node.clientWidth);
    assert.equal(await assistantFits(), true);
    assert.equal(await page.locator('#asst-question').isEnabled(), true);
    assert.equal(await page.locator('#asst-setup').isVisible(), false);
    assert.match(await page.locator('#asst-mode-note').innerText(), /本机/);
    await shot('local-empty');
    await page.fill('#asst-question', '今天花了多少');
    await click('#asst-send');
    assert.deepEqual((await asks()).map(([raw, text]) => [JSON.parse(raw), text]), [[{
      sessionId: 'original', question: '今天花了多少', policyRevision: 'policy-1', sessionRevision: 'session-1',
    }, '今天花了多少']]);
    const turn = {state: 'completed', status: 'ok', question: '今天花了多少', explanation: '今天花了 12 元。',
      answerVersion: 2, source: 'local', cards: [{kind: 'summary', from: '2024-03-30', through: '2024-03-30',
        totals: {expense: 1200, income: 0, balance: -1200, expenseCount: 1, incomeCount: 0},
        filters: [{label: '日期', value: '2024-03-30'}], detail: {from: '2024-03-30', through: '2024-03-30', direction: 'EXPENSE'}}]};
    await run({turns: [turn], sessionRevision: 'session-2', runningSession: null});
    await log.getByText('本机计算').waitFor();
    assert.match(await log.innerText(), /12 元/);
    await click('.asst-stats-toggle');
    assert.match(await log.locator('.asst-stats-body').innerText(), /支出.*12\.00/s);
    await shot('local-result');
    await run({turns: [turn, {state: 'completed', status: 'no_match', source: 'local_partial', question: '今年同比',
      explanation: '可比记录不足。', answerVersion: 2}], sessionRevision: 'session-3'});
    await page.evaluate(() => AssistantScreen.open());
    assert.match(await log.locator('.asst-source').last().innerText(), /本机.*不足/);
    await run({turns: [{state: 'completed', status: 'ok', source: 'local', question: '总忍不住点外卖',
      explanation: '小拾陪你看看。', answerVersion: 2, pendingAction: {label: '看看外卖支出', question: '那你帮我看看'}}]});
    await page.evaluate(() => AssistantScreen.open());
    await page.fill('#asst-question', '本机草稿');
    await log.getByRole('button', {name: '看看外卖支出'}).click();
    assert.deepEqual(JSON.parse((await asks()).at(-1)[0]), {sessionId: 'original', question: '那你帮我看看',
      policyRevision: 'policy-1', sessionRevision: 'session-3'});
    assert.equal(await page.inputValue('#asst-question'), '本机草稿');
    await click('#asst-stop');
    await page.selectOption('#asst-mode', 'local');
    const [modeSave] = await page.evaluate(() => LedgerNative.saves);
    assert.deepEqual(modeSave, {enabled: true, mode: 'local', chatConsent: false, summaryConsent: false,
      policyRevision: 'policy-1', model: '', baseUrl: ''});
    await click('#asst-settings');
    assert.equal(await page.locator('#asst-chat-consent').isDisabled(), true);
    assert.equal(await page.locator('#asst-summary-consent').isDisabled(), true);
    await page.uncheck('#asst-enabled');
    await click('#asst-save');
    assert.equal(await page.locator('#asst-question').isDisabled(), true);
    assert.equal(await log.locator('.asst-turn').count(), 1);
    await page.check('#asst-enabled');
    await click('#asst-save');
    assert.equal(await page.locator('#asst-question').isEnabled(), true);
    assert.equal(await page.inputValue('#asst-question'), '本机草稿');
    await run({hasApiKey: true, model: 'shared-model', baseUrl: 'https://fake.invalid/v1', policyRevision: 'new-model'});
    await page.evaluate(() => AssistantScreen.open());
    await page.selectOption('#asst-mode', 'auto');
    await click('#asst-settings');
    await page.check('#asst-chat-consent');
    assert.equal(await page.locator('#asst-summary-consent').isEnabled(), true);
    assert.equal(await page.locator('#asst-summary-consent').isChecked(), false);
    await click('#asst-save');
    assert.match(await page.locator('#asst-mode-note').innerText(), /shared-model/);
    await click('#asst-settings');
    await page.check('#asst-summary-consent');
    await page.evaluate(() => LedgerUI.event('fontScale', 1.5));
    assert.equal(await assistantFits(), true);
    await page.evaluate(() => LedgerUI.event('fontScale', 1));
    await shot('policy-settings');
    await run({policyRevision: 'changed-destination', baseUrl: 'https://other.invalid/v1', chatConsent: false});
    await click('#asst-save');
    assert.equal(await page.locator('#asst-summary-consent').isChecked(), false);
    assert.equal(await page.locator('#asst-chat-consent').isChecked(), false);
    assert.match(await page.locator('#asst-service-address').innerText(), /other.invalid/);
    assert.deepEqual(await calls(), []);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'greeting') {
    const message = '你好呀，我是小拾，你的二次元账房少女！';
    await run({turns: [
      {state: 'completed', status: 'ok', question: '你是谁', explanation: message, answerVersion: 2, source: 'model'},
      {state: 'failed', status: 'failed', question: '你好', explanation: '小拾在呢！', error: '暂时连不上模型服务。', errorDetail: 'ChatUnavailable', retryable: true}
    ]});
    await click('#stats .assistant-entry');
    assert.ok((await log.innerText()).includes(message));
    assert.equal(await log.locator('.asst-stats,.asst-progress').count(), 0);
    assert.equal(await log.locator('[data-asst-retry]').count(), 1);
    await page.fill('#asst-question', '保留这份草稿');
    assert.match(await log.locator('.asst-source').first().innerText(), /模型/);
    const retry = await page.locator('[data-asst-retry]').elementHandle();
    await run({mode: 'local'});
    await retry.evaluate(button => button.click());
    assert.deepEqual(await asks(), []);
    await run({mode: 'auto'});
    await page.evaluate(() => AssistantScreen.open());
    await click('[data-asst-retry]');
    const sent = await asks();
    assert.equal(sent.length, 1);
    assert.equal(sent[0][1], '你好');
    assert.deepEqual(JSON.parse(sent[0][0]), {sessionId: 'original', question: '你好', policyRevision: 'policy-1',
      sessionRevision: 'session-1', retryIndex: 1});
    assert.equal(await page.inputValue('#asst-question'), '保留这份草稿');
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'history') {
    await click('#stats .assistant-entry');
    await click('#asst-settings');
    const disclosure = await page.locator('#asst-disclosure').innerText();
    assert.match(disclosure, /最近 6 个已完成的对话轮次/);
    assert.match(disclosure, /原文/);
    await click('#asst-settings');
    assert.match(disclosure, /同一服务/);
    for (const length of [0, 6, 7, 16, 30]) {
      const turns = Array.from({length}, (_, i) => ({question: `问题${i}`, state: 'completed', status: 'ok'}));
      if (length) turns[length - 1].status = 'no_match';
      turns.push({question: '   ', state: 'completed'}, {question: '已取消', state: 'interrupted'}, {question: '失败', state: 'failed'});
      await run({turns});
      await page.fill('#asst-question', '下一问');
      await click('#asst-send');
      const [raw, question] = (await asks()).at(-1);
      assert.equal(question, '下一问');
      assert.deepEqual(JSON.parse(raw), {sessionId: 'original', question, policyRevision: 'policy-1', sessionRevision: 'session-1'});
      await click('#asst-stop');
      assert.equal(await log.locator('.asst-turn').count(), turns.length);
    }
    await run({turns: [{question: '状态未知', state: 'completed', status: '敏感状态'}, {question: '旧问句', state: 'completed'}]});
    await page.fill('#asst-question', '再问');
    await click('#asst-send');
    assert.doesNotMatch((await asks()).at(-1)[0], /状态未知|敏感状态|旧问句/);
    await click('#asst-stop');
    await run({asks: []});
    await page.fill('#asst-question', '问'.repeat(501));
    await click('#asst-send');
    assert.deepEqual(await asks(), []);
    await run({assistantEnabled: false, policyRevision: 'closed'});
    await page.fill('#asst-question', '保留草稿');
    await click('#asst-send');
    assert.deepEqual(await asks(), []);
    assert.equal(await page.inputValue('#asst-question'), '保留草稿');
    await run({assistantEnabled: true, policyRevision: 'policy-1', rejectAsk: true});
    await page.evaluate(() => AssistantScreen.open());
    await click('#asst-send');
    assert.equal(await page.inputValue('#asst-question'), '保留草稿');
    assert.equal(await page.locator('#asst-stop').isVisible(), false);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'progress') {
    const running = {question: '本月比上月多花在哪？', state: 'running'};
    const progress = {sessionId: 'original', turnIndex: 0, seq: 1, stage: 'querying', completed: [], unavailable: []};
    await run({runningSession: 'original', turns: [running], progress});
    await click('#stats .assistant-entry');
    const stage = log.locator('.asst-progress');
    assert.match(await stage.innerText(), /正在查询/);
    const tick = async patch => {
      const before = await page.evaluate(patch => {Object.assign(LedgerNative, patch); return LedgerNative.snapshots;}, patch);
      await page.waitForFunction(n => LedgerNative.snapshots > n, before);
    };
    const comparison = {...progress, seq: 3, stage: 'comparing', completed: ['querying', 'querying', '<private>']};
    await tick({progress: comparison});
    const evidence = await stage.innerText();
    assert.match(evidence, /正在对比/);
    assert.equal(evidence.match(/✓/g).length, 1);
    assert.doesNotMatch(evidence, /private/);
    for (const bad of [{seq: 2}, {seq: 3}, {seq: 4, turnIndex: 1}, {seq: 5, sessionId: 'other'}]) {
      await tick({progress: {...progress, ...bad}});
      assert.equal(await stage.innerText(), evidence);
    }
    await tick({progress: {...comparison, seq: 6, stage: 'checking', unavailable: ['comparing']}});
    assert.match(await stage.innerText(), /正在核对/);
    assert.match(await stage.innerText(), /不足|不可用/);
    await tick({progress: {...comparison, seq: 7, stage: 'composing', unavailable: ['comparing']}});
    assert.match(await stage.innerText(), /正在整理说明/);
    await shot('progress');
    await click('#asst-stop');
    assert.equal(await stage.count(), 0);
    assert.match(await log.innerText(), /本轮已停止/);
    await shot('interrupted');
    await run({runningSession: 'original', turns: [running], progress});
    await page.evaluate(() => AssistantScreen.open());
    assert.match(await stage.innerText(), /正在查询/);
    await tick({turns: [{...running, state: 'failed', error: '网络中断'}], runningSession: null, progress: comparison});
    assert.equal(await stage.count(), 0);
    assert.match(await log.innerText(), /网络中断/);
    await run({runningSession: 'original', turns: [running], progress});
    await page.evaluate(() => AssistantScreen.open());
    await tick({model: 'model-b', runningSession: null, turns: [{...running, state: 'interrupted'}]});
    assert.equal(await stage.count(), 0);
    assert.match(await page.locator('#asst-mode-note').innerText(), /model-b/);
    await click('#asst-history-open');
    await click('#asst-rename');
    await page.fill('#asst-rename-input', '新名字<示例>');
    await click('#asst-rename-confirm');
    assert.equal(await page.locator('.asst-session.active .asst-session-title').textContent(), '新名字<示例>');
    await click('#asst-history-close');
    await run({runningSession: 'original', turns: [running], progress, cancelled: null});
    await page.evaluate(() => AssistantScreen.open());
    await click('#asst-history-open');
    await click('#asst-remove');
    await click('#asst-remove-confirm');
    assert.equal(await stage.count(), 0);
    assert.equal(await page.evaluate(() => LedgerNative.cancelled), 'original');
    assert.equal(await page.locator('.asst-session.active').getAttribute('data-id'), 'other');
    assert.equal(await page.locator('#asst-question').isEnabled(), true);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'insights') {
    const question = '这个月为什么花得多？';
    const explanation = '支出 1,250 元，较上月同期增加 250 元。';
    const period = (month, amount, count, label, category = '餐饮') => {
      const range = {from: `2024-${month}-01`, through: `2024-${month}-15`};
      return {amount, count, label, category, detail: {...range, direction: 'EXPENSE', carry: {...range, merchant: '本地商户'}}};
    };
    const current = period('03', 48000, 2, '本期');
    const prior = period('02', 30000, 1, '上月同期');
    const rows = [
      {label: '餐饮', value: '+180 元', delta: 18000, category: '餐饮', periods: [current, prior]},
      {label: '交通', value: '+120 元 · 本期新增', delta: 12000, category: '交通', periods: [
        period('03', 12000, 1, '本期', '交通'), period('02', 0, 0, '基期', '交通')]},
      {label: '购物', value: '-50 元', delta: -5000, category: '购物', periods: [
        period('03', 8000, 1, '本期', '购物'), period('02', 13000, 1, '基期', '购物')]},
    ];
    const card = {kind: 'insight', schemaVersion: 1, insightKind: 'attribution', title: '支出变化', explanation,
      from: current.detail.from, through: current.detail.through, detail: current.detail,
      filters: [{label: '排除分类', value: '房租<合成>'}], sections: [{title: '对比上月同期', rows}]};
    const turn = {question, state: 'completed', status: 'ok', answerVersion: 2, explanation, cards: [card]};
    const record = (id, amount) => ({id, merchant: '本地商户', direction: 'EXPENSE',
      occurredAt: Date.parse('2024-03-06'), statisticalAmountCents: amount});
    const detailPages = {
      0: {count: 2, amount: 48000, records: [record(42, 30000)], hasMore: true, nextCursor: {occurredAt: 1234, id: 42}},
      42: {count: 2, amount: 48000, records: [record(41, 18000)], hasMore: false}
    };
    await run({turns: [turn], detailPages});
    await click('#stats .assistant-entry');
    const report = log.locator('.asst-insight').first();
    assert.equal(await report.isVisible(), true);
    assert.equal((await log.innerText()).split(explanation).length, 2);
    assert.match(await report.innerText(), /2024-03-01.*2024-03-15/);
    assert.match(await report.innerText(), /排除分类.*房租<合成>/);
    assert.match(await report.innerText(), /\+180 元/);
    assert.match(await report.innerText(), /-50 元/);
    assert.equal((await report.innerText()).match(/180/g).length, 1, '金额不应展示两次');
    assert.equal(await report.locator('.asst-trend-bar').count(), 3);
    assert.deepEqual(await asks(), []);
    await page.setViewportSize({width: 390, height: 844});
    await shot('insight');
    await page.setViewportSize({width: 320, height: 740});
    await page.emulateMedia({colorScheme: 'dark'});
    await page.addStyleTag({content: 'html {font-size: 20px !important;}'});
    assert.equal(await log.evaluate(node => node.scrollWidth <= node.clientWidth), true);
    assert.ok(await report.locator('button').evaluateAll(buttons => buttons.every(button =>
      button.clientHeight >= 40 && button.scrollWidth <= button.clientWidth)));
    await shot('insight-dark');
    const details = report.getByRole('group', {name: '餐饮'}).locator('[data-report-records]');
    assert.equal(await details.count(), 2);
    await details.first().click();
    assert.deepEqual(await page.evaluate(() => LedgerNative.detailArgs), {detail: current.detail, grouped: true, category: '餐饮'});
    await click('#category-more');
    assert.deepEqual(await page.evaluate(() => LedgerNative.cursor), [1234, 42]);
    assert.equal(await page.locator('[data-category-record]').count(), 2);
    await page.evaluate(() => closeSheet(false));
    await page.fill('#asst-question', '分析草稿');
    await details.last().click();
    assert.deepEqual(await page.evaluate(() => LedgerNative.detailArgs), {detail: prior.detail, grouped: true, category: '餐饮'});
    await page.locator('#sheet-content').getByText(/账本已更新/).waitFor();
    await page.locator('#sheet').getByRole('button', {name: '返回对话'}).click();
    assert.deepEqual(await asks(), [], '历史问题不能作为新的请求发送');
    assert.equal(await page.inputValue('#asst-question'), '分析草稿');
    for (const [action, title, index] of [['only', '只看这个分类', 0], ['exclude', '排除这项再算', 1]]) {
      await report.getByRole('button', {name: title}).nth(index).click();
      const [raw, sent] = (await asks()).at(-1);
      assert.equal(sent, title);
      assert.doesNotMatch(raw, /餐饮|交通|购物|本地商户|房租|48000/);
      assert.deepEqual(JSON.parse(raw).insightSelection, {turnIndex: 0, cardIndex: 0, sectionIndex: 0, rowIndex: index, action});
      await click('#asst-stop');
    }
    const reopen = async turns => {
      await run({turns});
      await page.evaluate(() => AssistantScreen.open());
    };
    const strange = '<img src=x onerror="alert(1)">';
    const months = [current, prior, period('01', 32000, 1, '1 月'), period('12', 28000, 1, '12 月')];
    await reopen([{...turn, cards: [{...card, sections: [{title: strange, rows: [
      {...rows[0], label: strange, value: strange, periods: months, detail: current.detail},
    ]}]}, {...card, schemaVersion: 99}, card]}]);
    assert.match(await log.innerText(), /重新查询/);
    assert.ok((await report.innerText()).includes(strange));
    assert.equal(await log.locator('img').count(), 0);
    assert.equal(await log.locator('[data-report-records]').count(), 4, '均值不能跳转，按实际月份展开');
    await reopen([{...turn, explanation: '同类历史记录不足，暂时无法比较。', status: 'unavailable', cards: [
      {...card, insightKind: 'anomaly', title: '大额支出核对', sections: [{title: '参考期', rows: [{label: '过去 90 天', value: '样本不足'}]}]},
    ]}]);
    assert.doesNotMatch(await log.innerText(), /本地查询暂时不可用|%/);
    await shot('insufficient');
    const titles = ['消费频次', '预算执行', '月末估算', '疑似周期支出', '疑似重复'];
    await reopen(['frequency', 'budget', 'forecast', 'recurring', 'duplicate'].map((insightKind, i) => ({...turn, cards: [
      {...card, insightKind, title: titles[i], sections: [{title: '核对依据', rows: [{...current, label: '账单', value: '待核对'}]}]}
    ]})));
    for (const title of titles) assert.ok((await log.innerText()).includes(title));
    assert.equal(await log.locator('[data-report-records]').count(), 5);
    assert.equal(await log.locator('[data-insight-selection]').count(), 0, '非归因报告不能使用分类追问');
    await run({detailPages: {0: {ok: false, stale: true}}});
    await log.locator('[data-report-records]').last().click();
    await page.locator('#sheet-content').getByText(/账本已更新/).waitFor();
    assert.equal(await page.locator('#sheet-content [data-category-record]').count(), 0);
    assert.equal(await page.locator('#sheet-content [data-stats-more]').count(), 0, '过期候选不可继续翻页');
    assert.equal((await asks()).length, 2);
    await page.evaluate(() => closeSheet(false));
    await reopen([{...turn, status: 'unavailable'}, {...turn, cards: [{...card, sections: [{title: '不完整', rows: [
      {...rows[0], periods: [current]},
    ]}]}]}]);
    assert.equal(await log.locator('[data-insight-selection]').count(), 0, '不可用或证据不全时不提供分类追问');
    await reopen([{...turn, explanation: '', cards: [{...card, schemaVersion: 88, explanation: '旧版分析文字'}]}]);
    assert.match(await log.innerText(), /旧版分析文字/);
    assert.match(await log.innerText(), /重新查询/);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'legacy') {
    const report = {kind: 'report', direction: 'EXPENSE', from: '2024-03-01', through: '2024-03-29',
      current: 850, count: 1, base: 300, delta: 550, previousDelta: 550, rows: [{name: '餐饮', count: 1, amount: 850, delta: 550}]};
    const breakdown = {kind: 'breakdown', direction: 'EXPENSE', rows: [{name: '合成隐私商户', count: 1, amount: 850}]};
    await run({turns: [report, breakdown].map((card, index) => ({state: 'completed', question: `旧问题${index}`, cards: [card]}))});
    await click('#stats .assistant-entry');
    assert.deepEqual(errors, []);
    assert.equal(await log.locator('.asst-report-total strong').textContent(), '¥8.50');
    assert.doesNotMatch(await log.innerText(), /合成隐私商户/);
    await log.locator('.asst-follow button').last().click();
    assert.doesNotMatch(JSON.stringify(await asks()), /合成隐私商户/);
    assert.deepEqual(errors, []);
    return;
  }
  if (scenario === 'chat') {
    const turns = Array.from({length: 7}, (_, i) => ({question: '旧问' + i, state: 'completed', status: 'ok'}));
    turns[0].explanation = '旧回答 99.00 元';
    turns[1].cards = [{kind: 'compare', metric: 'count', current: 23, base: 20, delta: 3,
      from: '2024-03-01', through: '2024-03-29', baseFrom: '2024-02-01', baseThrough: '2024-02-29', localFallback: true}];
    turns[6].choice = {field: 'merchant', candidates: ['合成<店>']};
    turns.push({question: '失败问句', state: 'failed'});
    await run({turns});
    await click('#stats .assistant-entry');
    const historyText = await page.locator('#asst-log').innerText();
    assert.match(historyText, /旧回答 99.00 元/);
    assert.match(historyText, /历史回答.*未经本地核验/);
    const card = page.locator('.asst-stats-body');
    assert.equal(await card.isVisible(), true);
    assert.match(await card.innerText(), /23 笔/);
    assert.doesNotMatch(await card.innerText(), /¥/);
    await click('.asst-stats-toggle');
    assert.equal(await card.isVisible(), false);
    await page.fill('#asst-question', '新问题<原文>');
    await page.press('#asst-question', 'Enter');
    const [[raw, question]] = await asks();
    assert.equal(question, '新问题<原文>');
    assert.deepEqual(JSON.parse(raw), {sessionId: 'original', question, policyRevision: 'policy-1', sessionRevision: 'session-1'});
    assert.equal(await page.inputValue('#asst-question'), '');
    await click('#asst-stop');
    assert.equal(await page.locator('.asst-choice').isDisabled(), true);
    await run({turns: turns.slice(0, 7), sessionRevision: 'session-2'});
    await page.evaluate(() => AssistantScreen.open());
    await click('.asst-choice');
    const [input, field, value] = await page.evaluate(() => LedgerNative.choices);
    const approval = JSON.parse(input);
    assert.deepEqual(approval, {sessionId: 'original', question: '旧问6', policyRevision: 'policy-1',
      sessionRevision: 'session-2', choiceIndex: 6});
    assert.doesNotMatch(input, /旧问0|失败问句|合成<店>/);
    assert.deepEqual([field, value], ['merchant', '合成<店>']);
    assert.deepEqual(errors, []);
    return;
  }
  assert.equal(await page.evaluate(() => LedgerNative.localScope), undefined);
  await click('#stats-analyze');
  const suggestions = page.locator('#stats-suggestions');
  assert.equal(await suggestions.count(), 1, '分析当前统计应提供本地建议');
  const local = await suggestions.innerText();
  for (const text of ['预算剩余', '10.01', '120.00', '合成<店>', '增加', '5.50', '复核', '餐饮', '减少', '3.00']) {
    assert.ok(local.includes(text), text);
  }
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await click('[data-suggestion="budget"]');
  assert.deepEqual(await page.evaluate(() => LedgerNative.rangeArgs), ['2024-03-01', '2024-03-31', 'EXPENSE', '[]', 0, 0, '']);
  await page.evaluate(() => closeSheet(false));
  for (const kind of ['merchant', 'category']) {
    for (const side of ['current', 'previous']) {
      await click(`[data-suggestion="${kind}"][data-side="${side}"]`);
      const grouped = kind === 'category';
      assert.deepEqual(await page.evaluate(() => LedgerNative.detailArgs), {grouped, category: grouped ? '餐饮' : '',
        detail: {from: side === 'current' ? '2024-03-01' : '2024-02-01',
          through: side === 'current' ? '2024-03-29' : '2024-02-29', merchant: grouped ? null : '合成<店>', reimbursement: ''}});
      await page.locator('#sheet [data-category-record="42"]').waitFor();
      await page.evaluate(() => closeSheet(false));
    }
  }
  assert.doesNotMatch(JSON.stringify(await page.evaluate(() => AssistantScreen.statisticsContext())), /合成|餐饮|budget/);
  await run({allowed: false});
  await click('#stats-interpret');
  assert.match(await panel.innerText(), /授权/);
  await run({allowed: true, mode: 'local'});
  await click('#stats-interpret');
  assert.match(await panel.innerText(), /仅本机/);
  await run({mode: 'auto'});
  await click('#stats-interpret');
  await run({policyRevision: 'stats-changed'});
  await click('#stats-confirm');
  assert.match(await panel.innerText(), /设置已变化/);
  assert.deepEqual(await calls(), []);
  await run({policyRevision: 'policy-1'});
  await click('#stats-interpret');
  for (const part of ['fake.invalid', 'fake-model', '请解读', '历史 0 条', '12.50', '10.00', '2024-03-29']) {
    assert.ok((await panel.innerText()).includes(part), part);
  }
  const staleConfirm = await page.locator('#stats-confirm').elementHandle();
  await click('#stats-decline');
  await staleConfirm.evaluate(button => button.click());
  assert.deepEqual(await calls(), []);
  await run({unavailable: true});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  assert.equal(await suggestions.innerText(), local);
  await run({unavailable: false});
  const facts = {currentCents: 1250, previousCents: 1000, currentCount: 3, previousCount: 2, changePercent: 25, focus: 'category'};
  for (const wrong of [{currentCents: 1251}, {previousCount: 1}, {changePercent: 24}, {changePercent: -25}, {focus: '虚构999元'}, null]) {
    const id = String((await calls()).length + 1);
    await run({reply: {id, answer: wrong && {...facts, ...wrong}}});
    await start();
    await panel.getByText(/仅显示本地/).waitFor();
    assert.doesNotMatch(await panel.innerText(), /分类|999/);
  }
  const first = (await calls())[0];
  assert.equal(first.consent, true);
  assert.deepEqual(Object.keys(first).sort(), ['baseUrl', 'consent', 'current', 'metric', 'model', 'previous', 'revision']);
  assert.deepEqual(first.current, {from: '2024-03-01', through: '2024-03-29', amountCents: 1250, count: 3});
  assert.deepEqual(first.previous, {from: '2024-02-01', through: '2024-02-29', amountCents: 1000, count: 2});
  await run({reply: null});
  await start();
  await click('#stats-stop');
  assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['7']);
  await run({reply: {id: '7', answer: facts}});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  await run({reply: {id: '9', answer: facts}});
  await start();
  await panel.getByText(/分类/).waitFor();
  await click('[data-statistics-source="previous"]');
  await page.evaluate(() => closeSheet(false));
  await run({reply: null});
  await start();
  await run({revision: '2', reply: {id: '10', answer: facts}});
  await page.locator('#stats-analysis').getByText(/重新分析/).waitFor();
  assert.equal(await suggestions.count(), 0);
  assert.equal(await page.evaluate(() => AssistantScreen.statisticsContext()), null);
  await run({emptyBase: true});
  await click('#stats-analyze');
  assert.equal(await panel.count(), 0);
  await click('#stats-analyze');
  assert.doesNotMatch(await suggestions.innerText(), /%/);
  const emptyBase = {...facts, previousCents: 0, previousCount: 0, changePercent: null};
  await run({reply: {id: '11', answer: {...emptyBase, changePercent: 0}}});
  await start();
  await panel.getByText(/仅显示本地/).waitFor();
  await run({reply: {id: '12', answer: emptyBase}});
  await start();
  await panel.getByText(/分类/).waitFor();
  await run({reply: null});
  await start();
  await click('#stats .assistant-entry');
  await run({reply: {id: '13', answer: emptyBase}});
  await click('#asst-history-open');
  await click('.asst-session[data-id="other"]');
  await page.fill('#asst-question', '普通问题');
  await click('#asst-send');
  const [[raw, sent]] = await page.evaluate(() => LedgerNative.asks);
  assert.deepEqual(JSON.parse(raw), {sessionId: 'other', question: '普通问题', policyRevision: 'policy-1', sessionRevision: 'session-1'});
  assert.equal(sent, '普通问题');
  await click('#asst-history-open');
  await click('.asst-session[data-id="original"]');
  assert.equal(await page.evaluate(() => LedgerNative.cancelled), 'other');
  assert.deepEqual(await page.evaluate(() => LedgerNative.stops), ['7', '8', '10', '13']);
  assert.equal(await panel.count(), 0);
  await page.evaluate(() => go('stats'));
  await run({staleLocal: true});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion]').count(), 0);
  await run({staleLocal: false, badSource: true, budget: 0});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion="merchant"], [data-suggestion="budget"]').count(), 0);
  assert.equal(await page.locator('[data-suggestion="category"]').count(), 2);
  await run({budget: 9800, badSource: false});
  await click('#stats-analyze');
  assert.match(await suggestions.innerText(), /超出预算.*11\.99/s);
  await click('#stats-reimbursement summary');
  await click('#stats-reimbursement [data-reimbursement="required"]');
  await click('#stats-analyze');
  assert.doesNotMatch(await suggestions.innerText(), /预算/);
  await click('[data-suggestion="merchant"][data-side="current"]');
  assert.equal(await page.evaluate(() => LedgerNative.detailArgs.detail.reimbursement), 'required');
  await page.evaluate(() => closeSheet(false));
  await run({localFailure: true});
  await click('#stats-analyze');
  assert.equal(await page.locator('[data-suggestion]').count(), 0);
  assert.equal(await page.locator('[data-statistics-source="range"]').count(), 1);
  await run({localScope: null});
  await click('#stats-type [data-type="income"]');
  await click('#stats-analyze');
  assert.equal(await page.evaluate(() => LedgerNative.localScope), null);
  assert.equal((await calls()).length, 13);
  assert.deepEqual(errors, []);
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
  try {
    const results = await Promise.allSettled(['local', 'chat', 'greeting', 'history', 'progress', 'insights', 'legacy', 'rounding', 'statistics', 'revision'].map(key => check(browser, key)));
    const failures = results.filter(result => result.status === 'rejected');
    if (failures.length) throw new AggregateError(failures.map(result => result.reason));
    console.log('离线回归通过。覆盖零配置本机、助手授权、版本化请求及历史隔离、进度、分析卡与追问、旧报告、分期明细、统计解读独立确认与拒绝、会话隔离和过期恢复。');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
