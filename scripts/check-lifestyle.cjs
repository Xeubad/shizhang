'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs'), vm=require('node:vm'), path=require('node:path');
const base=path.join(__dirname,'../app/src/main/assets/web');
const env={};
const file=path.join(base,'lifestyle.js');
if(fs.existsSync(file)) vm.runInNewContext(fs.readFileSync(file,'utf8'),env);
const life=vm.runInNewContext('typeof Lifestyle === "undefined" ? null : Lifestyle',env);
assert.ok(life,'消费画像尚不可用');
const today='2024-03-01';
assert.deepEqual({...life.latteRange(today)},{from:'2024-02-01',through:today,monthly:false});
assert.equal(life.latteRange('2026-01-05').from,'2025-12-07');
const row=(name,amount,count=1)=>({direction:'EXPENSE',name,amount,count});
const meal='学校/三餐', game='娱乐/游戏', tea='餐饮/奶茶咖啡';
const summary=(...rows)=>({totals:{expense:rows.filter(r=>r.direction==='EXPENSE').reduce((s,r)=>s+r.amount,0)},subcategories:rows});
const map=new Map([[meal,{layer:'essential',food:true}],[tea,{layer:'joy'}],[game,{layer:'joy'}],['培训',{layer:'growth'}],['本金',{layer:'excluded'}]]);
const resolve=k=>map.get(k)||{layer:'unknown'};
const test=summary(row(meal,30000,15),row(tea,21600,12),row(game,8400,1),row('培训',15000),row('本金',5000),row('未知',20000),{...row('工资',500000),direction:'INCOME'});
const p=life.profile(test,resolve);
assert.equal(p.food.amount,30000);assert.equal(p.joy.amount,30000);
assert.equal(p.joy.percent,30);assert.equal(p.food.percent,30);
assert.equal(p.unknown.amount,20000);assert.equal(p.excluded.amount,5000);
assert.equal(p.growth.amount,15000);assert.equal(p.joy.rows[0].name,tea);
assert.equal(p.optionalFood.amount,21600);
assert.equal(life.profile(summary(row(tea,2800)),()=>({layer:'essential',food:true})).optionalFood.amount,0);
assert.equal(life.profile(summary(row(tea,2800)),()=>({layer:'excluded'})).optionalFood.amount,0);
assert.equal(life.profile(summary(),resolve).food.percent,null);
assert.equal(life.profile(summary(row('本金',100)),resolve).joy.percent,0);
const changes=life.change(summary(row(meal,1200),row(tea,21600,12)),summary(row(meal,1150),row(tea,16000,8)));
assert.equal(changes.name,tea);assert.equal(changes.delta,5600);assert.equal(changes.countDelta,4);assert.equal(changes.averageDelta,-200);
assert.equal(life.change(summary(row(game,20)),summary()).averageDelta,null);
assert.equal(life.change(summary(),summary(row(game,20))).delta,-20);
assert.equal(life.change(test,test),null);
const data={accounts:[{type:'ASSET',uid:'cash',amountCents:500000},{type:'LIABILITY',uid:'cc',amountCents:50000},
 {type:'ASSET',uid:'fund',amountCents:300000,includedInAssets:false}],months:[
 {month:'2023-11',...row(meal,5000)},{month:'2023-12',...row(meal,100000)},{month:'2024-01',...row(tea,50)},
 {month:'2024-02',...row(meal,200000)},{month:'2024-03',...row(meal,15000)}]};
const runway=(input,override={})=>life.runway(input,today,resolve,override);
assert.equal(runway(data).months,3);assert.equal(runway(data).average,150000);assert.equal(runway(data).coverage,2);
assert.equal(runway(data,{fund:true}).months,5);assert.equal(runway(data,{cash:false}).months,null);
assert.equal(runway({...data,accounts:[]}).months,null);
assert.equal(runway({...data,accounts:[{type:'ASSET',uid:'cash',amountCents:0}]}).months,0);
const sparse=runway({...data,months:data.months.slice(-1)});
assert.equal(sparse.months,null);assert.equal(sparse.current,15000);
const scope={calendarDay:today,reimbursement:'required',revision:'v1',range:{from:'2023-12-01',through:'2023-12-31'}};
const prefs={thresholdCents:5000,accounts:{},goal:25};
Object.assign(env,{LifestyleSettings:{read:()=>prefs,resolve},categoryGroups:()=>[],categoryValue:()=>'',assetsHidden:false,accounts:[],
 statisticsMoney:n=>'¥ '+(n/100).toFixed(2),categoryLabel:n=>n,escapeText:String,statisticsReimbursements:{required:'需要报销'},
 StatisticsPeriod:{label:r=>r.from+' 至 '+r.through},native:{lifestyleWindows:(day,threshold,filter,rev)=>{
  assert.deepEqual([day,threshold,filter,rev],[today,5000,'required','v1']);
  return JSON.stringify({ok:true,revision:rev,...data,latte:[row(tea,5200,2),row(meal,1200)]});
 }}});
const compare={current:scope.range,previous:{from:'2023-11-01',through:'2023-11-30'},currentSummary:test,priorSummary:summary(row(meal,30000),row(tea,16000,8),row('未知',20000),row(game,8400),row('培训',15000),row('本金',5000))};
test.totals.expenseCount=31;
const info=life.model(test,compare,scope);
assert.equal(info.exploring,true);assert.equal(info.latte.amount,5200);assert.equal(info.latte.count,2);
assert.equal(info.compared.change.name,tea);assert.equal(info.configured.food,true);
const markup=life.html(info);
for(const s of ['30.0%','个人版恩格尔系数','享乐指数','25%','¥ 56.00','4 笔','¥ 2.00','近 30 天','需要报销','2/3','3.0 个月','探索中'])assert.ok(markup.includes(s),s);
env.assetsHidden=true;
const masked=life.html(life.model(test,compare,scope));
assert.doesNotMatch(masked,/3\.0 个月|4500\.00|1500\.00/);
assert.match(masked,/资产已隐藏/);
env.native.lifestyleWindows=()=>JSON.stringify({ok:true,revision:'stale'});
assert.equal(life.model(test,compare,scope).failed,true);
assert.match(life.html(life.model(summary(),null,scope)),/暂无支出/);
// Exercise the same local aggregation, period and drill dispatch as the packaged page.
const storage=new Map();
const currentDay='2024-03-01';
const bill=(id,date,category,amountCents,attrs={})=>({id,category,amountCents,direction:'EXPENSE',state:'POSTED',
 occurredAt:Date.parse(date+'T12:00:00Z'),requiresReimbursement:true,...attrs});
const preview={native:null,accounts:data.accounts,assetsHidden:false,statsReimbursement:'required',statsType:'expense',
 records:[bill(1,'2024-02-01',tea,5000),bill(2,'2024-02-02',tea,5001),bill(3,'2024-01-31',tea,199),
  bill(4,currentDay,tea,0),bill(5,currentDay,tea,300,{state:'REVIEW'}),bill(6,currentDay,tea,90,{requiresReimbursement:false}),
  bill(7,currentDay,tea,150,{direction:'INCOME'}),bill(8,currentDay,'餐饮/三餐',3000),bill(9,currentDay,meal,1000),
  bill(10,'2024-02-29','餐饮/三餐',42000,{requiresReimbursement:false}),bill(11,currentDay,tea,6000,{statisticalAmountCents:1000})],
 categoryGroups:()=>[{name:'餐饮',children:['三餐','奶茶咖啡']},{name:'学校',children:['三餐']}],
 categoryValue:(p,c)=>p+'/'+c,categoryGroupingPath:(_,v)=>v.split('/')[0],categoryLabel:x=>x,
 localTime:ms=>new Date(ms).toISOString().slice(0,16),statisticalAmount:r=>r.statisticalAmountCents??r.amountCents,
 localStorage:{getItem:k=>storage.get(k)||null,setItem:(k,v)=>storage.set(k,v)},
 escapeText:String,money:c=>String(c/100),Date:class extends Date {static now(){return Date.parse(currentDay+'T12:00:00Z')}}};
vm.createContext(preview);
for(const name of ['statistics.js','lifestyle-settings.js','lifestyle.js'])vm.runInContext(fs.readFileSync(path.join(base,name),'utf8'),preview);
const simulate=()=>vm.runInContext(`(()=>{const scope={calendarDay:StatisticsPeriod.today(),revision:'preview',range:StatisticsPeriod.range(),reimbursement:statsReimbursement,metric:statsType,period:StatisticsPeriod.type,timeZone:statisticsTimeZone()};const {summary,comparison}=collectStatistics(scope);return Lifestyle.model(summary,comparison,scope)})()`,preview);
let snapshot=simulate();
assert.equal(snapshot.latte.count,2);assert.equal(snapshot.latte.amount,6000);
assert.equal(snapshot.runway.average,42000);assert.equal(snapshot.current.unknown.amount,1000);
assert.equal(snapshot.current.food.percent,60);assert.equal(snapshot.current.joy.percent,20);
const lifestyle=vm.runInContext('Lifestyle',preview);
assert.match(lifestyle.html(snapshot),/主要是餐饮\/奶茶咖啡/);
assert.match(lifestyle.html(snapshot),/近 3 个完整月/);
// Simulate clicks on the actual rendered handlers, up to the existing detail loader.
let selected,content;
const actions=new Map();
const root={querySelectorAll:()=>['current','previous','latte','unknown','food'].map(life=>{const el={dataset:{life}};actions.set(life,el);return el;})};
const entry={dataset:{lifeDrill:'0'}};
const dialog={querySelector:()=>({}),querySelectorAll:key=>key==='[data-life-drill]'?[entry]:[]};
Object.assign(preview,{$:()=>({firstElementChild:dialog}),showSheet:(_,html)=>{content=html},
 showStatisticsDetails:(...args)=>{selected=args}});
vm.runInContext(`this.statsContext={calendarDay:StatisticsPeriod.today(),revision:'preview',range:StatisticsPeriod.range(),reimbursement:statsReimbursement,metric:statsType,period:StatisticsPeriod.type,timeZone:statisticsTimeZone()}`,preview);
const t=vm.runInContext('collectStatistics(statsContext)',preview);
lifestyle.render(root,t.summary,t.comparison,preview.statsContext);
actions.get('previous').onclick();
assert.equal(selected[1].from,'2024-02-01');assert.equal(selected[1].through,'2024-02-01');assert.equal(selected[3],tea);assert.equal(selected[5],5000);
actions.get('current').onclick();assert.equal(selected[5],1000);
actions.get('food').onclick();assert.match(content,/可选餐饮/);assert.match(content,/奶茶咖啡/);
actions.get('latte').onclick();assert.match(content,/近 30 天/);entry.onclick();
assert.equal(selected[1].through,currentDay);assert.equal(selected[4],2);assert.equal(selected[5],6000);
assert.equal(selected[8].drill.type,'categorySmall');assert.deepEqual(JSON.parse(selected[8].drill.key),[tea,5000]);
assert.equal(selected[8].refreshValues().amount,6000);
storage.set('shizhang.lifestyle.v1', JSON.stringify({...prefs,layers:{[meal]:{layer:'essential',food:true}}}));
snapshot=simulate();
assert.equal(snapshot.current.food.percent,80);assert.equal(snapshot.current.unknown.amount,0);
assert.equal(preview.records[8].category,meal);
// 3 月 1 日只与 2 月 1 日比较；奶茶减少 40 元，大于三餐新增的 30 元。
assert.equal(snapshot.compared.change.name,tea);
assert.equal(snapshot.compared.change.delta,-4000);
assert.equal(snapshot.comparison.previous.through,'2024-02-01');
assert.equal(snapshot.compared.previous.joy.percent,100);
preview.statsReimbursement='notRequired';
snapshot=simulate();
assert.equal(snapshot.latte.amount,90);assert.equal(snapshot.runway.average,42000);
assert.equal(snapshot.current.joy.percent,100);
preview.statsReimbursement='required';
vm.runInContext(`StatisticsPeriod.setCustom('2024-01-01','2024-01-02')`,preview);
snapshot=simulate();
assert.equal(snapshot.current.total,0);assert.equal(snapshot.latte.amount,6000);assert.equal(snapshot.runway.average,42000);
console.log('生活画像：净额分母、跨期变化、滚动窗口、分层、个人目标、资产隐藏和缺月处理通过');
