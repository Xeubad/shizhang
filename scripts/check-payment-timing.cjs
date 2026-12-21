const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const web = path.join(__dirname, '../app/src/main/assets/web');
let view;
const target = {};
const sandbox = {$: id=>{assert.equal(id, 'payment-timing-detail');return target;}, localTime: ms=>new Date(ms).toISOString().slice(0,16), showSheet(title, html) { view = {title, html}; }};
const file = path.join(web, 'payment-timing.js');
if (fs.existsSync(file)) vm.runInNewContext(fs.readFileSync(file, 'utf8'), sandbox);
const ui = vm.runInNewContext('typeof PaymentTiming === "undefined" ? null : PaymentTiming', sandbox);
assert.ok(ui, '识别记录应提供可用的耗时对比');
let seq = 0;
const row = (channel, state, ms, first = true) => ({channel, id: ++seq, createdAt: 1700000000000 + seq,
  timing: {state, endToEndMs: state === 'VISIBLE' ? ms : null, nativeAcceptedMs: state === 'NATIVE_ACCEPTED' ? ms : null,
    durationsMs: {...(first ? {FIRST_CHECK: 0} : {}), DETECTION: 30, PREFLIGHT: 2, SCREENSHOT: 8, PREPARE: 5,
      QUEUE: 1, MODEL_WAIT: 4, LOAD: 9, DECODE: 1, INFERENCE: ms-90, CATEGORY: 5, SAVE: 12, FEEDBACK: 13}}});
const samples = [row('alipay','VISIBLE',5300),row('wechat','VISIBLE',1200),row('alipay','VISIBLE',7200),
  row('wechat','NATIVE_ACCEPTED',300),row('wechat','STOPPED',90),row('alipay','VISIBLE',500,false),
  {channel:'wechat', createdAt:1700000000000, timing:null}];
const render = rows => ui.open({paymentTimingHistory:()=>JSON.stringify({ok:true,rows})});
render(samples);
assert.equal(view.title,'识别记录');
assert.match(view.html, /6\.25 秒/);
assert.match(view.html, /1\.20 秒/);
assert.match(view.html, /已送达系统/);
assert.match(view.html, /暂无数据/);
assert.match(view.html, /缺少.*起点/);
assert.match(view.html, /2 笔/);
assert.ok(!view.html.includes('0.50 秒'));
ui.showRecord(samples[0]);
assert.match(target.innerHTML, /5\.30 秒/);
assert.match(target.innerHTML, /文字识别/);
ui.showRecord(samples[3]);
assert.match(target.innerHTML, /送达系统/);
assert.ok(!target.innerHTML.includes('已上屏'));
ui.showRecord(samples[6]);
assert.match(target.innerHTML, /暂无数据/);
ui.showRecord(null);
assert.equal(target.hidden,true);
assert.equal(target.innerHTML,'');
const parts = ui.stages(samples[0].timing);
assert.deepEqual(Array.from(parts, p=>p.ms),[32,13,5,5220,17,13]);
assert.equal(ui.stages({durationsMs:{DETECTION:0}})[1].ms, null);
render(Array.from({length:21},(_,i)=>row('alipay','VISIBLE',1000+i*1000)));
assert.match(view.html, /11\.50 秒/);
render([row('wechat','VISIBLE',-2),row('alipay','NATIVE_ACCEPTED',3500)]);
assert.doesNotMatch(view.html, /-2 毫秒/);
assert.match(view.html, /3\.50 秒/);
render([]);
assert.match(view.html, /暂无数据/);
ui.open({paymentTimingHistory:()=>'{'});
assert.match(view.html, /重试/);
console.log('识别记录：双渠道、窗口、缺失起点、原生送达隔离、阶段归组、空态及异常通过');
