const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const file = path.join(__dirname, '../app/src/main/assets/web/lifestyle-settings.js');
let stored = null, html, fields, focused, closed = 0, refreshed = 0;
const plain = value => JSON.parse(JSON.stringify(value));
const $ = id => fields[id];
// Only simulate the dialog host and the form properties used by the event handlers.
function showSheet(title, body) {
  html = body;
  fields = {};
  for (const [tag, id] of body.matchAll(/<[^>]+\bid="([^"]+)"[^>]*>/g)) {
    fields[id] = {
      checked: /\schecked\b/.test(tag), hidden: /\shidden\b/.test(tag),
      value: tag.match(/value="([^"]*)"/)?.[1] || '',
      focus() { focused = id; }, scrollIntoView() {}
    };
  }
}
const localStorage = {
  getItem() { return stored; },
  setItem(key, value) { stored = value; }
};
const sandbox = vm.createContext({
  localStorage, $, showSheet, page:'stats', closeSheet() { closed++; }, drawStats() { refreshed++; },
  categoryGroups: (type, archived) => {
    assert.equal(type, 'expense'); assert.equal(archived, true);
    return [{name:'餐饮',children:['三餐','零食']}, {name:'学校',children:['三餐']},
      {name:'会员/通讯',children:['话费']}, {name:'会员',children:[]}];
  },
  categoryLabel: path => path === '餐饮/三餐' ? '餐饮/一日三餐' : path,
  escapeText: text => String(text).replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;'),
  accounts:[{uid:'a',name:'现金',includedInAssets:true,amountCents:123456789},
    {uid:'b',name:'现金',includedInAssets:false}, {uid:'c',name:'<储蓄>'}]
});
if (fs.existsSync(file)) vm.runInContext(fs.readFileSync(file, 'utf8'), sandbox);
const ui = vm.runInContext('typeof LifestyleSettings === "undefined" ? null : LifestyleSettings', sandbox);
assert.ok(ui, '消费画像应提供本机分层与账户设置');
const defaults = {layers:{},accounts:{},thresholdCents:5000,goal:null};
for (stored of [null, '{', 'null', '[]', '{"thresholdCents":0,"goal":"0","layers":[],"accounts":3}']) {
  assert.deepEqual(plain(ui.read()), defaults);
}
const get = localStorage.getItem;
localStorage.getItem = () => { throw Error('storage disabled'); };
assert.deepEqual(plain(ui.read()), defaults);
localStorage.getItem = get;
for (const [layer,food,paths] of [
  ['essential',true,['餐饮/三餐','餐饮/柴米油盐','餐饮/食材']],
  ['essential',false,['餐饮','交通/公交地铁','住宿/房租','会员/通讯','会员/通讯/话费']],
  ['growth',false,['娱乐/健身','医疗','医疗/治疗']],
  ['joy',false,['人情/请客','娱乐/游戏','餐饮/零食','餐饮/奶茶咖啡','旅行/酒店','会员/通讯/视频会员']],
  ['unknown',false,['学校/三餐','餐饮/新菜','会员','其他支出','__proto__','constructor']]
]) for (const name of paths) assert.deepEqual(plain(ui.resolve(name,defaults)), {layer,food}, name);

stored = JSON.stringify({layers:{'餐饮/三餐':{layer:'joy',food:true},'学校/三餐':{layer:'excluded',food:false},
  '会员':{layer:'growth',food:false},'餐饮':{layer:'bogus',food:true}},accounts:{a:'false',b:true},thresholdCents:1.3,goal:101});
assert.deepEqual(plain(ui.read()), {...defaults, layers:{'餐饮/三餐':{layer:'joy',food:false},
  '学校/三餐':{layer:'excluded',food:false},'会员':{layer:'growth',food:false}}, accounts:{b:true}});
assert.equal(ui.resolve('餐饮/三餐',ui.read()).layer,'joy');
assert.equal(ui.resolve('会员/通讯',ui.read()).layer,'essential');

stored = null;
ui.open(['<旧分类>','餐饮/三餐'], '学校/三餐');
assert.match(html,/餐饮\/一日三餐/);
assert.equal((html.match(/<option value="(?:growth|essential|joy|excluded)">/g)||[]).length, 36);
assert.doesNotMatch(html,/<option value="unknown">/);
assert.doesNotMatch(html,/<旧分类>|<储蓄>|123456789/);
assert.match(html,/&lt;旧分类&gt;/);
assert.equal(focused,'ls-layer-4');
assert.equal($('ls-account-0').checked,true);
assert.equal($('ls-account-1').checked,false);
assert.equal($('ls-account-2').checked,true);
$('ls-account-0').checked = false;
$('ls-account-1').checked = true;
$('ls-unknown').checked = true;
$('ls-unknown').onchange();
assert.ok($('ls-row-1').hidden && !$('ls-row-4').hidden);
const layer = $('ls-layer-4');
layer.value = 'essential'; layer.onchange();
assert.equal($('ls-food-label-4').hidden,false);
$('ls-food-4').checked = true;
$('ls-unknown').checked = false;
$('ls-unknown').onchange();
$('ls-search').value = '一日'; $('ls-search').oninput();
assert.ok(!$('ls-row-1').hidden && $('ls-row-4').hidden);
$('ls-layer-1').value = 'growth'; $('ls-layer-1').onchange();
assert.equal($('ls-food-label-1').hidden,true);
for (const invalid of ['','0','-1','0.001','1000000','1e2']) {
  $('ls-threshold').value = invalid; $('ls-save').onclick();
  assert.equal(stored,null);
}
$('ls-threshold').value = '0.01';
$('ls-goal').value = '100.01'; $('ls-save').onclick();
assert.equal(stored,null);
$('ls-goal').value = '0';
const set = localStorage.setItem;
localStorage.setItem = () => { throw Error('quota'); };
$('ls-save').onclick();
assert.equal(closed,0); assert.equal(refreshed,0);
localStorage.setItem = set;
$('ls-save').onclick();
assert.equal(closed,1); assert.equal(refreshed,1);
assert.deepEqual(plain(ui.read()), {layers:{'餐饮/三餐':{layer:'growth',food:false},'学校/三餐':{layer:'essential',food:true}},
  accounts:{a:false,b:true},thresholdCents:1,goal:0});

sandbox.page = 'ledger';
ui.open([], null, [sandbox.accounts[1]]);
assert.equal($('ls-account-0').checked,true);
assert.equal($('ls-layer-4').value,'essential');
$('ls-goal').value = '100'; $('ls-threshold').value = '999999.99'; $('ls-save').onclick();
assert.equal(ui.read().thresholdCents,99999999); assert.equal(ui.read().goal,100);
assert.equal(ui.read().accounts.a,false); assert.equal(refreshed,1);
ui.open(); $('ls-reset').onclick(); $('ls-cancel').onclick();
assert.equal(ui.read().goal,100);
ui.open(); $('ls-reset').onclick(); $('ls-save').onclick();
assert.deepEqual(plain(ui.read()),defaults);

// Historical paths not visible in the next period still retain their choices.
ui.open(Array.from({length:300},(_,i) => `历史/${i}`), '历史/299');
assert.equal(focused,'ls-layer-307');
$('ls-layer-307').value = 'excluded'; $('ls-layer-307').onchange();
$('ls-search').value = '无此分类'; $('ls-search').oninput();
assert.equal($('ls-empty').hidden,false);
$('ls-save').onclick();
ui.open(); $('ls-save').onclick();
assert.deepEqual(plain(ui.read().layers),{'历史/299':{layer:'excluded',food:false}});
console.log('消费画像设置：预设与精确路径、搜索和暂存、账户 UID、金额和目标边界、存储异常、还原与取消通过');
