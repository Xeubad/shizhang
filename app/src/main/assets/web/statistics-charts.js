function renderStatisticsTrend(summary,range,metric,scope){
 const root=$('stats-trend-content'), modes=$('stats-chart-modes');
 const period=scope.period;
 const canHeat=period==='month'||period==='year';
 const preferred=StatisticsDisplay.chart, mode=preferred==='heatmap'&&!canHeat?'bar':preferred;
 const previousMode=modes.querySelector('[aria-pressed="true"]')?.dataset.chartMode;
 if(previousMode!==mode||Boolean(modes.querySelector('[data-chart-mode="heatmap"]'))!==canHeat){
  modes.innerHTML=Object.entries(StatisticsDisplay.chartModes).filter(([id])=>id!=='heatmap'||canHeat)
   .map(([id,label])=>`<button type="button" data-chart-mode="${id}" aria-pressed="${id===mode}">${label}</button>`).join('');
  modes.querySelectorAll('button').forEach(button=>button.onclick=()=>{
   const next=button.dataset.chartMode;
   if(next===mode)return;
   StatisticsDisplay.setChart(next);
   modes.querySelector(`[data-chart-mode="${next}"]`)?.focus({preventScroll:true});
  });
 }
 const usesMetric=mode!=='dual'&&mode!=='heatmap';
 document.querySelector('.stats-trend-types').hidden=!usesMetric;
 const name=statisticsMetricNames[metric];
 $('stats-trend-title').textContent=mode==='heatmap'?'每日支出':mode==='dual'?'收支趋势':`${name}趋势`;
 if(mode==='heatmap'){renderStatisticsHeatmap(root,summary,scope);return}
 const buckets=statisticsBuckets(summary.buckets,range);
 const series=mode==='dual'?['expense','income'].filter(key=>summary.totals[key+'Count']>0):[metric];
 const count=(bucket,key)=>key==='balance'?bucket.expenseCount+bucket.incomeCount:bucket[key+'Count'];
 const active=buckets.filter(bucket=>series.some(key=>count(bucket,key)>0));
 if(!active.length){root.innerHTML='<p class="empty-state">本期暂无此指标的账单</p>';return}
 const drill=bucket=>openStatisticsBucket(scope,bucket,mode==='dual'?'balance':metric);
 if(mode==='table'){
  root.innerHTML=statisticsTrendTable(buckets,series);
  bindStatisticsChartDates(root,buckets,'tableDate',drill);
  return;
 }
 let running=0;
 const plotted=buckets.map(bucket=>series.map(key=>{
  const amount=statisticsMetric(bucket,key);
  return mode==='cumulative'?(running+=amount):amount;
 }));
 const cumulative=mode==='cumulative';
 const valueTable=statisticsTrendTable(buckets,series,cumulative?plotted:null);
 let high=0, low=0;
 for(const values of plotted){high=Math.max(high,...values);low=Math.min(low,...values)}
 const span=high-low||1;
 const position=value=>(high===low?50:(value-low)/span*100);
 const bar=mode==='bar'||mode==='dual';
 // 折线覆盖等宽时间桶，空日保留位置。窄屏横向滑动不改变时间间隔。
 const points=plotted.map(([amount],i)=>`${i+.5},${100-position(amount)}`).join(' ');
 const step=Math.max(1,Math.ceil(buckets.length/6));
 const crossYear=range.from.slice(0,4)!==range.through.slice(0,4);
 const label=bucket=>crossYear?bucket.key:range.monthly?`${Number(bucket.key.slice(5))}月`:`${Number(bucket.key.slice(5,7))}.${Number(bucket.key.slice(8))}`;
 const describe=(bucket,i)=>`${StatisticsPeriod.label(bucket)}，${series.map((key,j)=>
  `${mode==='cumulative'?'累计':''}${statisticsMetricNames[key]} ${statisticsMoney(plotted[i][j])}，本期间 ${count(bucket,key)} 笔`).join('；')}`;
 const legend=series.map(key=>`<span class="stats-series-${key}"><i aria-hidden="true"></i>${statisticsMetricNames[key]}</span>`).join('');
 root.innerHTML=`<div class="stats-series-legend">${legend}<span>刻度 ${statisticsMoney(low)} 至 ${statisticsMoney(high)}</span></div>
  <button type="button" class="stats-trend-picked" id="stats-trend-picked"></button>
  <div class="stats-chart-scroll"><div class="stats-chart-axis${crossYear?' stats-chart-cross-year':''}" style="--points:${buckets.length};--zero-offset:${(100-position(0))/100}">
   ${!bar&&active.length>1?`<svg class="stats-line-path" aria-hidden="true" viewBox="0 0 ${buckets.length} 100" preserveAspectRatio="none"><polyline points="${points}" vector-effect="non-scaling-stroke"/></svg>`:''}
   <div class="stats-chart-points">${buckets.map((bucket,i)=>`<button type="button" class="stats-chart-point" data-bucket="${bucket.key}" aria-label="${describe(bucket,i)}">
    <span class="stats-chart-markers" aria-hidden="true">${series.map((key,j)=>{
     const amount=plotted[i][j];
     if(!count(bucket,key)&&(!cumulative||active.length===1))return '';
     const height=bar?Math.abs(position(amount)-position(0)):0;
     const bottom=bar?Math.min(position(0),position(amount)):position(amount);
     return `<i class="stats-series-${key} ${bar?'stats-bar-mark':'stats-line-mark'} ${amount<0?'stats-negative-mark':''}" style="--mark-bottom:${bottom}%;--mark-height:${height}%"></i>`;
    }).join('')}</span>
    <span class="stats-axis-label" aria-hidden="true">${i===0||i===buckets.length-1||i%step===0?label(bucket):''}</span></button>`).join('')}</div>
  </div></div><details class="stats-trend-values"><summary>查看趋势数值</summary>${valueTable}</details>`;
 const picked=$('stats-trend-picked');
 function select(bucket,index,interactive=false){
  const text=describe(bucket,index);
  picked.textContent=text;
  picked.onclick=()=>drill(bucket);
  root.querySelector('.stats-chart-point.picked')?.classList.remove('picked');
  const point=root.querySelectorAll('[data-bucket]')[index];
  point?.classList.add('picked');
  if(interactive&&point&&window.UiPolish?.showPopover){
   const detail=series.map((key,j)=>`${mode==='cumulative'?'累计':''}${statisticsMetricNames[key]} ${statisticsMoney(plotted[index][j])}（${count(bucket,key)} 笔）`).join(' · ');
   UiPolish.showPopover(point,StatisticsPeriod.label(bucket),detail,{placement:'top',autoHideMs:2800});
  }
 }
 if(window.UiPolish?.animateStatsChart)UiPolish.animateStatsChart(root,bar);
 select(active[0],buckets.indexOf(active[0]));
 bindStatisticsChartDates(root,buckets,'bucket',(bucket,index)=>{select(bucket,index,true);drill(bucket)},(bucket,index)=>select(bucket,index,true));
 bindStatisticsChartDates(root,buckets,'tableDate',drill);
}

function statisticsTrendTable(buckets,series,cumulativeAmounts){
 return `<div class="stats-table-scroll"><table class="stats-value-table"><thead><tr><th scope="col">日期</th>${series.map(key=>`<th scope="col">${cumulativeAmounts?'累计':''}${statisticsMetricNames[key]} · 笔数</th>`).join('')}</tr></thead><tbody>
  ${buckets.map((bucket,i)=>`<tr><th scope="row"><button type="button" data-table-date="${bucket.key}">${StatisticsPeriod.label(bucket)}</button></th>
   ${series.map((key,j)=>`<td>${statisticsMoney(cumulativeAmounts?cumulativeAmounts[i][j]:statisticsMetric(bucket,key))} · ${key==='balance'?bucket.expenseCount+bucket.incomeCount:bucket[key+'Count']} 笔</td>`).join('')}</tr>`).join('')}
  </tbody></table></div>`;
}

function bindStatisticsChartDates(root,buckets,attribute,open,inspect){
 const selector='[data-'+attribute.replace(/[A-Z]/g,letter=>'-'+letter.toLowerCase())+']';
 const byKey=new Map(buckets.map((bucket,index)=>[bucket.key,{bucket,index}]));
 root.querySelectorAll(selector).forEach(button=>{
  if(button.tagName!=='BUTTON')return;
  const point=byKey.get(button.dataset[attribute]);
  if(!point)return;
  const {bucket,index}=point;
  let timer,start,held=false;
  const stop=()=>{clearTimeout(timer);start=null};
  if(inspect){
   button.onpointerdown=event=>{
    if(!event.isPrimary||event.button!==0)return;
    held=false;start=[event.clientX,event.clientY];
    timer=setTimeout(()=>{held=true;inspect(bucket,index)},480);
   };
   button.onpointermove=event=>{if(start&&Math.hypot(event.clientX-start[0],event.clientY-start[1])>8)stop()};
   button.onpointerup=button.onpointercancel=button.onpointerleave=stop;
   button.oncontextmenu=event=>event.preventDefault();
  }
  button.onclick=event=>{
   const suppressed=held&&event.detail>0;
   held=false;
   if(!suppressed)open(bucket,index);
  };
 });
}

function renderStatisticsHeatmap(root,summary,scope){
 const range={...scope.range,monthly:false};
 const source=summary.dailyBuckets||(scope.range.monthly?null:summary.buckets);
 if(!source){root.innerHTML='<p class="empty-state">当前版本暂无按日支出数据</p>';return}
 const buckets=statisticsBuckets(source,range), map=new Map(buckets.map(bucket=>[bucket.key,bucket]));
 if(!summary.totals.expenseCount){root.innerHTML='<p class="empty-state">本期暂无支出账单</p>';return}
 const positive=buckets.filter(bucket=>bucket.expenseCount&&bucket.expense>0);
 const highest=positive.reduce((high,bucket)=>Math.max(high,bucket.expense),0);
 const top=positive.filter(bucket=>bucket.expense===highest);
 // 按最高正额等宽分级，边界以整数分计算。全周期各月共用同一图例。
 const width=Math.ceil(highest/4), levels=[];
 for(let lo=1;lo<=highest;lo+=width)levels.push([lo,Math.min(highest,lo+width-1)]);
 const state=bucket=>!bucket?'outside':!bucket.expenseCount?'empty':bucket.expense<0?'negative':!bucket.expense?'zero':`level-${Math.ceil(bucket.expense/width)}`;
 const legend=[['outside','范围外'],['empty','零笔'],['zero','有账单 · 净额为零'],['negative','净额为负'],
  ...levels.map(([lo,hi],index)=>[`level-${index+1}`,lo===hi?statisticsMoney(lo):`${statisticsMoney(lo)} 至 ${statisticsMoney(hi)}`])];
 const description=bucket=>`${bucket.key}，${statisticsMoney(bucket.expense)}，${bucket.expenseCount} 笔${!bucket.expenseCount?'，零笔':bucket.expense===0?'，净额为零':bucket.expense<0?'，净额为负':''}`;
 const monthGroups=StatisticsPeriod.buckets({...scope.range,monthly:true});
 const pad=n=>String(n).padStart(2,'0');
 const calendar=monthGroups.map(month=>{
  const [year,number]=month.key.split('-').map(Number);
  const last=new Date(Date.UTC(year,number,0)).getUTCDate();
  const lead=(new Date(Date.UTC(year,number-1,1)).getUTCDay()+6)%7;
  const cells=Array.from({length:last},(_,index)=>{
   const day=index+1,key=`${month.key}-${pad(day)}`,bucket=map.get(key);
   if(!bucket)return `<span data-heat-state="outside" aria-label="${key}，范围外">${day}</span>`;
   return `<button type="button" data-heat-state="${state(bucket)}" data-heat-date="${key}" aria-label="${description(bucket)}">${day}</button>`;
  });
  return `<section class="stats-heat-month" aria-label="${year} 年 ${number} 月"><h3>${number} 月</h3><div class="stats-heat-grid">
   ${['一','二','三','四','五','六','日'].map(day=>`<span aria-hidden="true" class="stats-heat-weekday">${day}</span>`).join('')}
   ${'<span aria-hidden="true"></span>'.repeat(lead)}${cells.join('')}</div></section>`;
 }).join('');
 const highestDays=top.map(day=>`<button type="button" data-heat-date="${day.key}" aria-label="最高消费 ${description(day)}">${day.key}</button>`);
 const highestCard=top.length?`<div class="stats-heat-highest"><strong>最高消费 ${statisticsMoney(highest)}</strong>
  <div>${highestDays.slice(0,3).join('')}</div>${top.length>3?`<details><summary>查看全部 ${top.length} 个并列日期</summary><div>${highestDays.slice(3).join('')}</div></details>`:''}</div>`:'';
 root.innerHTML=`${highestCard}<ul class="stats-heat-legend" aria-label="热力图图例">${legend.map(([key,label])=>
  `<li><i data-legend-state="${key}" aria-hidden="true"></i>${label}</li>`).join('')}</ul>
  <p class="stats-heat-inspect muted" role="status">长按日期可查看金额和笔数。</p>
  ${calendar}<details class="stats-trend-values"><summary>查看每日数值</summary>${statisticsTrendTable(buckets,['expense'])}</details>`;
 const open=bucket=>{
  if(scope.calendarDay!==StatisticsPeriod.today()||!statisticsScopeMatches(scope)){
   drawStats();
   notify('统计日期已变化，请重新选择日期');
   return;
  }
  openStatisticsBucket(scope,bucket,'expense');
 };
 bindStatisticsChartDates(root,buckets,'heatDate',open,bucket=>{root.querySelector('.stats-heat-inspect').textContent=description(bucket)});
 bindStatisticsChartDates(root,buckets,'tableDate',open);
}
