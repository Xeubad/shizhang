'use strict';
const PaymentTiming = (() => {
 const names = {alipay:'支付宝', wechat:'微信'};
 const groups = [
  ['页面检测', ['FIRST_CHECK','DETECTION','PREFLIGHT']],
  ['截图与处理', ['SCREENSHOT','PREPARE']],
  ['排队等待', ['QUEUE','MODEL_WAIT']],
  ['文字识别', ['LOAD','LOCAL','DECODE','INITIALIZATION','INFERENCE','RELEASE_AND_CONVERT','PARSE','POST_PARSE']],
  ['分类与保存', ['CATEGORY','SAVE']],
  ['结果显示', ['FEEDBACK']]
 ];
 const valid = n => Number.isSafeInteger(n) && n >= 0;
 const format = ms => ms == null ? '暂无数据' : ms < 1000 ? `${Math.round(ms)} 毫秒` : `${(ms/1000).toFixed(2)} 秒`;
 function stages(timing){
  const durations = timing?.durationsMs || {};
  return groups.map(([name, keys]) => {
   const values = keys.map(key=>durations[key]).filter(valid);
   return {name: name==='结果显示' && timing?.state==='NATIVE_ACCEPTED' ? '送达系统' : name,
    ms: values.length ? values.reduce((a,b)=>a+b,0) : null};
  });
 }
 function elapsed(t, state){
  if(t?.state!==state || !valid(t.durationsMs?.FIRST_CHECK)) return null;
  const ms = state==='VISIBLE' ? t.endToEndMs : t.nativeAcceptedMs;
  return valid(ms) ? ms : null;
 }
 function metric(rows, state){
  const values = rows.map(row=>elapsed(row.timing,state)).filter(valid).sort((a,b)=>a-b);
  const n = values.length, mid = Math.floor(n/2);
  const median = !n ? null : n%2 ? values[mid] : (values[mid-1]+values[mid])/2;
  return `<strong>${format(median)}</strong><small>${n} 笔</small>`;
 }
 function comparison(title,rows,state){
  return `<h3>${title} · 中位数</h3><div class="pt-pair">` + Object.keys(names).map(key=>
   `<div><span class="pt-brand ${key}">${names[key]}</span>${metric(rows.filter(r=>r.channel===key),state)}</div>`
  ).join('') + '</div>';
 }
 function item(row, single=false){
  const t = row.timing, nativeOnly = t?.state==='NATIVE_ACCEPTED';
  const total = elapsed(t, nativeOnly ? 'NATIVE_ACCEPTED' : 'VISIBLE');
  const label = nativeOnly ? '已送达系统' : t?.state==='VISIBLE' ? '已上屏' : '未确认上屏';
  const title = single ? '识别耗时' : `${names[row.channel]} · ${localTime(row.createdAt).slice(5).replace('T',' ')}`;
  if(!t) return `<div class="pt-row"><span>${title}</span><span>暂无数据</span></div>`;
  const parts = stages(t), max = Math.max(1,...parts.map(p=>p.ms || 0));
  const hint = !valid(t.durationsMs?.FIRST_CHECK) ? '缺少本轮事件起点，仅展示已测阶段。' :
    nativeOnly ? '系统已接收通知，实际显示时间未知。' : total==null ? '未取得完整计时，不计入上屏统计。' : '';
  return `<details class="pt-detail" data-timing-id="${valid(row.id)?row.id:0}"><summary class="pt-row"><span>${title}<small>${label}</small></span><b>${format(total)}</b></summary>
   ${hint ? `<p>${hint}</p>` : ''}${parts.map(({name,ms})=>`<div class="pt-stage"><span>${name}</span><span aria-hidden="true"><i style="width:${Math.round(100*(ms||0)/max)}%"></i></span><b>${ms==null?'—':format(ms)}</b></div>`).join('')}
  </details>`;
 }
 function open(bridge = native){
  let rows;
  try {
   const result = JSON.parse(bridge.paymentTimingHistory());
   if(!result.ok || !Array.isArray(result.rows)) throw new Error();
   const counts = {wechat:0,alipay:0};
   rows = result.rows.filter(r=>r && (r.channel==='wechat'||r.channel==='alipay') && valid(r.createdAt))
    .sort((a,b)=>b.createdAt-a.createdAt || b.id-a.id).filter(r=>++counts[r.channel]<=20);
  } catch(_) {
   showSheet('识别记录','<div class="pt-history"><p>暂时无法读取识别记录。</p><button type="button" onclick="PaymentTiming.open()">重试</button></div>');
   return;
  }
  const nativeRows = rows.some(r=>r.timing?.state==='NATIVE_ACCEPTED');
  const html = comparison('金额上屏',rows,'VISIBLE') + (nativeRows ? comparison('送达系统',rows,'NATIVE_ACCEPTED') : '');
  showSheet('识别记录',`<section class="pt-history">${html}
   <p>各取最近 20 笔成功自动记账，从拾账收到本轮系统事件起算。${nativeRows?'通知送达不代表已上屏，分开统计。':''}</p>
   <h3>单笔耗时</h3>${rows.length ? rows.map(r=>item(r)).join('') : '<p>暂无数据。使用支付宝或微信自动记账后，来这里查看耗时。</p>'}
  </section>`);
 }
 function showRecord(row){
  const target = $('payment-timing-detail');
  target.hidden = !row;
  target.innerHTML = row ? item(row,true) : '';
 }
 return {open, showRecord, stages};
})();
