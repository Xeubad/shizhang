const statisticsMetricNames={expense:'支出',income:'收入',balance:'结余'};
const StatisticsPeriod = (() => {
 const types=['week','month','year','custom'];
 const date=(year,month,day)=>new Date(Date.UTC(year,month-1,day));
 const parse=value=>date(...value.split('-').map(Number));
 const key=day=>day.toISOString().slice(0,10);
 const addDays=(day,offset)=>date(day.getUTCFullYear(),day.getUTCMonth()+1,day.getUTCDate()+offset);
 const today=()=>localTime(Date.now()).slice(0,10);
 const earliest='2000-01-01';
 const storageKey='ledger.statistics.v1';
 let type='month', selections={}, trendType='expense';

 function validDate(value){
  return typeof value==='string'&&/^\d{4}-\d{2}-\d{2}$/.test(value)&&value>=earliest&&value<=today()&&key(parse(value))===value;
 }
 function restore(){
  try{
   const saved=JSON.parse(localStorage.getItem(storageKey));
   if(!saved)return;
   for(const kind of ['week','month','year']){
    // 当前周期不保存具体日期，跨周、跨月或跨年后仍指向当前周期。
    if(validDate(saved.selections?.[kind]))selections[kind]=saved.selections[kind];
   }
   const custom=saved.selections?.custom;
   if(Array.isArray(custom)&&custom.length===2&&custom.every(validDate)&&custom[0]<=custom[1])selections.custom=custom;
   if(types.includes(saved.type)&&(saved.type!=='custom'||selections.custom))type=saved.type;
   const metrics=Object.keys(statisticsMetricNames);
   if(metrics.includes(saved.metric))statsType=saved.metric;
   // 旧版没有趋势偏好，首次沿用当时的概览指标；此后分别记住。
   trendType=metrics.includes(saved.trendMetric)?saved.trendMetric:statsType;
  }catch(_){/* 本地存储不可用时仍可浏览统计。 */}
 }
 function save(){
  try{localStorage.setItem(storageKey,JSON.stringify({type,selections,metric:statsType,trendMetric:trendType}))}catch(_){}
 }

 // 用纯日历日期做增减，本地时区只用于确定今天和账单所属日。
 function boundary(kind,anchor,offset=0){
  const year=anchor.getUTCFullYear(),month=anchor.getUTCMonth()+1;
  if(kind==='week')return addDays(anchor,offset*7-(anchor.getUTCDay()+6)%7);
  if(kind==='year')return date(year+offset,1,1);
  return date(year,month+offset,1);
 }
 function budgetMonth({from}){
  return {from,through:key(addDays(boundary('month',parse(from),1),-1)),monthly:true};
 }
 function naturalRange(value){
  const now=today(),anchor=parse(value||now), start=boundary(type,anchor), next=boundary(type,anchor,1);
  const end=key(addDays(next,-1));
  return {from:key(start),through:end<now?end:now,monthly:type==='year'};
 }
 function range(){
  const saved=selections[type];
  if(type==='custom')return {from:saved[0],through:saved[1],monthly:parse(saved[1])-parse(saved[0])>=31*86400000};
  return naturalRange(saved);
 }
 function comparison(current){
  const start=parse(current.from), end=parse(current.through);
  if(type==='custom'){
   const length=Math.round((end-start)/86400000)+1;
   return {current,previous:{from:key(addDays(start,-length)),through:key(addDays(start,-1))},label:'上一时段'};
  }
  const previousStart=boundary(type,start,-1), previousEnd=addDays(start,-1);
  // 只有进行中的自然周期截齐天数，已结束的周期保留各自完整的自然边界。
  if(current.through===today()){
   const days=Math.min(end-start,previousEnd-previousStart)/86400000;
   return {current:{from:current.from,through:key(addDays(start,days))},
    previous:{from:key(previousStart),through:key(addDays(previousStart,days))},label:{week:'上周',month:'上月',year:'上年'}[type]};
  }
  return {current,previous:{from:key(previousStart),through:key(previousEnd)},label:{week:'上周',month:'上月',year:'上年'}[type]};
 }
 function select(kind){
  if(kind==='custom'&&!selections.custom){const {from,through}=range();selections.custom=[from,through]}
  type=kind;
  save();
  drawStats();
 }
 function choose(anchor){
  selections[type]=key(boundary(type,parse(anchor)))===key(boundary(type,parse(today())))?null:anchor;
  save();
  drawStats();
 }
 function move(offset){
  const day=key(boundary(type,parse(selections[type]||today()),offset));
  if(day<=today()&&day>=earliest)choose(day);
 }
 function calendarFields(value,max){
  const options=(first,last,selected,unit)=>{
   const items=[];
   for(let n=first;n<=last;n++){
    const key=String(n).padStart(2,'0');
    items.push(`<option value="${key}" ${key===selected?'selected':''}>${n}${unit}</option>`);
   }
   return items.join('');
  };
  const years=options(Number(earliest.slice(0,4)),Number(max.slice(0,4)),value.slice(0,4),'年');
  const months=options(1,12,value.slice(5,7),'月');
  return `<label>年份<select id="stats-pick-year">${years}</select></label>
   ${type==='month'?`<label>月份<select id="stats-pick-month">${months}</select></label>`:''}
   <input id="stats-pick-date" type="hidden" value="${value}">`;
 }
 function bindCalendar(max){
  const year=$('stats-pick-year'),month=$('stats-pick-month'),anchor=$('stats-pick-date');
  function preview(){
   if(year){
    if(month){
     const last=year.value===max.slice(0,4)?max.slice(5,7):'12';
     for(const option of month.options)option.disabled=option.value>last;
     if(month.value>last)month.value=last;
    }
    anchor.value=`${year.value}-${month?.value||'01'}-01`;
   }
   $('stats-pick-preview').textContent=validDate(anchor.value)?label(naturalRange(anchor.value)):'';
  }
  anchor.oninput=preview;
  if(year)year.onchange=preview;
  if(month)month.onchange=preview;
  preview();
 }
 function pick(){
  const {from,through}=range(), max=today();
  const value=selections[type]||max;
  const input=(id,label,value)=>`<label>${label}<input class="month-input" id="${id}" type="date" value="${value}" min="${earliest}" max="${max}" required></label>`;
  const titles={week:'选择周内任意一天',month:'选择月份',year:'选择年份',custom:'选择起止日期'};
  let fields;
  if(type==='custom')fields=input('stats-pick-from','开始日期',from)+input('stats-pick-through','结束日期',through);
  else fields=(type==='week'?input('stats-pick-date','定位日期',value):calendarFields(value,max))+'<output id="stats-pick-preview"></output>';
  showSheet(titles[type],`<div class="stats-pick-fields">${fields}</div><p id="stats-pick-error" role="status"></p><div class="sheet-actions"><button type="button" id="stats-pick-cancel">取消</button><button type="button" class="primary" id="stats-pick-apply">确定</button></div>`);
  if(type!=='custom')bindCalendar(max);
  $('stats-pick-cancel').onclick=()=>closeSheet();
  $('stats-pick-apply').onclick=()=>{
   const inputs=Array.from($('sheet-content').querySelectorAll('input'));
   if(inputs.some(field=>!validDate(field.value))||(inputs.length===2&&inputs[0].value>inputs[1].value)){
    $('stats-pick-error').textContent='请选择有效范围，结束日期不能早于开始日期或晚于今天';return;
   }
   if(type==='custom'){selections.custom=inputs.map(field=>field.value);save();drawStats()}
   else choose(inputs[0].value);
   closeSheet();
  };
 }
 // 工具栏同年可用短日期，跨年要保留两端年份。
 function label({from,through},short){
  if(!short)return from===through?from:`${from} 至 ${through}`;
  if(type==='year')return `${from.slice(0,4)}年`;
  if(type==='month')return `${from.slice(0,4)}年${Number(from.slice(5,7))}月`;
  if(from.slice(0,4)!==through.slice(0,4))return `${from}–${through}`;
  return from===through?from.slice(5):`${from.slice(5)}–${through.slice(5)}`;
 }
 function render(window){
  const full=label(window);
  $('stats-month').textContent=label(window,true);
  $('stats-range').setAttribute('aria-label',`选择统计日期，当前 ${full}`);
  $('stats-range').title=full;
  $('stats-prev').hidden=$('stats-next').hidden=type==='custom';
  if(type!=='custom'){
   const anchor=parse(selections[type]||today());
   $('stats-prev').disabled=key(boundary(type,anchor,-1))<earliest;
   $('stats-next').disabled=key(boundary(type,anchor,1))>today();
  }
  $('stats-period').querySelectorAll('button').forEach(button=>{
   const active=button.dataset.period===type;
   button.classList.toggle('active',active);
   button.setAttribute('aria-pressed',String(active));
  });
 }
 function buckets(window){
  const first=parse(window.from),last=parse(window.through),result=[];
  for(let day=first;day<=last;){
   const next=window.monthly?boundary('month',day,1):addDays(day,1);
   const end=addDays(next,-1);
   result.push({key:key(day).slice(0,window.monthly?7:10),from:key(day),through:key(end<last?end:last)});
   day=next;
  }
  return result;
 }
 function bind(){
  restore();
  StatisticsDisplay.bind();
  $('stats-type').querySelectorAll('button').forEach(button=>button.onclick=()=>{
   statsType=button.dataset.type;
   save();
   drawStats();
  });
  $('stats-period').querySelectorAll('button').forEach(button=>button.onclick=()=>select(button.dataset.period));
  $('stats-range').onclick=pick;
  $('stats-prev').onclick=()=>move(-1);
  $('stats-next').onclick=()=>move(1);
 }
 function renderTrend(summary,range,scope){
  $('stats-trend').querySelectorAll('[data-trend-type]').forEach(button=>{
   const active=button.dataset.trendType===trendType;
   button.setAttribute('aria-pressed',String(active));
   button.onclick=()=>{
    if(active)return;
    trendType=button.dataset.trendType;
    save();
    renderTrend(summary,range,scope);
   };
  });
  renderStatisticsTrend(summary,range,trendType,scope);
 }
 // 助手结果卡“查看明细”：把卡片实际区间设成自定义范围，再重画统计页。
 function setCustom(from,through){
  if(!validDate(from)||!validDate(through)||from>through)return false;
  type='custom';selections.custom=[from,through];save();
  if(typeof page!=='undefined'&&page==='stats')drawStats();
  return true;
 }
 return {get type(){return type},today,range,budgetMonth,render,label,buckets,bind,comparison,renderTrend,setCustom};
})();

const StatisticsDisplay=(()=>{
 const defaults={overview:['summary','comparison','top'],trend:['chart'],structure:['categories','merchants','accounts'],
  analysis:['insights','hours','weekdays','amountBands']};
 const labels={summary:'账单汇总',comparison:'上期对比',top:'单笔排行',chart:'金额趋势',categories:'分类明细',
  merchants:'商家排行',accounts:'账户排行',insights:'消费洞察',hours:'消费时段',weekdays:'一周消费',amountBands:'消费金额分布'};
 const tabs={overview:'概览',trend:'趋势',structure:'结构',analysis:'分析'};
 const chartModes={line:'折线',bar:'柱状',dual:'收支双柱',cumulative:'累计',table:'数值表',heatmap:'支出热力图'};
 const storageKey='ledger.statistics.display.v1';
 let preferences,active='overview',summaryMode='recent',current=null;
 let midnightTimer=null,readFrame=null,pendingRead=null,pageHidden=false;
 const fresh=()=>({order:Object.fromEntries(Object.entries(defaults).map(([tab,items])=>[tab,[...items]])),hidden:[],chart:'bar'});
 function restore(){
  preferences=fresh();
  try{
   const saved=JSON.parse(localStorage.getItem(storageKey));
   if(!saved)return;
   for(const [tab,items] of Object.entries(defaults)){
    const order=saved.order?.[tab];
    if(Array.isArray(order))preferences.order[tab]=[...new Set([...order.filter(id=>items.includes(id)),...items])];
   }
   if(Array.isArray(saved.hidden))preferences.hidden=saved.hidden.filter(id=>Object.prototype.hasOwnProperty.call(labels,id));
   if(Object.prototype.hasOwnProperty.call(chartModes,saved.chart))preferences.chart=saved.chart;
  }catch(_){/* 存储不可用时继续使用当前展示设置。 */}
 }
 function save(){try{localStorage.setItem(storageKey,JSON.stringify(preferences))}catch(_){}}
 function render(){
  const ready=statisticsHasBills(current?.summary?.totals)&&(!pendingRead||
   current.scope.revision===pendingRead.revision&&current.scope.calendarDay===pendingRead.calendarDay&&statisticsScopeMatches(current.scope));
  document.querySelectorAll('[data-stats-tab]').forEach(button=>{
   const selected=button.dataset.statsTab===active;
   button.classList.toggle('active',selected);
   button.setAttribute('aria-pressed',String(selected));
  });
  const life=$('stats-lifestyle');
  life.hidden=active!=='overview'||!!pendingRead||!current?.summary;
  if(!life.hidden&&!current.portraitReady){
   Lifestyle.render(life,current.summary,current.comparison,current.scope);
   current.portraitReady=true;
  }
  $('stats-type').hidden=(!ready&&!pendingRead)||active==='trend';
  document.querySelectorAll('[data-stats-panel]').forEach(panel=>{
   const tab=panel.dataset.statsPanel;
   panel.hidden=!ready||tab!==active;
   let visible=0;
   const previous=Array.from(panel.querySelectorAll('[data-stats-module]'),node=>node.dataset.statsModule);
   const order=preferences.order[tab];
   for(const id of order){
    const module=panel.querySelector(`[data-stats-module="${id}"]`);
    if(!module)continue;
    if(previous.some((key,i)=>key!==order[i]))panel.append(module);
    module.hidden=preferences.hidden.includes(id)||(id==='top'&&(!current?.direction||!current.summary?.top?.some(row=>row.direction===current.direction)));
    if(!module.hidden)visible++;
   }
   let empty=panel.querySelector('.stats-panel-empty');
   if(!empty){empty=document.createElement('p');empty.className='empty-state stats-panel-empty';empty.textContent='此栏暂无可显示的模块';}
   panel.append(empty);
   empty.hidden=visible>0;
  });
 }
 function settings(scroll=0,focus){
  const fields=Object.entries(preferences.order).map(([tab,items])=>`<fieldset><legend>${tabs[tab]}</legend>${items.map((id,i)=>
   `<div class="stats-setting-row"><label><input type="checkbox" data-module-visible="${id}" ${preferences.hidden.includes(id)?'':'checked'}>${labels[id]}</label>
    ${items.length>1?`<div><button type="button" data-move-module="${id}" data-offset="-1" aria-label="上移${labels[id]}" ${i===0?'disabled':''}>上移</button>
    <button type="button" data-move-module="${id}" data-offset="1" aria-label="下移${labels[id]}" ${i===items.length-1?'disabled':''}>下移</button></div>`:''}</div>`).join('')}</fieldset>`).join('');
  showSheet('统计显示设置',`<div id="stats-display-preferences">${fields}<label for="stats-default-chart">趋势图偏好</label>
   <select id="stats-default-chart">${Object.entries(chartModes).map(([key,label])=>`<option value="${key}" ${key===preferences.chart?'selected':''}>${label}</option>`).join('')}</select>
   <button type="button" id="stats-reset-display">恢复默认显示</button></div>`);
  const content=$('sheet-content');content.scrollTop=scroll;
  content.querySelectorAll('[data-module-visible]').forEach(input=>input.onchange=()=>{
   const id=input.dataset.moduleVisible;
   preferences.hidden=preferences.hidden.filter(key=>key!==id);
   if(!input.checked)preferences.hidden.push(id);
   save();render();
  });
  content.querySelectorAll('[data-move-module]').forEach(button=>button.onclick=()=>{
   const id=button.dataset.moveModule, offset=Number(button.dataset.offset);
   const order=Object.values(preferences.order).find(items=>items.includes(id));
   const from=order.indexOf(id), next=from+offset;
   if(next<0||next>=order.length)return;
   [order[from],order[next]]=[order[next],order[from]];
   save();render();
   settings(content.scrollTop,`[data-move-module="${id}"][data-offset="${order[next+offset]?offset:-offset}"]`);
  });
  $('stats-default-chart').onchange=event=>setChart(event.target.value);
  $('stats-reset-display').onclick=()=>{
   preferences=fresh();save();render();redrawTrend();settings(content.scrollTop,'#stats-reset-display');
  };
  if(focus)content.querySelector(focus)?.focus({preventScroll:true});
 }
 function redrawTrend(){
  if(!pendingRead&&active==='trend'&&current?.summary)StatisticsPeriod.renderTrend(current.summary,current.range,current.scope);
 }
 function setChart(mode){preferences.chart=mode;save();redrawTrend();}
 function isVisible(){return page==='stats'&&!pageHidden&&document.visibilityState!=='hidden'}
 function clearMidnight(){clearTimeout(midnightTimer);midnightTimer=null;}
 function scheduleMidnight(){
  clearMidnight();
  if(!isVisible())return;
  const now=new Date(Date.now());
  const next=new Date(now.getFullYear(),now.getMonth(),now.getDate()+1);
  midnightTimer=setTimeout(refresh,next-now);
 }
 function pause(){
  clearMidnight();
  if(readFrame!==null)cancelAnimationFrame(readFrame);
  readFrame=null;
 }
 function leave(){pause();pendingRead=null;}
 function load(scope){
  scheduleMidnight();
  if(!native&&isVisible()){applyStatistics(scope,collectStatistics(scope));return}
  if(readFrame!==null)cancelAnimationFrame(readFrame);
  readFrame=null;
  const status=$('stats-page-status');
  if(!pendingRead){
   status.textContent='正在加载统计…';status.hidden=false;
   for(const metric of ['expense','income','balance'])$(`stats-${metric}`).textContent='—';
  }
  pendingRead=scope;
  render();
  refreshStatisticsDrill(scope);
  if(!isVisible())return;
  // 将加载提示绘制一帧，随后才调用会阻塞主线程的原生桥。
  readFrame=requestAnimationFrame(()=>{
   readFrame=requestAnimationFrame(()=>{
    readFrame=null;
    if(!isVisible()||pendingRead!==scope)return;
    if(!statisticsScopeMatches(scope)||scope.calendarDay!==StatisticsPeriod.today()){drawStats();return}
    const result=collectStatistics(scope);
    if(!isVisible()||pendingRead!==scope)return;
    if(!statisticsScopeMatches(scope)||scope.calendarDay!==StatisticsPeriod.today()){drawStats();return}
    pendingRead=null;
    applyStatistics(scope,result);
   });
  });
 }
 function bind(){
  restore();
  document.querySelectorAll('[data-stats-tab]').forEach(button=>button.onclick=()=>{
   active=button.dataset.statsTab;
   if(pendingRead||!needsRefresh()){
    render();redrawTrend();
   }else drawStats();
  });
  document.addEventListener('visibilitychange',()=>{if(isVisible())refresh(false);else pause()});
  window.addEventListener('pagehide',()=>{pageHidden=true;pause()});
  window.addEventListener('pageshow',()=>{pageHidden=false;refresh(false)});
  $('stats-display-settings').onclick=()=>settings();
 }
 function show(summary,range,direction,scope,comparison){
  if(!current||!['from','through','monthly'].every(key=>current.range[key]===range[key])||
   current.scope.reimbursement!==scope.reimbursement||current.scope.period!==scope.period)summaryMode='recent';
  current={summary,range,direction,scope,comparison,portraitReady:false};
  render();redrawTrend();
 }
 function needsRefresh(){
  return !current||current.scope.revision!==statisticsRevision()||
   current.scope.calendarDay!==StatisticsPeriod.today()||!statisticsScopeMatches(current.scope);
 }
 function refresh(listChanged){
  if(!isVisible())return;
  if(listChanged||pendingRead||needsRefresh())drawStats();
  else scheduleMidnight();
 }
 return {bind,show,load,leave,refresh,chartModes,labels,setChart,get summaryMode(){return summaryMode},
  set summaryMode(mode){summaryMode=mode},get chart(){return preferences.chart}};
})();

function statsRecords(range,reimbursement){
 return records.filter(row=>{
  const day=localTime(row.occurredAt).slice(0,10);
  return row.state==='POSTED'&&day>=range.from&&day<=range.through&&
   (!reimbursement||!!row.requiresReimbursement===(reimbursement==='required'))&&
   (row.direction==='EXPENSE'||row.direction==='INCOME'&&statisticalAmount(row)>0);
 });
}
const statisticsPreviewDimensions={merchants:'merchant',accounts:'account',hours:'hour',weekdays:'weekday',amountBands:'amountBand'};
const statisticsUnlinkedAccount='未关联账户';
const statisticsPreviewAmountBands=[
 [0,'negative','负净额'],[1,'zero','0 元'],[1000,'under10','大于 0 至不足 10 元'],[10000,'10to100','10 至不足 100 元'],
 [50000,'100to500','100 至不足 500 元'],[100000,'500to1000','500 至不足 1000 元'],[Infinity,'atLeast1000','1000 元及以上']
];
// 浏览器预览的聚合和明细共享原生契约中的维度键。
function statisticsPreviewDimension(row,type,accountNames){
 switch(type){
  case 'merchant': {
   const label=row.merchant?.trim();
   if(!label)return ['unfilled','未填写商家'];
   const key=row.merchantKey?.trim()?`merchant:${row.merchantKey}`:`text:${label}`;
   return [key,label];
  }
  case 'account':return accountNames.has(row.accountUid)?[`account:${row.accountUid}`,accountNames.get(row.accountUid)]:['unknown',statisticsUnlinkedAccount];
  case 'hour': {
   const hour=new Date(row.occurredAt).getHours();
   return [String(hour),`${String(hour).padStart(2,'0')}:00`];
  }
  case 'weekday': {
   const day=new Date(row.occurredAt).getDay()||7;
   return [String(day),`周${'一二三四五六日'[day-1]}`];
  }
  case 'amountBand': {
   const amount=statisticalAmount(row);
   const [,key,label]=statisticsPreviewAmountBands.find(([upper])=>amount<upper);
   return [key,label];
  }
 }
}
function statisticsPreviewAccounts(){return new Map(accounts.map(account=>[account.uid,account.name]));}
function statisticsRecordOrder(a,b){return b.occurredAt-a.occurredAt||b.id-a.id;}
function readStatistics(range,reimbursement=statsReimbursement,revision){
 if(native?.statisticsRange){
  const response=JSON.parse(native.statisticsRange(range.from,range.through,range.monthly,reimbursement));
  if(!response.ok)throw Error(response.error);
  if(revision&&Object.prototype.hasOwnProperty.call(response,'revision')&&response.revision!==revision)throw Error('账本版本已变化');
  return response.summary;
 }
 if(native)throw Error('统计读取失败');
 const totals={income:0,expense:0,incomeCount:0,expenseCount:0};
 const categories=new Map(), subcategories=new Map(), buckets=new Map(), dailyBuckets=new Map();
 const dimensions=Object.entries(statisticsPreviewDimensions).map(([field,type])=>({field,type,groups:new Map()}));
 const rows=statsRecords(range,reimbursement), top=[], accountNames=statisticsPreviewAccounts();
 const directories={expense:categoryGroups('expense',true),income:categoryGroups('income',true)};
 for(const row of rows){
  const type=row.direction==='INCOME'?'income':'expense', amount=statisticalAmount(row);
  totals[type]+=amount;totals[type+'Count']++;
  const day=localTime(row.occurredAt).slice(0,10),bucket=range.monthly?day.slice(0,7):day;
  // 排行按一级聚合；完整分类另存一份，点开一级时用来展开二级。
  const parent=categoryGroupingPath(directories[type],row.category);
  for(const [groups,value] of [[categories,parent],[buckets,bucket],[dailyBuckets,day]]){
   const id=JSON.stringify([row.direction,value]);
   const entry=groups.get(id)||{direction:row.direction,name:value,key:value,amount:0,count:0};
   entry.amount+=amount;entry.count++;groups.set(id,entry);
  }
  const subKey=JSON.stringify([row.direction,row.category]);
  const sub=subcategories.get(subKey)||{direction:row.direction,name:row.category,parent,amount:0,count:0};
  sub.amount+=amount;sub.count++;subcategories.set(subKey,sub);
  for(const {type:dimension,groups} of dimensions){
   const [key,label]=statisticsPreviewDimension(row,dimension,accountNames);
   const id=JSON.stringify([row.direction,key]);
   const entry=groups.get(id)||{direction:row.direction,key,label,amount:0,count:0,drill:{type:dimension,key}};
   if(label<entry.label)entry.label=label;
   entry.amount+=amount;entry.count++;groups.set(id,entry);
  }
 }
 // 与原生查询保持同序：净额、时间和 ID 依次倒序。
 for(const direction of ['EXPENSE','INCOME']){
  top.push(...rows.filter(row=>row.direction===direction)
   .sort((a,b)=>statisticalAmount(b)-statisticalAmount(a)||statisticsRecordOrder(a,b))
   .slice(0,6).map(row=>({id:row.id,merchant:row.merchant,category:row.category,note:row.note,
    amount:statisticalAmount(row),occurredAt:row.occurredAt,direction})));
 }
 const compare=(a,b)=>a<b?-1:Number(a>b);
 const bucketOrder=(a,b)=>compare(a.key,b.key)||compare(a.direction,b.direction);
 return {totals,categories:[...categories.values()].sort((a,b)=>b.amount-a.amount),
  subcategories:[...subcategories.values()].sort((a,b)=>b.amount-a.amount),
  buckets:[...buckets.values()].sort(bucketOrder),dailyBuckets:[...dailyBuckets.values()].sort(bucketOrder),top,
  ...Object.fromEntries(dimensions.map(({field,groups})=>[field,[...groups.values()].sort((a,b)=>b.amount-a.amount||
   compare(a.direction,b.direction)||compare(a.key,b.key))]))};
}
function statisticsMoney(cents){return `${cents<0?'−':''}¥ ${money(Math.abs(cents||0))}`}
const statisticsReimbursements={'':'全部',required:'需要报销',notRequired:'无需报销'};
function statisticsRevision(){
 try{
  if(!native)return 'preview';
  const revision=native.statisticsRevision?native.statisticsRevision():dataRevision;
  return typeof revision==='string'?revision:'';
 }catch(_){return ''}
}
function statisticsTimeZone(){return Intl.DateTimeFormat().resolvedOptions().timeZone}
function statisticsScopeMatches(scope){
 const range=StatisticsPeriod.range();
 return scope.period===StatisticsPeriod.type&&scope.metric===statsType&&scope.reimbursement===statsReimbursement&&
  scope.range.from===range.from&&scope.range.through===range.through&&scope.timeZone===statisticsTimeZone()&&
  (!scope.comparisonDay||scope.comparisonDay===StatisticsPeriod.today());
}
function statisticsSlice(range,totals,metric){
 const count=metric==='balance'?totals.incomeCount+totals.expenseCount:totals[metric+'Count'];
 return {from:range.from,through:range.through,amountCents:statisticsMetric(totals,metric),count};
}
function bindStatisticsAnalysis(scope,totals,comparison){
 const {range,revision,calendarDay}=scope;
 const button=$('stats-analyze');
 const stable=revision&&revision===statisticsRevision();
 button.disabled=!stable||!comparison;
 button.onclick=null;
 AssistantScreen.refreshStatistics(!stable||!comparison);
 if(!stable){
  $('stats-retry')?.remove();
  $('stats-compare-range').hidden=true;
  $('stats-change').innerHTML='账本版本已变化或暂不可用 <button type="button" id="stats-retry">重试</button>';
  $('stats-retry').onclick=drawStats;
 }
 if(button.disabled)return;
 // 今日变化也可能改变对比截齐规则，单独记录分析预览的日期。
 const analysisScope={...scope,comparisonDay:calendarDay};
 // 只在用户主动分析时提取聚合值，排除摘要中的商户、备注和单笔排行。
 button.onclick=()=>{
  if(!statisticsScopeMatches(analysisScope)||revision!==statisticsRevision()){
   drawStats();
   AssistantScreen.refreshStatistics(true,true);
   return;
  }
  const {current,currentTotals,previous,prior,change}=comparison;
  AssistantScreen.showStatistics({
   ...analysisScope,definition:'按本地日期含首尾，仅计已入账账单。支出按净额，收入仅计正数，结余为收入减支出。',
   range:statisticsSlice(range,totals,scope.metric),
   comparison:{current:statisticsSlice(current,currentTotals,scope.metric),previous:statisticsSlice(previous,prior,scope.metric),change}
  });
 };
}
function drawPeriodStats(){
 if(page!=='stats')return;
 const range=StatisticsPeriod.range();
 StatisticsPeriod.render(range);
 document.querySelectorAll('#stats-type button').forEach(button=>{
  const active=button.dataset.type===statsType;
  button.classList.toggle('active',active);button.setAttribute('aria-pressed',String(active));
 });
 document.querySelectorAll('#stats-reimbursement button').forEach(button=>button.setAttribute('aria-pressed',String(button.dataset.reimbursement===statsReimbursement)));
 $('stats-reimbursement-prefix').hidden=!!statsReimbursement;
 $('stats-reimbursement-value').textContent=statisticsReimbursements[statsReimbursement];
 const scope={period:StatisticsPeriod.type,metric:statsType,reimbursement:statsReimbursement,revision:statisticsRevision(),range,
  calendarDay:StatisticsPeriod.today(),timeZone:statisticsTimeZone()};
 const analyze=$('stats-analyze');
 analyze.disabled=true;analyze.onclick=null;
 AssistantScreen.refreshStatistics();
 StatisticsDisplay.load(scope);
}
function collectStatistics(scope){
 const {range,reimbursement,revision}=scope;
 let summary;
 try{summary=readStatistics(range,reimbursement,revision)}catch(_){summary=null}
 return {summary,comparison:readStatisticsComparison(summary,scope)};
}
function applyStatistics(scope,{summary,comparison}){
 const {range,metric,revision}=scope;
 const balance=metric==='balance',direction=balance?'':metric.toUpperCase();
 const name=statisticsMetricNames[metric];
 const stable=revision&&revision===statisticsRevision();
 const status=$('stats-page-status');
 const failure=!summary||!stable;
 const empty=!failure&&!statisticsHasBills(summary.totals);
 status.hidden=!failure&&!empty&&!!comparison;
 status.textContent=failure?(stable?'统计读取失败 ':'账本版本已变化或暂不可用 '):empty?'本期暂无账单':'';
 if(failure)summary=null;
 const totals=summary?.totals;
 const focusedSource=statisticsFocusSource(document.activeElement);
 drawStatisticsComparison(comparison);
 bindStatisticsAnalysis(scope,totals,comparison);
 const retry=$('stats-retry');
 if(retry){
  if(!failure)status.append(document.createTextNode(`${empty?'。':''}上期对比读取失败 `));
  status.append(retry);
 }
 StatisticsDisplay.show(summary,range,direction,scope,comparison);
 if(!summary||empty){refreshStatisticsDrill();return}
 for(const metric of ['expense','income','balance']) $(`stats-${metric}`).textContent=statisticsMoney(statisticsMetric(totals,metric));
 $('analysis-label').textContent=balance?'本期结余':`${name}总计`;
 $('analysis-total').textContent=$(`stats-${metric}`).textContent;
 drawStatisticsHeroRatio(totals,range);
 drawStatisticsSummary(summary,range,scope);
 const structureDirection=direction||'EXPENSE';
 const structureName=statisticsMetricNames[structureDirection.toLowerCase()];
 $('stats-ranking-heading').textContent=`${structureName}分类明细`;
 $('stats-label').textContent=`总${structureName}`;
 $('stats-total').textContent=statisticsMoney(totals[structureDirection.toLowerCase()]);
 $('stats-count').textContent=`共 ${totals[structureDirection.toLowerCase()+'Count']} 笔`;
 drawStatisticsCategories(summary,range,structureDirection,scope);
 if(direction)drawStatisticsTop(summary,direction,scope);
 for(const key of ['merchants','accounts','hours','weekdays','amountBands']){
  renderStatisticsDimension(summary,key,['merchants','accounts'].includes(key)?structureDirection:'EXPENSE',scope);
 }
 renderStatisticsInsights(summary,scope,comparison);
 if(focusedSource&&!focusedSource.source.isConnected&&document.activeElement===document.body){
  focusedSource.find()?.focus({preventScroll:true});
 }
 refreshStatisticsDrill();
}
function refreshStatisticsDrill(pendingScope){
 if($('sheet').open&&(pendingScope||!sheetClosing))$('sheet-content').firstElementChild?._refreshStatistics?.(pendingScope);
}
function statisticsFocusSource(source){
 const keys=['data-stats-drill','data-ranking-category','data-summary-drill','data-bucket','data-heat-date','data-table-date'];
 const key=keys.find(key=>source?.hasAttribute(key));
 if(!key)return null;
 const container=source.parentElement?.closest('[id]');
 const value=source.getAttribute(key);
 const region=key==='data-heat-date'?(source.closest('.stats-heat-month')?'.stats-heat-month ':'.stats-heat-highest '):'';
 return {source,find:()=>source.isConnected?source:container?.querySelector(`${region}[${key}="${CSS.escape(value)}"]`)};
}
function statisticsHasBills(totals){return Boolean(totals&&(totals.expenseCount>0||totals.incomeCount>0))}
// 用分的整数比值取整，避免 29 / 200 * 100 在半入边界落到 14.5 以下。
function statisticsChangePercent(delta,base){
 if(!Number.isSafeInteger(delta)||!Number.isSafeInteger(base)||base<=0)return NaN;
 const denominator=BigInt(base);
 const rounded=(BigInt(Math.abs(delta))*100n+denominator/2n)/denominator;
 return Math.sign(delta)*Number(rounded);
}
function readStatisticsComparison(summary,{range,revision,reimbursement,metric}){
 try{
  if(!summary)throw Error();
  const {current,previous,label}=StatisticsPeriod.comparison(range);
  // 对比只用合计，按月汇总可避免长范围生成不需要的逐日数据。
  const priorSummary=readStatistics({...previous,monthly:true},reimbursement,revision);
  const currentSummary=current.through===range.through?summary:readStatistics({...current,monthly:true},reimbursement,revision);
  const prior=priorSummary.totals, currentTotals=currentSummary.totals;
  const {amountCents:before,count}=statisticsSlice(previous,prior,metric), after=statisticsMetric(currentTotals,metric);
  const delta=after-before;
  const percent=metric==='balance'?null:statisticsChangePercent(delta,before);
  const difference=delta===0?'金额持平':`较${label}${delta>0?'增加':'减少'} ${Number.isSafeInteger(percent)?`${Math.abs(percent)}%`:statisticsMoney(Math.abs(delta))}`;
  return {current,currentTotals,currentSummary,previous,prior,priorSummary,change:count?difference:'上期暂无账单'};
 }catch(_){return null}
}
function drawStatisticsComparison(comparison){
 const change=$('stats-change'),dates=$('stats-compare-range');
 dates.hidden=!comparison;
 if(comparison){
  change.textContent=comparison.change;
  dates.textContent=`${StatisticsPeriod.label(comparison.current)} 对比 ${StatisticsPeriod.label(comparison.previous)}`;
 }else{
  change.innerHTML='统计读取失败 <button type="button" id="stats-retry">重试</button>';
  $('stats-retry').onclick=drawStats;
 }
}
function statisticsMetric(totals,type){return type==='balance'?totals.income-totals.expense:totals[type]}
function drawStatisticsCategories(summary,range,direction,scope){
 const ranked=(summary?.categories||[]).filter(row=>row.direction===direction);
 const shareable=ranked.every(row=>row.amount>=0);
 const total=shareable?ranked.reduce((sum,row)=>sum+row.amount,0):0;
 const visible=ranked.length>6?[...ranked.slice(0,5),{name:'其他分类',amount:ranked.slice(5).reduce((sum,row)=>sum+row.amount,0)}]:ranked;
 const percentage=row=>(total?row.amount/total*100:0).toFixed(0);
 let end=0;
 const displayName=row=>categoryLabel(row.name,direction).trim()||'未分类';

 const labels=[];
 $('donut').style.background=total?'conic-gradient('+visible.map((row,i)=>{
  const start=end;
  end+=row.amount/total*100;
  // 太小的扇区只在图例里显示名称，给相邻引线留空间；起点与渐变共用同一角度。
  if(end-start>=3)labels.push({turn:(start+end)/200,color:chartColors[i],name:displayName(row),percent:percentage(row)});
  return `${chartColors[i]} ${start}% ${end}%`;
 }).join(',')+')':'var(--surface-2, #e6edf2)';
 $('donut-labels').innerHTML=statisticsDonutLabels(labels);
 $('chart-labels').innerHTML=visible.map((row,i)=>`<div class="legend-row"><i class="dot" style="background:${chartColors[i]}" aria-hidden="true"></i><span>${escapeText(displayName(row))}</span>${total?`<span>${percentage(row)}%</span>`:''}</div>`).join('')||'<span class="muted small">暂无分类数据</span>';
 $('ranking').innerHTML=ranked.map(row=>`<button type="button" data-ranking-category="${escapeText(row.name)}" class="category-row ranking-row">${categoryBadge(row.name,direction)}<span class="category-middle ranking-info"><span class="ranking-line"><span class="category-name">${escapeText(displayName(row))}</span>${total?`<span class="percentage">${percentage(row)}%</span>`:''}</span><span class="ranking-scale"><span class="ranking-bar" aria-hidden="true"><i style="width:${percentage(row)}%"></i></span><span class="ranking-meta">${row.count} 笔</span></span></span><span class="category-amount">${statisticsMoney(row.amount)}</span><span class="chevron" aria-hidden="true">›</span></button>`).join('')||'<div class="empty-state">本期暂无这类账单</div>';
 if(window.UiPolish?.animateRanking)UiPolish.animateRanking($('ranking'),$('chart-labels'),`${range.from}:${range.through}:${direction}:${ranked.map(r=>r.name+':'+r.amount).join(',')}`);
 $('ranking').querySelectorAll('[data-ranking-category]').forEach((button,index)=>{
  const row=ranked[index];
  button.onclick=()=>openCategoryBreakdown(summary,row,range,direction,scope);
 });
}
function openCategoryBreakdown(summary,row,range,direction,scope){
 const subs=(summary?.subcategories||[]).filter(item=>item.direction===direction&&item.parent===row.name).sort((a,b)=>b.amount-a.amount);
 const name=categoryLabel(row.name,direction);
 const all=()=>openStatisticsDrill(scope,range,direction,'categoryTree',row.name,name,row,updated=>
  updated.categories?.find(item=>item.direction===direction&&item.name===row.name));
 if(!subs.length||(subs.length===1&&subs[0].name===row.name)){all();return}
 const label=item=>item.name===item.parent?'未细分':categoryLabel(item.name,direction).split('/').pop();
 showSheet(`${name} · 二级分类`,
  subs.map(item=>`<button type="button" class="sheet-row" data-breakdown="${escapeText(item.name)}"><span>${escapeText(label(item))}</span><span>${statisticsMoney(item.amount)} · ${item.count} 笔</span></button>`).join('')+
  `<button type="button" class="sheet-row breakdown-all" data-breakdown-all><span>看「${escapeText(name)}」全部账单</span><span>${statisticsMoney(row.amount)}</span></button>`);
 $('sheet-content').querySelectorAll('[data-breakdown]').forEach((button,index)=>{
  const item=subs[index],title=item.name===item.parent?`${name} · 未细分`:categoryLabel(item.name,direction);
  button.onclick=()=>openStatisticsDrill(scope,range,direction,'categoryExact',item.name,title,item,updated=>
   updated.subcategories?.find(candidate=>candidate.direction===direction&&candidate.name===item.name));
 });
 $('sheet-content').querySelector('[data-breakdown-all]').onclick=all;
}

function statisticsDonutLabels(labels){
 const sides=[[],[]];
 for(const label of labels){
  const angle=label.turn*2*Math.PI, x=Math.sin(angle), y=-Math.cos(angle);
  sides[x<0?0:1].push({...label,x,y,target:100+82*y});
 }
 return sides.map((items,side)=>{
  items.sort((a,b)=>a.target-b.target);
  let previous=-12;
  const sign=side?1:-1, elbow=180+sign*92, tip=180+sign*98;
  return items.map(({x,y,target,color,name,percent},index)=>{
   // 保持每侧引线的角度顺序；上下留出两行文字的高度，密集时顺序错开。
   const row=Math.max(previous+28,Math.min(target,184-(items.length-1-index)*28));
   previous=row;
   const shortName=Array.from(name);
   const text=escapeText(shortName.length>6?shortName.slice(0,5).join('')+'…':name);
   const textX=tip+sign*4;
   return `<g><polyline points="${180+72*x},${100+72*y} ${180+90*x},${100+90*y} ${elbow},${row} ${tip},${row}" stroke="${color}"/><circle cx="${tip}" cy="${row}" r="2" fill="${color}"/><text x="${textX}" y="${row-2}" text-anchor="${side?'start':'end'}">${text}<tspan x="${textX}" dy="13"> ${percent}%</tspan></text></g>`;
  }).join('');
 }).join('');
}
function drawStatisticsHeroRatio(totals,range){
 const box=$('stats-hero-ratio');
 if(!box)return;
 const expense=totals?.expense||0,income=totals?.income||0,sum=expense+income;
 if(sum<=0){box.hidden=true;box.innerHTML='';return}
 const expPct=Math.round(expense/sum*100),incPct=100-expPct;
 const totalCount=(totals.expenseCount||0)+(totals.incomeCount||0);
 const buckets=Math.max(1,StatisticsPeriod.buckets(range).length);
 const avgExpense=Math.round(expense/buckets);
 box.hidden=false;
 box.innerHTML=`
  <div class="stats-ratio-head">
   <span>支出 ${statisticsMoney(expense)} <small>(${totals.expenseCount||0} 笔)</small></span>
   <span>收入 ${statisticsMoney(income)} <small>(${totals.incomeCount||0} 笔)</small></span>
  </div>
  <div class="stats-ratio-bar" aria-hidden="true">
   <i class="is-expense" style="width:${expPct}%"></i>
   <i class="is-income" style="width:${incPct}%"></i>
  </div>
  <div class="stats-ratio-foot">
   <span>共 ${totalCount} 笔交易</span>
   <span>${range.monthly?'月均':'日均'}支出 ${statisticsMoney(avgExpense)}</span>
  </div>`;
}
function drawStatisticsTop(summary,direction,scope){
 const root=$('stats-top'), name=direction==='INCOME'?'收入':'支出';
 const rows=(summary?.top||[]).filter(row=>row.direction===direction);
 if(!rows.length){root.innerHTML=`<p class="empty-state">本期暂无${name}账单</p>`;return}
 root.innerHTML=rows.map((row,index)=>{
  const category=String(row.category||'').trim()||'未分类';
  // 副标题优先商户，其次备注，都没有时退回发生日期，避免出现空行。
  const detail=String(row.merchant||'').trim()||String(row.note||'').trim()||localTime(row.occurredAt).slice(5,10).replace('-','.');
  return `<button type="button" class="stats-top-row" data-top-record="${row.id}"><span class="stats-top-rank" aria-hidden="true">${index+1}</span>${categoryBadge(category,row.direction)}<span class="stats-top-info"><span class="category-name">${escapeText(categoryLabel(category,row.direction))}</span><small>${escapeText(detail)}</small></span><span class="category-amount">${statisticsMoney(row.amount)}</span><span class="chevron" aria-hidden="true">›</span></button>`;

 }).join('');
 root.querySelectorAll('[data-top-record]').forEach(button=>{
  button.onclick=()=>{
   if(scope.revision!==statisticsRevision()||!statisticsScopeMatches(scope))return;
   const anchor=button.getBoundingClientRect();
   // 打开失败时保持原列表，不做额外跳转。
   if(!openRecord(Number(button.dataset.topRecord),false,anchor,()=>drawStats()))button.focus({preventScroll:true});
  };
 });
}
function drawStatisticsSummary(summary,range,scope){
 const root=$('stats-summary'), totals=summary.totals;
 const directions=['expense','income'].filter(key=>totals[key+'Count']>0);
 const buckets=statisticsBuckets(summary.buckets,range);
 const average=Object.fromEntries(directions.map(key=>[key,Math.round(totals[key]/buckets.length)]));
 average.balance=Math.round(statisticsMetric(totals,'balance')/buckets.length);
 const mode=StatisticsDisplay.summaryMode;
 const valid=buckets.filter(bucket=>bucket.expenseCount+bucket.incomeCount>0);
 const shown=(mode==='complete'?buckets:mode==='expanded'?valid:valid.slice(-5)).slice().reverse();
 const crossYear=range.from.slice(0,4)!==range.through.slice(0,4);
 const label=bucket=>crossYear?bucket.key:range.monthly?`${Number(bucket.key.slice(5))}月`:`${Number(bucket.key.slice(5,7))}.${Number(bucket.key.slice(8))}`;
 const line=(name,cells,attributes)=>{
  const balance=cells.balance??statisticsMetric(cells,'balance');
  return `<tr ${attributes}><th scope="row">${name}</th>${directions.map(key=>`<td data-summary-metric="${key}">${statisticsMoney(cells[key])}</td>`).join('')}
   <td data-summary-metric="balance" class="${balance<0?'negative':''}">${balance>0?'+':''}${statisticsMoney(balance)}</td></tr>`;
 };
 const modes=[['recent','最近 5 个期间'],...(valid.length>5?[['expanded','展开']]:[]),['complete','完整周期']];
 const controls=modes.map(([key,name])=>`<button type="button" data-summary-mode="${key}" aria-pressed="${mode===key}">${name}</button>`).join('');
 root.innerHTML=`<div class="stats-summary-modes" role="group" aria-label="显示期间">${controls}</div><div class="stats-table-scroll"><table class="stats-summary-table">
  <thead><tr><th scope="col">日期</th>${directions.map(key=>`<th scope="col">${statisticsMetricNames[key]}</th>`).join('')}<th scope="col">结余</th></tr></thead>
  <tbody>${line('总计',totals,'class="summary-total"')}${line(range.monthly?'月均':'日均',average,'class="summary-average"')}${shown.map(bucket=>
   line(bucket.expenseCount+bucket.incomeCount?`<button type="button" data-summary-drill="${bucket.key}" aria-label="${StatisticsPeriod.label(bucket)}账单明细">${label(bucket)}</button>`:label(bucket),
    bucket,`data-summary-bucket="${bucket.key}"`)).join('')}</tbody></table></div>`;
 root.querySelectorAll('[data-summary-mode]').forEach(button=>button.onclick=()=>{
  const next=button.dataset.summaryMode;
  if(next===mode)return;
  StatisticsDisplay.summaryMode=next;drawStatisticsSummary(summary,range,scope);
  root.querySelector(`[data-summary-mode="${next}"]`).focus({preventScroll:true});
 });
 const byKey=new Map(shown.map(bucket=>[bucket.key,bucket]));
 root.querySelectorAll('[data-summary-drill]').forEach(button=>button.onclick=()=>{
  const bucket=byKey.get(button.dataset.summaryDrill);
  openStatisticsBucket(scope,bucket,directions.length===1?directions[0]:'balance');
 });
}
function statisticsBuckets(entries,range){
 const cells=new Map();
 for(const entry of entries||[]){
  const cell=cells.get(entry.key)||{expense:0,income:0,expenseCount:0,incomeCount:0};
  const metric=entry.direction==='INCOME'?'income':'expense';
  cell[metric]+=entry.amount;cell[metric+'Count']+=entry.count;
  cells.set(entry.key,cell);
 }
 return StatisticsPeriod.buckets(range).map(bucket=>({...bucket,expense:0,income:0,expenseCount:0,incomeCount:0,...cells.get(bucket.key)}));
}
function renderStatisticsDimension(summary,key,direction,scope){
 const root=document.querySelector(`[data-stats-dimension="${key}"]`);
 const title=StatisticsDisplay.labels[key];
 const rows=(summary[key]||[]).filter(row=>row.direction===direction&&row.count>0).slice().sort((a,b)=>b.amount-a.amount);
 const available=Array.isArray(summary[key])&&(!native||typeof native.statisticsDimensionRecords==='function');
 // 同组按净额绝对值比较，符号仍由金额文字和条形样式共同表达。
 const compareAmounts=['hours','weekdays','amountBands'].includes(key);
 const peak=rows.reduce((max,row)=>Math.max(max,Math.abs(row.amount)),0);
 const totalPositive=rows.every(row=>row.amount>=0)?rows.reduce((sum,row)=>sum+row.amount,0):0;
 const totalCount=rows.reduce((sum,row)=>sum+row.count,0);
 const label=row=>key==='accounts'&&(row.drill?.key??row.key)==='unknown'?statisticsUnlinkedAccount:row.label;
 const topRow=rows[0];
 const headerBadge=rows.length?`<span class="stats-dim-badge">${totalCount} 笔 · 最高 ${escapeText(label(topRow))}</span>`:'';
 let weekVisual='';
 if(key==='weekdays'&&rows.length){
  const weekOrder=['周一','周二','周三','周四','周五','周六','周日'];
  const byLabel=new Map(rows.map(row=>[label(row),row]));
  const ordered=weekOrder.map(name=>({name,row:byLabel.get(name)||null}));
  if(ordered.some(item=>item.row)){
   weekVisual=`<div class="stats-week-bars" aria-hidden="true">${ordered.map(({name,row})=>{
    const amount=row?row.amount:0;
    const height=peak?Math.max(row?10:0,Math.round(Math.abs(amount)/peak*100)):0;
    const isPeak=row&&Math.abs(amount)===peak&&peak>0;
    return `<div class="stats-week-col${isPeak?' is-peak':''}${row?'':' is-empty'}">
      <div class="stats-week-track"><i style="--col-h:${height}%" class="${amount<0?'is-negative':''}"></i></div>
      <span>${name.replace('周','')}</span>
    </div>`;
   }).join('')}</div>`;
  }
 }
 const bar=(row,isPeak)=>`<span class="stats-dimension-bar${isPeak?' is-peak':''}" aria-hidden="true" data-sign="${row.amount<0?'negative':row.amount>0?'positive':'zero'}" style="--bar-width:${peak?Math.max(row.amount?4:0,Math.abs(row.amount)/peak*100):0}%"></span>`;
 const share=row=>totalPositive>0&&row.amount>0?`<em class="stats-dim-share">${Math.max(1,Math.round(row.amount/totalPositive*100))}%</em>`:'';
 const rowText=(row,index)=>`<span class="stats-dim-main"><span class="stats-dim-title-line"><b class="stats-dim-name">${escapeText(label(row))}</b>${share(row)}<small>${row.count} 笔</small></span>${compareAmounts||rows.length>1?bar(row,index===0):''}</span><strong>${statisticsMoney(row.amount)}</strong>`;
 root.innerHTML=`<div class="stats-dim-head"><h2>${title}</h2>${headerBadge}</div>`+weekVisual+(rows.length?`<div class="stats-dimension-list">${rows.map((row,index)=>available&&row.drill?
  `<button type="button" class="stats-dimension-row${index===0?' is-peak':''}" data-stats-drill="${escapeText(JSON.stringify([key,row.drill.type,row.drill.key]))}">${rowText(row,index)}<i class="stats-dim-chevron" aria-hidden="true">›</i></button>`:
  `<div class="stats-dimension-row${index===0?' is-peak':''}">${rowText(row,index)}</div>`).join('')}</div>`:
  `<p class="empty-state">${Array.isArray(summary[key])?'本期暂无这类账单':'当前版本暂无此维度数据'}</p>`);
 root.querySelectorAll('.stats-dimension-row').forEach((button,index)=>{
  if(button.tagName!=='BUTTON')return;
  const row=rows[index],{type,key:drillKey}=row.drill;
  button.onclick=()=>openStatisticsDrill(scope,scope.range,direction,type,drillKey,label(row),row,updated=>
   updated[key]?.find(item=>item.direction===direction&&item.drill?.type===type&&item.drill.key===drillKey));
 });
}
function renderStatisticsInsights(summary,scope,comparison){
 const root=document.querySelector('[data-stats-module="insights"]');
 const range=scope.range, totals=summary.totals;
 const basis=`${StatisticsPeriod.label(range)} · ${statisticsReimbursements[scope.reimbursement]} · ${totals.expenseCount} 笔支出`;
 const weekday={days:0,count:0,amount:0,active:0}, weekends={days:0,count:0,amount:0,active:0};
 const daily=summary.dailyBuckets||(range.monthly?null:summary.buckets);
 let compareHtml=`<p class="si-empty-note">当前版本暂无按日数据</p>`;
 if(daily){
  for(const day of statisticsBuckets(daily,{...range,monthly:false})){
   const index=new Date(`${day.key}T00:00:00Z`).getUTCDay();
   const group=index===0||index===6?weekends:weekday;
   group.days++;group.count+=day.expenseCount;group.amount+=day.expense;
   if(day.expenseCount)group.active++;
  }
  const mean=group=>group.days?Math.round(group.amount/group.days):null;
  let winner='none', verdict='样本不足，暂不判断哪组日均较高。';
  if([weekday,weekends].every(statisticsSufficientSample)){
   const left=weekday.amount*weekends.days,right=weekends.amount*weekday.days;
   const percent=statisticsChangePercent(Math.abs(left-right),Math.min(left,right));
   if(left===right){verdict='工作日与周末日均持平。'}
   else{
    winner=left>right?'weekday':'weekends';
    verdict=`${winner==='weekday'?'周一至周五':'周末'}日均较高${Number.isSafeInteger(percent)?`，高出 ${percent}%`:''}`;
   }
  }
  const tile=(name,group,isHigher)=>`<div class="si-compare-tile${isHigher?' is-higher':''}">
    <div class="si-tile-top"><span>${name}</span>${isHigher?'<em class="si-tile-tag">较高</em>':''}</div>
    <b>${group.days?statisticsMoney(mean(group)):'—'}</b>
    <small>日均 · ${group.count} 笔 · ${group.active}/${group.days} 有效日</small>
  </div>`;
  compareHtml=`<div class="si-compare-grid">${tile('周一至周五',weekday,winner==='weekday')}${tile('周末',weekends,winner==='weekends')}</div>
   <div class="si-verdict"><i class="fa-solid fa-chart-pie" aria-hidden="true"></i><span>${verdict}</span></div>`;
 }
 const hours=(summary.hours||[]).filter(row=>row.direction==='EXPENSE'&&row.count>0).slice().sort((a,b)=>b.count-a.count);
 const busiest=hours.filter(row=>row.count===hours[0]?.count);
 const highlights=[];
 if(busiest.length){
  highlights.push(`<div class="si-highlight-row">
   <span class="si-highlight-icon" aria-hidden="true"><i class="fa-regular fa-clock"></i></span>
   <div class="si-highlight-copy"><b>高频消费时段</b><p>笔数最多为 ${busiest.map(row=>escapeText(row.label)).join('、')}，共 ${busiest[0].count} 笔</p></div>
  </div>`);
 }
 if(comparison){
  const {current,currentSummary,previous,priorSummary}=comparison;
  const sample=(result,range,allowDailyFallback)=>{
   const daily=result.dailyBuckets||(allowDailyFallback?result.buckets:null);
   return {count:result.totals.expenseCount,amount:result.totals.expense,active:Array.isArray(daily)?
    new Set(daily.filter(row=>row.direction==='EXPENSE'&&row.count>0&&row.key>=range.from&&row.key<=range.through).map(row=>row.key)).size:null};
  };
  const now=sample(currentSummary,current,currentSummary===summary&&!scope.range.monthly);
  const prior=sample(priorSummary,previous,false);
  const describe=(period,group)=>`${StatisticsPeriod.label(period)}（${statisticsMoney(group.amount)} · ${group.count} 笔${group.active===null?'':` · ${group.active} 个有效日`}）`;
  let statement='本期和上一比较期样本不足，暂不判断变化。';
  if([now,prior].every(statisticsSufficientSample)){
   const delta=now.amount-prior.amount,percent=statisticsChangePercent(delta,prior.amount);
   const changeText=`${delta>0?'增加':'减少'} ${statisticsMoney(Math.abs(delta))}${Number.isSafeInteger(percent)?`（${Math.abs(percent)}%）`:''}`;
   statement=`支出较上一比较期${delta===0?'持平':changeText}。`;
  }
  highlights.push(`<div class="si-highlight-row">
   <span class="si-highlight-icon" aria-hidden="true"><i class="fa-solid fa-arrows-left-right"></i></span>
   <div class="si-highlight-copy"><b>期际变化</b><p>${statement}</p><small>${describe(current,now)} 对比 ${describe(previous,prior)}</small></div>
  </div>`);
 }
 root.innerHTML=`<div class="si-head"><h2>消费洞察</h2><span class="si-scope">${basis}</span></div>
  ${compareHtml}
  ${highlights.length?`<div class="si-highlights">${highlights.join('')}</div>`:''}
  <p class="si-footnote">按本地日期统计；周末含周六和周日，日均按区间实际天数计算；每侧至少 5 笔且 3 个有效日才判断差异。</p>`;
}
function statisticsSufficientSample(group){return group.count>=5&&group.active>=3}
function openStatisticsBucket(scope,bucket,metric){
 const direction=metric==='balance'?'':metric.toUpperCase();
 const values={count:metric==='balance'?bucket.expenseCount+bucket.incomeCount:bucket[metric+'Count'],amount:statisticsMetric(bucket,metric)};
 const range={from:bucket.from,through:bucket.through,monthly:false};
 openStatisticsDrill(scope,range,direction,null,null,`${statisticsMetricNames[metric]}明细`,values,summary=>({
  count:metric==='balance'?summary.totals.expenseCount+summary.totals.incomeCount:summary.totals[metric+'Count'],
  amount:statisticsMetric(summary.totals,metric)
 }),range);
}
function openStatisticsDrill(scope,range,direction,type,key,title,values,refreshValues,refreshRange=scope?.range??range){
 if(scope&&(scope.revision!==statisticsRevision()||!statisticsScopeMatches(scope)))return;
 const drill=type?{type,key}:null;
 const category=type==='categoryTree'||type==='categoryExact'?key:null;
 showStatisticsDetails(title,range,direction,category,values.count,values.amount,null,null,{
  directOnly:type==='categoryExact',scope,drill,refreshValues,refreshRange
 });
}
function showStatisticsDetails(title,range,direction,category,count,amount,loadPage,analysis,
 {directOnly=false,scope,drill,refreshValues,refreshRange}={}){
 const reimbursement=analysis?.reimbursement??scope?.reimbursement??statsReimbursement;
 const versioned=scope&&typeof native?.statisticsDimensionRecords==='function';
 const panel=$('sheet'),content=$('sheet-content');
 const source=scope&&(panel.open?panel._returnControl:lastControl);
 const focusSource=statisticsFocusSource(source);
 let revision=scope?.revision, updated=false, needsRefresh=false, refreshFailed=false;
 const groups=(direction?[direction]:['INCOME','EXPENSE']).map(direction=>({direction,rows:[],cursor:null,more:true,failed:false}));
 const before=(left,right)=>left.occurredAt<right.occurredAt||left.occurredAt===right.occurredAt&&left.id<right.id;
 const validCursor=cursor=>Number.isSafeInteger(cursor?.occurredAt)&&Number.isSafeInteger(cursor?.id)&&cursor.id>0;
 function loadVersioned(group){
  const {cursor}=group;
  const result=JSON.parse(native.statisticsDimensionRecords(JSON.stringify({from:range.from,through:range.through,
   reimbursement,direction:group.direction,drill,cursor,expectedRevision:revision})));
  if(result.ok!==true)throw Error();
  if(result.reset===true||result.revision!==revision||revision!==statisticsRevision())return false;
  const {records,hasMore,nextCursor}=result;
  if(!Array.isArray(records)||typeof hasMore!=='boolean'||records.some((row,index)=>{
   const previous=index?records[index-1]:cursor;
   return !validCursor(row)||row.direction!==group.direction||previous&&!before(row,previous);
  }))throw Error();
  const last=records[records.length-1];
  if(hasMore&&(!validCursor(nextCursor)||!last||nextCursor.id!==last.id||nextCursor.occurredAt!==last.occurredAt))throw Error();
  group.rows.push(...records);group.cursor=hasMore?nextCursor:null;group.more=hasMore;group.failed=false;
  return true;
 }
 function refreshVersioned(){
  needsRefresh=true;
  for(const group of groups)Object.assign(group,{rows:[],cursor:null,more:true,failed:false});
  try{
   revision=statisticsRevision();
   if(!revision||!statisticsScopeMatches(scope))throw Error();
   const summary=readStatistics(refreshRange,reimbursement,revision);
   if(revision!==statisticsRevision())throw Error();
   const values=refreshValues(summary);
   count=values?.count??0;amount=values?.amount??0;
   for(const group of groups)if(!loadVersioned(group))throw Error();
   needsRefresh=false;refreshFailed=false;updated=true;
  }catch(_){refreshFailed=true}
 }
 function load(group){
  try{
   if(versioned){
    if(needsRefresh||!loadVersioned(group))refreshVersioned();
    return;
   }
   let currentTotal=null;
   if(native || loadPage){
    const {occurredAt=0,id=0}=group.cursor||{};
    const selected=JSON.stringify(category===null?[]:[category]);
    // 助手报告提供原始筛选查询，直达与金额统计一致的记录。
    const result=JSON.parse(loadPage ? loadPage(occurredAt,id) :
      native.statisticsRangeRecords(range.from,range.through,group.direction,selected,occurredAt,id,reimbursement));
    if(!result.ok)throw Error();
    // 桥按一级返回本级和直属二级。过滤仅作用于展示，翻页始终使用原始页尾。
    let rows=result.records;
    if(directOnly){
     if(rows.some(row=>typeof row.category!=='string'))throw Error();
     if(result.hasMore){
      const next=result.nextCursor;
      if(!(next?.occurredAt>0&&next.id>0))throw Error();
      if(group.cursor&&(next.occurredAt>occurredAt||next.occurredAt===occurredAt&&next.id>=id))throw Error();
     }
     rows=rows.filter(row=>row.category===category);
    }
    group.rows.push(...rows);
    group.cursor=result.nextCursor;group.more=result.hasMore;
    group.scanning=directOnly&&group.more&&!rows.length;
    if(loadPage&&Number.isFinite(result.amount)&&Number.isFinite(result.count))currentTotal={amount:result.amount,count:result.count};
   }else{
    const directory=categoryGroups(group.direction==='INCOME'?'income':'expense',true);
    const accountNames=statisticsPreviewAccounts();
    group.rows=statsRecords(range,reimbursement).filter(row=>{
     if(row.direction!==group.direction)return false;
     if(drill?.type==='categorySmall'){
      const [path,threshold]=JSON.parse(drill.key),net=statisticalAmount(row);
      return row.category===path&&net>0&&net<=threshold;
     }
     if(category!==null)return row.category===category||(!directOnly&&categoryGroupingPath(directory,row.category)===category);
     return !drill||statisticsPreviewDimension(row,drill.type,accountNames)?.[0]===drill.key;
    }).sort(statisticsRecordOrder);
    group.more=false;
   }
   group.failed=false;
   if(currentTotal){count=currentTotal.count;amount=currentTotal.amount;}
  }catch(_){group.failed=true;group.scanning=false}
 }
 function restoreSource(){
  if(!scope)return;
  const restored=focusSource?.find()||source;
  panel._returnControl=restored?.getClientRects().length?restored:document.querySelector('[data-stats-tab][aria-pressed="true"]');
 }
 function bindRefresh(){
  if(!scope)return;
  restoreSource();
  content.firstElementChild._refreshStatistics=pendingScope=>{
   const loading=content.firstElementChild.hasAttribute('data-stats-detail-loading');
   if(pendingScope){
    if(revision===pendingScope.revision)return;
    if(sheetClosing||!versioned||!statisticsScopeMatches(scope)){restoreSource();closeSheet(false);return}
    if(loading)return;
    // 先移除旧行与维度名称，等汇总读取完成后再重读明细。
    showSheet('账单明细','<p class="sheet-copy" role="status" data-stats-detail-loading>正在加载统计…</p>');
    bindRefresh();
    return;
   }
   restoreSource();
   if(!statisticsScopeMatches(scope)){closeSheet(false);return}
   if(versioned&&(revision!==statisticsRevision()||refreshFailed||loading)){
    refreshVersioned();
    if(loading&&!refreshFailed&&!count){closeSheet(false);return}
    render();
   }
  };
 }
 function render(top=0){
  if(analysis&&(!statisticsScopeMatches(analysis)||statisticsRevision()!==analysis.revision)){
   AssistantScreen.refreshStatistics(true);
   return;
  }
  if(scope&&!statisticsScopeMatches(scope)){closeSheet(false);return}
  if(versioned&&revision!==statisticsRevision()&&!refreshFailed){refreshVersioned();top=0}
  if(refreshFailed){
   showSheet(title,'<p class="sheet-copy" role="status">账本已变化，暂时无法重读明细。</p><button type="button" id="stats-detail-retry" class="load-more-records">重新读取</button>');
   bindRefresh();
   $('stats-detail-retry').onclick=()=>{refreshVersioned();render()};
   return;
  }
  const sections=groups.map((group,index)=>{
   const rows=group.rows.map(row=>`<button type="button" class="category-detail-row" data-category-record="${row.id}">${ledgerIcon(row)}<span><b>${escapeText(row.merchant||'待补全商户')}</b><small>${localTime(row.occurredAt).replace('T',' ')}</small></span><strong>${signedMoney(statisticalAmount(row),row.direction==='INCOME')}</strong><span class="chevron" aria-hidden="true">›</span></button>`).join('');
   const name=group.direction==='INCOME'?'收入':'支出';
   const label=group.scanning?'正在查找未细分账单…':group.failed?'明细读取失败，重试':'加载更多';
   const more=group.more?`<button type="button" ${groups.length===1?'id="category-more"':''} data-stats-more="${index}" class="load-more-records" ${group.scanning?'disabled':''}>${label}</button>`:'';
   return `<section class="stats-detail-section">${groups.length>1?`<h3>${name}</h3>`:''}<div class="category-detail-list">${rows||(!group.more?'<p class="empty-state">暂无账单</p>':'')}</div>${more}</section>`;
  }).join('');
  showSheet(title,`<p class="sheet-copy" ${analysis?'data-analysis-details':''}>${StatisticsPeriod.label(range)} · ${count} 笔 · ${statisticsMoney(amount)}</p>${updated?'<p class="stats-details-updated" role="status">账本已变化，已从第一页重读明细。</p>':''}${sections}`);
  bindRefresh();content.scrollTop=top;
  content.querySelectorAll('[data-category-record]').forEach(button=>button.onclick=()=>{
   if(!button.isConnected||sheetClosing)return;
   if(versioned&&revision!==statisticsRevision()){render();return}
   const anchor=button.getBoundingClientRect(), previousTop=content.scrollTop, id=Number(button.dataset.categoryRecord);
   closeSheet(false);
   const reopen=()=>{
    render(previousTop);
    content.querySelector(`[data-category-record="${id}"]`)?.focus({preventScroll:true});
   };
   if(!openRecord(id,false,anchor,reopen))reopen();
  });
  content.querySelectorAll('[data-stats-more]').forEach(button=>{
   const group=groups[Number(button.dataset.statsMore)];
   function nextPage(){
    if(!button.isConnected||sheetClosing)return;
    const before=revision, previousTop=content.scrollTop;
    load(group);
    // 连续整页都是子类时逐帧继续，退出或切换弹窗即停止。
    if(group.scanning&&button.disabled)requestAnimationFrame(nextPage);
    else {
     render(before===revision?previousTop:0);
     content.querySelector(`[data-stats-more="${button.dataset.statsMore}"]`)?.focus({preventScroll:true});
    }
   }
   if(group.scanning)requestAnimationFrame(nextPage);
   else button.onclick=nextPage;
  });
 }
 for(const group of groups){if(!versioned||(!group.cursor&&group.more))load(group);if(refreshFailed)break}
 render();
}
