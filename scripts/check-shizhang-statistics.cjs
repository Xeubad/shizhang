'use strict';
// 真实 Web 入口，所有账单和桥均为本脚本内的合成数据。
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const entry = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

function installNative() {
  Date.now = () => new Date(2024, 2, 30, 12).getTime();
  const json = data => JSON.stringify({ok: true, ...data});
  const rows = [
    ['2024-02-29', 0, true], ['2024-03-01', 350, true], ['2024-03-30', 100, true],
    ['2024-03-03', 250, false], ['2024-03-04', 50, true, 'INCOME'],
    ['2007-12-31', 500, false], ['2008-01-06', 800, false], ['2008-01-07', 999, false]
  ].map(([date, amount, required, direction = 'EXPENSE'], i) => ({
    date, id: i + 1, direction, state: 'POSTED', category: '合成分类', merchant: `合成店铺${i + 1}`,
    occurredAt: Date.parse(date + 'T12:00:00'), requiresReimbursement: required,
    amountCents: amount || 800, reimbursementReceivedCents: amount ? 0 : 800, statisticalAmountCents: amount
  }));
  const selected = (from, through, filter) => rows.filter(row => row.date >= from && row.date <= through &&
    (!filter || row.requiresReimbursement === (filter === 'required')));
  function summarize(records) {
    const totals = {expense: 0, income: 0, expenseCount: 0, incomeCount: 0};
    for (const row of records) {
      const metric = row.direction.toLowerCase();
      totals[metric] += row.statisticalAmountCents;
      totals[metric + 'Count']++;
    }
    return {totals, categories: [], buckets: [], subcategories: [], top: [], days: [], previous: {}};
  }
  window.LedgerNative = {
    revision: '1', asks: [], assistantReads: 0, remember() {},
    snapshotFirst(month) {
      return json({month, records: [], ledgerView: {hasMore: false, summary: summarize([])},
        dataRevision: this.revision, viewKey: 'k' + this.revision, channels: {ocr: {enabled: true, permitted: true}},
        accounts: [], recognitionTasks: [], automatic: {enabled: false, applications: []}, captureHealth: {ready: true}});
    },
    statistics: () => json({summary: summarize([])}),
    statisticsRevision() { return this.revision; },
    statisticsRange(from, through, monthly, filter) {
      if (this.fail) return json({ok: false});
      if (this.changeDuringRead) {
        this.changeDuringRead = false;
        this.revision = String(Number(this.revision) + 1);
      }
      return json({summary: summarize(selected(from, through, filter))});
    },
    statisticsRangeRecords(from, through, direction, category, beforeAt, beforeId, filter) {
      const records = selected(from, through, filter).filter(row => row.direction === direction);
      return json({records, hasMore: false});
    },
    assistantSnapshot() {
      this.assistantReads++;
      return json({allowed: true, assistantEnabled: true, canUseLocal: true, canUseChatModel: true, mode: 'auto', policyRevision: 'policy-1',
        model: 'fake-model', baseUrl: 'https://fake.invalid/v1', sessions: [{id: 'ordinary', title: '原有会话', updatedAt: Date.now()}]});
    },
    assistantSession: id => json({id, sessionRevision: 'session-1', turns: []}),
    assistantAsk(...args) { this.asks.push(args); return json({}); }
  };
}

async function check(browser) {
  const page = await browser.newPage({viewport: {width: 320, height: 720}, timezoneId: 'Asia/Shanghai',
    offline: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
  page.setDefaultTimeout(3000);
  await page.addInitScript(installNative);
  await page.goto(entry);
  const click = selector => page.locator(selector).click();
  const text = selector => page.locator(selector).textContent();
  const ready = () => page.locator('#stats-analyze:enabled').waitFor({state: 'visible'});
  const period = kind => click(`#stats-period [data-period="${kind}"]`);
  const context = () => page.evaluate(() => AssistantScreen.statisticsContext());
  const ledger = () => page.evaluate(() => [LedgerUI.getState().month, LedgerUI.getState().filter]);
  const original = await ledger();
  await click('#ledger [aria-label="统计"]');
  await ready();
  assert.deepEqual(errors, []);
  assert.equal(await text('#stats-compare-range'), '2024-03-01 至 2024-03-29 对比 2024-02-01 至 2024-02-29');
  assert.ok(await page.evaluate(() => {
    const [period, range, controls] = Array.from(document.querySelectorAll('.stats-toolbar > *'), el => el.getBoundingClientRect());
    return period.bottom <= range.top && range.bottom <= controls.top;
  }), '粒度、日期、报销应分三行');
  assert.equal(await context(), null);
  await click('#stats-reimbursement summary');
  await click('[data-reimbursement="required"]');
  await ready();
  assert.doesNotMatch(await text('#stats-change'), /%|暂无/);
  await click('#stats-analyze');
  const report = await context();
  assert.deepEqual([report.period, report.metric, report.reimbursement, report.revision], ['month', 'expense', 'required', '1']);
  assert.ok(report.definition);
  assert.equal(report.comparison.change, await text('#stats-change'));
  assert.match(await text('#stats-analysis'), /需要报销.*账本版本 1/);
  await page.evaluate(() => { AssistantScreen.statisticsContext().range.count = 50; });
  assert.equal((await context()).range.count, 2);
  assert.doesNotMatch(JSON.stringify(report), /合成|merchant|records|note/);
  const {current, previous} = report.comparison;
  assert.deepEqual([report.range, current, previous], [
    {from: '2024-03-01', through: '2024-03-30', amountCents: 450, count: 2},
    {from: '2024-03-01', through: '2024-03-29', amountCents: 350, count: 1},
    {from: '2024-02-01', through: '2024-02-29', amountCents: 0, count: 1}
  ]);
  async function details(side, ids) {
    await click(`[data-statistics-source="${side}"]`);
    assert.deepEqual(await page.locator('#sheet [data-category-record]').evaluateAll(nodes => nodes.map(n => +n.dataset.categoryRecord)), ids);
    await page.evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
  }
  await details('range', [2, 3]);
  await details('current', [2]);
  await details('previous', [1]);
  await click('[data-statistics-source="range"]');
  await page.evaluate(() => { LedgerNative.revision = '2'; LedgerUI.event('refresh'); });
  assert.equal(await page.locator('#sheet').isVisible(), false);
  assert.equal(await context(), null);
  assert.match(await text('#stats-analysis'), /重新分析/);
  assert.equal(await page.locator('[data-statistics-source]').count(), 0);
  await click('#stats-analyze');
  assert.equal((await context()).revision, '2');
  await click('#stats-type [data-type=balance]');
  assert.equal(await context(), null);
  await click('#stats-analyze');
  assert.equal((await context()).range.amountCents, -400);
  await details('current', [5, 2]);
  await click('#stats-type [data-type=income]');
  await click('#stats-analyze');
  assert.equal((await context()).range.amountCents, 50);
  await details('range', [5]);
  await page.evaluate(() => { LedgerNative.changeDuringRead = true; drawStats(); });
  await page.locator('#stats-retry').waitFor({state: 'visible'});
  assert.equal(await context(), null);
  assert.ok(await page.locator('#stats-analyze').isDisabled());
  await click('#stats-retry');
  await click('#stats-analyze');
  assert.equal((await context()).revision, '3');
  await page.evaluate(() => { LedgerNative.fail = true; drawStats(); });
  await page.locator('#stats-retry').waitFor({state: 'visible'});
  assert.equal(await context(), null);
  assert.ok(await page.locator('#stats-analyze').isDisabled());
  await page.evaluate(() => { LedgerNative.fail = false; });
  await click('#stats-retry');
  await ready();
  assert.equal(await context(), null);
  await page.evaluate(() => { LedgerNative.revision = '4'; });
  await click('#stats-analyze');
  assert.equal(await context(), null);
  assert.match(await text('#stats-analysis'), /重新分析/);
  await click('#stats-analyze');
  assert.equal((await context()).revision, '4');
  await click('#stats-type [data-type=expense]');
  await click('#stats-reimbursement summary');
  await click('[data-reimbursement="notRequired"]');
  await click('#stats-analyze');
  assert.equal((await context()).range.amountCents, 250);
  await details('range', [4]);
  await period('week');
  await click('#stats-range');
  await page.locator('#stats-pick-date').fill('2008-01-06');
  assert.match(await text('#stats-pick-preview'), /2007-12-31 至 2008-01-06/);
  await click('#stats-pick-apply');
  async function fits() {
    assert.ok(await page.evaluate(() => ['#stats-month', '#stats-range', '.stats-toolbar', '#stats'].every(selector => {
      const node = document.querySelector(selector);
      return node.scrollWidth <= node.clientWidth + 1 && node.scrollHeight <= node.clientHeight + 1 ||
        selector === '#stats' && node.scrollWidth <= node.clientWidth + 1;
    })), '窄屏统计日期必须完整显示');
  }
  assert.match(await text('#stats-month'), /2007-12-31.*2008-01-06/);
  await fits();
  await click('#stats-analyze');
  assert.equal((await context()).range.amountCents, 1300);
  await page.evaluate(() => {
    LedgerUI.event('fontScale', 1.5);
    document.documentElement.style.fontSize = '24px';
  });
  await fits();
  assert.ok(await page.locator('#stats-analysis').evaluate(el => el.scrollWidth <= el.clientWidth + 1));
  await page.evaluate(() => {
    LedgerUI.event('fontScale', 1);
    document.documentElement.style.fontSize = '';
  });
  await details('range', [6, 7]);
  await period('year');
  await click('#stats-range');
  await page.selectOption('#stats-pick-year', '2008');
  await click('#stats-pick-apply');
  await ready();
  assert.equal(await text('#stats-compare-range'), '2008-01-01 至 2008-12-31 对比 2007-01-01 至 2007-12-31');
  await period('month');
  await click('#stats-range');
  assert.equal(await page.inputValue('#stats-pick-year'), '2024');
  const april = page.locator('#stats-pick-month [value="04"]');
  assert.equal(await april.evaluate(option => option.disabled), true);
  await page.selectOption('#stats-pick-year', '2008');
  assert.equal(await april.evaluate(option => option.disabled), false);
  await page.selectOption('#stats-pick-month', '02');
  await click('#stats-pick-apply');
  await ready();
  assert.equal(await text('#stats-compare-range'), '2008-02-01 至 2008-02-29 对比 2008-01-01 至 2008-01-31');
  await period('week');
  assert.match(await text('#stats-month'), /2007-12-31.*2008-01-06/);
  await period('custom');
  await click('#stats-range');
  await page.fill('#stats-pick-from', '2007-12-31');
  await page.fill('#stats-pick-through', '2007-12-30');
  await click('#stats-pick-apply');
  assert.match(await text('#stats-pick-error'), /早于/);
  await page.fill('#stats-pick-through', '2008-01-01');
  await click('#stats-pick-apply');
  await ready();
  await fits();
  assert.equal(await text('#stats-compare-range'), '2007-12-31 至 2008-01-01 对比 2007-12-29 至 2007-12-30');
  assert.match(await text('#stats-change'), /暂无/);
  const readsBeforeAnalyze = await page.evaluate(() => LedgerNative.assistantReads);
  await click('#stats-analyze');
  await details('previous', []);
  assert.deepEqual(await ledger(), original);
  assert.deepEqual(await page.evaluate(() => [LedgerNative.asks, LedgerNative.assistantReads]), [[], readsBeforeAnalyze]);
  await click('#stats .assistant-entry');
  assert.equal(await context(), null);
  await click('#asst-history-open');
  await click('#asst-history-close');
  await page.fill('#asst-question', '查今天');
  await click('#asst-send');
  const sends = await page.evaluate(() => LedgerNative.asks);
  assert.equal(sends.length, 1);
  const [[approval, question]] = sends;
  assert.equal(question, '查今天');
  assert.deepEqual(JSON.parse(approval), {sessionId: 'ordinary', question, policyRevision: 'policy-1', sessionRevision: 'session-1'});
  assert.deepEqual(errors, []);
}

async function checkPagedBreakdown(browser) {
  const page = await browser.newPage({offline: true, serviceWorkers: 'block', viewport: {width: 360, height: 720}});
  page.setDefaultTimeout(4000);
  try {
    await page.route(/^https?:/, route => route.abort());
    await page.addInitScript(installNative);
    await page.goto(entry);
    await page.evaluate(() => {
      const direction = 'EXPENSE', parent = '餐饮', child = '餐饮/外卖';
      const rows = Array.from({length: 8}, (_, index) => ({
        id: 8 - index, category: index === 4 || index === 7 ? parent : child,
        direction, occurredAt: Date.now(), state: 'POSTED', merchant: `合成${index}`, amountCents: 100, requiresReimbursement: true
      }));
      const summary = {totals: {expense: 800, expenseCount: 8, income: 0, incomeCount: 0},
        categories: [{direction, name: parent, count: 8, amount: 800}], buckets: [], top: [],
        subcategories: [{direction, name: parent, parent, count: 2, amount: 200},
          {direction, name: child, parent, count: 6, amount: 600}]};
      LedgerNative.statisticsRange = () => JSON.stringify({ok: true, summary});
      LedgerNative.pages = [];
      let failOnce = true;
      LedgerNative.statisticsRangeRecords = (from, through, dir, selection, at, id, filter) => {
        LedgerNative.pages.push([dir, JSON.parse(selection), at, id, filter]);
        if (id === 3 && failOnce) {
          failOnce = false;
          return JSON.stringify({ok: false});
        }
        const [path] = JSON.parse(selection);
        const rest = rows.filter(row => (path === parent || row.category === path) && (!id || row.id < id));
        const records = rest.slice(0, 2), hasMore = rest.length > records.length;
        const nextCursor = hasMore ? {id: records[1].id, occurredAt: records[1].occurredAt} : null;
        return JSON.stringify({ok: true, records, hasMore, nextCursor});
      };
    });
    const click = selector => page.locator(selector).click();
    const ids = () => page.locator('#sheet [data-category-record]').evaluateAll(nodes => nodes.map(n => +n.dataset.categoryRecord));
    async function open(selector) {
      await click('[data-ranking-category="餐饮"]');
      await click(selector);
      await page.locator('#sheet [data-category-record]').first().waitFor();
    }
    async function close() {
      await page.evaluate(() => LedgerUI.back());
      await page.locator('#sheet').waitFor({state: 'hidden'});
    }
    await click('#ledger [aria-label="统计"]');
    await click('#stats-reimbursement summary');
    await click('[data-reimbursement="required"]');
    await click('[data-stats-tab="structure"]');
    await open('[data-breakdown="餐饮"]');
    assert.deepEqual(await ids(), [4], '未细分应跨过连续两页二级账单');
    assert.match(await page.locator('#sheet .sheet-copy').innerText(), /2 笔 · ¥ 2$/);
    await click('#category-more');
    assert.match(await page.locator('#category-more').innerText(), /重试/);
    await click('#category-more');
    assert.deepEqual(await ids(), [4, 1]);
    assert.equal(await page.locator('#category-more').count(), 0);
    const now = await page.evaluate(() => Date.now());
    assert.deepEqual(await page.evaluate(() => LedgerNative.pages), [0, 7, 5, 3, 3].map(id =>
      ['EXPENSE', ['餐饮'], id ? now : 0, id, 'required']));
    await close();
    await open('[data-breakdown-all]');
    for (let i = 0; i < 3; i++) await click('#category-more');
    assert.deepEqual(await ids(), [8, 7, 6, 5, 4, 3, 2, 1]);
    await close();
    await open('[data-breakdown="餐饮/外卖"]');
    for (let i = 0; i < 2; i++) await click('#category-more');
    assert.deepEqual(await ids(), [8, 7, 6, 5, 3, 2]);
    await close();
    // 桥未给出可用路径或游标停滞时，保留重试位置，避免误报空账单或无限扫描。
    await page.evaluate(() => {
      const read = LedgerNative.statisticsRangeRecords;
      let attempt = 0;
      LedgerNative.statisticsRangeRecords = (...args) => {
        const result = JSON.parse(read(...args));
        if (args[5] === 7) {
          attempt++;
          if (attempt === 1) result.nextCursor.id = 7;
          if (attempt === 2) result.records[0].category = null;
        }
        return JSON.stringify(result);
      };
    });
    await click('[data-ranking-category="餐饮"]');
    await click('[data-breakdown="餐饮"]');
    const retry = page.locator('#category-more').filter({hasText: '重试'});
    await retry.click();
    await retry.click();
    await page.locator('#sheet [data-category-record]').first().waitFor();
    assert.deepEqual(await ids(), [4]);
  } finally { await page.close(); }
}

async function checkOfflineCategoryGroups(browser) {
  const page = await browser.newPage({offline: true, serviceWorkers: 'block'});
  try {
    await page.route(/^https?:/, route => route.abort());
    await page.goto(entry);
    const result = await page.evaluate(() => {
      categoryTree.expense = [{name: '会员/通讯', children: ['话费']}];
      customCategories.expense = [{name: '会员', parent: ''}, {name: '茶点', parent: '会员'}];
      const date = '2024-03-30';
      records = ['会员', '会员/茶点', '会员/通讯', '会员/通讯/话费'].map((category, i) => ({
        id: i + 1, category, direction: 'EXPENSE', state: 'POSTED', merchant: `合成店铺${i + 1}`,
        amountCents: 100, occurredAt: Date.parse(date + 'T12:00:00')
      }));
      const range = {from: date, through: date};
      const ranked = readStatistics(range).categories.map(({name, count}) => [name, count]);
      const matching = ['会员', '会员/通讯'].map(path => {
        showStatisticsDetails(path, range, 'EXPENSE', path, 2, 200);
        return [...document.querySelectorAll('[data-category-record]')].map(el => Number(el.dataset.categoryRecord)).sort();
      });
      return {ranked, matching};
    });
    assert.deepEqual(result, {ranked: [['会员', 2], ['会员/通讯', 2]], matching: [[1, 2], [3, 4]]});
    await page.evaluate(() => {
      const range = {from: '2024-03-30', through: '2024-03-30'};
      const summary = readStatistics(range);
      openCategoryBreakdown(summary, summary.categories.find(row => row.name === '会员/通讯'), range, 'EXPENSE');
    });
    await page.locator('[data-breakdown="会员/通讯"]').click();
    assert.deepEqual(await page.locator('#sheet [data-category-record]').evaluateAll(nodes => nodes.map(n => +n.dataset.categoryRecord)), [3]);
  } finally { await page.close(); }
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
  try {
    await checkPagedBreakdown(browser);
    await checkOfflineCategoryGroups(browser);
    await check(browser);
    console.log('通过：统计分层、自然周期与自定义、窄屏、报销与两期明细、版本失效、普通会话隔离、离线。');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
