'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || '../tools/ui-checks/node_modules/playwright');
const entry = pathToFileURL(path.resolve(__dirname, '../app/src/main/assets/web/index.html')).href;

function fixture() {
  Date.now = () => window.statisticsTestNow ?? new Date(2024, 2, 30, 12).getTime();
  const ok = result => JSON.stringify({ok: true, ...result});
  const days = ['2024-02-29', '2024-03-02', '2024-03-03', '2024-03-04', '2024-03-05', '2024-03-06', '2024-03-07', '2024-03-09', '2024-03-10'];
  const amounts = [900, 900, 0, -150, 100, 300, 900, 150, 900];
  const rows = days.map((date, index) => ({date, id: index + 1, direction: 'EXPENSE', state: 'POSTED',
    category: index % 2 ? '餐饮/外卖' : '餐饮', merchant: '仅本机商家', occurredAt: Date.parse(date + 'T09:00:00'),
    amountCents: amounts[index], statisticalAmountCents: amounts[index], requiresReimbursement: index % 2 === 0}));
  const incomeRow = {...rows[1], id: 10, direction: 'INCOME', amountCents: 450, statisticalAmountCents: 450};
  const dualRows = [...rows, {...rows[1], id: 11}, incomeRow, {...incomeRow, id: 12}];
  const categoryParent = category => category?.split('/')[0] || '未分类';
  function group(records, keyFor) {
    const out = new Map();
    for (const row of records) {
      const key = keyFor(row);
      const identity = `${row.direction}:${key}`;
      const item = out.get(identity) || {direction: row.direction, key, amount: 0, count: 0};
      item.amount += row.amountCents;
      item.count++;
      out.set(identity, item);
    }
    return [...out.values()];
  }
  function summarize(records, monthly) {
    const dimension = (type, keyFor, labelFor = key => key) => group(records, keyFor)
      .map(row => ({...row, label: labelFor(row.key), drill: {type, key: row.key}}));
    const totals = {expense: 0, expenseCount: 0, income: 0, incomeCount: 0};
    for (const row of records) {
      const key = row.direction.toLowerCase();
      totals[key] += row.amountCents;
      totals[key + 'Count']++;
    }
    return {totals,
      buckets: group(records, row => row.date.slice(0, monthly ? 7 : 10)), dailyBuckets: group(records, row => row.date),
      categories: group(records, row => categoryParent(row.category)).map(row => ({...row, name: row.key})),
      subcategories: group(records, row => row.category || '未分类')
        .map(row => ({...row, name: row.key, parent: categoryParent(row.key)})),
      top: records, merchants: dimension('merchant', row => row.id % 2 ? 'm1' : 'm2', () => '仅本机商家'),
      accounts: dimension('account', () => 'unknown', () => '未知账户'), hours: dimension('hour', () => '9', () => '09:00'),
      weekdays: dimension('weekday', row => String(new Date(row.occurredAt).getDay() || 7)),
      amountBands: dimension('amountBand', () => 'synthetic', () => '测试金额区间')};
  }
  const selected = (from, through, filter, records = rows) => records.filter(row => row.date >= from && row.date <= through &&
    (!filter || row.requiresReimbursement === (filter === 'required')));
  window.LedgerNative = {
    revision: '10', queries: [], updateCalls: 0, autoWrites: [], auto: false, asks: [], assistantReads: 0, remember() {},
    snapshotFirst(month) { return ok({month, records: [], ledgerView: {hasMore: false, summary: summarize([], false)},
      dataRevision: 'list-1', viewKey: 'k', channels: {}, accounts: [], recognitionTasks: [],
      automatic: {enabled: false, applications: []}, captureHealth: {ready: true}}); },
    recordDetails(id) {
      (this.recordReads ||= []).push(id);
      const record = (this.syntheticSample || rows).find(row => row.id === id);
      return record ? ok({record, rawText: '', history: []}) : ok({ok: false});
    },
    updateInfo() { return ok({version: '2.0.1', online: !this.offlineBuild, auto: this.auto, qa: !!this.qa}); },
    setUpdateAuto(value) { this.autoWrites.push(value); this.auto = value; },
    updateEntry() { this.updateCalls++; },
    statisticsRevision() { return this.revision; },
    statisticsRange(from, through, monthly, reimbursement) {
      if (this.fail) return ok({ok: false});
      const records = this.syntheticSample || (this.dual ? dualRows : rows);
      return ok({revision: this.legacyRange ? undefined : this.rangeRevision || this.revision,
        summary: summarize(selected(from, through, reimbursement, records), monthly)});
    },
    statisticsDimensionRecords(json) {
      const query = JSON.parse(json);
      this.queries.push(query);
      if (this.resetOnPage || query.expectedRevision !== this.revision) {
        this.resetOnPage = false;
        this.revision = String(+this.revision + 1);
        return ok({reset: true});
      }
      const {from, through, reimbursement, direction, drill, cursor} = query;
      const records = selected(from, through, reimbursement, this.syntheticSample || (this.dual ? dualRows : rows))
        .filter(row => row.direction === direction).filter(row => !drill ||
        drill.type === 'merchant' && (row.id % 2 ? 'm1' : 'm2') === drill.key ||
        drill.type === 'account' && drill.key === 'unknown' && !row.accountUid ||
        drill.type === 'categoryTree' && categoryParent(row.category) === drill.key ||
        drill.type === 'categoryExact' && row.category === drill.key)
        .filter(row => !cursor || row.occurredAt < cursor.occurredAt || row.occurredAt === cursor.occurredAt && row.id < cursor.id)
        .sort((a, b) => b.occurredAt - a.occurredAt || b.id - a.id);
      const [first] = records;
      return ok({revision: this.revision, records: records.slice(0, 1), hasMore: records.length > 1,
        nextCursor: records.length > 1 ? {occurredAt: first.occurredAt, id: first.id} : null});
    },
    assistantSnapshot() { this.assistantReads++; return ok({}); },
    assistantAsk(...args) { this.asks.push(args); return ok({}); }
  };
}

async function checkReviewedRegressions(browser) {
  const heat = date => `.stats-heat-month button[data-heat-date="${date}"]`;
  const cases = {
    '旧桥未关联账户文案、原查询键与账单详情': async page => {
      await page.evaluate(() => go('stats'));
      await waitForStatistics(page);
      await page.locator('[data-stats-tab="structure"]').click();
      const account = page.locator('[data-stats-dimension="accounts"] button');
      assert.match(await account.innerText(), /未关联账户/);
      await account.click();
      assert.equal(await page.locator('#sheet-title').innerText(), '未关联账户');
      assert.deepEqual(await page.evaluate(() => LedgerNative.queries.at(-1).drill), {type: 'account', key: 'unknown'});
      await page.locator('#sheet [data-category-record]').click();
      await page.locator('#record-panel').waitFor();
      assert.equal(await page.locator('#record-account').innerText(), '未关联账户');
    },
    '旧 Chromium 与旧桥': async page => {
      await page.evaluate(() => go('stats'));
      await waitForStatistics(page);
      assert.equal(await page.locator('#stats-page-status').isVisible(), false, '旧 Chromium 应能读取带版本的统计');
      await page.evaluate(() => { LedgerNative.rangeRevision = '9'; drawStats(); });
      await page.locator('#stats-retry').waitFor();
      assert.equal(await page.locator('#stats-analyze').isDisabled(), true);
      await page.evaluate(() => { LedgerNative.legacyRange = true; drawStats(); });
      await waitForStatistics(page);
      assert.equal(await page.locator('#stats-page-status').isVisible(), false, '旧桥可省略统计响应的版本');
      await page.evaluate(() => { LedgerNative.legacyRange = false; LedgerNative.rangeRevision = null; drawStats(); });
      await page.locator('[data-stats-tab="structure"]').click();
      assert.match(await page.locator('[data-stats-dimension="merchants"]').innerText(), /仅本机商家/);
    },
    '原生恢复跨午夜': async page => {
      await startHeat(page);
      await page.locator('#stats-analyze').click();
      assert.equal(await page.locator('#stats-analysis').isVisible(), true);
      assert.equal(await page.locator(heat('2024-03-16')).count(), 0);
      await page.evaluate(() => { window.statisticsTestNow += 3600000; LedgerUI.event('refresh'); });
      assert.match(await page.locator('#stats-range').getAttribute('aria-label'), /2024-03-16/);
      assert.equal(await page.locator('#stats-analysis').isVisible(), false);
      for (const day of ['2024-03-15', '2024-03-16']) await checkHeatDrill(page, day);
    },
    '浏览器后台跨午夜': async page => {
      await startHeat(page);
      await page.evaluate(() => {
        Object.defineProperty(document, 'visibilityState', {configurable: true, value: 'hidden'});
        document.dispatchEvent(new Event('visibilitychange'));
        window.statisticsTestNow += 3600000;
        document.dispatchEvent(new Event('visibilitychange'));
      });
      assert.equal(await page.locator(heat('2024-03-16')).count(), 0, '后台不应刷新统计');
      await page.evaluate(() => {
        Object.defineProperty(document, 'visibilityState', {configurable: true, value: 'visible'});
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await checkHeatDrill(page, '2024-03-16');
    },
    '上海前台下一午夜自动更新': async page => {
      await startHeat(page);
      await page.evaluate(() => {
        const nearMidnight = Date.parse('2024-03-15T23:59:59.650+08:00');
        const start = performance.now();
        Date.now = () => nearMidnight + Math.floor(performance.now() - start);
        drawStats();
      });
      await page.locator(heat('2024-03-16')).waitFor({timeout: 2200});
      assert.match(await page.locator('#stats-range').getAttribute('aria-label'), /2024-03-16/);
      await checkHeatDrill(page, '2024-03-16');
    },
    '午夜定时器生命周期': async page => {
      await page.evaluate(() => {
        const schedule = window.setTimeout.bind(window), cancel = window.clearTimeout.bind(window);
        const noon = Date.parse('2024-03-15T12:00:00+08:00');
        window.statisticsTestNow = noon;
        window.midnightTimers = new Set();
        window.setTimeout = (callback, delay, ...args) => {
          const id = schedule(callback, delay, ...args);
          if (delay === 12 * 3600000) midnightTimers.add(id);
          return id;
        };
        window.clearTimeout = id => { midnightTimers.delete(id); cancel(id); };
        go('stats');
      });
      const count = () => page.evaluate(() => midnightTimers.size);
      const visible = value => page.evaluate(value => {
        Object.defineProperty(document, 'visibilityState', {configurable: true, value});
        document.dispatchEvent(new Event('visibilitychange'));
      }, value);
      assert.equal(await count(), 1);
      await visible('hidden');
      assert.equal(await count(), 0);
      await visible('visible');
      assert.equal(await count(), 1);
      await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
      assert.equal(await count(), 0);
      await page.evaluate(() => window.dispatchEvent(new Event('pageshow')));
      assert.equal(await count(), 1);
      await page.evaluate(() => go('ledger'));
      assert.equal(await count(), 0);
    },
    '过期热力格提示重选': async page => {
      await startHeat(page);
      await page.evaluate(selector => {
        window.statisticsTestNow += 3600000;
        document.querySelector(selector).click();
      }, heat('2024-03-15'));
      assert.match(await page.locator('.toast.show').innerText({timeout: 800}), /日期.*重新选择/);
      assert.deepEqual(await page.evaluate(() => LedgerNative.queries), []);
      await checkHeatDrill(page, '2024-03-16');
    },
    '慢同步桥前绘制加载态并合并筛选': async page => {
      await page.evaluate(() => go('stats'));
      await page.locator('#analysis-total').waitFor();
      assert.equal(await page.locator('#analysis-total').innerText(), '¥ 31');
      await page.evaluate(() => {
        const status = document.getElementById('stats-page-status');
        window.loadFrames = [];
        window.slowReads = [];
        const read = LedgerNative.statisticsRange;
        LedgerNative.syntheticSample = ['2024-03-26', '2024-03-19'].map((date, index) => ({date, id: index + 1,
          direction: 'EXPENSE', amountCents: index ? 300 : 900, requiresReimbursement: true}));
        LedgerNative.statisticsRange = function (...args) {
          slowReads.push({args, frames: [...loadFrames], visible: !!status.getClientRects().length});
          const end = performance.now() + 55;
          while (performance.now() < end) { /* 模拟阻塞主线程的原生桥。 */ }
          return read.apply(this, args);
        };
        const loadingVisible = () => !!status.getClientRects().length && /正在加载/.test(status.textContent) &&
          !document.querySelector('[data-stats-panel]:not([hidden])');
        requestAnimationFrame(() => {
          loadFrames.push(loadingVisible());
          document.querySelector('[data-period="week"]').click();
          document.querySelector('#stats-reimbursement [data-reimbursement="required"]').click();
          document.querySelector('[data-stats-tab="structure"]').click();
          requestAnimationFrame(() => {
            document.querySelector('[data-stats-tab="trend"]').click();
            document.querySelector('[data-stats-tab="overview"]').click();
            loadFrames.push(loadingVisible());
          });
        });
        document.querySelector('[data-period="year"]').click();
      });
      await page.waitForFunction(() => window.slowReads?.length && document.getElementById('stats-page-status').hidden);
      const reads = await page.evaluate(() => slowReads);
      assert.deepEqual(reads.map(read => read.args), [
        ['2024-03-25', '2024-03-30', false, 'required'], ['2024-03-18', '2024-03-23', true, 'required']
      ]);
      assert.ok(reads.every(read => read.visible && read.frames.length === 2 && read.frames.every(Boolean)));
      assert.match(await page.locator('#stats-range').getAttribute('aria-label'), /2024-03-25.*2024-03-30/);
      assert.equal(await page.locator('#stats-reimbursement-value').innerText(), '需要报销');
      assert.equal(await page.locator('#analysis-total').isVisible(), true);
      assert.equal(await page.locator('#analysis-total').innerText(), '¥ 9');
      assert.equal(await page.locator('#stats-change').innerText(), '较上周增加 200%');
      await page.locator('[data-stats-tab="structure"]').click();
      assert.equal(await page.locator('#stats-total').isVisible(), true);
      assert.equal(await page.locator('#stats-total').innerText(), '¥ 9');
      assert.equal(await page.locator('#stats-count').innerText(), '共 1 笔');
      assert.deepEqual(await page.evaluate(() => slowReads.length), 2, '切栏应复用最后一次快照');
    },
    '历史分类明细进入编辑并恢复': async page => {
      await page.evaluate(() => {
        const row = (id, date, direction, category) => ({id, date, occurredAt: Date.parse(`${date}T09:00:00`),
          state: 'POSTED', source: 'MANUAL', direction, category, merchant: `合成商家${id}`, amountCents: 100});
        LedgerNative.syntheticSample = [row(81, '2009-02-05', 'EXPENSE', '餐饮'), row(82, '2009-02-05', 'EXPENSE', '交通'),
          row(83, '2009-01-05', 'EXPENSE', '餐饮'), row(84, '2009-02-05', 'INCOME', '餐饮')];
        go('stats');
      });
      await page.locator('#stats-range').click();
      await page.locator('#stats-pick-year').selectOption('2009');
      await page.locator('#stats-pick-month').selectOption('02');
      await page.locator('#stats-pick-apply').click();
      await page.locator('#sheet').waitFor({state: 'hidden'});
      await page.locator('[data-stats-tab="structure"]').click();
      const category = page.locator('#ranking [data-ranking-category="餐饮"]');
      await category.click();
      const details = page.locator('#sheet [data-category-record]');
      await details.first().waitFor();
      assert.deepEqual(await details.evaluateAll(rows => rows.map(row => row.dataset.categoryRecord)), ['81']);
      assert.deepEqual(await page.evaluate(() => LedgerNative.queries.map(({from, through, direction, drill}) =>
        [from, through, direction, drill])), [['2009-02-01', '2009-02-28', 'EXPENSE', {type: 'categoryTree', key: '餐饮'}]]);
      await details.click();
      await page.locator('#record-panel').waitFor();
      assert.equal(await page.locator('#record-panel').evaluate(panel => panel.open), true);
      assert.deepEqual(await page.evaluate(() => [page, draft.id, LedgerNative.recordReads]), ['stats', 81, [81]]);
      await page.evaluate(() => LedgerUI.back());
      await details.waitFor();
      assert.equal(await page.locator('#record-panel').isVisible(), false);
      assert.deepEqual(await details.evaluateAll(rows => rows.map(row => row.dataset.categoryRecord)), ['81']);
    },
    '统计换版加载时隐藏旧合计、排行和明细': async page => {
      await page.evaluate(() => go('stats'));
      await waitForStatistics(page);
      assert.equal(await page.locator('#analysis-total').innerText(), '¥ 31');
      assert.equal(await page.locator('#analysis-total').isVisible(), true);
      const top = page.locator('#stats-top [data-top-record]').first();
      assert.match(await top.innerText(), /仅本机商家/);
      assert.equal(await top.isVisible(), true);
      await page.locator('#stats-summary [data-summary-drill]').first().click();
      const detail = page.locator('#sheet [data-category-record]').first();
      assert.match(await detail.innerText(), /仅本机商家/);
      assert.equal(await detail.isVisible(), true);

      await page.evaluate(() => {
        const visible = selector => !!document.querySelector(selector)?.getClientRects().length;
        const sample = phase => ({phase, loading: visible('#stats-page-status') &&
          /正在加载/.test(document.getElementById('stats-page-status').textContent),
          total: visible('#analysis-total'), top: visible('#stats-top [data-top-record]'),
          detail: visible('#sheet [data-category-record]')});
        window.revisionFrames = [];
        window.staleRecordReads = 0;
        LedgerNative.recordDetails = () => { staleRecordReads++; return JSON.stringify({ok: false}); };
        const oldControls = ['#stats-top [data-top-record]', '#stats-summary [data-summary-drill]',
          '#sheet [data-category-record]'].map(selector => document.querySelector(selector));
        const read = LedgerNative.statisticsRange;
        LedgerNative.statisticsRange = function (...args) {
          revisionFrames.push(sample('读取汇总'));
          return read.apply(this, args);
        };
        LedgerNative.syntheticSample = [];
        LedgerNative.revision = '11';
        LedgerUI.event('refresh');
        revisionFrames.push(sample('收到刷新'));
        const previousQueries = LedgerNative.queries.length;
        oldControls.forEach(button => button.click());
        window.staleDrillReads = LedgerNative.queries.length - previousQueries;
        requestAnimationFrame(() => revisionFrames.push(sample('加载帧')));
      });
      await waitForStatistics(page);
      const frames = await page.evaluate(() => revisionFrames);
      for (const phase of ['收到刷新', '加载帧', '读取汇总']) {
        assert.deepEqual(frames.find(frame => frame.phase === phase),
          {phase, loading: true, total: false, top: false, detail: false});
      }
      assert.deepEqual(await page.evaluate(() => [staleRecordReads, staleDrillReads]), [0, 0]);
      assert.match(await page.locator('#stats-page-status').innerText(), /本期暂无账单/);
      assert.equal(await page.locator('#analysis-total').isVisible(), false);
      assert.equal(await top.isVisible(), false);
      assert.equal(await detail.count(), 0);
      assert.equal(await page.locator('#sheet').isVisible(), false);
    },
    'pageshow 同日换时区': async page => {
      const cdp = await page.context().newCDPSession(page);
      await cdp.send('Emulation.setTimezoneOverride', {timezoneId: 'Asia/Shanghai'});
      await page.evaluate(() => {
        window.statisticsTestNow = Date.parse('2024-03-15T04:00:00Z');
        Date.now = () => window.statisticsTestNow;
        records = [{id: 81, state: 'POSTED', direction: 'EXPENSE', category: '餐饮', amountCents: 200,
          occurredAt: Date.parse('2024-03-14T16:30:00Z')}];
        go('stats');
      });
      await page.locator('[data-stats-tab="trend"]').click();
      await page.locator('[data-chart-mode="heatmap"]').click();
      assert.equal(await page.locator(heat('2024-03-15')).getAttribute('data-heat-state'), 'level-4');
      await page.locator('#stats-analyze').click();
      assert.equal(await page.locator('#stats-analysis').isVisible(), true);
      await cdp.send('Emulation.setTimezoneOverride', {timezoneId: 'Europe/London'});
      assert.equal(await page.evaluate(() => Intl.DateTimeFormat().resolvedOptions().timeZone), 'Europe/London');
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true})));
      assert.match(await page.locator('#stats-range').getAttribute('aria-label'), /2024-03-15/);
      assert.equal(await page.locator(heat('2024-03-15')).getAttribute('data-heat-state'), 'empty');
      assert.equal(await page.locator(heat('2024-03-14')).getAttribute('data-heat-state'), 'level-4');
      assert.equal(await page.locator('#stats-analysis').isVisible(), false);
      await page.locator(heat('2024-03-14')).press('Enter');
      assert.equal(await page.locator('[data-category-record="81"]').count(), 1);
    },
    '单有效点': async page => {
      for (const cents of [100, 0]) {
        await sample(page, [['2024-03-02', cents]]);
        for (const mode of ['line', 'cumulative', 'bar']) {
          await page.locator(`[data-chart-mode="${mode}"]`).click();
          assert.equal(await page.locator('#stats-trend-content polyline').count(), 0, mode);
          const marks = page.locator('.stats-line-mark, .stats-bar-mark');
          assert.equal(await marks.count(), 1, mode);
          assert.equal(await marks.first().evaluate(mark => mark.closest('[data-bucket]').dataset.bucket), '2024-03-02');
        }
      }
      await page.locator('[data-bucket="2024-03-02"]').press('Enter');
      assert.match(await page.locator('#sheet .sheet-copy').innerText(), /1 笔 · ¥ 0/);
    },
    '累计数值与当天明细': async page => {
      await sample(page, [['2024-03-01', 100], ['2024-03-02', 200]]);
      await page.locator('[data-chart-mode="cumulative"]').click();
      const day = '2024-03-02';
      assert.match(await page.locator(`[data-bucket="${day}"]`).getAttribute('aria-label'), /累计支出 ¥ 3，本期间 1 笔/);
      await page.locator('.stats-trend-values summary').click();
      const date = page.locator(`[data-table-date="${day}"]`);
      assert.equal(await date.locator('xpath=ancestor::tr/td').innerText(), '¥ 3 · 1 笔');
      assert.match(await page.locator('.stats-value-table thead').innerText(), /累计支出 · 笔数/);
      await date.press('Enter');
      assert.match(await page.locator('#sheet .sheet-copy').innerText(), /1 笔 · ¥ 2/);
      assert.equal(await page.locator('[data-category-record="2"]').count(), 1);
    },
    '自动检查仅在原生设置': async page => {
      await page.evaluate(() => go('settings'));
      assert.equal(await page.getByRole('switch', {name: '自动检查更新'}).count(), 0);
      await page.locator('#settings details', {has: page.locator('#version-update-entry')}).locator('summary').click();
      await page.locator('#version-update-entry').click();
      await page.evaluate(() => { LedgerNative.auto = true; LedgerUI.event('refresh'); go('settings'); });
      assert.equal(await page.getByRole('switch', {name: '自动检查更新'}).count(), 0);
      await page.locator('#version-update-entry').click();
      assert.deepEqual(await page.evaluate(() => [LedgerNative.updateCalls, LedgerNative.auto, LedgerNative.autoWrites]), [2, true, []]);
    }
  };
  async function startHeat(page) {
    await page.evaluate(() => {
      window.statisticsTestNow = Date.parse('2024-03-15T23:30:00+08:00');
      LedgerNative.snapshotFirst = () => JSON.stringify({ok: true, unchanged: true});
      go('stats');
    });
    await page.locator('[data-stats-tab="trend"]').click();
    await page.locator('[data-chart-mode="heatmap"]').click();
    assert.equal(await page.locator(heat('2024-03-15')).count(), 1);
  }
  async function checkHeatDrill(page, day) {
    await page.locator(heat(day)).waitFor();
    await page.locator(heat(day)).press('Enter');
    assert.deepEqual(await page.evaluate(() => {
      const last = LedgerNative.queries[LedgerNative.queries.length - 1];
      return [last?.from, last?.through, last?.expectedRevision];
    }), [day, day, '10']);
    await page.evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
  }
  async function sample(page, days) {
    await page.evaluate(days => {
      LedgerNative.syntheticSample = days.map(([date, cents], index) => ({date, id: index + 1, state: 'POSTED',
        direction: 'EXPENSE', category: '餐饮', amountCents: cents, statisticalAmountCents: cents,
        occurredAt: Date.parse(date + 'T09:00:00')}));
      go('stats');
    }, days);
    await page.locator('[data-stats-tab="trend"]').click();
  }
  const failures = [];
  for (const [name, run] of Object.entries(cases)) {
    const page = await browser.newPage({timezoneId: name === 'pageshow 同日换时区' ? undefined : 'Asia/Shanghai',
      reducedMotion: name === '历史分类明细进入编辑并恢复' ? 'no-preference' : 'reduce',
      offline: true, serviceWorkers: 'block'});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
    page.setDefaultTimeout(2800);
    try {
      if (name !== 'pageshow 同日换时区') await page.addInitScript(fixture);
      if (name === '旧 Chromium 与旧桥') await page.addInitScript(() => {
        Object.hasOwn = undefined;
        Array.prototype.at = undefined;
      });
      await page.goto(entry);
      await run(page);
      assert.deepEqual(errors, []);
      console.log(`通过：${name}`);
    } catch (error) {
      failures.push(error);
      console.error(`失败：${name}\n${error.stack}`);
    } finally { await page.close(); }
  }
  assert.equal(failures.length, 0, '复核回归用例失败数');
}

async function waitForStatistics(page) {
  await page.waitForFunction(() => document.getElementById('stats-page-status').textContent !== '正在加载统计…');
}

async function checkPreview(browser) {
  const page = await browser.newPage({viewport: {width: 320, height: 720}, timezoneId: 'Asia/Shanghai',
    colorScheme: 'dark', reducedMotion: 'reduce', hasTouch: true, offline: true, serviceWorkers: 'block'});
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
  page.setDefaultTimeout(2800);
  await page.addInitScript(() => { Date.now = () => new Date(2024, 2, 30, 12).getTime(); });
  await page.goto(entry);
  const result = await page.evaluate(() => {
    const row = (id, time, net, extra = {}) => ({id, state: 'POSTED', direction: 'EXPENSE', category: '餐饮',
      occurredAt: Date.parse(time), statisticalAmountCents: net, amountCents: 8000, merchant: ' 合成店 ',
      accountUid: 'account-fixture', requiresReimbursement: true, ...extra});
    const same = '2024-03-03T09:00:00';
    accounts = [{uid: 'account-fixture', name: '合成账户'}];
    records = [row(1, '2024-02-29T23:00:00', 0, {merchant: ' ', accountUid: 'missing'}), row(2, same, 900),
      row(3, same, 900), row(4, '2024-03-04T01:00:00', -10, {requiresReimbursement: false}),
      row(5, same, 0, {direction: 'INCOME'}), row(6, same, -3, {direction: 'INCOME'}),
      row(7, same, 2000, {state: 'REVIEW'}), row(8, '2024-04-01T00:00:00', 10000),
      row(9, same, 2000, {direction: 'INCOME', merchant: '合成收入商家', merchantKey: 'profile-9'})];
    LedgerUI.event('fontScale', 1.5);
    go('stats');
    const year = {from: '2024-01-01', through: '2024-03-30', monthly: true};
    return {year: readStatistics(year, ''), required: readStatistics({...year, from: '2024-03-01', monthly: false}, 'required')};
  });
  const {year, required} = result;
  assert.deepEqual(year.totals, {income: 2000, expense: 1790, incomeCount: 1, expenseCount: 4});
  assert.deepEqual(required.totals, {income: 2000, expense: 1800, incomeCount: 1, expenseCount: 2});
  assert.deepEqual(year.buckets.filter(row => row.direction === 'EXPENSE').map(row => [row.key, row.amount, row.count]),
    [['2024-02', 0, 1], ['2024-03', 1790, 3]]);
  assert.deepEqual(year.dailyBuckets.filter(row => row.direction === 'EXPENSE').map(row => [row.key, row.amount, row.count]),
    [['2024-02-29', 0, 1], ['2024-03-03', 1800, 2], ['2024-03-04', -10, 1]]);
  assert.deepEqual(required.top.filter(row => row.direction === 'EXPENSE').map(row => row.id), [3, 2]);
  for (const [key, type, value, amount, count, label] of [
    ['merchants', 'merchant', 'text:合成店', 1790, 3, '合成店'], ['merchants', 'merchant', 'unfilled', 0, 1, '未填写商家'],
    ['accounts', 'account', 'account:account-fixture', 1790, 3, '合成账户'], ['accounts', 'account', 'unknown', 0, 1, '未关联账户'],
    ['hours', 'hour', '9', 1800, 2, '09:00'], ['weekdays', 'weekday', '7', 1800, 2, '周日'],
    ['amountBands', 'amountBand', 'negative', -10, 1, '负净额'], ['amountBands', 'amountBand', 'zero', 0, 1, '0 元']]) {
    assert.deepEqual(year[key].find(row => row.direction === 'EXPENSE' && row.key === value),
      {direction: 'EXPENSE', key: value, label, amount, count, drill: {type, key: value}});
  }
  assert.equal(year.merchants.find(row => row.direction === 'INCOME').key, 'merchant:profile-9');
  assert.equal(required.dailyBuckets.length, 2);
  const tap = selector => page.locator(selector).tap();
  const tab = name => tap(`[data-stats-tab="${name}"]`);
  const close = async () => {
    await page.evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
  };
  const ids = () => page.locator('[data-category-record]').evaluateAll(nodes => nodes.map(node => +node.dataset.categoryRecord));
  await tab('trend');
  await tap('[data-chart-mode="heatmap"]');
  assert.equal(await page.locator('.stats-heat-month').count(), 1);
  assert.equal(await page.locator('.stats-heat-month [data-heat-state="outside"]').count(), 1);
  assert.equal(await page.locator('.stats-heat-month [data-heat-state="empty"]').count(), 28);
  assert.match(await page.locator('.stats-heat-legend').innerText(), /¥ 13\.51 至 ¥ 18/);
  await tap('#stats-period [data-period="year"]');
  assert.equal(await page.locator('.stats-heat-month').count(), 3);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth === innerWidth), '年度热力图大字布局溢出');
  const cell = page.locator('.stats-heat-month [data-heat-date="2024-02-29"]');
  await cell.scrollIntoViewIfNeeded();
  const {x, y, width, height} = await cell.boundingBox();
  const touchPoints = [{x: x + width / 2, y: y + height / 2}];
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints});
  await page.waitForFunction(() => document.querySelector('.stats-heat-inspect').textContent.includes('2024-02-29'));
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  assert.match(await page.locator('.stats-heat-inspect').innerText(), /2024-02-29.*¥ 0.*1 笔/);
  assert.equal(await page.locator('#sheet').isVisible(), false);
  await cell.tap();
  assert.deepEqual(await ids(), [1]);
  await close();
  await tap('#stats-reimbursement summary');
  await tap('#stats-reimbursement [data-reimbursement="required"]');
  for (const [section, selectors] of [
    ['structure', ['merchants', 'accounts']], ['analysis', ['hours', 'weekdays', 'amountBands']]]) {
    await tab(section);
    for (const key of selectors) {
      await page.locator(`[data-stats-dimension="${key}"] button`).filter({hasText: /2 笔/}).tap();
      assert.deepEqual(await ids(), [3, 2], key);
      assert.match(await page.locator('#sheet .sheet-copy').innerText(), /2 笔 · ¥ 18/);
      await close();
    }
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth === innerWidth), `${section} 大字布局溢出`);
  }
  await page.evaluate(() => { records = records.filter(row => row.id === 1 || row.id === 4); drawStats(); });
  await tap('#stats-reimbursement summary');
  await tap('#stats-reimbursement [data-reimbursement=""]');
  await tab('trend');
  assert.equal(await page.locator('.stats-heat-highest').count(), 0);
  assert.equal(await page.locator('.stats-heat-month [data-heat-state="zero"]').count(), 1);
  assert.equal(await page.locator('.stats-heat-month [data-heat-state="negative"]').count(), 1);
  await page.evaluate(() => {
    records.push({id: 13, state: 'POSTED', direction: 'EXPENSE', category: '餐饮',
      occurredAt: Date.parse('2024-03-05T09:00:00'), amountCents: 20, statisticalAmountCents: 20});
    drawStats();
  });
  await tab('analysis');
  for (const key of ['hours', 'weekdays', 'amountBands']) {
    const module = page.locator(`[data-stats-dimension="${key}"]`);
    const bars = module.locator('.stats-dimension-bar');
    assert.deepEqual(await bars.evaluateAll(nodes => nodes.map(node => [node.getAttribute('aria-hidden'),
      node.dataset.sign, Math.round(parseFloat(getComputedStyle(node, '::after').width) / node.clientWidth * 100)])),
    [['true', 'positive', 100], ['true', 'zero', 0], ['true', 'negative', 50]], key);
    const negative = module.getByRole('button', {name: /1 笔.*−¥ 0\.1$/});
    await negative.press('Enter');
    assert.deepEqual(await ids(), [4]);
    await close();
  }
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth === innerWidth), '分析条形图大字布局溢出');
  assert.deepEqual(errors, []);
  await page.close();
}

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH, args: ['--disable-background-networking']});
  try {
    if (process.argv.includes('--preview-only')) { await checkPreview(browser); return; }
    await checkReviewedRegressions(browser);
    if (process.argv.includes('--review-only')) return;
    const page = await browser.newPage({viewport: {width: 320, height: 720}, timezoneId: 'Asia/Shanghai',
      colorScheme: 'dark', reducedMotion: 'reduce', offline: true, serviceWorkers: 'block'});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route(/^https?:/, route => { errors.push(route.request().url()); return route.abort(); });
    page.setDefaultTimeout(2800);
    await page.addInitScript(fixture);
    await page.goto(entry);
    const click = selector => page.locator(selector).click();
    const text = selector => page.locator(selector).textContent();
    const tab = name => click(`[data-stats-tab="${name}"]`);
    const evaluate = fn => page.evaluate(fn);
    await evaluate(() => go('settings'));
    assert.equal(await evaluate(() => document.querySelector('#vision-ai-entry')?.classList.contains('settings-direct-entry')), true);
    assert.deepEqual(await evaluate(() => Array.from(document.querySelectorAll('.account-preferences > button'),
      button => button.id || button.className)), ['bill-report-entry', 'merchant-profiles-entry',
      'category-management-entry', 'panel-library-entry', 'popup-editor-entry', 'privacy-lock-entry',
      'backup', 'version-update-entry', 'privacy-banner', 'about-app']);
    await page.locator('#settings details', {has: page.locator('#category-management-entry')}).locator('summary').click();
    await click('#category-management-entry');
    assert.equal(await text('#category-manager h2'), '分类管理');
    await click('#category-manager [data-kind=income]');
    assert.equal(await page.locator('#category-manager [data-kind=income]').getAttribute('aria-pressed'), 'true');
    await evaluate(() => closeSheet(false));
    await page.locator('#settings details', {has: page.locator('#version-update-entry')}).locator('summary').click();
    assert.match(await text('#version-update-entry'), /版本更新/);
    await click('#version-update-entry');
    assert.equal(await evaluate(() => LedgerNative.updateCalls), 1);
    await evaluate(() => { LedgerNative.qa = true; drawSettings(); });
    await evaluate(() => document.getElementById('version-update-entry').click());
    assert.ok(await page.locator('#version-update-entry').isDisabled());
    assert.equal(await evaluate(() => LedgerNative.updateCalls), 1);
    await evaluate(() => { LedgerNative.qa = false; LedgerNative.offlineBuild = true; drawSettings(); });
    assert.ok(await page.locator('#version-update-entry').isDisabled());
    await evaluate(() => document.getElementById('version-update-entry').click());
    assert.equal(await evaluate(() => LedgerNative.updateCalls), 1);
    await evaluate(() => go('stats'));
    await evaluate(() => LedgerUI.event('fontScale', 1.5));
    await waitForStatistics(page);
    assert.ok(await evaluate(() => document.body.matches('.large-text') &&
      matchMedia('(prefers-reduced-motion: reduce)').matches && getComputedStyle(document.documentElement).colorScheme === 'dark'));
    assert.equal(await page.locator('[data-stats-tab]').count(), 4);
    assert.equal(await page.locator('#stats-summary [data-summary-bucket]').count(), 5);
    assert.doesNotMatch(await text('#stats-summary thead'), /收入/);
    const average = await text('#stats-summary .summary-average');
    await click('#stats-summary [data-summary-mode="expanded"]');
    assert.equal(await page.locator('#stats-summary [data-summary-bucket]').count(), 8);
    await click('#stats-summary [data-summary-mode="complete"]');
    assert.equal(await page.locator('#stats-summary [data-summary-bucket]').count(), 30);
    assert.equal(await text('#stats-summary .summary-average'), average);
    await tab('trend');
    const zeroLine = await page.locator('.stats-chart-axis').evaluate(axis => parseFloat(getComputedStyle(axis, '::before').top));
    assert.ok(zeroLine > 80 && zeroLine < 128, `混合正负值的零线应位于图内，实际为 ${zeroLine}`);
    assert.equal(await page.locator('[data-bucket="2024-03-04"] .stats-negative-mark').count(), 1);
    await evaluate(() => { LedgerNative.dual = true; drawStats(); });
    await click('[data-chart-mode="dual"]');
    const marks = await page.locator('[data-bucket="2024-03-02"] .stats-bar-mark').evaluateAll(nodes => nodes.map(node => [
      parseFloat(node.style.getPropertyValue('--mark-height')), getComputedStyle(node).backgroundColor,
    ]));
    assert.equal(marks.length, 2);
    assert.ok(Math.abs(marks[0][0] / marks[1][0] - 2) < 0.001 && marks[0][1] !== marks[1][1]);
    await click('[data-bucket="2024-03-02"]');
    assert.deepEqual(await evaluate(() => LedgerNative.queries.slice(-2).map(query => [query.direction, query.expectedRevision, query.cursor])),
      [['INCOME', '10', null], ['EXPENSE', '10', null]]);
    await click('[data-stats-more="0"]');
    await evaluate(() => { LedgerNative.resetOnPage = true; });
    await click('[data-stats-more="1"]');
    assert.deepEqual(await evaluate(() => LedgerNative.queries.slice(-2).map(query => [query.direction, query.expectedRevision, query.cursor])),
      [['INCOME', '11', null], ['EXPENSE', '11', null]]);
    assert.deepEqual(await page.locator('[data-category-record]').evaluateAll(nodes => nodes.map(node => +node.dataset.categoryRecord)), [12, 11]);
    await evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
    await evaluate(() => { LedgerNative.dual = false; LedgerNative.revision = '10'; LedgerNative.queries.length = 0; drawStats(); });
    await click('[data-chart-mode="cumulative"]');
    assert.match(await page.locator('[data-bucket="2024-03-04"]').getAttribute('aria-label'), /累计支出 ¥ 7\.5，本期间 1 笔/);
    await click('[data-chart-mode="heatmap"]');
    assert.equal(await page.locator('[data-heat-state="zero"]').count(), 1);
    assert.equal(await page.locator('[data-heat-state="negative"]').count(), 1);
    assert.equal(await page.locator('.stats-heat-highest [data-heat-date]').count(), 3);
    await click('#stats-period [data-period="year"]');
    await waitForStatistics(page);
    assert.equal(await page.locator('.stats-heat-month [data-heat-date="2024-02-29"]').count(), 1);
    const cell = page.locator('.stats-heat-month [data-heat-date="2024-02-29"]');
    await cell.scrollIntoViewIfNeeded();
    const {x, y, width, height} = await cell.boundingBox();
    await page.mouse.move(x + width / 2, y + height / 2);
    await page.mouse.down();
    await page.waitForFunction(() => document.querySelector('.stats-heat-inspect').textContent.includes('2024-02-29'));
    await page.mouse.up();
    assert.equal(await evaluate(() => LedgerNative.queries.length), 0);
    assert.match(await text('.stats-heat-inspect'), /2024-02-29.*¥ 9.*1 笔/);
    await page.locator('.stats-heat-month [data-heat-date="2024-02-29"]').press('Enter');
    assert.deepEqual(await evaluate(() => LedgerNative.queries.at(-1)), {from: '2024-02-29', through: '2024-02-29',
      reimbursement: '', direction: 'EXPENSE', drill: null, cursor: null, expectedRevision: '10'});
    await evaluate(() => LedgerUI.event('refresh'));
    await evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
    await waitForStatistics(page);
    assert.ok(await cell.evaluate(node => node === document.activeElement), '刷新后焦点应返回所选日历格');
    await tab('structure');
    await page.locator('[data-stats-dimension="merchants"] .stats-dimension-row').first().click();
    const first = await evaluate(() => LedgerNative.queries.at(-1));
    assert.equal(first.drill.type, 'merchant');
    await click('#category-more');
    assert.ok((await evaluate(() => LedgerNative.queries.at(-1))).cursor.id > 0);
    await evaluate(() => { LedgerNative.resetOnPage = true; });
    await click('#category-more');
    assert.deepEqual(await evaluate(() => [LedgerNative.queries.at(-1).expectedRevision, LedgerNative.queries.at(-1).cursor]), ['11', null]);
    await evaluate(() => {
      LedgerNative.snapshotFirst = () => JSON.stringify({ok: true, unchanged: true});
      LedgerNative.revision = '12'; LedgerUI.event('refresh');
    });
    await waitForStatistics(page);
    assert.deepEqual(await evaluate(() => [LedgerNative.queries.at(-1).expectedRevision, LedgerNative.queries.at(-1).cursor]), ['12', null]);
    await evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
    await tab('analysis');
    assert.match(await text('[data-stats-module="insights"]'), /样本不足|有效日/);
    await click('#stats-period [data-period="month"]');
    await waitForStatistics(page);
    assert.match(await text('[data-stats-module="insights"]'), /上一比较期.*样本不足/);
    assert.doesNotMatch(await text('[data-stats-module="insights"]'), /支出较上一比较期/);
    for (const [priorDays, priorBills, expected] of [[3, 4, false], [2, 5, false], [3, 5, true]]) {
      await page.evaluate(({priorDays, priorBills}) => {
        const makeRows = (month, dayCount, count, cents) => Array.from({length: count}, (_, index) => {
          const date = `2024-${month}-${String(index % dayCount + 1).padStart(2, '0')}`;
          return {date, id: Number(month) * 10 + index, direction: 'EXPENSE', category: '餐饮', merchant: '仅本机商家',
            occurredAt: Date.parse(date + 'T09:00:00'), amountCents: cents, statisticalAmountCents: cents};
        });
        LedgerNative.syntheticSample = [...makeRows('03', 3, 5, 100), ...makeRows('02', priorDays, priorBills, 0)];
        drawStats();
      }, {priorDays, priorBills});
      await waitForStatistics(page);
      const insight = await text('[data-stats-module="insights"]');
      assert.equal(/支出较上一比较期增加/.test(insight), expected);
      if (expected) assert.doesNotMatch(insight, /%/);
    }
    await evaluate(() => { LedgerNative.syntheticSample = null; });
    await evaluate(() => { LedgerNative.rangeRevision = '11'; drawStats(); });
    assert.ok(await page.locator('#stats-analyze').isDisabled());
    await page.locator('#stats-retry').waitFor();
    await evaluate(() => { LedgerNative.rangeRevision = null; });
    await click('#stats-retry');
    const readsBeforeAnalyze = await evaluate(() => LedgerNative.assistantReads);
    await click('#stats-analyze');
    assert.doesNotMatch(JSON.stringify(await evaluate(() => AssistantScreen.statisticsContext())), /仅本机商家|merchant|amountBand/);
    assert.deepEqual(await evaluate(() => [LedgerNative.assistantReads, LedgerNative.asks]), [readsBeforeAnalyze, []]);
    await evaluate(() => { go('stats'); StatisticsPeriod.setCustom('2023-12-29', '2024-01-04'); });
    await tab('overview');
    await waitForStatistics(page);
    assert.equal(await text('#stats-page-status'), '本期暂无账单');
    assert.equal(await page.locator('[data-stats-panel]:visible').count(), 0);
    await evaluate(() => { LedgerNative.fail = true; drawStats(); });
    await page.locator('#stats-retry').waitFor();
    assert.match(await text('#stats-page-status'), /统计读取失败/);
    await evaluate(() => { LedgerNative.fail = false; });
    await click('#stats-retry');
    await waitForStatistics(page);
    assert.equal(await text('#stats-page-status'), '本期暂无账单');
    await evaluate(() => StatisticsPeriod.setCustom('2023-12-29', '2024-03-04'));
    await click('#stats-reimbursement summary');
    await click('#stats-reimbursement [data-reimbursement="required"]');
    await tab('trend');
    await click('[data-chart-mode="bar"]');
    assert.match(await text('#stats-month'), /2023.*2024/);
    assert.ok(await evaluate(() => document.documentElement.scrollWidth === innerWidth));
    assert.equal(await page.locator('.stats-chart-cross-year').count(), 1);
    await click('#stats-display-settings');
    await page.locator('[data-module-visible="summary"]').uncheck();
    await page.locator('[data-move-module="comparison"][data-offset="-1"]').press('Enter');
    await page.locator('#stats-default-chart').selectOption('table');
    const savedState = await evaluate(() => LedgerUI.getState());
    await page.reload();
    await page.evaluate(state => {
      LedgerUI.event('restoreState', state);
      LedgerUI.event('fontScale', 1.5);
    }, savedState);
    assert.equal(await text('#stats-reimbursement-value'), '需要报销');
    assert.match(await text('#stats-month'), /2023.*2024/);
    assert.equal(await page.locator('[data-stats-panel="overview"] [data-stats-module]').first().getAttribute('data-stats-module'), 'comparison');
    assert.ok(await page.locator('[data-stats-module="summary"]').isHidden());
    await tab('trend');
    assert.equal(await page.locator('[data-chart-mode="table"]').getAttribute('aria-pressed'), 'true');
    await click('#stats-display-settings');
    await click('#stats-reset-display');
    assert.equal(await page.locator('#stats-default-chart').inputValue(), 'bar');
    assert.ok(await page.locator('[data-module-visible="summary"]').isChecked());
    await evaluate(() => LedgerUI.back());
    await page.locator('#sheet').waitFor({state: 'hidden'});
    assert.equal(await text('#stats-reimbursement-value'), '需要报销');
    assert.match(await text('#stats-month'), /2023.*2024/);
    assert.deepEqual(errors, []);
    await checkPreview(browser);
    console.log('通过：四栏、汇总与重试、日热力键盘与触摸、维度分页与快照、洞察、偏好、版本入口与 320px 深色大字低动效（模拟桥和纯浏览器）。');
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
