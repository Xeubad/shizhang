'use strict';
// 统计画像只读汇总。分类按完整原路径匹配，显示名称仅用于文案。
const Lifestyle = (()=>{
 const layers={essential:'生存',growth:'成长',joy:'享乐',excluded:'不计入',unknown:'未归层'};
 const layerKeys=Object.keys(layers);
 const summaries=[...layerKeys,'food','optionalFood'];
 const treats=new Set(['餐饮/奶茶咖啡','餐饮/零食','人情/请客']);
 const expenseRows=summary=>(summary?.subcategories||[]).filter(r=>r.direction==='EXPENSE');
 const sum=rows=>rows.reduce((total,row)=>total+row.amount,0);
 const count=rows=>rows.reduce((total,row)=>total+row.count,0);
 const byAmount=(a,b)=>b.amount-a.amount;
 const dateKey=d=>d.toISOString().slice(0,10);
 function latteRange(today){
  const start=new Date(`${today}T00:00:00Z`);
  start.setUTCDate(start.getUTCDate()-29);
  return {from:dateKey(start),through:today,monthly:false};
 }
 function completeMonths(today){
  const [year,month]=today.split('-').map(Number);
  return [3,2,1].map(i=>dateKey(new Date(Date.UTC(year,month-1-i,1))).slice(0,7));
 }
 function profile(summary,resolve){
  const result={total:summary.totals.expense};
  for(const key of summaries)result[key]={rows:[],amount:0,count:0,percent:null};
  for(const row of expenseRows(summary)){
   const {layer,food}=resolve(row.name);
   result[layer].rows.push(row);
   if(layer==='essential'&&food)result.food.rows.push(row);
   else if(layer==='joy'&&(treats.has(row.name)||row.name.startsWith('餐饮/')))result.optionalFood.rows.push(row);
  }
  // 未归层和“不计入”不进入分子，分母始终为本期支出净额。
  for(const key of summaries){
   const group=result[key];group.rows.sort(byAmount);
   group.amount=sum(group.rows);group.count=count(group.rows);
   if(result.total>0)group.percent=group.amount*100/result.total;
  }
  return result;
 }
 function change(now,prior){
  const index=s=>new Map(expenseRows(s).map(row=>[row.name,row]));
  const left=index(now),right=index(prior);
  let best=null;
  for(const name of new Set([...left.keys(),...right.keys()])){
   const current=left.get(name)||{name,count:0,amount:0};
   const previous=right.get(name)||{name,count:0,amount:0};
   const delta=current.amount-previous.amount;
   if(!delta||best&&Math.abs(delta)<=Math.abs(best.delta))continue;
   best={name,current,previous,delta,countDelta:current.count-previous.count,
    averageDelta:current.count&&previous.count?Math.round(current.amount/current.count-previous.amount/previous.count):null};
  }
  return best;
 }
 function runway(data,today,resolve,overrides){
  const selected=data.accounts.filter(a=>Object.prototype.hasOwnProperty.call(overrides,a.uid)?overrides[a.uid]:a.includedInAssets!==false);
  const hasAssets=selected.some(a=>a.type==='ASSET');
  const net=selected.reduce((n,a)=>n+(a.type==='ASSET'?a.amountCents:-a.amountCents),0);
  const costs=new Map();
  for(const row of data.months){
   if(row.amount>0&&resolve(row.name).layer==='essential')costs.set(row.month,(costs.get(row.month)||0)+row.amount);
  }
  const baseline=completeMonths(today).map(month=>({month,amount:costs.get(month)||null}));
  const covered=baseline.filter(r=>r.amount!==null),coverage=covered.length;
  // 只在展示月均值时舍入。不能先把部分月或缺失月按零计入分母。
  const average=coverage?sum(covered)/coverage:null;
  return {net:hasAssets?net:null,baseline,coverage,average,current:costs.get(today.slice(0,7))||0,
   months:hasAssets&&average?Math.max(0,net)/average:null};
 }
 function windows(scope,threshold){
  const {calendarDay:today,reimbursement,revision}=scope;
  if(native){
   const data=JSON.parse(native.lifestyleWindows(today,threshold,reimbursement,revision));
   if(!data.ok||data.revision!==revision||!Array.isArray(data.latte)||!Array.isArray(data.months)||!Array.isArray(data.accounts))throw Error('画像区间不可用');
   return data;
  }
  // 仅浏览器示例使用内存账单，Android 端必须使用原生完整数据。
  const aggregate=(rows,monthly)=>{
   const map=new Map();
   for(const row of rows){
    const amount=statisticalAmount(row);
    if(row.direction!=='EXPENSE'||amount<=0||(!monthly&&amount>threshold))continue;
    const month=monthly?localTime(row.occurredAt).slice(0,7):'',name=row.category;
    const key=JSON.stringify([month,name]),entry=map.get(key)||{month,name,count:0,amount:0};
    entry.count++;entry.amount+=amount;map.set(key,entry);
   }
   return [...map.values()];
  };
  return {latte:aggregate(statsRecords(latteRange(today),reimbursement),false),accounts,
   months:aggregate(statsRecords({from:completeMonths(today)[0]+'-01',through:today},''),true)};
 }
 function model(summary,comparison,scope){
  const prefs=LifestyleSettings.read(),resolve=key=>LifestyleSettings.resolve(key,prefs);
  const current=profile(summary,resolve),today=scope.calendarDay;
  let data=null;
  try{data=windows(scope,prefs.thresholdCents)}catch(_){/* 单独提示失败，保留本期画像。 */}
  const paths=new Set(categoryGroups('expense',true).flatMap(g=>[g.name,...g.children.map(c=>categoryValue(g.name,c))]));
  const extra=new Set();
  for(const r of [...expenseRows(summary),...expenseRows(comparison?.priorSummary),...(data?.latte||[]),...(data?.months||[])]){
   if(!paths.has(r.name))extra.add(r.name);
  }
  const mapped=[...paths,...extra].map(resolve);
  const configured={food:mapped.some(r=>r.layer==='essential'&&r.food),joy:mapped.some(r=>r.layer==='joy')};
  const days=summary.dailyBuckets||(!scope.range.monthly?summary.buckets:[])||[];
  const months=new Set(days.filter(r=>r.direction==='EXPENSE'&&r.count>0).map(r=>r.key.slice(0,7)));
  const exploring=summary.totals.expenseCount<30||months.size<2;
  const compared=comparison&&{previous:profile(comparison.priorSummary,resolve),current:profile(comparison.currentSummary,resolve),
   change:change(comparison.currentSummary,comparison.priorSummary)};
  const latte=data?.latte.filter(row=>resolve(row.name).layer==='joy').sort(byAmount);
  return {current,comparison,compared,scope,prefs,configured,exploring,extra:[...extra],
   accounts:data?.accounts||accounts,latte:latte&&{rows:latte,amount:sum(latte),count:count(latte)},
   runway:data&&!assetsHidden?runway(data,today,resolve,prefs.accounts):null,hidden:assetsHidden,failed:!data};
 }
 const moneyText=cents=>statisticsMoney(Math.round(cents));
 const label=key=>escapeText(categoryLabel(key,'EXPENSE')||'未分类');
 const percent=value=>value.toFixed(1)+'%';
 const filterLabel=m=>statisticsReimbursements[m.scope.reimbursement];
 function ratio(m,key){
  const item=m.current[key],food=key==='food';
  const value=!m.configured[key]?'待设置':item.percent==null?'—':percent(item.percent);
  let delta='上期暂无可比支出';
  const before=m.compared?.previous[key].percent,now=m.compared?.current[key].percent;
  if(before!=null&&now!=null){
   const diff=Number((now-before).toFixed(1));
   delta=diff===0?'较上期持平':`较上期 ${diff>0?'+':'−'}${Math.abs(diff).toFixed(1)} 个百分点`;
  }
  const goal=m.prefs.goal;
  const note=food?'个人版恩格尔系数':goal==null?'享乐支出占比':`个人上限 ${goal}%${item.percent!=null&&item.percent>=goal?' · 已达到':''}`;
  return `<button type="button" class="life-ratio" data-life="${key}"><span>${food?'基本食品占比':'享乐指数'} <i aria-hidden="true">›</i></span>
   <small>${note}</small><strong>${value}</strong><span>${moneyText(item.amount)} · ${item.count} 笔</span>
   <small>${m.configured[key]?delta:'设置分类归属'}</small>
   ${!food&&item.amount>0?`<small>主要是${label(item.rows[0].name)}</small>`:''}</button>`;
 }
 function changeHtml(m){
  const c=m.compared?.change;
   if(!c)return `<div class="life-change"><b>这期有什么变化</b><small>${!m.compared?'上期对比暂不可用':!m.current.total&&!m.compared.previous.total?'目前没有可比较的支出':'各分类支出金额没有变化'}</small></div>`;
  const average=c.averageDelta;
  const times=c.countDelta===0?'笔数不变':`${c.countDelta>0?'多':'少'}了 ${Math.abs(c.countDelta)} 笔`;
  const price=average===0?'平均每笔不变':`平均每笔${average>0?'多':'少'} ${moneyText(Math.abs(average))}`;
  const reason=average==null?(c.previous.count?'本期没有这类账单':'本期新增，上期没有这类账单'):`${times}，${price}`;
  return `<div class="life-change"><b>这期有什么变化</b><p>${label(c.name)}${c.delta>0?'多花':'少花'} ${moneyText(Math.abs(c.delta))}</p><span>${reason}</span>
   <div class="life-periods">${['previous','current'].map((key,i)=>`<button type="button" data-life="${key}" ${c[key].count?'':'disabled'}>${i?'本期':'上期'} ${c[key].count} 笔 · ${moneyText(c[key].amount)}${c[key].count?' ›':''}</button>`).join('')}</div>
   <small>${StatisticsPeriod.label(m.comparison.current)} 对比 ${StatisticsPeriod.label(m.comparison.previous)}</small></div>`;
 }
 function runwayHtml(m){
  const r=m.runway;
  if(m.hidden)return '<strong>资产已隐藏</strong><small>在资产页恢复显示后查看</small>';
  if(!r)return '<small>暂时无法读取</small>';
  const title=r.months==null?'无法估算':r.months>0&&r.months<0.1?'不足 0.1 个月':`${r.months.toFixed(1)} 个月`;
  const reason=r.net==null?'请选择有余额记录的资产账户':!r.coverage?'暂无完整月基础支出':`基础月均 ${moneyText(r.average)}`;
  return `<strong>${title}</strong><span>${reason}</span><small>覆盖 ${r.coverage}/3 个月${r.coverage<3?' · 探索中':''}</small>
   ${!r.coverage&&r.current?`<small>本月已记基础支出 ${moneyText(r.current)}</small>`:''}`;
 }
 function html(m){
  const p=m.current,l=m.latte,hasSpend=p.total>0;
  const unknown=p.unknown,coverage=unknown.amount>0&&hasSpend?unknown.amount/p.total:0;
  return `<div class="life-heading"><h2>生活画像</h2>${m.exploring?'<span>探索中</span>':''}<button type="button" data-life="settings">画像设置 <i aria-hidden="true">›</i></button></div>
   <section class="life-primary"><div class="life-context">${StatisticsPeriod.label(m.scope.range,true)} · ${filterLabel(m)} · ${hasSpend?'支出 '+moneyText(p.total):'本期暂无支出净额'}</div>
   <div class="life-pair">${ratio(m,'food')}${ratio(m,'joy')}</div>
   ${hasSpend?`<button type="button" class="life-layers" data-life="layers"><span class="life-band" aria-hidden="true">${layerKeys.map(k=>`<i class="life-${k}" style="flex:${Math.max(0,p[k].amount)}"></i>`).join('')}</span>
    <span class="life-legend">${layerKeys.filter(k=>p[k].count).map(k=>`<span><i class="life-${k}"></i>${layers[k]} ${percent(p[k].percent)}</span>`).join('')}</span></button>`:''}
   ${unknown.count?`<button type="button" class="life-missing" data-life="unknown">${unknown.count} 笔未归层 · ${moneyText(unknown.amount)}${coverage>=0.3?' · 覆盖不足':''}　去归层 ›</button>`:''}
   <small>按分类估算${m.exploring?' · 本期不足 30 笔或未覆盖 2 个月':''}</small>
   ${m.comparison&&m.comparison.current.through!==m.scope.range.through?`<small>变化按可比天数计算，本期截至 ${m.comparison.current.through}</small>`:''}</section>
   ${changeHtml(m)}
   <div class="life-support"><button type="button" data-life="latte"><b>拿铁因子 <i aria-hidden="true">›</i></b><small>近 30 天 · ${filterLabel(m)}</small>
    ${!l?'<strong>暂时无法读取</strong>':!m.configured.joy?'<strong>待设置</strong>':`<strong>${moneyText(l.amount)}</strong><span>${l.count} 笔 · 日均 ${moneyText(l.amount/30)}</span>`}
    <small>享乐单笔 ≤ ${moneyText(m.prefs.thresholdCents)}</small></button>
    <button type="button" data-life="runway" ${m.hidden?'disabled':''}><b>生存月数${m.hidden?'':' <i aria-hidden="true">›</i>'}</b><small>当前净额 · 近 3 个完整月</small>${runwayHtml(m)}</button></div>
    ${m.failed?'<button type="button" class="life-missing" data-life="retry">近期数据加载失败，点击重试</button>':''}`;
 }
 function drill(m,row,range,small=false){
  const {scope,prefs}=m;
  const refresh=summary=>small?windows({...scope,revision:statisticsRevision()},prefs.thresholdCents).latte.find(r=>r.name===row.name):expenseRows(summary).find(r=>r.name===row.name);
  openStatisticsDrill({...scope,comparisonDay:scope.calendarDay},range,'EXPENSE',small?'categorySmall':'categoryExact',
   small?JSON.stringify([row.name,prefs.thresholdCents]):row.name,categoryLabel(row.name,'EXPENSE')||'未分类',row,refresh,range);
 }
 function settings(m,path=null){LifestyleSettings.open(m.extra,path,m.accounts)}
 function details(m,key){
  const p=m.current,r=m.runway;
  if(key==='settings'){settings(m);return}
  if(key==='previous'||key==='current'){drill(m,m.compared.change[key],m.comparison[key]);return}
  const titles={food:'基本食品占比',joy:'享乐指数',latte:'拿铁因子',runway:'生存月数',layers:'支出去向',unknown:'未归层支出'};
  const small=key==='latte',range=small?latteRange(m.scope.calendarDay):m.scope.range;
  const items=[];
  function list(group){
   return group.rows.map(row=>{
    const index=items.push(row)-1;
    return `<div class="life-list-row"><button type="button" data-life-drill="${index}"><span>${label(row.name)}<small>${row.count} 笔</small></span><b>${moneyText(row.amount)} ›</b></button>
     <button type="button" data-life-edit="${index}">${key==='unknown'?'归层':'调整归属'}</button></div>`;
   }).join('');
  }
  let content='';
  if(key==='runway'){
   if(!r||assetsHidden)return;
   content=`<p>选中资产余额 − 选中负债待还，再除以最近三个完整自然月的基础月均支出。仅为估算，不预估报销到账，也不代表所有资产可随时支取。</p>
    <div class="life-runway">${runwayHtml(m)}</div><p>选中账户净额：${r.net==null?'未设置':moneyText(r.net)} · 不受当前周期和报销筛选影响</p>
    <p>基础支出包括全部报销状态，未记录基础支出的月份不参与平均。</p>
    ${r.baseline.map(b=>`<div class="life-month"><span>${b.month}</span><b>${b.amount===null?'缺少基础支出 · 已跳过':moneyText(b.amount)}</b></div>`).join('')}`;
  }else{
   content=`<p>${StatisticsPeriod.label(range)} · ${filterLabel(m)}</p>`;
   if(key==='layers'){
    content+='<p>按本期全部支出净额计算占比。未归层和“不计入”只保留在总额中，不计入各项指标的分子。</p>';
    content+=layerKeys.filter(k=>p[k].count).map(k=>`<h3>${layers[k]} · ${moneyText(p[k].amount)}</h3>${list(p[k])}`).join('');
   }else if(small){
    content+=`<p>近 30 天单笔净额大于零且不超过 ${moneyText(m.prefs.thresholdCents)} 的享乐消费。按 30 天折算一个月，不评价消费好坏。</p>`;
    if(m.latte)content+=`<h3>月化估算 ${moneyText(m.latte.amount)} · ${m.latte.count} 笔</h3>${list(m.latte)||'<p>近 30 天未记录符合条件的支出。</p>'}`;
    else content+='<p>暂时无法读取，请返回重试。</p>';
   }else{
    if(key==='food')content+='<p>生存类中标记为基本食品的支出 ÷ 本期总支出。个人版恩格尔系数不含未标记的零食、咖啡等，不宜和官方统计比较。</p>';
    if(key==='joy')content+='<p>享乐支出 ÷ 本期总支出。按金额从高到低排列，仅与你自己的目标比较。</p>';
    if(key==='unknown')content+='<p>点「归层」调整分析归属，立即用于所有历史周期，不改动原账单。</p>';
    content+=`<h3>${moneyText(p[key].amount)} · ${p[key].count} 笔</h3>${list(p[key])||'<p>本期无对应支出。</p>'}`;
    if(key==='food'&&p.optionalFood.count)content+=`<h3>可选餐饮 · ${moneyText(p.optionalFood.amount)}</h3><p>归为享乐的餐饮和请客，未计入基本食品。</p>${list(p.optionalFood)}`;
   }
  }
  showSheet(titles[key],`<div class="life-detail">${content}<button type="button" class="life-config">画像设置</button></div>`);
  const root=$('sheet-content').firstElementChild;
  root._refreshStatistics=()=>{if(!fresh(m))closeSheet(false)};
  root.querySelector('.life-config').onclick=()=>settings(m);
  root.querySelectorAll('[data-life-edit]').forEach(b=>b.onclick=()=>settings(m,items[Number(b.dataset.lifeEdit)].name));
  root.querySelectorAll('[data-life-drill]').forEach(b=>b.onclick=()=>drill(m,items[Number(b.dataset.lifeDrill)],range,small));
 }
 function fresh(m){return m.scope.revision===statisticsRevision()&&m.scope.calendarDay===StatisticsPeriod.today()&&statisticsScopeMatches(m.scope)&&m.hidden===assetsHidden}
 function render(root,summary,comparison,scope){
  try{
   const m=model(summary,comparison,scope);
   if(!fresh(m))throw Error('统计范围已变化');
   root.innerHTML=html(m);
   root.querySelectorAll('[data-life]').forEach(b=>b.onclick=()=>{
    if(!fresh(m)||b.dataset.life==='retry'){drawStats();return}
    details(m,b.dataset.life);
   });
  }catch(_){
   root.innerHTML='<button type="button" class="life-missing">生活画像读取失败，点击重试</button>';
   root.firstElementChild.onclick=drawStats;
  }
 }
 return {profile,change,runway,latteRange,model,html,render,layers};
})();
