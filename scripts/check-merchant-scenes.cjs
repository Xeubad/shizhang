'use strict';
// Offline WebView contract checks: real save and scene handlers against a synchronous bridge.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const web = name => fs.readFileSync(path.resolve(__dirname, '../app/src/main/assets/web', name), 'utf8');
const app = web('app.js');
const index = web('index.html');
assert.ok(index.includes('href="merchant-scenes.css"'));
assert.ok(index.indexOf('src="merchant-scenes.js"') > 0 && index.indexOf('src="merchant-scenes.js"') < index.indexOf('src="app.js"'));
const extract = name => {
  const start = app.indexOf(`function ${name}(`);
  assert.notEqual(start, -1, name);
  return app.slice(start, app.indexOf('\nfunction ', start));
};
const element = () => ({dataset: {}, value: '', textContent: '', focus() {}, setAttribute(k, v) { this[k] = v; },
  parentElement: {classList: {remove() {}}}, remove() { nodes.delete(this.id); }});
const nodes = new Map(['sheet', 'merchant-profiles-list', 'category', 'amount', 'direction', 'record-life-setting'].map(id => [id, element()]));
const $ = id => nodes.get(id);
$('merchant-profiles-list').querySelector = () => null;
const actions = [], saves = [], messages = [];
const record = {id: 12, uid: 'record-12', state: 'POSTED', merchant: '旧商户', merchantKey: 'old', expectedRev: '9'};
const values = {direction: 'EXPENSE', category: '交通', merchant: '新商户', amount: '12', occurredAt: 1000};
const saved = {...record, merchant: '新商户', merchantKey: 'new', direction: 'EXPENSE', category: '交通'};
const fixture = {
  crypto: require('node:crypto').webcrypto, $, merchantRev: 'old-revision', merchantProfiles: [],
  draft: {...record}, records: [record], readDraft: () => values, remember() {}, refresh() { fixture.merchantRev = 'fresh'; },
  readOnlyImageReview: () => false, working: false, recordPanelClosing: false, manualReview: false,
  filter: 'expense', recordPanelOpen: true, page: 'ledger', recordReturnAction: null, go() {},
  closeRecordPanel(animate, done) { fixture.animationDone = done; },
  notify(text) { messages.push(text); },
  showSheet(title, html) {
    fixture.sheet = html;
    for (const id of nodes.keys()) if (id.startsWith('scene-')) nodes.delete(id);
    for (const [, id] of html.matchAll(/ id="([^"]+)"/g)) nodes.set(id, element());
  }, closeSheet() { fixture.sheet = null; },
  native: {
    save(raw) { saves.push(JSON.parse(raw)); return JSON.stringify(fixture.result); },
    merchantAction(raw) { actions.push(JSON.parse(raw)); return fixture.reply; }
  },
  categoryGroups: () => [{name: '交通', children: ['打车']}, {name: '餐饮', children: []}],
  categoryLabel: x => x, categoryValue: (a, b) => `${a}/${b}`,
  escapeText: text => String(text).replaceAll('<', '&lt;').replaceAll('>', '&gt;'),
  settingsPanels: new Map(), openMerchantProfiles() {},
  RecordExperience: {render() {}}, updateAmountSign() {},
  document: {createElement: element}
};
vm.createContext(fixture);
vm.runInContext(['savePayload', 'matchesStoredCategory', 'categoryGroupFor', 'submitDraft', 'cancelEditor',
  'updateRecordLifestyle', 'setRecordCategory', 'merchantCategoryOptions', 'merchantProfileId', 'merchantModeKind', 'merchantRow'].map(extract).join('\n'), fixture);
const operation = {choice: {direction: 'EXPENSE', path: '交通'}};
const body = (rec, op = operation) => JSON.parse(fixture.savePayload(op, values, rec));
const once = body(record);
assert.equal(once.categoryOnce, true);
assert.equal(once.intent.origin, 'EDIT');
assert.deepEqual(once, body(record));
assert.equal(body(record, {}).categoryOnce, undefined);
assert.equal(body({...record, state: 'REVIEW'}).categoryOnce, undefined);
assert.equal(body(null).categoryOnce, undefined);
console.log('PASS only explicit edits of posted records use categoryOnce; ordinary intents and retries survive');

vm.runInContext(web('merchant-scenes.js') + '\nthis.scenes = MerchantScenes;', fixture);
const profile = {key: 'new', name: '新商户', direction: 'EXPENSE', scenes: [
  {id: 'a', keywords: ['<b>出租</b>'], path: '交通/打车'},
  {id: 'b', keywords: ['外卖', '跑腿'], path: '餐饮'}
]};
const list = fixture.merchantRow(profile, new Map(), true);
assert.ok(fixture.scenes.matches(profile, '跑腿'));
assert.ok(fixture.scenes.matches(profile, '交通'));
assert.ok(!fixture.scenes.matches(profile, '早餐'));
assert.ok(!fixture.merchantRow({...profile, keyOnly: true}, new Map(), true).includes('data-scene='));
assert.ok(list.includes('交通/打车') && list.includes('外卖') && !list.includes('<b>出租</b>'));
assert.ok(fixture.scenes.panel({...profile, scenes: null}).includes('新建'));
assert.ok(fixture.scenes.panel({...profile, scenes: [{id: null}, null]}).includes('新建'));
assert.ok(!fixture.scenes.matches({...profile, scenes: [{keywords: null}]}, '交通'));
assert.ok(fixture.scenes.panel({...profile, scenes: Array(30).fill(profile.scenes[0])}).includes('disabled'));
assert.ok(!fixture.scenes.panel({...profile, mode: 'FORGET'}).includes('新建'));
const choose = () => fixture.setRecordCategory('EXPENSE', '交通', true);
$('category').closest = () => ({after(button) { nodes.set(button.id, button); }});
fixture.result = {ok: true, sceneRecord: saved};
choose();
assert.equal($('record-remember-scene')['aria-checked'], 'false');
fixture.submitDraft();
fixture.animationDone();
assert.ok(!fixture.sheet);
assert.equal(actions.length, 0);
fixture.draft = {...record, state: 'REVIEW'};
choose();
assert.equal($('record-remember-scene'), undefined);
fixture.draft = {...record};
choose();
$('record-remember-scene').onclick();
assert.equal($('record-remember-scene')['aria-checked'], 'true');
fixture.result = undefined;
assert.doesNotThrow(() => fixture.submitDraft());
assert.ok(!fixture.sheet);
assert.equal($('record-remember-scene')['aria-checked'], 'true');
fixture.result = {ok: false, error: '账单已变化'};
fixture.submitDraft();
assert.equal(messages.at(-1), '账单已变化');
assert.ok(!fixture.sheet);
fixture.result = {ok: true, sceneRecord: saved};
fixture.submitDraft();
assert.deepEqual(saves.at(-1), saves.at(-2));
assert.deepEqual(saves.at(-1), saves.at(-3));
assert.ok(!fixture.sheet);
fixture.animationDone();
assert.match(fixture.sheet, /新商户/);
assert.match(fixture.sheet, /交通/);
assert.ok(!fixture.sheet.includes('旧商户'));
assert.equal(actions.length, 0);
const confirm = () => $('scene-confirm').onclick();
const words = text => { $('scene-keywords').value = text; $('scene-keywords').oninput(); };
for (const invalid of [' ', '字'.repeat(41), 'a,b,c,d,e,f,g,h,i,j,k', '错\u0001字']) {
  words(invalid);
  confirm();
  assert.equal(actions.length, 0);
}
words(' 打车，叫车、Taxi\nT A X I ');
fixture.reply = '';
confirm();
fixture.reply = '{"ok":true}';
confirm();
assert.deepEqual(actions[0], actions[1]);
assert.match(actions[0].opId, /^[0-9a-f]{32}$/);
assert.deepEqual(actions[0], {action: 'SCENE_SAVE', sceneId: '', key: 'new', direction: 'EXPENSE',
  recordId: 12, recordUid: 'record-12', path: '交通', keywords: ['打车', '叫车', 'Taxi'],
  expectedRev: 'fresh', confirmed: true, opId: actions[0].opId});
assert.ok(!fixture.sheet);
fixture.scenes.fromRecord(null, record.id, record.uid);
assert.ok(!fixture.sheet);
fixture.scenes.fromRecord({...saved, uid: 'stale'}, record.id, record.uid);
assert.ok(!fixture.sheet);
fixture.merchantProfiles = [{...profile, mode: 'FORGET'}];
fixture.scenes.fromRecord(saved, record.id, record.uid);
assert.ok(!fixture.sheet);
fixture.merchantProfiles[0].direction = 'INCOME';
fixture.scenes.fromRecord(saved, record.id, record.uid);
assert.match(fixture.sheet, /新商户/);
$('scene-cancel').onclick();
assert.ok(!fixture.sheet);
assert.equal(actions.length, 2);
console.log('PASS opt-in after successful save only, canonical merchant, limits, duplicate terms and lost reply');

const controls = [{dataset: {scene: 'edit', index: '1'}}, {dataset: {scene: 'delete', index: '0'}}, {dataset: {scene: 'new'}}];
fixture.scenes.bind({querySelectorAll: () => controls}, profile, 'rev-3');
controls[0].onclick();
assert.equal($('scene-keywords').value, '外卖，跑腿');
$('scene-path').value = '交通/打车';
words('专车');
fixture.reply = '{"ok":false,"error":"分类已更新"}';
confirm();
assert.equal(actions[2].sceneId, 'b');
assert.equal(actions[2].path, '交通/打车');
assert.equal(actions[2].expectedRev, 'rev-3');
assert.match($('scene-error').textContent, /分类已更新/);
controls[1].onclick();
assert.equal(actions.length, 3);
assert.ok(fixture.sheet.includes('交通/打车') && !fixture.sheet.includes('<b>出租</b>'));
confirm();
assert.equal(actions[3].action, 'SCENE_DELETE');
assert.equal(actions[3].sceneId, 'a');
assert.equal(actions[3].confirmed, true);
assert.notEqual(actions[3].opId, actions[2].opId);
controls[2].onclick();
fixture.reply = '{"ok":true}';
words('早餐');
confirm();
assert.equal(actions.length, 4);
$('scene-path').value = '餐饮';
confirm();
assert.deepEqual(actions[4], {action: 'SCENE_SAVE', sceneId: '', key: 'new', direction: 'EXPENSE',
  path: '餐饮', keywords: ['早餐'], expectedRev: 'rev-3', confirmed: true, opId: actions[4].opId});
console.log('PASS profile rule list, explicit edit and delete by id, captured revision and bridge errors');
