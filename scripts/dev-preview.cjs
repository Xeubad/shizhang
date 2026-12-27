#!/usr/bin/env node
// Local preview for the WebView front end (app/src/main/assets/web) without an
// emulator and without npm dependencies: serve the real assets, inject a mock
// `window.LedgerNative`, and reload the browser when a source file changes.
//
//   node scripts/dev-preview.cjs            # http://127.0.0.1:5180/
//   node scripts/dev-preview.cjs --port 6000 --rows 800 --no-open
//
// The mock mirrors the shape LedgerWebBridge.buildSnapshot() hands to the page:
// a flat `records` array plus a nested `ledgerView{hasMore,nextCursor,summary}`.
'use strict';
const http = require('http'), fs = require('fs'), path = require('path'), { execFile } = require('child_process');

const argv = process.argv.slice(2);
const flag = (name, fallback) => {
  const at = argv.indexOf('--' + name);
  return at < 0 ? fallback : (argv[at + 1] && !argv[at + 1].startsWith('--') ? argv[at + 1] : true);
};
const ROOT = path.resolve(__dirname, '..');
const WEB = path.join(ROOT, 'app/src/main/assets/web');
const PORT = Number(flag('port', 5180));
const ROWS = Number(flag('rows', 800));
// Mirrors LedgerWebBridge.PAGE_SIZE: the packaged page opens with 60 rows and
// continues from the sentinel, so the preview must page the same way.
const PAGE_SIZE = 60;
const MOCK_FILE = path.join(WEB, '..', 'dev-mock-native.js'); // optional override

const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.json': 'application/json; charset=utf-8',
  '.png': 'image/png', '.jpg': 'image/jpeg', '.svg': 'image/svg+xml', '.webp': 'image/webp' };

const DAY = 86400000;
function seedRecords(rows) {
  const now = new Date();
  const first = new Date(now.getFullYear(), now.getMonth(), 1).getTime();
  const names = ['肯德基', '全家便利店', '滴滴出行', '瑞幸咖啡', '地铁', '美团外卖', '星巴克', '盒马鲜生', '中国移动', '药店'];
  const cats = ['餐饮', '日用', '交通', '餐饮', '交通', '餐饮', '餐饮', '日用', '通讯', '医疗'];
  const notes = ['', '工作日午餐', '早高峰打车', '拿铁去冰', '', '加班晚餐', '和同事拼单', '', '本月话费', '感冒药'];
  return Array.from({ length: rows }, (_, i) => ({
    id: 900000 - i, uid: 'dev-' + i,
    merchant: names[i % names.length] + ` #${i + 1}`,
    category: cats[i % cats.length], note: notes[i % notes.length],
    amountCents: 500 + ((i * 137) % 20000),
    direction: i % 23 === 0 ? 'INCOME' : 'EXPENSE',
    occurredAt: first + (i % 28) * DAY + 8 * 3600000 + (i % 900) * 1000,
    state: 'POSTED', source: ['OCR', 'SMS', 'MANUAL'][i % 3],
    transactionId: i % 4 === 0 ? '4200002' + (2000 + i) : null,
    paymentProvider: ['wechat', 'alipay', ''][i % 3],
    tags: i % 5 === 0 ? ['可报销'] : [], requiresReimbursement: false,
    reimbursementReceivedCents: 0, hasScreenshot: i % 3 !== 0, hasMerchantIcon: false, refund: null
  }));
}

function mockSource(rows) {
  if (fs.existsSync(MOCK_FILE)) return fs.readFileSync(MOCK_FILE, 'utf8');
  return `(() => {
  const ALL = ${JSON.stringify(seedRecords(rows))};
  let REV = 1;
  const page = (cursorId) => {
    let start = 0;
    if (cursorId) start = ALL.findIndex(r => r.id === cursorId) + 1;
    const slice = ALL.slice(start, start + ${PAGE_SIZE});
    const more = start + ${PAGE_SIZE} < ALL.length;
    const last = slice[slice.length - 1];
    return { records: slice, hasMore: more, nextCursor: more && last ? { occurredAt: last.occurredAt, id: last.id } : null };
  };
  const totals = ALL.reduce((acc, r) => {
    if (r.direction === 'INCOME') { acc.incomeCents += r.amountCents; acc.incomeCount += 1; }
    else { acc.expenseCents += r.amountCents; acc.expenseCount += 1; }
    return acc;
  }, { expenseCents: 0, incomeCents: 0, expenseCount: 0, incomeCount: 0 });
  const categories = [...ALL.reduce((m, r) => m.set(r.category, (m.get(r.category) || 0) + r.amountCents), new Map())]
    .map(([name, expenseCents]) => ({ name, expenseCents, count: 1 })).sort((a, b) => b.expenseCents - a.expenseCents);
  const days = [...ALL.reduce((m, r) => { const d = new Date(r.occurredAt).getDate(); const cur = m.get(d) || { day: d, expenseCents: 0, count: 0 }; cur.expenseCents += r.amountCents; cur.count += 1; m.set(d, cur); return m; }, new Map()).values()];
  const summary = () => ({ totals, previous: { month: 'prev', expenseCents: Math.round(totals.expenseCents * 0.9) }, categories, days });
  const view = (p) => ({ records: p.records, hasMore: p.hasMore, nextCursor: p.nextCursor, summary: summary() });
  const extra = {
    channels: { ocr: { enabled: true, permitted: true, connected: true } },
    automatic: { enabled: true, applications: [] }, accounts: [
      { id: 1, name: '微信', icon: 'wechat', balanceCents: 123456, defaultAccount: true },
      { id: 2, name: '支付宝', icon: 'alipay', balanceCents: 654321, defaultAccount: false }
    ], bankOptions: [], customCategories: { expense: [], income: [] }, recognitionTasks: [],
    monthlyBudgetCents: 300000, pendingDeletion: null,
    quickTemplates: [
      { id: 'tpl-1', name: '早餐', amountCents: 1200, direction: 'EXPENSE', category: '餐饮', merchant: '包子铺', note: '' },
      { id: 'tpl-2', name: '咖啡', amountCents: 1800, direction: 'EXPENSE', category: '餐饮', merchant: '瑞幸咖啡', note: '生椰拿铁' },
      { id: 'tpl-3', name: '地铁', amountCents: 400, direction: 'EXPENSE', category: '交通', merchant: '地铁', note: '通勤' }
    ],
    captureHealth: { enabled: true, ready: true, message: '本地预览' },
    screenshotStorage: { bytes: 0, files: 0, policyDays: 30 }, automationRunning: false, version: 'dev-preview',
    channels: { ocr: { enabled: false, permitted: true } }
  };
  const snapshot = (p) => JSON.stringify(Object.assign({
    ok: true, dataRevision: String(REV), viewKey: 'dev' + REV, records: p.records, ledgerView: view(p)
  }, extra));
  window.LedgerNative = new Proxy({
    snapshotFirst: () => { window.__calls.full = (window.__calls.full || 0) + 1; return snapshot(page(0)); },
    snapshotFirstData: () => snapshot(page(0)),
    settingsSnapshot: () => {
      window.__calls.light = (window.__calls.light || 0) + 1;
      return JSON.stringify({ ok: true, version: 'dev-preview', channels: extra.channels, automatic: extra.automatic,
        captureHealth: extra.captureHealth, automationRunning: extra.automationRunning, status: '' });
    },
    setChannel: (key, enabled) => {
      setTimeout(() => { extra.channels[key] = Object.assign({}, extra.channels[key], { enabled });
        window.LedgerUI && window.LedgerUI.event('refresh', 'null'); }, 320);
    },
    recordPage: (m, q, d, beforeAt, beforeId, expected) => {
      if (expected !== String(REV)) return JSON.stringify({ ok: true, reset: true, dataRevision: String(REV) });
      return snapshot(page(beforeId));
    },
    statistics: () => JSON.stringify({ ok: true, totals, categories, days, previous: summary().previous }),
    recordDetails: (id) => JSON.stringify(Object.assign({ ok: true }, extra, {
      record: ALL.find(r => r.id === Number(id)) || null, rawText: 'dev preview raw text', history: []
    })),
    accounts: () => JSON.stringify(Object.assign({ ok: true }, extra)),
    // Preview helpers, callable from the console:
    __calls: window.__calls = {},
    __bump: () => String(++REV),
    __noise: () => { REV += 1; return String(REV); }
  }, { get(t, k) { if (k in t) return t[k]; return () => JSON.stringify(Object.assign({ ok: true, records: [], items: [] }, extra)); } });
})();`;
}

function inject(html) {
  // The shipped CSP has `connect-src 'none'`; the dev server needs one same-origin
  // fetch for live reload, so relax exactly that directive in the preview copy.
  html = html.replace("connect-src 'none'", "connect-src 'self'");
  const tag = '<script src="/__mock.js"></script><script>' + [
    '(function(){',
    '  var rev="";setInterval(function(){',
    '    fetch("/__rev",{cache:"no-store"}).then(function(r){return r.text()}).then(function(v){',
    '      if(!rev){rev=v;return}if(v!==rev){location.reload()}',
    '    }).catch(function(){});',
    '  },600);',
    '})();'
  ].join('') + '</script>';
  return html.includes('</head>') ? html.replace('</head>', tag + '</head>') : tag + html;
}

let revision = String(Date.now());
const watchers = [];
function watch(file) {
  try {
    fs.watch(file, { persistent: false }, () => { revision = String(Date.now()); });
    watchers.push(file);
  } catch (_) {}
}
['index.html', 'app.js', 'app.css', 'v21.css'].forEach(name => watch(path.join(WEB, name)));
if (fs.existsSync(MOCK_FILE)) watch(MOCK_FILE);

const server = http.createServer((req, res) => {
  const url = decodeURIComponent(req.url.split('?')[0]);
  if (url === '/__rev') { res.writeHead(200, { 'content-type': 'text/plain', 'cache-control': 'no-store' }); return res.end(revision); }
  if (url === '/__mock.js') { res.writeHead(200, { 'content-type': TYPES['.js'], 'cache-control': 'no-store' }); return res.end(mockSource(ROWS)); }
  const target = path.join(WEB, url === '/' ? 'index.html' : url.replace(/^\/+/, ''));
  if (!target.startsWith(WEB) || !fs.existsSync(target) || fs.statSync(target).isDirectory()) {
    res.writeHead(404, { 'content-type': 'text/plain' }); return res.end('not found');
  }
  const body = fs.readFileSync(target);
  res.writeHead(200, {
    'content-type': TYPES[path.extname(target)] || 'application/octet-stream',
    'cache-control': 'no-store'
  });
  res.end(path.extname(target) === '.html' ? inject(body.toString('utf8')) : body);
});

server.listen(PORT, '127.0.0.1', () => {
  const url = `http://127.0.0.1:${PORT}/`;
  console.log(`花有谱 WebView 预览: ${url}`);
  console.log(`  数据: ${ROWS} 条 mock 账目（--rows 改数量），原生桥: mock（控制台 LedgerNative.__noise() 制造一次无关刷新）`);
  console.log(`  自定义假数据: 覆盖 ${path.relative(ROOT, MOCK_FILE)}（导出 window.LedgerNative 即可）`);
  console.log('  改 app.js / app.css / index.html 后浏览器自动刷新；Ctrl+C 结束');
  if (!flag('no-open', false)) {
    const opener = process.platform === 'darwin' ? 'open' : process.platform === 'win32' ? 'explorer' : 'xdg-open';
    execFile(opener, [url], () => {});
  }
});
