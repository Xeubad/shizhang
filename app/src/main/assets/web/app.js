'use strict';
const $=id=>document.getElementById(id);
const native=window.LedgerNative;
// Android 11 may ship an older WebView that supports grid gap but not flex gap.
const gapProbe=document.createElement('div');gapProbe.style.cssText='display:flex;flex-direction:column;row-gap:1px;position:absolute;visibility:hidden';gapProbe.innerHTML='<div style="height:1px"></div><div style="height:1px"></div>';document.body.append(gapProbe);document.body.classList.toggle('no-flex-gap',gapProbe.scrollHeight!==3);gapProbe.remove();
let query='',searching=false;
let ledgerView=null,viewKey='',viewLimit=200,searchTimer,undoTimer;
let dataRevision='',loadedScope='',loadingPage=false,reconciling=false,editorBaseline=null,recordReturnControl=null;
const listScope=()=>JSON.stringify([month,query,filter]);
let recognitionTasks=[],recordPanelOpen=false,recordPanelClosing=false,recordAnchor=null,recordHome=null,recordReturnAction=null;
let ledgerTouchActive=false,ledgerRenderPending=false;
let shareImport=null,manualImport=null,manualReview=false,manualSaving=false;
let lastControl=null,lastControlAt=0,sheetAnchor=null,sheetClosing=false,manualOpen=false,manualClosing=false,manualHome=null,manualAnchor=null,manualReturnControl=null;
function controlBounds(control){if(!control?.getBoundingClientRect)return null;const r=control.getBoundingClientRect();return {left:r.left,top:r.top,width:r.width,height:r.height,radius:parseFloat(getComputedStyle(control).borderTopLeftRadius)||Math.min(r.width,r.height)/2}}
function clickOrigin(){return Date.now()-lastControlAt<1200?controlBounds(lastControl):null}
function nativeOrigin(control){const r=controlBounds(control);if(!r)return '{}';const left=Math.max(0,r.left),top=Math.max(0,r.top),width=Math.max(0,Math.min(innerWidth,r.left+r.width)-left),height=Math.max(0,Math.min(innerHeight,r.top+r.height)-top);return JSON.stringify({left,top,width,height,radius:Math.min(r.radius,width/2,height/2),viewportWidth:innerWidth})}
document.addEventListener('click',e=>{const control=e.target.closest('button,[role="button"]');if(control){lastControl=control;lastControlAt=Date.now()}},true);
let automatic={enabled:false,applications:[]},screenshotStorage={},captureHealth={enabled:false,ready:false},visionAi={},visionFormLoaded=false,merchantProfiles=[],merchantRev='',cloudBackup={};
let records=[],channels={},accounts=[],bankOptions=[],customCategories={expense:[],income:[]},categoryTree={expense:[],income:[]},categoryDisabled={expense:new Set(),income:new Set()},categoryNames={expense:{},income:{}},categoryIcons={expense:{},income:{}},categoryIconChoices=[],categoryMigrationNotified=false,automationRunning=false,notificationAuto={enabled:false,permitted:false,connected:false},screenshotWatch={enabled:false,permitted:false,partialOnly:false,observerAttached:false,scheduled:false},voiceAssistant={isDefaultAssistant:false,connected:false},quickTileSupported=false,filter='expense',page='ledger',month=localMonth(Date.now()),draft=null,working=false,importAi=false,importError='',previewUrl='',timer;
const captureName=r=>r.origin==='screenshot_watch'?'自动 · 截屏':r.origin==='assistant:screen'?'助手识屏':r.origin==='tile:screen'?'磁贴识图':r.captureMode==='page'||['page_auto','wechat_auto','payment_auto'].some(origin=>String(r.origin||'').startsWith(origin))||/^(page_auto|wechat_auto|payment_auto)/.test(String(r.diagnostic?.trigger||''))?'自动记账':sourceNames[r.source];
const sourceNames={OCR:'摇一摇',IMAGE:'图片导入',SMS:'自动 · 短信',NOTIFICATION:'自动 · 通知',MANUAL:'手动'};
// 分类树由 Native 下发；这里只保留图标别名，用于旧账单和自定义分类推断图标。
const amountFormatter=new Intl.NumberFormat('en-US',{minimumFractionDigits:0,maximumFractionDigits:2});
const money=cents=>amountFormatter.format(Number(cents||0)/100);
const amountPrefix=income=>`${income?'+':'−'} ¥`;
const signedMoney=(cents,income=false)=>`${amountPrefix(income)} ${money(cents)}`;
function escapeText(value){const e=document.createElement('span');e.textContent=value??'';return e.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function localTime(time){const d=new Date(time),pad=n=>String(n).padStart(2,'0');return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`}
function localMonth(time){const d=new Date(time),value=`${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`;return value.length<7?localTime(time).slice(0,7):value.slice(0,7)}
function monthRecords(){return records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month)}
function statisticalAmount(r){return Number(r.statisticalAmountCents??r.amountCents??0)}
function sums(list){return list.reduce((a,r)=>{a[r.direction==='INCOME'?'income':'expense']+=statisticalAmount(r);return a},{income:0,expense:0})}
function notify(text){const t=document.querySelector('.toast');if(!t)return;const sheet=$('sheet');const host=sheet?.open?sheet:document.body;if(t.parentElement!==host)host.appendChild(t);t.textContent=text;t.classList.add('show');clearTimeout(timer);timer=setTimeout(()=>t.classList.remove('show'),2800)}
function showUndo(deletion){let bar=$('delete-undo');clearTimeout(undoTimer);if(!deletion||deletion.expiresAt<=Date.now()){bar?.remove();return}if(!bar){bar=document.createElement('div');bar.id='delete-undo';bar.className='delete-undo';bar.setAttribute('role','status');document.body.append(bar)}bar.innerHTML='<span>已删除</span><button type="button">撤销</button>';bar.querySelector('button').onclick=()=>{try{const result=JSON.parse(native.undoDelete(deletion.id));if(!result.ok){notify(result.error||'撤销时间已过');bar.remove();return}bar.remove();viewKey='';refresh();if(page==='stats')drawStats();notify('已恢复账单')}catch(_){notify('恢复失败，请重试')}};undoTimer=setTimeout(()=>bar.remove(),deletion.expiresAt-Date.now())}
function loadedTotals(){return ledgerView?.summary?.totals||sums(monthRecords())}
function loadedCategories(type){return ledgerView?.summary?.categories?.filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE'))||categoryTotals(monthRecords().filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE')))}
function remember(){try{native?.remember(JSON.stringify(getState()))}catch(_){}}
function getState(){return {page,recordPanel:recordPanelOpen,manualPanel:manualOpen,shareImport,manualImport,manualReview,accountDetail:AccountExperience.state(),manualSelection:RecordExperience.state(),month,filter,billReport:BillReportUI.state(),editorBaseline,draft:draft?{...draft,...readDraft()}:null,previewUrl,manual:{amount:$('manual-amount').value,merchant:$('manual-merchant')?.value||'',note:$('manual-note').value,type:manualType,category:manualCategory,operation:manualOperation,categories:manualCategories,operations:manualOperations},statsReimbursement,assetsHidden}}
function interruptShare(){
 if(shareImport&&!shareImport.finished&&!shareImport.interrupted){
  shareImport.interrupted=true;
  if(draft?.shareTaskId===shareImport.taskId)working=false;
 }
}
function go(id){
 if(page==='stats'&&id!=='stats')StatisticsDisplay.leave();
 if(id!=='import')interruptShare();manualReview=false;closeSheet(false);$('stats-reimbursement').open=false;if(manualOpen||manualClosing)closeManual(false);if(recordPanelOpen||recordPanelClosing)closeRecordPanel(false);if(id!=='ledger'&&searching)setSearchOpen(false,false);page=id;document.querySelectorAll('.screen').forEach(s=>s.classList.toggle('mobile-active',s.id===id));if(id==='ledger')MonthlyBudget.open();if(id==='settings')drawSettings();if(id==='import'&&!draft)newDraft();if(id==='manual'){drawCategories();RecordExperience.manualFields()}if(id==='stats')drawStats();if(typeof AssistantScreen!=='undefined'&&id!=='assistant')AssistantScreen.close();if(id==='assistant')AssistantScreen.open();if(id==='assets')drawAssets();if(id==='account-detail')AccountExperience.renderDetail();if(id==='vision-ai')drawVisionAi();if(id==='merchant-profiles')drawMerchantProfiles();if(id==='panel-library'&&typeof PanelLibrary!=='undefined')PanelLibrary.render();remember()
}
function categoryStyle(r){return [iconForCategory(r.category,r.direction),r.direction==='INCOME'?'pink':/交通|停车|高速/.test(r.category)?'blue':/购物|服饰|日用/.test(r.category)?'orange':'green']}
function ledgerIcon(r,pending=false){
 // 设过图标的分类优先于通用标识，商户图片仍由下方逻辑优先展示。
 const customized=customCategoryIcon(r.category,r.direction);
 const wechat=!customized&&r.paymentProvider==='wechat'&&['','其他','其他收入'].includes(String(r.category||'').trim());
 const [icon,color]=wechat?['weixin','green']:pending&&!customized?['wand-magic-sparkles','blue']:categoryStyle(r);
 const fallback=icon?`<i class="${wechat?'fa-brands':'fa-solid'} fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(r.category||'其他')[0])}</span>`;
 if(!r.hasMerchantIcon||!/^[a-f0-9]{64}$/.test(r.merchantIconKey||''))return `<span class="category-icon ${color}">${fallback}</span>`;
 return `<span class="category-icon ${color} merchant-icon"><img src="https://appassets.androidplatform.net/merchant-icon/${r.merchantIconKey}.img?v=${r.merchantIconRevision||0}" alt="" decoding="async"/>${fallback}</span>`;
}

// 原生 revision 会把截图、权限这类跟列表无关的变化也算进去，重建一次列表在真机是 20-60ms。
// 所以先算一枚内容指纹，指纹没变就只刷设置区，不动列表 DOM。
let listStampValue='';
function listStamp(shown,attempts){
 let h=2166136261;
 const mix=text=>{const v=String(text);for(let i=0;i<v.length;i++){h^=v.charCodeAt(i);h=Math.imul(h,16777619)>>>0}};
 mix(shown.length);mix(attempts.length);mix(filter);mix(ledgerView?.hasMore);mix(String(month)+'|'+String(query)+'|'+new Date().toDateString());
 mix(JSON.stringify(categoryIcons));mix(JSON.stringify(categoryNames));
 // 快照里的金额字段叫 amountCents（没有 amount），漏掉它会让「改金额」产生相同指纹，列表停在旧金额。
 for(const r of shown){mix(r.id);mix(r.amountCents);mix(r.statisticalAmountCents);mix(r.direction);mix(r.occurredAt);mix(r.reimbursementReceivedCents);mix(r.hasScreenshot);mix(r.tags?.length);mix(r.state);mix(r.merchant);mix(r.category);mix(r.note);mix(r.source)}
 for(const t of attempts){mix(t.id);mix(t.status);mix(t.message)}
 return h.toString(36);
}
// 搜索框里输纯数字时按金额匹配：整数命中「这一元档」，带小数精确到分；
// 与关键字匹配取并集，规则和 native 侧 LedgerReadView.amountClause 一致：
// `15` 命中 15.00–15.99，`15.5` 精确命中 15.50，`>15`/`<=15.5` 比较，
// `10-20`/`10~20` 闭区间，前置 `-`/`−` 按绝对值（支出在列表里本来就带负号）。
function amountMatches(cents,search){
 const value=Number(cents);
 if(!Number.isFinite(value))return false;
 const raw=String(search||'').trim().replace(/[¥￥,，\s]/g,'').replace(/[−—]/g,'-');
 if(!raw)return false;
 const exact=text=>{const m=/^(\d{1,7})(?:\.(\d{1,2}))?$/.exec(text);return m&&m[2]!==undefined?Number(m[1])*100+Number(m[2].padEnd(2,'0')):null};
 const yuan=text=>{const m=/^(\d{1,7})$/.exec(text);return m?Number(m[1])*100:null};
 const cmp=/^(>=|<=|>|<|=)(.+)$/.exec(raw);
 if(cmp){
  const body=cmp[2].replace(/^-/,''),unit=yuan(body),fraction=exact(body);
  if(fraction!==null)return {">=":value>=fraction,">":value>fraction,"<=":value<=fraction,"<":value<fraction,"=":value===fraction}[cmp[1]];
  if(unit===null)return false;
  return {">=":value>=unit,">":value>=unit+100,"<=":value<unit+100,"<":value<unit,"=":value>=unit&&value<unit+100}[cmp[1]];
 }
 const range=/^(\d{1,7}(?:\.\d{1,2})?)[-~至到](\d{1,7}(?:\.\d{1,2})?)$/.exec(raw);
 if(range){
  const bound=text=>{const fraction=exact(text);return fraction!==null?fraction:Number(/^(\d{1,7})$/.exec(text)[1])*100};
  const low=bound(range[1]),high=bound(range[2]);
  return value>=Math.min(low,high)&&value<=Math.max(low,high);
 }
 const body=raw.replace(/^-/,'');
 const unit=yuan(body),fraction=exact(body);
 if(fraction!==null)return value===fraction;
 if(unit===null)return false;
 return value>=unit&&value<unit+100;
}
// 一行账单 / 一天分组的 markup 单独成函数：续页时只重建新来的那一天，
// 不必把整张列表推倒重来。输出必须与 render() 里逐字一致。
function itemMarkup(item){
 if(item.task)return recognitionRow(item.task);
 const r=item.record,category=categoryLabel(r.category||'其他',r.direction);
  const pending=r.state==='REVIEW',income=r.direction==='INCOME',source=captureName(r)||'手动',aiSource=['OCR','IMAGE'].includes(r.source);
 const title=r.source==='MANUAL'&&(!r.merchant||r.merchant==='未填写商户')?category:r.merchant||'待补全商户';
 const noteText=String(r.note||'').trim();
 const noteHtml=noteText?`<span class="record-note">${escapeText(noteText)}</span>`:'';
  return swipeRow(`<button class="transaction entry ${pending?'ai-pending-entry':''}" ${pending?'data-pending':'data-record'}="${r.id}" aria-label="${pending?'':'编辑'}${escapeText(title)}，${pending?'待确认记账':(income?'收入':'支出')+money(r.amountCents)+'元'}，${escapeText(category)}，${escapeText(source)}${noteText?'，备注'+escapeText(noteText):''}">${ledgerIcon(r,pending)}<span class="record-main entry-text"><span class="record-name entry-title">${escapeText(title)}</span>${noteHtml}<span class="record-meta entry-subtitle"><span class="record-time">${localTime(r.occurredAt).slice(11)}</span><span class="record-category">${escapeText(category)}</span>${BillLabels.badge(r)}${r.isReimbursementRepayment?`<span class="tag reimbursement-received">含报销到账 ¥${money(r.reimbursementReceivedCents)}</span>`:""}<span class="tag ${aiSource?'ai':r.source==='MANUAL'?'manual':''}">${escapeText(source)}</span></span></span>${pending?'<span class="pending tag">待确认</span>':`<span class="amount entry-amount ${income?'positive':''}">${signedMoney(r.amountCents,income)}</span>`}<span class="chevron" aria-hidden="true">›</span></button>`,r.id,false,title);
}
function dayGroupMarkup(key,items){
 const selected=filter==='income'?'income':'expense';
 const direction=selected==='income'?'INCOME':'EXPENSE';
 const rows=items.filter(item=>item.record).map(item=>item.record),d=new Date(items[0].time);
 const today=localTime(Date.now()).slice(0,10),yesterday=localTime(Date.now()-86400000).slice(0,10);
 const label=key===today?'今天':key===yesterday?'昨天':['星期日','星期一','星期二','星期三','星期四','星期五','星期六'][d.getDay()];
 const dailyTotals=new Map();if(!query&&ledgerView?.summary?.days)for(const row of ledgerView.summary.days)if(row.direction===direction)dailyTotals.set(row.day,(dailyTotals.get(row.day)||0)+row.amount);
 const pending=rows.filter(r=>r.state==='REVIEW').length,dayTotal=!query&&ledgerView?.summary?.days?(dailyTotals.get(d.getDate())||0):sums(rows.filter(r=>r.state==='POSTED'))[selected];
 return `<div class="date-line day-header" data-day="${key}"><span>${d.getMonth()+1}月${d.getDate()}日　${label}</span><span>${pending?pending+' 笔待确认':rows.some(r=>r.state==='POSTED')?'¥ '+money(dayTotal):'识别记录'}</span></div><section class="card transactions">`+items.map(itemMarkup).join('')+'</section>';
}
function bindTimeline(){
 bindTimeline();
}
function render(){
 const list=monthRecords(),total=loadedTotals(),[y,m]=month.split('-');
 document.querySelector('#month h1').textContent=`${y}年${Number(m)}月`;
 const selected=filter==='income'?'income':'expense',direction=selected==='income'?'INCOME':'EXPENSE';
 document.querySelector('.balance-title').textContent=selected==='income'?'本月收入':'本月支出';
 if(window.UiPolish?.setAmount)UiPolish.setAmount(document.querySelector('.balance-number'),total[selected]);
 else document.querySelector('.balance-number').innerHTML=`<small>¥</small> ${money(total[selected])}`;
 $('home-count').textContent=`共 ${total[selected+'Count']??list.filter(r=>r.direction===direction).length} 笔${selected==='income'?'收入':'消费'}`;
 document.querySelector('.totals').innerHTML=`<div>收入 ¥ ${money(total.income)}</div><div>支出 ¥ ${money(total.expense)}</div>`;
 drawChart(list,new Date(),ledgerView?.summary?.days);
 const previous=localMonth(new Date(Number(y),Number(m)-2,1).getTime()),before=ledgerView?.summary?.previous?.[selected]??sums(records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===previous))[selected];
 $('home-change').textContent=before?`较上月 ${total[selected]>=before?'↑':'↓'} ${Math.abs((total[selected]-before)/before*100).toFixed(0)}%`:'本月每日趋势';
 if(window.UiPolish?.animateSummaryMeta)UiPolish.animateSummaryMeta([$('home-count'),$('home-change')],`${month}:${selected}`);
 MonthlyBudget.render(total.expense,selected==='income',month);
 const search=query.toLowerCase();
 const shown=records.filter(r=>(r.state==='POSTED'||r.state==='REVIEW')&&(query||localMonth(r.occurredAt)===month)
  &&(filter==='income'?r.direction==='INCOME':r.direction!=='INCOME')
  &&(!query||amountMatches(r.amountCents,query)||[r.merchant,r.category,categoryLabel(r.category,r.direction),r.note,r.transactionId,sourceNames[r.source]].some(v=>String(v||'').toLowerCase().includes(search))));
 const attempts=recognitionTasks.filter(t=>!t.recordId&&!['SKIPPED','DUPLICATE'].includes(t.status)&&localMonth(t.createdAt)===month&&(!query||[captureName(t),taskNames[t.status],t.message].some(v=>String(v||'').toLowerCase().includes(search))));
 const stamp=listStamp(shown,attempts);
 if(stamp===listStampValue&&$('entries')._timelineMarkup){drawSettings();return}
 listStampValue=stamp;
 const timeline=[...shown.map(record=>({record,time:record.occurredAt,id:record.id})),...attempts.map(task=>({task,time:task.createdAt,id:task.id}))].sort((a,b)=>b.time-a.time||b.id-a.id||Number(!!a.task)-Number(!!b.task));
 const groups=new Map();for(const item of timeline){const key=localTime(item.time).slice(0,10);if(!groups.has(key))groups.set(key,[]);groups.get(key).push(item)}
 const dailyTotals=new Map();if(!query&&ledgerView?.summary?.days)for(const row of ledgerView.summary.days)if(row.direction===direction)dailyTotals.set(row.day,(dailyTotals.get(row.day)||0)+row.amount);
 const today=localTime(Date.now()).slice(0,10),yesterday=localTime(Date.now()-86400000).slice(0,10);
 const timelineMarkup=[...groups].map(([key,items])=>dayGroupMarkup(key,items)).join('');
 renderTimeline((query?'<p class="search-scope">搜索全部月份</p>':'')+(timelineMarkup||`<div class="empty-state">${query?'未找到匹配的账单':'这个月还没有'+(selected==='income'?'收入':'支出')+'账单'}<br>点「＋记账」手记或导入账单截图</div>`)+(ledgerView?.hasMore?'<button type="button" id="load-more-records" class="load-more-records">加载更多账单</button>':''));
 if($('load-more-records'))$('load-more-records').onclick=loadMoreRecords;
 $('entries').querySelectorAll('.merchant-icon img').forEach(img=>{const failed=()=>{img.parentElement.classList.remove('merchant-icon');img.remove()};img.onerror=failed;if(img.complete&&!img.naturalWidth)failed()});
 $('entries').querySelectorAll('[data-record],[data-pending]').forEach(e=>e.onclick=()=>{const id=Number(e.dataset.record||e.dataset.pending);if(e.dataset.record&&typeof LedgerFeatures!=='undefined'&&LedgerFeatures.toggleRecordSelection(id))return;openRecord(id,false,e.getBoundingClientRect())});
 if(typeof LedgerFeatures!=='undefined'&&LedgerFeatures.isBatchMode())LedgerFeatures.syncBatchUI();
 $('entries').querySelectorAll('[data-task]').forEach(e=>e.onclick=()=>openTask(Number(e.dataset.task),e.getBoundingClientRect()));
 bindSwipeRows();
 document.querySelectorAll('[data-filter]').forEach(e=>{e.classList.toggle('active',e.dataset.filter===filter);e.setAttribute('aria-pressed',String(e.dataset.filter===filter))});
 drawSettings();
}
// Keep unchanged rows alive across native snapshot updates. Replacing a button
// between touch-down and touch-up cancels its click in Android WebView.
function renderTimeline(markup){
 if(ledgerTouchActive){ledgerRenderPending=true;return}
 if($('entries')._timelineMarkup===markup)return;
 const existing=new Map(Array.from($('entries').querySelectorAll('.swipe-row')).map(row=>[row.dataset.swipeKey,row]));
 const template=document.createElement('template');template.innerHTML=markup;
 template.content.querySelectorAll('.swipe-row').forEach(row=>{const previous=existing.get(row.dataset.swipeKey),html=row.outerHTML;if(previous&&previous._timelineMarkup===html)row.replaceWith(previous);else row._timelineMarkup=html});
 // Avoid detaching the touch target at all when the timeline has not changed.
 $('entries').textContent='';$('entries').appendChild(template.content);$('entries')._timelineMarkup=markup;
 if(window.UiPolish?.animateListTransition)UiPolish.animateListTransition($('entries'),`${month}:${filter}:${query}`);
}
const taskNames={QUEUED:'等待识别',CAPTURING:'正在截图',RECOGNIZING:'AI 识别中',FAILED:'识别失败',NO_BILL:'未识别到账单',DUPLICATE:'已跳过重复',CANCELLED:'已停止',REVIEW:'待确认',SUCCEEDED:'已记账'};
function recognitionRow(t){const running=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status),label=taskNames[t.status]||'识别记录';return swipeRow(`<button class="entry recognition-entry ${running?'is-recognizing':'is-failed'}" data-task="${t.id}" aria-label="${escapeText(captureName(t)||'图片识别')}，${label}"><span class="category-icon">${running?'<span class="recognition-spinner" aria-hidden="true"></span>':'<i class="fa-regular fa-image" aria-hidden="true"></i>'}</span><span class="entry-text"><span class="entry-title">${label}</span><span class="entry-subtitle">${localTime(t.createdAt).slice(11)} · ${escapeText(captureName(t)||'图片识别')}</span></span><span class="recognition-state">${running?'处理中':'未入账'}</span><span class="chevron" aria-hidden="true">›</span></button>`,t.id,true,'识别记录',running)}
function swipeRow(content,id,task,label,busy=false){return `<div class="swipe-row" data-swipe-key="${task?'task':'record'}:${id}"><button class="swipe-delete" type="button" tabindex="-1" aria-hidden="true" aria-label="删除${escapeText(label)}" data-delete-id="${id}" data-delete-task="${task}" ${busy?'disabled':''}><i class="fa-regular fa-trash-can" aria-hidden="true"></i><span>${busy?'识别中':'删除'}</span></button>${content}</div>`}
function setSwipeOpen(row,open){row.classList.toggle('swipe-open',open);row.classList.remove('swipe-dragging');row.querySelector('.swipe-delete').tabIndex=open?0:-1;row.querySelector('.swipe-delete').setAttribute('aria-hidden',String(!open));row.querySelector('.entry').style.removeProperty('transform')}
function closeSwipeRows(except=null){$('entries').querySelectorAll('.swipe-open').forEach(row=>{if(row!==except)setSwipeOpen(row,false)})}
function bindSwipeRows(){
 $('entries').querySelectorAll('.swipe-row').forEach(row=>{
  if(row._swipeBound)return;row._swipeBound=true;
  const entry=row.querySelector('.entry'),remove=row.querySelector('.swipe-delete');let gesture=null,suppressUntil=0;
  entry.addEventListener('pointerdown',e=>{if(e.isPrimary===false||e.button>0)return;closeSwipeRows(row);gesture={id:e.pointerId,x:e.clientX,y:e.clientY,base:row.classList.contains('swipe-open')?-80:0,axis:''}});
  entry.addEventListener('pointermove',e=>{if(!gesture||e.pointerId!==gesture.id)return;const dx=e.clientX-gesture.x,dy=e.clientY-gesture.y;if(!gesture.axis&&Math.max(Math.abs(dx),Math.abs(dy))>10){gesture.axis=Math.abs(dx)>Math.abs(dy)*1.3?'x':'y';if(gesture.axis==='x')try{entry.setPointerCapture(e.pointerId)}catch(_){}}if(gesture.axis!=='x')return;row.classList.add('swipe-dragging');e.preventDefault();entry.style.transform=`translateX(${Math.max(-80,Math.min(0,gesture.base+dx))}px)`;suppressUntil=Date.now()+400});
  const finish=e=>{if(!gesture||e.pointerId!==gesture.id)return;if(gesture.axis==='x'){const open=e.type!=='pointercancel'&&gesture.base+e.clientX-gesture.x<-36;setSwipeOpen(row,open);suppressUntil=Date.now()+400}gesture=null};
  // Android implicitly captures the original text/icon target. Its release bubbles
  // when capture moves to this button; that is not cancellation of our gesture.
  entry.addEventListener('pointerup',finish);entry.addEventListener('pointercancel',finish);entry.addEventListener('lostpointercapture',e=>{if(e.target===entry&&gesture){row.classList.remove('swipe-dragging');entry.style.removeProperty('transform');gesture=null}});
  entry.addEventListener('click',e=>{if(Date.now()<suppressUntil||row.classList.contains('swipe-open')){e.preventDefault();e.stopImmediatePropagation();if(Date.now()>=suppressUntil)setSwipeOpen(row,false)}},true);
  row.addEventListener('keydown',e=>{if(e.key==='Escape')setSwipeOpen(row,false)});
  const activateDelete=()=>{if(row.classList.contains('swipe-open')&&!remove.disabled)deleteEntry(Number(remove.dataset.deleteId),remove.dataset.deleteTask==='true')};
  let deletePress=null,pointerHandled=false;
  remove.addEventListener('pointerdown',e=>{pointerHandled=true;if(e.isPrimary===false||e.button>0||remove.disabled||!row.classList.contains('swipe-open'))return;deletePress={id:e.pointerId,x:e.clientX,y:e.clientY,moved:false};try{remove.setPointerCapture(e.pointerId)}catch(_){}});
  remove.addEventListener('pointermove',e=>{if(deletePress?.id===e.pointerId&&Math.hypot(e.clientX-deletePress.x,e.clientY-deletePress.y)>10)deletePress.moved=true});
  remove.addEventListener('pointercancel',()=>{deletePress=null});
  // Recent Android WebViews can omit click immediately after a swipe. Activate
  // a genuine tap on pointer-up; ignore its later compatibility click.
  remove.addEventListener('pointerup',e=>{if(deletePress?.id!==e.pointerId)return;const press=deletePress;deletePress=null;const r=remove.getBoundingClientRect();if(press.moved||Math.hypot(e.clientX-press.x,e.clientY-press.y)>10||e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)return;e.preventDefault();activateDelete()});
  remove.onclick=e=>{if(!pointerHandled||e.detail===0)activateDelete()};
 });
}
$('entries').addEventListener('pointerdown',e=>{if(!e.target.closest('.swipe-row'))closeSwipeRows()});
$('entries').addEventListener('pointerdown',e=>{if(e.isPrimary!==false)ledgerTouchActive=true},true);
function finishLedgerTouch(){ledgerTouchActive=false;if(ledgerRenderPending){ledgerRenderPending=false;setTimeout(()=>render(),80)}}
document.addEventListener('pointerup',finishLedgerTouch,true);document.addEventListener('pointercancel',finishLedgerTouch,true);window.addEventListener('blur',finishLedgerTouch);
function openTask(id,anchor=null){if(recordPanelClosing)closeRecordPanel(false);recordReturnControl=document.activeElement;editorBaseline=null;const t=recognitionTasks.find(t=>t.id===id);if(!t){notify('识别记录已不存在');return}if(t.recordId){openRecord(t.recordId,false,anchor);return}draft={id:0,recognitionTaskId:t.id,taskStatus:t.status,source:t.source,captureMode:/^(page_auto|wechat_auto|payment_auto)/.test(String(t.origin||''))?'page':'',amount:'',merchant:'',category:'其他',direction:'EXPENSE',occurredAt:t.createdAt,note:'',reason:t.message,state:'REVIEW',rawText:''};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importAi=false;importError=t.status==='FAILED'?t.message:'';previewUrl=t.hasScreenshot?'https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg':'';updateEditor();showRecordPanel(anchor);remember()}
function syncTaskEditor(){if((!recordPanelOpen&&page!=='import')||!draft?.recognitionTaskId)return;const t=recognitionTasks.find(t=>t.id===draft.recognitionTaskId);if(!t)return;if(t.recordId&&working){const r=records.find(r=>r.id===t.recordId);if(r){applyRecord(r);remember()}return}if(t.status!==draft.taskStatus||(!previewUrl&&t.hasScreenshot)){draft={...draft,...readDraft(),taskStatus:t.status,reason:t.message};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importError=t.status==='FAILED'?t.message:'';if(t.hasScreenshot)previewUrl='https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg';updateEditor();remember()}}
function capsuleBounds(){return {left:innerWidth/2-80,top:innerHeight-90,width:160,height:52}}
function fluidPanel(panel,origin,reverse=false,done=()=>{}){
 FluidMotion.run(panel,origin,reverse,done,$('record-shade'));
}
function showRecordPanel(origin){if(page==='import')go('ledger');if(recordPanelOpen)return;closeSheet(false);const panel=$('record-panel');recordAnchor=origin?{left:origin.left,top:origin.top,width:origin.width,height:origin.height}:capsuleBounds();recordHome=document.createComment('record-editor-home');$('import').before(recordHome);panel.querySelector('.record-panel-content').append($('import'));recordPanelOpen=true;panel.hidden=false;panel.open=true;$('record-shade').hidden=false;PanelFocus.activate(panel,recordReturnControl);fluidPanel(panel,recordAnchor);remember()}
function closeRecordPanel(animate=true,done=()=>{}){const panel=$('record-panel');if(!panel.open){done();return}recordPanelOpen=false;recordPanelClosing=true;const finish=()=>{FluidMotion.stop(panel);panel.removeAttribute('style');panel.classList.remove('morphing');panel._fade?.cancel();panel._fade=null;panel.querySelector('.record-panel-content').style.opacity='1';panel.hidden=true;panel.open=false;$('capture-preview').removeAttribute('src');$('capture-gallery').innerHTML='';$('record-shade').hidden=true;document.querySelector('.workspace').removeAttribute('aria-hidden');if(recordHome){recordHome.replaceWith($('import'));recordHome=null}PanelFocus.release(panel);recordPanelClosing=false;remember();done()};if(animate)fluidPanel(panel,recordAnchor,true,finish);else finish()}
function settingsHelp(){showSheet('如何记账',`<div class="settings-help"><h3>支付成功，自动记支出</h3><p>开启微信或支付宝开关，按步骤开启页面识别权限。看到支付成功页面时会自动截图，识别成功后直接入账。</p><h3>没抓到，摇一摇补录</h3><p>打开单笔支付结果或账单详情，摇动手机补录。红包、快速返回等没有停留在成功页的交易，也可以用这个方式记录。</p><h3>收入由你主动记录</h3><p>自动识别只记录支出；收入可手动记账、导入截图或摇一摇记录。</p><h3>记录保存在本机</h3><p>识别在本机完成，无需配置，截图不上传。账单和商户图标保存在本机。截图由应用自动压缩和定期清理，清理截图不会删除账单。</p></div>`)}
function drawSettings(){
 for(const toggle of document.querySelectorAll('[data-payment-app]')) {
  const app=(automatic.applications||[]).find(a=>a.packageName===toggle.dataset.paymentApp);
  const busy=settingsPending?.key===toggle.dataset.paymentApp;
  toggle.setAttribute('aria-checked',String(!!(automatic.enabled&&app?.selected)));
  toggle.disabled=!!app&&!app.installed&&!app.selected;
  toggle.title=busy?settingsPending.label:(app&&!app.installed?'请先安装'+app.label:'');
 }
 const names=[...new Set([...categoryGroups('expense').map(g=>g.name),...customTop('expense').map(c=>c.name)])];
 for(const select of document.querySelectorAll('[data-payment-default-category]')){
  const app=(automatic.applications||[]).find(a=>a.packageName===select.dataset.paymentDefaultCategory);
  select.innerHTML='<option value="">不设置</option>'+names.map(name=>`<option value="${escapeText(name)}">${escapeText(categoryLabel(name,'expense'))}</option>`).join('');
  select.value=names.includes(app?.defaultCategory)?app.defaultCategory:'';
 }
 const autoStatusEl=$('automatic-status-label');
 if(automatic.enabled){
  if(!channels.ocr?.permitted){
   autoStatusEl.textContent='等待页面识别授权';
   autoStatusEl.onclick=null;
   autoStatusEl.style.cursor='';
  }else if(automationRunning){
   autoStatusEl.textContent='已开启 · 实时监听所选应用支付成功页';
   autoStatusEl.onclick=null;
   autoStatusEl.style.cursor='';
  }else{
   autoStatusEl.textContent='⚠ 页面识别服务未连接，点此重新开启无障碍';
   autoStatusEl.style.cursor='pointer';
   autoStatusEl.onclick=()=>native?.repairCapture?.();
  }
 }else{
  autoStatusEl.textContent='首次开启，将引导完成页面识别授权';
  autoStatusEl.onclick=null;
  autoStatusEl.style.cursor='';
 }
 const notifToggle=$('notification-auto-toggle'),notifStatus=$('notification-auto-status');
 if(notifToggle&&notifStatus){
  const n=notificationAuto||{enabled:false,permitted:false,connected:false};
  notifToggle.setAttribute('aria-checked',String(!!n.enabled));
  notifToggle.classList.toggle('off',!n.enabled);
  if(n.enabled){
   if(!n.permitted){
    notifStatus.textContent='等待通知使用权（若开关置灰，请先在应用信息中允许受限设置）· 点此去授权';
    notifStatus.style.cursor='pointer';
    notifStatus.onclick=()=>native?.openNotificationAccessSettings?.();
   }else if(n.connected){
    notifStatus.textContent='已连接 · 自动解析微信支付、支付宝、云闪付及银行通知';
    notifStatus.style.cursor='';
    notifStatus.onclick=null;
   }else{
    notifStatus.textContent='已授权 · 等待系统连接（点此立即重连）';
    notifStatus.style.cursor='pointer';
    notifStatus.onclick=()=>{native?.rebindNotificationAuto?.();refreshSoon()};
   }
  }else{
   notifStatus.textContent='未开启 · 无需无障碍，收到支付通知自动入账';
   notifStatus.style.cursor='';
   notifStatus.onclick=null;
  }
 }
 const shotToggle=$('screenshot-watch-toggle'),shotStatus=$('screenshot-watch-status');
 if(shotToggle&&shotStatus){
  const s=screenshotWatch||{enabled:false,permitted:false,partialOnly:false,observerAttached:false,scheduled:false};
  shotToggle.setAttribute('aria-checked',String(!!s.enabled));
  shotToggle.classList.toggle('off',!s.enabled);
  if(s.enabled){
   if(!s.permitted&&s.partialOnly){
    shotStatus.textContent='仅授予部分照片权限，点此去应用信息改为「全部允许」';
    shotStatus.style.cursor='pointer';
    shotStatus.onclick=()=>native?.openAppDetailsSettings?.();
   }else if(!s.permitted){
    shotStatus.textContent='等待照片全部读取权限，点此授权';
    shotStatus.style.cursor='pointer';
    shotStatus.onclick=()=>native?.requestMediaImagesPermission?.();
   }else if(s.observerAttached){
    shotStatus.textContent='已就绪 · 实时感知系统截屏并本地识图，留存凭证与商户图标';
    shotStatus.style.cursor='';
    shotStatus.onclick=null;
   }else if(s.scheduled){
    shotStatus.textContent='已就绪 · 系统截屏后按需唤醒本地识图，待机 0 耗电';
    shotStatus.style.cursor='';
    shotStatus.onclick=null;
   }else{
    shotStatus.textContent='已授权 · 触发器待重注册（点此重试）';
    shotStatus.style.cursor='pointer';
    shotStatus.onclick=()=>{native?.setScreenshotWatch?.(true);refreshSoon()};
   }
  }else{
   shotStatus.textContent='未开启 · 无需无障碍与前台保活，非账单截屏静默跳过';
   shotStatus.style.cursor='';
   shotStatus.onclick=null;
  }
 }
 const assistBtn=$('voice-assistant-setup'),assistStatus=$('voice-assistant-status');
 if(assistBtn&&assistStatus){
  const va=voiceAssistant||{isDefaultAssistant:false,connected:false};
  assistBtn.textContent=va.isDefaultAssistant?'已设置':'去设置';
  assistStatus.textContent=va.isDefaultAssistant
   ?'已设为系统默认助手 · 付款后长按电源键或斜滑即可直接识屏'
   :'未设为默认助手 · 无需无障碍、相册权限与后台常驻';
 }
 const legacyBanner=$('legacy-power-banner');
 if(legacyBanner){
  const hasLowPower=!!(notificationAuto?.enabled||screenshotWatch?.enabled||voiceAssistant?.isDefaultAssistant);
  const hasLegacy=!!(automatic?.enabled||channels?.ocr?.enabled);
  legacyBanner.hidden=!(hasLowPower&&hasLegacy);
 }
 for(const toggle of document.querySelectorAll('[data-channel]')){
  const key=toggle.dataset.channel,state=channels[key]||{enabled:false,permitted:false};
  const busy=settingsPending?.key===key;
  toggle.setAttribute('aria-checked',String(!!state.enabled));
  if(busy)toggle.setAttribute('aria-busy','true');else toggle.removeAttribute('aria-busy');
  let label=state.enabled?'已开启':key==='ocr'&&state.permitted?'已暂停':'已关闭';
  if(state.enabled&&!state.permitted)label='等待授权';
  else if(state.enabled&&state.permitted)label=key==='ocr'?(captureHealth.shakeMessage||'正在启动摇动监听'):key==='sms'?'等待交易短信':state.connected?'已连接':'等待连接';
  if(busy)label=settingsPending.label;
  const detail=!state.enabled&&state.permitted?(key==='ocr'?'点此撤销授权':'系统仍授权'):key==='ocr'?(state.enabled?'检查后台设置':'截图识别'):key==='sms'?'银行交易短信':'交易通知';
  const copy=toggle.dataset.channel==='ocr'?document.querySelector('[data-channel-info=ocr]'):toggle.parentElement.querySelector('.setting-copy');
  copy.querySelector('.permission').textContent=`${label} · ${detail}`;
  copy.setAttribute('aria-label',`${toggle.getAttribute('aria-label')}，${label}，${detail}`);
 }
 drawVisionAi();
 drawVersionUpdateEntry();
}

function drawVersionUpdateEntry(){
 const entry=$('version-update-entry');
 let info=null;
 try{if(native?.updateInfo)info=JSON.parse(native.updateInfo())}catch(_){info=null}
 if(info?.ok===false)info=null;
 const enabled=info?.online===true&&info.qa!==true;
 entry.hidden=!info?.version;
 entry.disabled=!enabled||typeof native?.updateEntry!=='function';
 const stateEl=$('version-update-state');
 if(stateEl)stateEl.textContent=info?.version?`${info.version}${entry.disabled?' · 更新关闭':''}`:'';
 entry.onclick=entry.disabled?null:()=>native.updateEntry();
}
function formatTokens(n){
 const value=Math.max(0,Number(n||0));
 if(value>=1000000)return (value/1000000).toFixed(2).replace(/\.00$/,'')+'M';
 if(value>=10000)return (value/1000).toFixed(1).replace(/\.0$/,'')+'k';
 return value.toLocaleString();
}
function drawTokenDashboard(usage){
 const kpis=$('ai-token-kpis'),split=$('ai-token-split'),chart=$('ai-token-chart'),features=$('ai-token-features'),foot=$('ai-token-foot'),resetBtn=$('ai-token-reset');
 if(!kpis)return;
 const u=usage||{};
 const today=u.today||{tokens:0,requests:0,prompt:0,completion:0};
 const month=u.month||{tokens:0,requests:0,prompt:0,completion:0};
 const total=u.total||{tokens:0,requests:0,prompt:0,completion:0};
 const vision=u.vision||{tokens:0,requests:0};
 const assistant=u.assistant||{tokens:0,requests:0};
 const recent=Array.isArray(u.recentDays)?u.recentDays:[];
 const last=u.last||{};
 if(resetBtn)resetBtn.disabled=!total.tokens&&!total.requests;

 kpis.innerHTML=[
  ['今日消耗',today.tokens,today.requests,true],
  ['本月消耗',month.tokens,month.requests,false],
  ['累计消耗',total.tokens,total.requests,false],
 ].map(([label,tokens,reqs,accent])=>`<div class="ai-kpi-tile${accent?' is-accent':''}">
  <span>${label}</span>
  <b>${formatTokens(tokens)}</b>
  <small>${reqs} 次调用</small>
 </div>`).join('');

 const promptSum=Math.max(0,Number(total.prompt||0));
 const compSum=Math.max(0,Number(total.completion||0));
 const ioTotal=promptSum+compSum;
 const promptPct=ioTotal?Math.round(promptSum/ioTotal*100):50;
 const compPct=ioTotal?100-promptPct:50;
 split.innerHTML=`<div class="ai-split-labels">
   <span><i class="ai-dot-in"></i>输入 Prompt <b>${formatTokens(promptSum)}</b>${ioTotal?` (${promptPct}%)`:''}</span>
   <span><i class="ai-dot-out"></i>输出 Completion <b>${formatTokens(compSum)}</b>${ioTotal?` (${compPct}%)`:''}</span>
  </div>
  <div class="ai-split-bar" aria-hidden="true"><span class="is-in" style="width:${ioTotal?promptPct:0}%"></span><span class="is-out" style="width:${ioTotal?compPct:0}%"></span></div>`;

 const peak=recent.reduce((max,d)=>Math.max(max,Number(d.total||0)),0);
 chart.innerHTML=recent.length?`<div class="ai-chart-head"><span>近 7 天趋势</span><small>${peak?`峰值 ${formatTokens(peak)}`:'暂无波动'}</small></div>
  <div class="ai-chart-bars">${recent.map(d=>{
   const val=Number(d.total||0);
   const h=peak?Math.max(val?12:0,Math.round(val/peak*100)):0;
   const isPeak=peak>0&&val===peak;
   return `<div class="ai-chart-col${isPeak?' is-peak':''}${val?'':' is-empty'}">
    <div class="ai-chart-track"><i style="--bar-h:${h}%"></i></div>
    <span>${escapeText(d.label||'')}</span>
   </div>`;
  }).join('')}</div>`:'';

 features.innerHTML=`<div class="ai-feature-chip"><span><i class="fa-regular fa-image" aria-hidden="true"></i> 视觉识别</span><b>${formatTokens(vision.tokens)}</b><small>${vision.requests} 次</small></div>
  <div class="ai-feature-chip"><span><i class="fa-solid fa-comments" aria-hidden="true"></i> 账本助手</span><b>${formatTokens(assistant.tokens)}</b><small>${assistant.requests} 次</small></div>`;

 if(typeof LedgerFeatures!=='undefined')LedgerFeatures.renderTokenExtras(u);
 if(last.total>0&&last.at>0){
  const featName=last.feature==='assistant'?'账本助手':'视觉识别';
  const timeText=localTime(last.at).replace('T',' ').slice(5,16);
  const estTag=last.estimated?'（估算）':'';
  const modelsText=(u.models||[]).slice(0,2).map(m=>`${escapeText(m.model)} ${formatTokens(m.total)}`).join(' · ');
  foot.innerHTML=`最近调用：${timeText} · ${featName} · <b>+${formatTokens(last.total)}</b> tokens${estTag}${modelsText?`<br>常用模型：${modelsText}`:''}${u.hasEstimated?'<br>注：未返回 usage 的接口按字符数本地估算。':''}`;
 }else{
  foot.textContent='暂无调用记录，启用 AI 视觉识别或使用账本助手后会自动统计。';
 }
}
let assistantConfigCache=null;
function syncAssistantFormControls(){
 const toggle=$('asst-enabled'),chat=$('asst-chat-consent'),summary=$('asst-summary-consent'),box=$('ai-assistant-config');
 if(!toggle||!chat||!summary)return;
 const asstEnabled=toggle.getAttribute('aria-checked')==='true';
 const baseUrl=($('vision-ai-base-url')?.value||'').trim();
 const model=($('vision-ai-model')?.value||'').trim();
 const hasKey=(!!visionAi?.hasApiKey&&!visionAi?.keyBroken)||Boolean(($('vision-ai-api-key')?.value||'').trim());
 const hasService=Boolean(baseUrl&&model&&hasKey);
 if(box)box.classList.toggle('is-disabled',!asstEnabled);
 chat.disabled=!asstEnabled||(!hasService&&!chat.checked);
 if(!asstEnabled||!chat.checked){
  summary.disabled=true;
  if(!chat.checked)summary.checked=false;
 }else{
  summary.disabled=false;
 }
 const saved=assistantConfigCache||{};
 const testBtn=$('asst-test'),probeBtn=$('asst-probe');
 if(testBtn)testBtn.disabled=!asstEnabled||!saved.canUseChatModel;
 if(probeBtn)probeBtn.disabled=!asstEnabled||!saved.canUseChatModel||!saved.canSendSummary;
}
function drawAssistantInAiCenter(resetForm){
 let asst=null;
 try{if(native?.assistantSnapshot)asst=JSON.parse(native.assistantSnapshot())}catch(_){asst=null}
 assistantConfigCache=asst;
 const toggle=$('asst-enabled'),chat=$('asst-chat-consent'),summary=$('asst-summary-consent'),disclosure=$('asst-disclosure'),resultEl=$('asst-test-result');
 if(disclosure){
  const historyLimit=Number.isInteger(asst?.historyLimit)?asst.historyLimit:6;
  disclosure.textContent=`开启账本数据授权后，模型可根据你的问题自主调用只读查账工具（汇总、排行、对比、趋势、明细、分析与账户余额），发送财务数字、分类、商用商户名与最近 ${historyLimit} 轮对话上下文用于综合分析；真人姓名/个人转账对象以及手机号、身份证号、银行卡号、邮箱与长订单号会在本机自动脱敏。`;
 }
 if(resetForm&&toggle&&chat&&summary){
  toggle.setAttribute('aria-checked',String(asst?!!asst.assistantEnabled:true));
  chat.checked=!!asst?.chatConsent;
  summary.checked=!!(asst?.chatConsent&&asst?.summaryConsent);
 }
 if(resultEl){
  if(asst?.testing){resultEl.hidden=false;resultEl.classList.remove('is-error');resultEl.textContent='正在测试账本助手…'}
  else if(asst?.testResult){resultEl.hidden=false;resultEl.classList.remove('is-error');resultEl.textContent=asst.testResult}
  else if(!resultEl.dataset.sticky){resultEl.hidden=true;resultEl.textContent=''}
 }
 syncAssistantFormControls();
}
function invalidateAssistantConsentOnServiceEdit(){
 const chat=$('asst-chat-consent'),summary=$('asst-summary-consent'),resultEl=$('asst-test-result');
 if(chat&&(chat.checked||summary?.checked)){
  chat.checked=false;
  if(summary)summary.checked=false;
  if(resultEl){
   resultEl.hidden=false;
   resultEl.classList.remove('is-error');
   resultEl.dataset.sticky='1';
   resultEl.textContent='服务配置已变更，请核对后重新勾选账本助手授权再保存';
  }
 }
 syncAssistantFormControls();
}
function drawVisionAi(){
 const vision=visionAi||{},providers=vision.providers||[],providerSelect=$('vision-ai-provider');
 const prevProvider=providerSelect.value;
 providerSelect.innerHTML=providers.map(p=>`<option value="${escapeText(p.id)}">${escapeText(p.label)}</option>`).join('');
 $('vision-ai-retries').innerHTML=[0,1,2,3].map(n=>`<option value="${n}">${n} 次</option>`).join('');
 // 表单字段仅在首次打开或保存成功后从已存配置回填，避免后台刷新覆盖用户未保存输入与已粘贴的 Key。
 const resetForm=!visionFormLoaded;
 if(resetForm){
  visionFormLoaded=true;
  providerSelect.value=providers.some(p=>p.id===vision.provider)?vision.provider:(providers[0]?.id||'custom');
  $('vision-ai-retries').value=String(vision.retries??1);
  $('vision-ai-toggle').setAttribute('aria-checked',String(!!vision.enabled));
  const visionEnabled=vision.visionEnabled!==false;
  $('vision-ai-capability').setAttribute('aria-checked',String(visionEnabled));
  $('vision-ai-consent').checked=!!vision.consent;
  $('vision-ai-base-url').value=vision.baseUrl||'';
  $('vision-ai-model').value=vision.model||'';
 }else{
  providerSelect.value=providers.some(p=>p.id===prevProvider)?prevProvider:(providers[0]?.id||'custom');
 }
 const keyBroken=!!vision.keyBroken;
 $('vision-ai-api-key').placeholder=keyBroken?'Key 已失效，请重新填写':(vision.hasApiKey?'已保存，留空表示不修改':'请填写或粘贴 API Key');
 const noteEl=$('vision-ai-note');
 if(vision.testing)noteEl.textContent='正在测试连接…';
 else if(vision.modelsFetching)noteEl.textContent='正在获取模型列表…';
 else if(vision.testResult)noteEl.textContent=vision.testResult;
 else if(vision.modelsError)noteEl.textContent=vision.modelsError;
 else if(keyBroken)noteEl.textContent='保存的 Key 已无法读取，请重新填写并保存';
 else if(!noteEl.dataset.sticky)noteEl.textContent='';
 const fetchBtn=$('vision-ai-fetch-models'),pickBtn=$('vision-ai-pick-model'),dataList=$('vision-ai-model-list'),chips=$('vision-ai-model-chips'),modelsStatus=$('vision-ai-models-status');
 const list=Array.isArray(vision.models)?vision.models:[];
 if(fetchBtn){fetchBtn.disabled=!!vision.modelsFetching;fetchBtn.textContent=vision.modelsFetching?'获取中…':'获取模型'}
 if(dataList)dataList.innerHTML=list.map(m=>`<option value="${escapeText(m)}"></option>`).join('');
 if(pickBtn){pickBtn.hidden=list.length===0;pickBtn.textContent=`选择 (${list.length})`}
 if(modelsStatus){
  if(vision.modelsFetching){modelsStatus.hidden=false;modelsStatus.classList.remove('is-error');modelsStatus.textContent='正在向服务商请求模型列表…'}
  else if(vision.modelsError){modelsStatus.hidden=false;modelsStatus.classList.add('is-error');modelsStatus.textContent=vision.modelsError}
  else if(list.length>0){modelsStatus.hidden=false;modelsStatus.classList.remove('is-error');modelsStatus.textContent=`已获取 ${list.length} 个模型，点击「选择 (${list.length})」快速填入`}
  else if(!modelsStatus.dataset.sticky){modelsStatus.hidden=true;modelsStatus.textContent=''}
 }
 if(chips){
  if(list.length===0){chips.hidden=true;chips.innerHTML=''}
  else{
   const cur=$('vision-ai-model')?.value||vision.model||'';
   chips.innerHTML=list.map(m=>`<button type="button" class="ai-model-chip${m===cur?' is-selected':''}" data-pick-model="${escapeText(m)}">${escapeText(m)}</button>`).join('');
   chips.querySelectorAll('[data-pick-model]').forEach(btn=>btn.onclick=()=>{
    if($('vision-ai-model'))$('vision-ai-model').value=btn.dataset.pickModel;
    chips.hidden=true;
    syncAssistantFormControls();
    notify(`已选择模型：${btn.dataset.pickModel}`);
   });
  }
 }
 const statusPill=$('vision-ai-status-pill');
 if(statusPill){
  const active=!!vision.enabled&&!keyBroken;
  statusPill.classList.toggle('is-active',active);
  statusPill.textContent=keyBroken?'Key 已失效':(active?(vision.model?`已启用 · ${vision.model}`:'已启用'):'未开启');
 }
 drawTokenDashboard(vision.tokenUsage);
 drawAssistantInAiCenter(resetForm);
 // 设置页入口若存在状态节点则同步更新，否则静默跳过。
 const todayTokens=Number(vision.tokenUsage?.today?.tokens||0);
 const entryState=$('vision-ai-entry-state');
 if(entryState)entryState.textContent=keyBroken?'需重新填写 Key':(vision.enabled?(todayTokens>0?`已开启 · 今日 ${formatTokens(todayTokens)}`:'已开启'):'未开启');
}
function unnamedMerchantLabels(profiles){
 const groups=new Map(),labels=new Map();
 for(const p of profiles){
  if(!p.keyOnly)continue;
  const short=p.key.slice(0,4)+'…'+p.key.slice(-4);
  if(!groups.has(short))groups.set(short,new Set());
  groups.get(short).add(p.key);
 }
 // 首尾相同的短键按完整键稳定编号，避免随列表排序互换。
 for(const [short,keys] of groups){
  const width=String(keys.size).length;
  [...keys].sort().forEach((key,i)=>{
   const suffix=keys.size>1?`-${String(i+1).padStart(width,'0')}`:'';
   labels.set(key,`无名商户 ${short}${suffix}`);
  });
 }
 return labels;
}
let merchantSearchQuery='',merchantFilter='all',merchantExpandedId='',merchantControlsBound=false;
function merchantProfileId(p){return `${p.direction}:${p.key}`}
function merchantModeKind(p){return p.mode==='FORGET'?'forget':p.source==='BRAND'?'brand':p.mode==='SET'?'set':'auto'}
function merchantRow(p,labels,expanded){
 const type=p.direction==='INCOME'?'income':'expense';
 const modeKind=merchantModeKind(p);
 const mode=p.mode==='FORGET'?'已忘记':p.source==='BRAND'?'品牌 · '+escapeText(p.brandName):p.mode==='SET'?'手选':'自动';
 const current=p.path||p.category;
 const currentText=current?categoryLabel(current,p.direction):'';
 const name=p.keyOnly?labels.get(p.key):p.name;
 const sceneCount=MerchantScenes.count(p);
 const id=merchantProfileId(p);
 const head=`<article class="merchant-profile${p.keyOnly?' merchant-key-only':''}${expanded?' is-open':''}" data-profile-key="${escapeText(p.key)}" data-profile-direction="${escapeText(p.direction)}" data-profile-id="${escapeText(id)}">
  <button type="button" class="mp-summary" aria-expanded="${expanded}">
   <span class="mp-dir is-${type}" aria-hidden="true">${type==='income'?'收':'支'}</span>
   <div class="merchant-profile-copy">
    <b>${escapeText(name)}</b>
    <span class="mp-meta-line">
     <span class="sr-only">${type==='income'?'收入':'支出'} · </span>
     ${currentText?`<em class="mp-cat-pill">${escapeText(currentText)}</em>`:'<em class="mp-cat-pill is-empty">未设默认分类</em>'}
     <em class="mp-mode-pill is-${modeKind}">${mode}</em>
     ${sceneCount?`<em class="mp-mode-pill">${sceneCount} 个场景</em>`:''}
    </span>
   </div>
   <i class="fa-solid fa-chevron-down mp-chevron" aria-hidden="true"></i>
  </button>`;
 const end='<div class="merchant-detail" aria-live="polite"></div></div></article>';
 if(p.keyOnly){
  return `${head}<div class="mp-panel">
   <p class="mp-panel-hint">此记录仅保留了匿名商户键，可直接清除该偏好。</p>
   <div class="merchant-tools mp-action-grid"><button type="button" data-action="FORGET"><i class="fa-regular fa-trash-can" aria-hidden="true"></i> 忘记</button></div>${end}`;
 }
 const relation=p.brandKey
  ?`<button type="button" data-action="UNLINK"><i class="fa-solid fa-link-slash" aria-hidden="true"></i> 解除 · ${escapeText(p.brandName)}</button>`
  :`<button type="button" data-action="LINK" ${p.mode==='FORGET'?'disabled':''}><i class="fa-solid fa-link" aria-hidden="true"></i> 关联品牌</button>`;
 const options=merchantCategoryOptions(p.direction,current);
 return `${head}
  <div class="mp-panel">
   <div class="mp-section-label">默认分类（${type==='income'?'收入':'支出'}）</div>
   <div class="merchant-tools mp-cat-row"><select aria-label="默认分类"><option value="">选择分类</option>${options}</select><button type="button" class="mp-save-btn" data-action="SET">设为默认</button></div>
   ${MerchantScenes.panel(p)}
   <div class="merchant-tools mp-action-grid">
    <button type="button" data-action="RECORDS"><i class="fa-solid fa-receipt" aria-hidden="true"></i> 关联账单</button>
    ${relation}
    <button type="button" data-action="AUTO" ${p.mode==='FORGET'?'disabled':''}><i class="fa-solid fa-rotate-left" aria-hidden="true"></i> 恢复自动</button>
    <button type="button" data-action="FORGET"><i class="fa-regular fa-trash-can" aria-hidden="true"></i> 忘记</button>
   </div>${end}`;
}
function merchantCategoryOptions(direction,current){
 const type=direction==='INCOME'?'income':'expense';
 const paths=categoryGroups(type).flatMap(group=>[group.name,...group.children.map(child=>categoryValue(group.name,child))]);
 return paths.map(path=>`<option value="${escapeText(path)}" ${current===path?'selected':''}>${escapeText(categoryLabel(path,direction))}</option>`).join('');
}
function showMerchantRecords(detail,data,loadMore){
 const sources={OCR:'截图识别',IMAGE:'图片识别',SMS:'短信',MANUAL:'手记',NOTIFICATION:'通知'};
 const kinds={CSV:'CSV 导入',ZIP:'ZIP 恢复',MERGE:'合并',MIGRATION:'迁账',LEGACY:'旧账',LOCAL:'本地'};
 detail.querySelector('.mp-load-more')?.remove();
 let list=detail.querySelector('.mp-records-list');
 if(!list){list=document.createElement('div');list.className='mp-records-list';detail.append(list)}
 for(const record of data.records){
  const item=document.createElement('div');
  item.className='mp-record-item';
  const amount=record.amountCents==null?'待确认':'¥'+(Number(record.amountCents)/100).toFixed(2);
  const dateText=new Date(Number(record.occurredAt)).toLocaleDateString();
  const srcText=sources[record.originalSource]||record.originalSource;
  const kindText=kinds[record.writeKind]||record.writeKind;
  item.innerHTML=`<div class="mp-record-main"><b>${escapeText(record.category||'未分类')}</b><small>${escapeText(dateText)} · ${escapeText(srcText)} · ${escapeText(kindText)}</small></div><strong class="mp-record-amount">${escapeText(amount)}</strong>`;
  list.append(item);
 }
 if(!list.children.length){detail.textContent='暂无关联账单';return}
 if(data.nextCursor){
  const more=document.createElement('button');
  more.type='button';more.className='mp-load-more';more.textContent='加载更多账单';
  more.onclick=()=>loadMore(data.nextCursor);detail.append(more);
 }
}
function manageMerchant(row,p){
 const detail=row.querySelector('.merchant-detail');
 const summaryBtn=row.querySelector('.mp-summary');
 const id=merchantProfileId(p);
 const setExpanded=open=>{
  row.classList.toggle('is-open',open);
  if(summaryBtn)summaryBtn.setAttribute('aria-expanded',String(open));
  if(open)merchantExpandedId=id;
  else if(merchantExpandedId===id)merchantExpandedId='';
 };
 if(summaryBtn){
  summaryBtn.onclick=()=>{
   const next=!row.classList.contains('is-open');
   if(next){
    row.parentElement?.querySelectorAll('.merchant-profile.is-open').forEach(other=>{
     if(other!==row){
      other.classList.remove('is-open');
      other.querySelector('.mp-summary')?.setAttribute('aria-expanded','false');
     }
    });
   }
   setExpanded(next);
  };
 }
 const expectedRev=merchantRev;
 MerchantScenes.bind(row,p,expectedRev);
 let pending;
 function submit(action,extra={}){
  if(!native?.merchantAction){notify('请在 Android 应用中管理');return}
  const payload={action,key:p.key,direction:p.direction,expectedRev,...extra};
  const body=JSON.stringify(payload);
  if(pending?.body!==body)pending={body,opId:Array.from(crypto.getRandomValues(new Uint8Array(16)),byte=>byte.toString(16).padStart(2,'0')).join('')};
  try{
   const result=JSON.parse(native.merchantAction(JSON.stringify({...payload,opId:pending.opId})));
   if(!result.ok){notify(result.error||'操作失败，请重新打开');refresh();return}
   pending=null;
   if(action==='RECORDS')showMerchantRecords(detail,result.data,cursor=>submit(action,{cursor}));
   else{refresh();drawMerchantProfiles()}
  }catch(_){notify('操作失败，请重试')}
 }
 function confirmChange(message,label,apply){
  setExpanded(true);
  detail.innerHTML=`<p class="mp-confirm-msg">${escapeText(message)}</p><div class="mp-confirm-actions"><button type="button" class="mp-confirm-cancel">取消</button><button type="button" class="mp-confirm-ok">${label}</button></div>`;
  const [cancel,confirm]=detail.querySelectorAll('button');
  cancel.onclick=()=>detail.replaceChildren();confirm.onclick=apply;
 }
 row.querySelectorAll('[data-action]').forEach(button=>button.onclick=()=>{
  setExpanded(true);
  const action=button.dataset.action;
  detail.replaceChildren();
  const side=p.direction==='INCOME'?'收入':'支出';
  if(action==='LINK'){
   const candidates=merchantProfiles.filter(b=>!b.keyOnly&&b.key!==p.key&&b.direction===p.direction&&b.mode==='SET'&&b.path&&!b.brandKey);
   if(!candidates.length){detail.textContent='请先为同方向的品牌设置默认分类';return}
   const select=document.createElement('select');
   select.setAttribute('aria-label','选择品牌');
   select.add(new Option('选择要关联的品牌',''));
   for(const b of candidates)select.add(new Option(`${b.name} · ${b.path}`,b.key));
   detail.append(select);
   select.onchange=()=>{
    const b=candidates.find(item=>item.key===select.value);
    if(b)confirmChange(`将${p.name}关联到${b.name}？仅影响今后的${side}分类，门店手选优先，否则沿用品牌默认分类（当前为${b.path}）。`,
     '确认关联',()=>submit(action,{brandKey:b.key,confirmed:true}));
   };
   return;
  }
  if(action==='UNLINK')return confirmChange(`解除${p.name}与${p.brandName}的关联？今后的${side}分类将由门店独立决定。`,
   '确认解除',()=>submit(action,{brandKey:p.brandKey,confirmed:true}));
  if(action==='FORGET'){
   const name=row.querySelector('.merchant-profile-copy b').textContent;
   return confirmChange(`忘记「${name}」的${side}偏好？${MerchantScenes.count(p)?'该方向的场景规则也会全部删除。':''}历史账单不会恢复此偏好。可在知识库重新设置默认分类。`,'确认忘记',()=>submit(action,{confirmed:true}));
  }
  if(action==='SET'){
   const path=row.querySelector('select').value;
   if(!path){notify('请先选择分类');return}
   return submit(action,{path});
  }
  submit(action);
 });
}
function bindMerchantControls(){
 if(merchantControlsBound)return;
 merchantControlsBound=true;
 const search=$('merchant-profiles-search'),clear=$('merchant-profiles-search-clear'),filters=$('merchant-profiles-filters');
 if(search){
  search.oninput=()=>{
   merchantSearchQuery=search.value.trim();
   if(clear)clear.hidden=!merchantSearchQuery;
   drawMerchantProfiles();
  };
 }
 if(clear){
  clear.onclick=()=>{
   merchantSearchQuery='';
   if(search){search.value='';search.focus()}
   clear.hidden=true;
   drawMerchantProfiles();
  };
 }
 if(filters){
  filters.querySelectorAll('[data-mp-filter]').forEach(btn=>{
   btn.onclick=()=>{
    const next=btn.dataset.mpFilter||'all';
    if(next===merchantFilter)return;
    merchantFilter=next;
    drawMerchantProfiles();
   };
  });
 }
}
function drawMerchantProfiles(){
 bindMerchantControls();
 const list=$('merchant-profiles-list');
 const labels=unnamedMerchantLabels(merchantProfiles);
 const total=merchantProfiles.length;
 const setCount=merchantProfiles.filter(p=>merchantModeKind(p)==='set').length;
 const brandCount=merchantProfiles.filter(p=>merchantModeKind(p)==='brand').length;
 const autoCount=merchantProfiles.filter(p=>merchantModeKind(p)==='auto').length;
 const statsEl=$('merchant-profiles-stats');
 if(statsEl){
  const pills=[`<span class="mp-stat-pill is-total">共 ${total} 个商户</span>`];
  if(setCount)pills.push(`<span class="mp-stat-pill">手选 ${setCount}</span>`);
  if(brandCount)pills.push(`<span class="mp-stat-pill">品牌 ${brandCount}</span>`);
  if(autoCount)pills.push(`<span class="mp-stat-pill">自动 ${autoCount}</span>`);
  statsEl.innerHTML=pills.join('');
 }
 const filters=$('merchant-profiles-filters');
 if(filters){
  filters.querySelectorAll('[data-mp-filter]').forEach(btn=>btn.setAttribute('aria-pressed',String(btn.dataset.mpFilter===merchantFilter)));
 }
 const query=merchantSearchQuery.toLowerCase();
 const filtered=merchantProfiles.filter(p=>{
  const modeKind=merchantModeKind(p);
  if(merchantFilter==='expense'&&p.direction!=='EXPENSE')return false;
  if(merchantFilter==='income'&&p.direction!=='INCOME')return false;
  if(['set','auto','brand','forget'].includes(merchantFilter)&&modeKind!==merchantFilter)return false;
  if(!query)return true;
  const name=(p.keyOnly?labels.get(p.key):p.name)||'';
  const cat=p.path||p.category||'';
  const catLabel=cat?categoryLabel(cat,p.direction):'';
  const brand=p.brandName||'';
  return `${name} ${cat} ${catLabel} ${brand}`.toLowerCase().includes(query)||MerchantScenes.matches(p,query);
 });
 const emptyMsg=!total?'还没有商户档案。':(query||merchantFilter!=='all'?'没有符合筛选条件的商户档案。':'还没有商户档案。');
 list.innerHTML=filtered.length?filtered.map(p=>merchantRow(p,labels,merchantProfileId(p)===merchantExpandedId)).join(''):`<p class="merchant-profiles-empty">${emptyMsg}</p>`;
 const mpState=$('merchant-profiles-entry-state');
 if(mpState)mpState.textContent=total?total+' 个':'';
 $('merchant-profiles-note').textContent='';
 list.querySelectorAll('.merchant-profile').forEach((row,index)=>manageMerchant(row,filtered[index]));
 // 知识库丢失或不完整时，按已有账单重新补齐：只补没有档案的商户，已有档案不动。
 $('merchant-profiles-rebuild').onclick=()=>{
  if(!native?.rebuildMerchantProfiles){notify('请在 Android 应用中重建');return}
 // 确认框复用同一个 sheet，先归位卡片，确保关闭动画期间刷新仍能找到商户列表。
  if(settingsPanels.has('merchant-profiles'))restoreSettingsPanels();
  showSheet('重新分析历史账单？','<p class="sheet-copy">会扫描已有账单，为还没建档的商户补上分类。已有档案不会被覆盖，账单本身也不会改动。</p><div class="sheet-actions"><button type="button" id="merchant-profiles-rebuild-cancel">取消</button><button type="button" class="primary" id="merchant-profiles-rebuild-confirm">开始分析</button></div>',{panel:true,subtitle:'商户知识库'});
  $('merchant-profiles-rebuild-cancel').onclick=()=>openMerchantProfiles();
  $('merchant-profiles-rebuild-confirm').onclick=()=>{
   let result;
   try{result=JSON.parse(native.rebuildMerchantProfiles())}
   catch(_){notify('重新分析失败，请重试');openMerchantProfiles();return}
   if(!result?.ok){notify(result?.error||'重新分析失败');openMerchantProfiles();return}
   notify(result.added>0?`已补充 ${result.added} 个商户档案`:'没有需要补充的商户');
   refresh();openMerchantProfiles();
  };
 };
}
function openMerchantProfiles(){
 drawMerchantProfiles();
 openSettingsPanel('merchant-profiles','商户知识库','记住商户所属分类，下次自动带入');
}
function migratedMerchantRow(row,index){
 const titleId=`migrated-merchant-${index}`;
 const direction=row.direction==='INCOME'?'收入':'支出';
 const heading=`<h3 id="${titleId}">${escapeText(row.name)}</h3><p>${direction} · ${row.count} 笔</p>`;
 const categoryText=category=>`${escapeText(category.path)} · ${category.count} 笔${category.available?'':' · 分类不可用'}`;
 const categories=row.categories;
 let content;
 if(row.preserved){
  const history=categories.length?`<p>历史分类</p><ul class="migration-merchant-history">${categories.map(category=>`<li>${categoryText(category)}</li>`).join('')}</ul>`:'';
  content=`<p class="migration-merchant-result">已保留${row.preservedPath?' · '+escapeText(row.preservedPath):''}</p>${history}`;
 }else{
  const choices=row.multiple?`<fieldset><legend>选择历史分类</legend>${categories.map((category,i)=>
   `<label><input type="radio" name="${titleId}" value="${i}" ${category.available?'':'disabled'}><span>${categoryText(category)}</span></label>`).join('')}</fieldset>`:
   (categories.length?`<p>${categoryText(categories[0])}</p>`:'<p>暂无可用的历史分类</p>');
  content=`${choices}<div class="migration-merchant-actions"><button type="button" data-migration-confirm disabled>确认保存</button>
   <button type="button" data-migration-ignore>忽略</button></div><p class="migration-merchant-result" role="status"></p>`;
 }
 return `<article class="migration-merchant-row" aria-labelledby="${titleId}">${heading}${content}</article>`;
}
function validMigratedMerchant(row){
 const isCount=count=>Number.isSafeInteger(count)&&count>0;
 return row&&/^[a-f0-9]{64}$/.test(row.key)&&typeof row.name==='string'&&row.name.trim()&&
  ['EXPENSE','INCOME'].includes(row.direction)&&isCount(row.count)&&typeof row.preserved==='boolean'&&
  Array.isArray(row.categories)&&row.multiple===(row.categories.length>1)&&row.categories.every(category=>
   category&&typeof category.path==='string'&&category.path&&isCount(category.count)&&typeof category.available==='boolean');
}
function openMigratedMerchants(){
 const title='从迁入旧账恢复商户分类';
 const returnToProfiles=()=>{openMerchantProfiles();$('merchant-migration-entry').focus()};
 restoreSettingsPanels();
 showSheet(title,`<div class="migration-merchants">
  <div class="migration-merchant-toolbar"><button type="button" id="merchant-migration-back">返回商户知识库</button>
  <button type="button" id="merchant-migration-refresh" hidden>重新读取</button></div>
  <p class="sheet-copy">核对迁入账单的历史分类。保存后用于同一商户、同一收支方向的后续识别，已有偏好会保留。</p>
  <p id="merchant-migration-status" role="status"></p><div id="merchant-migration-rows"></div></div>`,{panel:true,full:true});
 $('sheet')._categoryBack=returnToProfiles;
 $('merchant-migration-back').onclick=returnToProfiles;
 $('merchant-migration-back').focus();
 const status=$('merchant-migration-status'),list=$('merchant-migration-rows'),reload=$('merchant-migration-refresh');
 if(typeof native?.migrationMerchantCandidates!=='function'||typeof native?.merchantAction!=='function'){
  status.textContent='当前版本暂不支持从迁入旧账恢复商户分类。';return;
 }
 reload.hidden=false;
 const pending=new Map();
 function readCandidates(){
  list.replaceChildren();status.textContent='';
  let result;
  try{result=backupEventData(native.migrationMerchantCandidates())}catch(_){/* 允许重新读取。 */}
  if(result?.ok!==true||typeof result.rev!=='string'||!result.rev||!Array.isArray(result.rows)||!result.rows.every(validMigratedMerchant)){
   status.textContent=typeof result?.error==='string'?result.error:'暂时无法读取迁入商户，请重试。';return;
  }
  let revision=result.rev;
  if(!result.rows.length){status.textContent='暂无可核对的迁入商户。';return}
  list.innerHTML=result.rows.map(migratedMerchantRow).join('');
  list.querySelectorAll('article').forEach((card,index)=>{
   const row=result.rows[index];
   const rowKey=`${row.direction}:${row.key}`;
   if(row.preserved){pending.delete(rowKey);return}
   const confirm=card.querySelector('[data-migration-confirm]');
   const ignore=card.querySelector('[data-migration-ignore]');
   const feedback=card.querySelector('[role="status"]');
   const choices=card.querySelectorAll('input');
   let selected=row.multiple?null:row.categories[0];
   // 保留未收到回执的完整请求，重试时仍由原生按操作号判定是否已经应用。
   if(pending.has(rowKey)){
    const path=pending.get(rowKey).path;
    selected=row.categories.find(category=>category.path===path);
    choices.forEach((choice,i)=>{choice.checked=row.categories[i]===selected;choice.disabled=true});
    feedback.textContent='未确认保存结果，可重试。';
   }
   confirm.disabled=!pending.has(rowKey)&&!selected?.available;
   choices.forEach(choice=>choice.onchange=()=>{
    selected=row.categories[Number(choice.value)];
    confirm.disabled=!selected.available;
   });
   ignore.onclick=()=>{
    const next=card.nextElementSibling,previous=card.previousElementSibling;
    card.remove();
    if(!list.children.length)status.textContent='本次核对没有剩余候选。';
    (next?.querySelector('button:not(:disabled)')||previous?.querySelector('button:not(:disabled)')||reload).focus();
   };
   confirm.onclick=()=>{
    let payload=pending.get(rowKey);
    if(!payload){
     if(!selected?.available)return;
     const opId=Array.from(crypto.getRandomValues(new Uint8Array(16)),byte=>byte.toString(16).padStart(2,'0')).join('');
     payload={action:'RESTORE_MIGRATED',key:row.key,direction:row.direction,expectedRev:revision,path:selected.path,confirmed:true,opId};
     pending.set(rowKey,payload);
    }
    let reply;
    try{reply=backupEventData(native.merchantAction(JSON.stringify(payload)))}catch(_){/* 可用同一操作号重试。 */}
    if(reply?.ok!==true||typeof reply.rev!=='string'||!reply.rev){
     if(reply?.ok===false){
      pending.delete(rowKey);
      choices.forEach((choice,i)=>{choice.disabled=!row.categories[i].available});
      confirm.disabled=!selected?.available;
      feedback.textContent=(typeof reply.error==='string'?reply.error+'。':'保存失败。')+'可重新读取候选后再试。';
     }else{
      choices.forEach(choice=>{choice.disabled=true});
      feedback.textContent='未确认保存结果，可重试。';
     }
     return;
    }
    if(revision===payload.expectedRev)revision=reply.rev;
    pending.delete(rowKey);
    card.querySelector('fieldset')?.remove();
    confirm.parentElement.remove();
    feedback.textContent=`已恢复 · ${payload.path}`;
    feedback.tabIndex=-1;
    feedback.focus({preventScroll:true});
    refresh();
   };
  });
 }
 reload.onclick=readCandidates;
 readCandidates();
}
function drawChart(list,now=new Date(),aggregated=null){
 const [year,mo]=month.split('-').map(Number),days=new Date(year,mo,0).getDate(),current=localMonth(now.getTime());
 const eligible=list.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month&&Number.isSafeInteger(r.amountCents)&&r.amountCents>0&&['INCOME','EXPENSE'].includes(r.direction));
 // Current months stop at today, except explicitly dated future records. Past months use the full month.
 const lastDay=month<current?days:Math.max(month===current?now.getDate():1,...(aggregated?aggregated.map(r=>r.day):eligible.map(r=>new Date(r.occurredAt).getDate())));
 const mode=filter==='income'?'income':'expense',name=mode==='income'?'累计收入':'累计支出',values=Array(lastDay).fill(0);
 if(aggregated)aggregated.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[r.day-1]+=r.amount);else eligible.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[new Date(r.occurredAt).getDate()-1]+=statisticalAmount(r));
 let sum=0;const cumulative=[0,...values.map(v=>sum+=v)];
 // A simple sparkline: zero at the beginning, cumulative values with a little headroom.
 const max=Math.max(sum,100)*1.08,y=v=>54-v/max*46,points=cumulative.map((v,i)=>[i*250/lastDay,y(v)]),zero=y(0);
 const path=points.map(([x,y],i)=>`${i?'L':'M'}${x.toFixed(2)} ${y.toFixed(2)}`).join(' '),svg=document.querySelector('.chart svg');
 svg.querySelectorAll('path')[0].setAttribute('d',`${path} V${zero} H0Z`);svg.querySelectorAll('path')[1].setAttribute('d',path);
 svg.querySelector('g').innerHTML=[0,lastDay].map(d=>`<circle cx="${points[d][0]}" cy="${points[d][1]}" r="1.5"/>`).join('');
 svg.setAttribute('role','img');svg.setAttribute('aria-label',`${year}年${mo}月每日${name}，月初从零开始，截至${mo}月${lastDay}日，${name}${money(sum)}元。仅计入已确认账单。`);
 let caption=document.querySelector('.trend-caption');if(!caption){caption=document.createElement('button');caption.className='trend-caption';caption.type='button';document.querySelector('.chart').prepend(caption)}caption.textContent=`每日${name} · 查看明细`;caption.onclick=showTrendDetails;caption.setAttribute('aria-label',`查看每日${name}明细`);
 const buckets=Array(8).fill(0);values.forEach((v,i)=>buckets[Math.min(7,Math.floor(i/lastDay*8))]+=v);const peak=Math.max(1,...buckets);
 $('home-bars').innerHTML=buckets.map((v,i)=>`<i style="height:${v?Math.max(6,v/peak*51):3}px;--bar-index:${i}" aria-hidden="true"></i>`).join('');
 $('home-bars').setAttribute('aria-label',`${name}${money(sum)}元，按日期分为八段`);
 if(window.UiPolish?.animateBars)UiPolish.animateBars($('home-bars'),`${month}:${mode}:${buckets.join(',')}`);
 svg.dataset.endDay=lastDay;svg.dataset.endCents=sum;svg.dataset.maxCents=max;svg.dataset.dailyCents=JSON.stringify(cumulative);
}
function showTrendDetails(){
 const svg=document.querySelector('.chart svg'),last=Number(svg.dataset.endDay),[year,mo]=month.split('-').map(Number),list=monthRecords(),mode=filter==='income'?'income':'expense',label=mode==='income'?'收入':'支出';let cumulative=0;
 const rows=Array.from({length:last},(_,i)=>{const day=i+1,total=ledgerView?.summary?.days?ledgerView.summary.days.filter(r=>r.day===day&&r.direction===(mode==='income'?'INCOME':'EXPENSE')).reduce((s,r)=>s+r.amount,0):sums(list.filter(r=>new Date(r.occurredAt).getDate()===day))[mode];cumulative+=total;return `<tr><th scope="row">${mo}/${day}</th><td>${money(total)}</td><td>${money(cumulative)}</td></tr>`}).join('');
 showSheet(`${year}年${mo}月每日${label}`,`<div class="trend-curve">${svg.outerHTML}</div><p class="sheet-copy">仅计入已确认${label}账单。月初从 0 开始，逐日累加${label}金额；待确认及失败的识别不计入。</p><div class="trend-table-wrap"><table class="trend-table"><thead><tr><th scope="col">日期</th><th scope="col">当日${label}（元）</th><th scope="col">累计${label}（元）</th></tr></thead><tbody>${rows}</tbody></table></div>`);
}

function refresh(){
 if(!native){render();return true}
 try{
  const scope=listScope();
  const result=JSON.parse(native.snapshotFirst?native.snapshotFirst(month,query,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshotView?native.snapshotView(month,query,viewLimit,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshot());
  if(result.error||result.ok===false)throw Error(result.error);
  applyMigrationGate(result, !result.unchanged);
  if(result.unchanged)return false;
  // 已加载的历史不能因为一次无关的写入被丢掉：原实现要求 revision 一字不差，
  // 而 revision 是全局计数器（截一张图、切一次渠道都会变），于是随便一个事件
  // 就把 800 行打回 200 行，用户看到的就是「列表少了一截」。这里改成保留尾部，
  // revision 真变了再异步补页把它对齐。
  const fresh=result.records||[];
  const previousView=ledgerView,previousRevision=dataRevision;
  const keepTail=!!native.snapshotFirst&&loadedScope===scope&&fresh.length>0&&records.length>fresh.length;
  records=keepTail?[...fresh,...records.slice(fresh.length)]:fresh;
  viewKey=result.viewKey||'';dataRevision=result.dataRevision||'';loadedScope=scope;
  ledgerView=result.ledgerView||null;
  if(keepTail&&ledgerView){
   ledgerView.hasMore=previousView.hasMore;ledgerView.nextCursor=previousView.nextCursor;
   if(previousRevision&&previousRevision!==dataRevision)reconcileTail(records.length);
  }
  clearPending();
  recognitionTasks=result.recognitionTasks||[];channels=result.channels;accounts=result.accounts||[];bankOptions=result.bankOptions||[];customCategories=result.customCategories||{expense:[],income:[]};categoryTree=result.categoryTree||{expense:[],income:[]};categoryDisabled={expense:new Set((result.categoryDisabled||{}).expense||[]),income:new Set((result.categoryDisabled||{}).income||[])};categoryNames=result.categoryNames||{expense:{},income:{}};if(result.categoryMigration&&!categoryMigrationNotified){categoryMigrationNotified=true;notify(`分类已升级，共调整 ${result.categoryMigration.changed} 笔账单`)};automationRunning=!!result.automationRunning;automatic=result.automatic||{enabled:false,applications:[]};notificationAuto=result.notificationAuto||{enabled:false,permitted:false,connected:false};screenshotWatch=result.screenshotWatch||{enabled:false,permitted:false,partialOnly:false,observerAttached:false,scheduled:false};voiceAssistant=result.voiceAssistant||{isDefaultAssistant:false,connected:false};quickTileSupported=!!result.quickTileSupported;visionAi=result.visionAi||{};cloudBackup=result.cloudBackup||{};merchantProfiles=result.merchantProfiles||[];merchantRev=String(result.merchantRev||'');screenshotStorage=result.screenshotStorage||{};captureHealth=result.captureHealth||{enabled:false,ready:false};
  categoryIcons=result.categoryIcons||{expense:{},income:{}};categoryIconChoices=result.categoryIconChoices||[];
  MonthlyBudget.update(result.monthlyBudgetCents);
  if(typeof LedgerFeatures!=='undefined')LedgerFeatures.sync(result);
  showUndo(result.pendingDeletion);render();syncTaskEditor();syncRecordHistory();return true;
 }catch(_){notify('账本读取失败，请重试');return false}
}
// 续页只重建「变长的那一天」和新来的那些天：整张列表推倒重来要付 0.62ms/行
// （无障碍开着时更多），而一天通常只有几行。条件不满足就老实回退全量 render。
function appendTimeline(added){
 if(!added.length)return true;
 const entries=$('entries'),headers=[...entries.querySelectorAll('.day-header')],tail=headers[headers.length-1];
 if(!tail||query||ledgerTouchActive)return false;
 if(tail.nextElementSibling?.tagName!=='SECTION')return false;
 // 和 render() 用同一套可见性条件：状态、月份、收/支方向。少一条就会把不该出现的行塞进列表。
 const visible=added.filter(record=>(record.state==='POSTED'||record.state==='REVIEW')&&localMonth(record.occurredAt)===month&&(filter==='income'?record.direction==='INCOME':record.direction!=='INCOME'));
 if(!visible.length)return true;
 const groups=new Map();
 for(const record of visible){const key=localTime(record.occurredAt).slice(0,10);if(!groups.has(key))groups.set(key,[]);groups.get(key).push({record,time:record.occurredAt,id:record.id})}
 for(const [,items] of groups)items.sort((a,b)=>b.time-a.time||b.id-a.id);
 const tailKey=tail.dataset.day,keys=[...groups.keys()];
 // 新页的数据必须比尾部更旧；万一中间某天已经在列表里，说明顺序被打乱了，交回全量。
 if(keys.some(key=>key!==tailKey&&headers.some(header=>header.dataset.day===key)))return false;
 if(keys[0]>tailKey)return false;
 const fragment=document.createDocumentFragment();
 for(const [key,items] of groups){
  if(key===tailKey){
   const all=records.filter(record=>localTime(record.occurredAt).slice(0,10)===key&&(filter==='income'?record.direction==='INCOME':record.direction!=='INCOME'));
   const sorted=all.map(record=>({record,time:record.occurredAt,id:record.id})).sort((a,b)=>b.time-a.time||b.id-a.id);
   fragment.append(timelineFragment(dayGroupMarkup(key,sorted)));
   tail.nextElementSibling.remove();tail.remove();
  }else fragment.append(timelineFragment(dayGroupMarkup(key,items)));
 }
 const more=$('load-more-records');
 if(more)more.before(fragment);else entries.append(fragment);
 if(more)more.remove();
 if(ledgerView?.hasMore)entries.insertAdjacentHTML('beforeend','<button type="button" id="load-more-records" class="load-more-records">加载更多账单</button>');
 if($('load-more-records'))$('load-more-records').onclick=loadMoreRecords;
 bindTimeline();
 return true;
}
function timelineFragment(markup){const template=document.createElement('template');template.innerHTML=markup;return template.content}

// 补页对账：长度不变（所以滚动位置不跳），但别处删掉的账目会消失。
// 每次只读一页，requestAnimationFrame 让出主线程，上限 24 页防止无限追。
function reconcileTail(target){
 if(reconciling||!native?.recordPage)return;
 const cursor=ledgerView?.nextCursor;if(!cursor)return;
 reconciling=true;
 const cap=Math.max(0,Math.min(target,5000));
 let guard=0,out=records.slice(0,Math.min(records.length,cap)),at={occurredAt:cursor.occurredAt,id:cursor.id};
 const seen=new Set(out.map(r=>r.id));
 const finish=()=>{reconciling=false;const same=out.length===records.length&&out.every((r,i)=>r.id===records[i].id);records=out;if(!same)render()};
 const step=()=>{
  if(guard++>24)return finish();
  let result;try{result=JSON.parse(native.recordPage(month,query,filter==='income'?'INCOME':'EXPENSE',at.occurredAt,at.id,dataRevision))}catch(_){return finish()}
  if(!result.ok||result.reset)return finish();
  for(const row of result.records||[]){if(out.length>=cap)break;if(seen.has(row.id))continue;seen.add(row.id);out.push(row)}
  const next=result.ledgerView?.nextCursor;
  if(out.length>=cap||!result.ledgerView?.hasMore||!next)return finish();
  at=next;requestAnimationFrame(step);
 };
 step();
}
function loadMoreRecords(){
 if(loadingPage||reconciling)return;
 if(!native?.recordPage){viewLimit+=200;refresh();return}
 const cursor=ledgerView?.nextCursor;if(!cursor)return;
 loadingPage=true;
 try{
  const result=JSON.parse(native.recordPage(month,query,filter==='income'?'INCOME':'EXPENSE',cursor.occurredAt,cursor.id,dataRevision));
  if(!result.ok)throw Error(result.error);
  if(result.reset){viewKey='';refresh();notify('账本已更新，请继续加载');return}
  const knownIds=new Set(records.map(r=>r.id));const added=result.records.filter(r=>!knownIds.has(r.id));records.push(...added);
  ledgerView.hasMore=result.ledgerView.hasMore;ledgerView.nextCursor=result.ledgerView.nextCursor;if(!appendTimeline(added))render();
 }catch(_){notify('更多账单读取失败，请重试')}finally{loadingPage=false}
}
function newDraft(){editorBaseline=null;draft={id:0,amount:'',direction:'EXPENSE',merchant:'',category:'餐饮',occurredAt:Date.now(),note:'',state:'REVIEW',source:'MANUAL',reason:'',rawText:''};previewUrl='';importError='';updateEditor()}
function recordWithDetails(record){
 if(record._detailsLoaded||!native?.recordDetails)return {...record};
 try{const details=JSON.parse(native.recordDetails(record.id));if(!details.ok)throw Error(details.error);return {...record,...details.record,rawText:details.rawText,history:details.history}}
 catch(_){notify('详情读取失败，请重新打开');return {...record,history:[],rawText:''}}
}
function syncRecordHistory(){
 if(!draft?.id||(!recordPanelOpen&&page!=='import'))return;
 const current=records.find(r=>r.id===draft.id);if(!current)return;
 // 编辑快照与打开时的版本必须成对保留。干净表单才允许整体换成新详情。
 if(editorDirty()){
  if(current.uid!==draft.uid)return;
  for(const key of ['hasMerchantIcon','merchantIconKey','merchantIconRevision','iconStatus'])draft[key]=current[key];
  $('import').querySelector('.record-hero').innerHTML=ledgerIcon(draft);
  return;
 }
 const revision=r=>JSON.stringify([r.uid,r.expectedRev,r.note,r.occurredAt,r.amountCents,r.state,r.direction,r.category,
  r.refund,r.historyRevision,r.hasScreenshot,r.merchant,r.hasMerchantIcon,r.merchantIconKey,r.merchantIconRevision,
  r.iconStatus,r.paymentProvider,r.tags,r.requiresReimbursement,r.accountUid]);
 if(revision(current)===revision(draft))return;
 const detail=native?.recordDetails?readRecordDetails(current.id):current;
 if(!detail)return;
 loadRecordSnapshot(detail,draft.imageReadOnly,draft.shareTaskId);
 remember();
}
function readDraft(){return {merchant:$('merchant').value,category:$('category').dataset.value,amount:$('amount').value,direction:$('direction').dataset.value,occurredAt:draft&&(draft.refund||localTime(draft.occurredAt)===$('occurred-at').value)?draft.occurredAt:new Date($('occurred-at').value).getTime(),note:$('note').value,tags:BillLabels.read(),requiresReimbursement:$('reimbursement-yes').getAttribute('aria-pressed')==='true',...(draft?.accountSelectionSpecified?{accountUid:draft.accountUid}:{})}}
function updateEditor(){if(!draft)return;$('merchant').value=draft.merchant||'';$('category').dataset.value=draft.category||'其他';$('occurred-at').value=localTime(draft.occurredAt||Date.now());updateTimeChip();$('amount').parentElement.classList.remove('error-field');$('amount').value=draft.amount??(draft.amountCents!=null?String(draft.amountCents/100):'');$('note').value=draft.note||'';$('direction').dataset.value=draft.direction||'EXPENSE';$('direction').textContent=draft.direction==='INCOME'?'收入':'支出';updateAmountSign();$('source-label').textContent=draft.captureMode==='page'?'交易自动识别':({OCR:'摇一摇识别',IMAGE:'截图识别',SMS:'短信记账',NOTIFICATION:'通知记账',MANUAL:'手动记账'})[draft.source]||'';
 BillLabels.renderEditor(draft,working);
 document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>{button.setAttribute('aria-pressed',String((button.dataset.reimbursement==='true')===!!draft.requiresReimbursement));button.disabled=working});
 const posted=draft.state==='POSTED';
 const editor=$('import'),automatic=['SMS','NOTIFICATION'].includes(draft.source),aiRecord=['OCR','IMAGE'].includes(draft.source);
 editor.classList.toggle('standard-record',!!draft.id&&(automatic||draft.source==='MANUAL'));editor.classList.toggle('ai-record',aiRecord);editor.classList.toggle('posted-record',posted);
 editor.classList.toggle('compact-record',!!(draft.id||draft.recognitionTaskId));
 const hero=editor.querySelector('.record-hero');hero.hidden=!draft.id;hero.innerHTML=draft.id?ledgerIcon(draft):'';
 const original=$('original-message');original.hidden=true;original.querySelector('p').textContent=draft.rawText||'';
const showTaskDiag=!!draft.recognitionTaskId&&draft.taskStatus==='FAILED'&&!!native?.openDiagnostics;document.querySelector('#import .pending').textContent=draft.recognitionTaskId?(draft.taskStatus==='RECOGNIZING'?(importAi?'AI 识别中':'正在识别'):(taskNames[draft.taskStatus]||'识别记录')):(posted?'已入账':'待确认');$('editor-title').textContent=captureName(draft)||'手动记账';$('delete-record').hidden=(!draft.id&&!draft.recognitionTaskId)||working;$('delete-record').textContent=draft.recognitionTaskId?'删除识别记录':'删除账单';$('raw-text-button').hidden=!draft.rawText;if($('task-diagnostics-button'))$('task-diagnostics-button').hidden=!showTaskDiag;document.querySelector('.editor-tools').style.display=(draft.rawText||showTaskDiag)?'flex':'none';$('review-reason').hidden=posted||!draft.reason;$('review-reason').textContent=draft.reason||'';
 const scanner=document.querySelector('.scanner');scanner.hidden=draft.source==='MANUAL'&&!!draft.id;const canPick=!working&&!draft.id&&!draft.recognitionTaskId,canView=!!previewUrl&&!working;scanner.setAttribute('aria-disabled',String(!canPick&&!canView));scanner.setAttribute('aria-label',canView?'查看原始截图':canPick?'选择支付截图':'暂无原始截图');scanner.tabIndex=canPick||canView?0:-1;scanner.classList.toggle('placeholder',!previewUrl);scanner.classList.toggle('has-preview',!!previewUrl);$('capture-preview').hidden=!previewUrl;if(previewUrl)$('capture-preview').src=previewUrl;else $('capture-preview').removeAttribute('src');
 document.querySelector('.scanning').textContent=working?(draft.taskStatus==='CAPTURING'?'正在获取账单截图…':draft.taskStatus==='QUEUED'?'已获取截图，等待识别…':(importAi?'AI 识别中…':'正在识别账单…')):importError||(previewUrl?'本次识别截图 · 请核对记账信息':draft.id?(draft.source==='OCR'||draft.source==='IMAGE'?'这笔历史记录未保存原始截图，可查看识别原文并核对字段':'此记录来自'+(captureName(draft)||'手动记账')+'，没有截图'):'点击上方选择支付截图，自动识别');
 document.querySelector('.scanner').classList.toggle('no-record-image',!!(draft.id||draft.recognitionTaskId)&&!previewUrl);
 document.querySelector('#import .page-title h1').textContent=draft.recognitionTaskId?'识别记录':draft.id?'账单详情':'截图智能导入';
 document.querySelector('#import .subtitle').textContent=draft.id?(posted?'已自动入账，可编辑或删除':'请补全提示项后保存'):'主动选择支付截图，自动识别后本地记账';
 document.querySelector('#import .subtitle').hidden=!!draft.id;
 document.querySelector('.scanning').classList.toggle('recognition-error',!!importError);document.querySelector('.scanning').hidden=!!draft.id||!!draft.recognitionTaskId&&!working;document.querySelector('.dots').hidden=!!draft.id;
 document.querySelectorAll('.dots span').forEach((e,i)=>e.classList.toggle('active',working?i===0:i===1));scanner.classList.toggle('working',working);
 const refundPending=!!draft.refund&&!posted;
 document.querySelector('#import-form .primary').disabled=working;document.querySelector('#import-form .primary').hidden=refundPending&&!draft.netRefund;document.querySelector('#import-form .primary').textContent=working?'识别中，请稍候':posted?'保存修改':draft.netRefund?'预览按净额入账':'确认记账';document.querySelectorAll('#merchant,#amount,#note,#category,#time-label').forEach(e=>e.disabled=working);
 $('amount').readOnly=!!draft.refund;$('amount').min=draft.refund?'0':'0.01';$('merchant').readOnly=!!draft.refund;$('time-label').disabled=working||!!draft.refund;
 $('category').setAttribute('aria-label',draft.refund?'修改分类':'修改分类与收支方向');
 $('refund-match').hidden=!refundPending||!(draft.refundCandidateCount>0);$('refund-match').disabled=working;
 $('refund-summary').hidden=!draft.refund;
 if(draft.refund){const r=draft.refund;$('refund-summary').textContent=refundPending?`原付 ¥${money(r.originalAmountCents)} · ${r.mode==='single'?'本次':'累计'}成功退款 ¥${money(r.refundedCents)}`:`${r.refundedCents===r.originalAmountCents?'已全额退款 · ':''}原付 ¥${money(r.originalAmountCents)} · 已退 ¥${money(r.refundedCents)} · 实付 ¥${money(draft.amountCents)}`}
 if(refundPending&&!draft.netRefund&&!draft.refundCandidateCount){
  $('refund-summary').textContent+=draft.refund.mode==='single'?'。单次退款无法确定累计退款，请补充完整付款详情。':'。付款凭据不足或存在冲突，不能按净额入账。请核对原单、平台、交易单号和付款时间。';
 }
 renderCaptureGallery();RecordExperience.render();
 PaymentTiming.showRecord(draft.id ? draft.paymentTiming : null);
 MerchantScenes.recordOption();
 updateRecordLifestyle();
 if(manualReview||readOnlyImageReview())$('delete-record').hidden=true;
 if(refundPending&&draft.netRefund){
  const label=document.querySelector('#record-account .record-select-value');
  if(label)label.textContent=draft.netRefund.account;
 }
 if(readOnlyImageReview()||refundPending&&draft.netRefund){
  document.querySelectorAll('#merchant,#amount,#note,#record-fields button,#bill-labels-button').forEach(field=>field.disabled=true);
 }
 if(readOnlyImageReview()){
  const status=posted?'已入账':'已有待核账单';
  $('refund-match').hidden=true;
  document.querySelector('#import .pending').textContent=status;
  const submit=document.querySelector('#import-form .primary');
  submit.disabled=true;submit.textContent=status;
 }
}
function historyKind(item){return ({payment:'付款截图',payment_supplement:'补充截图',refund_pending:'退款截图',partial_refund:'退款截图',full_refund:'退款截图',refund_supplement:'退款补图'})[item.kind]||'账单截图'}
function orderedCaptureHistory(){return [...(draft?.history||[])].sort((a,b)=>a.sequence-b.sequence)}
function renderCaptureGallery(){
 const history=orderedCaptureHistory(),section=$('capture-gallery'),scroll=section.querySelector('.capture-thumbnails')?.scrollLeft||0;
 section.hidden=!draft?.id||history.length===0;
 if(section.hidden){section.innerHTML='';return}
 document.querySelector('.scanner').hidden=true;
 const available=history.filter(item=>item.hasScreenshot).length;
 section.innerHTML=`<div class="capture-gallery-heading"><b>原始截图 <span>${available} 张</span></b><small>${history.length>2?'左右滑动 · 点击放大':'点击放大'}</small></div><div class="capture-thumbnails" tabindex="0" aria-label="账单截图，可左右滑动">${history.map(item=>`<button type="button" class="history-image${item.hasScreenshot?'':' missing-image'}" data-history-sequence="${item.sequence}" aria-label="查看${historyKind(item)}，第 ${item.sequence} 张">${item.hasScreenshot?`<img loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}"/>`:'<i class="fa-regular fa-image" aria-hidden="true"></i>'}<span><b>${historyKind(item)}</b><small>${item.hasScreenshot?'点击查看':'未保存或已清理'}</small></span></button>`).join('')}</div>`;
 section.querySelector('.capture-thumbnails').scrollLeft=scroll;
 section.querySelectorAll('[data-history-sequence]').forEach(button=>button.onclick=()=>viewHistory(Number(button.dataset.historySequence)));
}
function viewHistory(sequence){
 const history=orderedCaptureHistory(),index=history.findIndex(item=>item.sequence===sequence);if(index<0)return;
 showSheet('原始截图',`<div id="capture-pages" class="capture-pages" tabindex="0" aria-label="左右滑动切换截图">${history.map(item=>`<figure class="capture-page">${item.hasScreenshot?`<img class="capture-full" loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}，第 ${item.sequence} 张"/>`:'<p class="sheet-copy">本次截图未保存或已清理。</p>'}</figure>`).join('')}</div><div class="capture-navigation"><button type="button" id="capture-previous" aria-label="上一张截图">‹</button><span id="capture-position" role="status" aria-live="polite"></span><button type="button" id="capture-next" aria-label="下一张截图">›</button></div><div id="capture-description"></div>`);
 $('sheet').classList.add('capture-viewer');
 const pages=$('capture-pages');let current=index;
 const describe=()=>{const item=history[current];$('sheet-title').textContent=`${historyKind(item)} · ${current+1} / ${history.length}`;$('capture-position').textContent=`${current+1} / ${history.length}`;$('capture-previous').disabled=current===0;$('capture-next').disabled=current===history.length-1;$('capture-description').innerHTML=`<p class="capture-caption">${localTime(item.at).replace('T',' ')}${item.refundedCents?` · 已退 ¥${money(item.refundedCents)} · 实付 ¥${money(item.amountCents)}`:''}</p>${item.rawText?`<details class="capture-original"><summary>查看识别原文</summary><div class="raw-text">${escapeText(item.rawText)}</div></details>`:''}`};
 const move=delta=>pages.scrollTo({left:Math.max(0,Math.min(history.length-1,current+delta))*pages.clientWidth,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'auto':'smooth'});
 $('capture-previous').onclick=()=>move(-1);$('capture-next').onclick=()=>move(1);
 pages.onkeydown=e=>{if(e.key==='ArrowLeft'||e.key==='ArrowRight'){e.preventDefault();move(e.key==='ArrowLeft'?-1:1)}};
 pages.onscroll=()=>{const next=Math.max(0,Math.min(history.length-1,Math.round(pages.scrollLeft/Math.max(1,pages.clientWidth))));if(next!==current){current=next;describe()}};
 pages.scrollLeft=index*pages.clientWidth;describe();
}
function refundError(message){
 showSheet('无法关联退款',`<p class="sheet-copy" role="alert">${escapeText(message)}</p><button type="button" id="refund-back" class="sheet-row">重新选择原账单</button>`);
 $('refund-back').onclick=chooseRefundTarget;
}
function readRefundCandidates(pendingId){
 const result=JSON.parse(native.refundCandidates(pendingId));
 if(!result.ok)throw Error(result.error||'无法读取原账单');
 return result.candidates.filter(r=>Number.isSafeInteger(r.id)&&r.id>0&&r.id!==pendingId);
}
function previewNetRefund(){
 if(!draft?.netRefund||draft.state!=='REVIEW'||readOnlyImageReview())return;
 const pending=draft,refund=pending.refund,preview=pending.netRefund;
 showSheet('按净额入账？',`<p class="sheet-copy">未找到对应的原付款，请确认这笔支出尚未记账。<br>${escapeText(pending.merchant)} · ${localTime(pending.occurredAt).replace('T',' ')}<br>原付 ¥${money(refund.originalAmountCents)}，累计成功退款 ¥${money(refund.refundedCents)}<br>净支出 ¥${money(pending.amountCents)} · ${escapeText(preview.account)}</p><div class="sheet-actions"><button type="button" onclick="closeSheet()">返回核对</button><button type="button" class="primary" id="confirm-net-refund">确认按净额入账</button></div>`);
 const confirm=$('confirm-net-refund');
 confirm.onclick=()=>{
  if(confirm.disabled||!confirm.isConnected||sheetClosing||readOnlyImageReview())return;
  confirm.disabled=true;
  try{
   if(draft!==pending)throw Error('账单已变化，请重新打开核对');
   const result=JSON.parse(native.confirmNetRefund(pending.id,preview.token,pending.shareTaskId||0));
   if(!result.ok)throw Error(result.error||'退款信息已变更，请重新核对');
   closeSheet();refresh();
   if(pending.shareTaskId){cancelEditor(true);notify('已按净额入账');return}
   const updated=result.id===pending.id&&readRecordDetails(pending.id);
   if(!updated){cancelEditor(true);notify('已按净额入账，请重新打开查看');return}
   applyRecord(updated);remember();notify('已按净额入账');
  }catch(error){showSheet('无法按净额入账',`<p class="sheet-copy" role="alert">${escapeText(error.message)}</p>`)}
 };
}
function chooseRefundTarget(){
 if(!native||!draft?.id||!draft.refund||readOnlyImageReview())return;
 const pending=draft;
 let candidates;
 try{candidates=readRefundCandidates(pending.id)}
 catch(error){refundError(error.message||'读取失败，请稍后重试');return}
 showSheet('选择退款对应的原账单',`<p class="sheet-copy">核对商户、原付款金额和时间，确认后将更新原账单，并保留两次识别截图。</p>${candidates.map(r=>`<button type="button" class="sheet-row" data-refund-target="${r.id}"><span>${escapeText(r.merchant)}<br><small>${localTime(r.occurredAt).replace('T',' ')} · 原付 ¥${money(r.originalAmountCents)}</small></span><span>选择 ›</span></button>`).join('')||'<p class="sheet-copy" role="alert">没有找到可关联的原账单。请先记录原付款，或核对支付平台和原付款金额后重新识别。</p>'}`);
 $('sheet-content').querySelectorAll('[data-refund-target]').forEach((button,index)=>{
  button.onclick=()=>confirmRefundTarget(pending,candidates[index]);
 });
}
function confirmRefundTarget(pending,target){
 const stale='原账单或退款记录已变更、已过期或不存在，请重新核对。';
 if(draft!==pending||readOnlyImageReview()){refundError(stale);return}
 const refund=pending.refund;
 showSheet('确认更新原账单？',`<p class="sheet-copy">${escapeText(target.merchant)} · ${localTime(target.occurredAt).replace('T',' ')}<br>原付 ¥${money(refund.originalAmountCents)}，${refund.mode==='single'?'本次':'累计'}成功退款 ¥${money(refund.refundedCents)}。将按原账单已记录的退款核算实付金额，重复退款不会再次扣减，原分类和备注继续保留。</p><div class="sheet-actions"><button type="button" id="refund-back">返回选择</button><button type="button" id="confirm-refund" class="primary">确认更新原账单</button></div>`);
 $('refund-back').onclick=chooseRefundTarget;
 const confirm=$('confirm-refund');
 confirm.onclick=()=>{
  if(confirm.disabled||!confirm.isConnected||sheetClosing)return;
  confirm.disabled=true;
  let result;
  try{
   // 候选可能跨月或未分页加载。只核对用户选中的原生候选，最终仍由原生事务校验。
   const current=!readOnlyImageReview()&&draft===pending&&readRefundCandidates(pending.id).find(r=>r.id===target.id);
   if(!current||current.merchant!==target.merchant||current.occurredAt!==target.occurredAt||
      current.amountCents!==target.amountCents||current.originalAmountCents!==target.originalAmountCents){
    refundError(stale);return;
   }
   result=JSON.parse(native.confirmRefund(pending.id,target.id));
   if(!result.ok){refundError(result.error||'退款更新失败，请重新核对');return}
  }catch(error){refundError(error.message||'退款更新失败，请重新核对');return}
  closeSheet();refresh();
  const updated=result.id===target.id&&readRecordDetails(target.id);
  if(!updated){cancelEditor(true);notify('退款已处理，原账单详情读取失败，请重新打开');return}
  applyRecord(updated);remember();
  notify(result.updated?'退款已更新，原账单截图已保留':'该退款已记录，无需重复扣减');
 };
}
function updateTimeChip(){$('time-label').textContent=$('occurred-at').value.replace('T',' ').replace(/-/g,'/');$('time-label').title='修改交易时间：'+$('time-label').textContent}
function updateAmountSign(){$('amount-sign').textContent=amountPrefix($('direction').dataset.value==='INCOME')}
function applyRecord(r,keepPreview=false,importEvent=null){
 const detail=recordWithDetails(r);
 loadRecordSnapshot(detail,!!importEvent&&(importEvent.duplicate===true||detail.state==='POSTED'),
  importEvent?.origin==='share'?importEvent.taskId:null);
}
function loadRecordSnapshot(detail,imageReadOnly,shareTaskId){
 draft={...detail,imageReadOnly,shareTaskId,_storedMerchant:detail.merchant,
  _storedDirection:detail.direction,_storedCategory:detail.category};
 previewUrl=detail.hasScreenshot?'https://appassets.androidplatform.net/record-capture/'+detail.id+'.jpg':'';
 working=false;importError='';updateEditor();editorBaseline=JSON.stringify(readDraft());
}
function readRecordDetails(id){
 if(!native?.recordDetails)return null;
 try{
  const detail=JSON.parse(native.recordDetails(id));
  if(detail.ok&&detail.record?.id===id)return {...detail.record,rawText:detail.rawText,history:detail.history,_detailsLoaded:true};
 }catch(_){}
 return null;
}
function openRecord(id,keepPreview=false,anchor=null,onReturn=null,importEvent=null){
 if(recordPanelClosing)closeRecordPanel(false);
 const control=document.querySelector(`[data-pending="${id}"],[data-record="${id}"]`),origin=anchor||controlBounds(control);
 const r=records.find(x=>x.id===id)||readRecordDetails(id);
 if(!r){notify('账单已不存在');return false}
 recordReturnAction=onReturn;
 const targetMonth=localMonth(r.occurredAt),targetFilter=r.direction==='INCOME'?'income':'expense';
 // 助手从报告打开账单时，关闭详情应回到原来的筛选弹层。
 const fromAssistant=page==='assistant'&&onReturn;
 if(!fromAssistant&&page!=='stats'&&(month!==targetMonth||filter!==targetFilter)){month=targetMonth;filter=targetFilter;viewLimit=200;viewKey='';refresh()}
 if(!fromAssistant&&page!=='ledger'&&page!=='stats'&&page!=='account-detail')go('ledger');
 recordReturnControl=control||document.activeElement;applyRecord(records.find(x=>x.id===id)||r,keepPreview,importEvent);showRecordPanel(origin);remember();return true;
}
// 选图器取消时没有回调，只有收到 working 才占用导入入口。
function interruptManualImport(){
 if(manualImport&&!manualImport.finished&&!manualImport.interrupted){
  manualImport.interrupted=true;remember();
 }
}
function pickImage(){
 if(manualOpen){
  if(manualType!=='expense')return;
  if(!native?.importImage){notify('请在 Android 应用中导入截图');return}
  if(manualImport?.working){notify('正在识别，请稍候');return}
  setManualKeyboard(false);
  manualImport={working:false,interrupted:false};remember();
  try{native.importImage()}catch(_){manualImport=null;remember();notify('打开选图失败，请重试')}
  return;
 }
 if(draft?.id||draft?.recognitionTaskId){notify('原始截图仅供核对，不能替换；请从新增入口导入新截图');return}
 if(working||manualImport?.working){notify('正在识别，请稍候');return}
 if(!native){notify('请在 Android 应用中导入截图');return}
 manualImport=null;remember();native.importImage();
}
function readOnlyImageReview(){
 return !!draft?.imageReadOnly||manualReview&&(draft?.state==='POSTED'||manualImport?.duplicate);
}
function reviewManualImage(id,duplicate){
 const request=manualImport;
 request.finished=true;request.working=false;request.duplicate=duplicate;remember();
 if(request.interrupted||!manualOpen||recordPanelOpen||$('sheet').open)return;
 const record=readRecordDetails(id)||records.find(item=>item.id===id);
 if(!record){notify('账单已不存在');return}
 const anchor=controlBounds(document.querySelector('#manual .entry-import'));
 closeManual(false);manualReview=true;recordReturnAction=null;recordReturnControl=manualReturnControl;
 applyRecord(record);showRecordPanel(anchor);remember();
}
function handleShareEvent(type,data){
 const {taskId}=data;
 if(!Number.isSafeInteger(taskId)||taskId<=0)return;
 if(type==='importStatus'&&data.working){
  if(shareImport&&taskId<=shareImport.taskId)return;
  const ownProgress=working&&draft?.shareTaskId===shareImport?.taskId&&!!shareImport;
  const interrupted=manualOpen||manualClosing||recordPanelOpen||recordPanelClosing||page==='manual'||
   (page==='import'&&!ownProgress)||$('sheet').open;
  shareImport={taskId,interrupted,ai:!!data.ai};
  if(interrupted){remember();return}
  interruptManualImport();working=true;importAi=!!data.ai;
  newDraft();draft.shareTaskId=taskId;go('import');return;
 }
 if(!shareImport||taskId!==shareImport.taskId||shareImport.finished)return;
 if(page!=='import'||draft?.shareTaskId!==taskId||manualOpen||recordPanelOpen||$('sheet').open)interruptShare();
 if(type!=='preview')shareImport.finished=true;
 if(shareImport.interrupted){remember();return}
 if(type==='preview'){previewUrl=data.url;updateEditor();remember();return}
 working=false;
 if(type==='openRecord'&&openRecord(data.recordId,true,null,null,data))return;
 draft.recognitionTaskId=taskId;
 importError=data.error||'未识别到账单，请重新选择截图或手动补录';
 updateEditor();remember();
}
function handleImportEvent(type,data){
 if(data?.origin==='share')return handleShareEvent(type,data);
 const id=Number(data?.recordId??data?.id??data);
 const request=manualImport;
 if(request&&data?.origin==='image'){
  if(request.finished)return;
  if(type==='importStatus'&&data.working){
   if(request.working)return;
   request.working=true;request.taskId=data.taskId;remember();return;
  }
  if(!request.working||request.taskId!==data.taskId)return;
  if(type==='openRecord')reviewManualImage(id,data.duplicate===true);
  else if(type==='importError'||type==='importStatus'){
   request.working=false;request.finished=true;remember();
   if(type==='importError'||data.error)notify(data.error||'识别失败，请重试');
  }
  return;
 }
 if(type==='openRecord')openRecord(id,true,null,null,data?.origin==='image'?data:null);
}
function viewOrPickImage(){if(previewUrl&&!working){showSheet('原始截图',`<img class="capture-full" src="${escapeText(previewUrl)}" alt="本笔账单的原始截图"/><p class="sheet-copy">仅供查看，原始截图不可替换。</p>`);$('sheet').classList.add('capture-viewer');return}pickImage()}
function editorDirty(){return !!draft?.id&&(!!draft.operation?.choice||editorBaseline!==null&&JSON.stringify(readDraft())!==editorBaseline)}
function cancelEditor(force=false,afterClose){
 if(!force&&editorDirty()){
  showSheet('保留这次修改？','<p class="sheet-copy">账单内容已修改，还没有保存。</p><div class="sheet-actions"><button type="button" id="keep-editing">继续编辑</button><button type="button" id="discard-edits">放弃修改</button></div>');
  $('keep-editing').onclick=()=>closeSheet();$('discard-edits').onclick=()=>{closeSheet(false);cancelEditor(true)};return;
 }
 const returnPage=recordPanelOpen?page:'ledger',returnAction=recordReturnAction;
 recordReturnAction=null;
 const done=()=>{
  draft=null;editorBaseline=null;working=false;previewUrl='';
  if(manualReview){manualReview=false;beginManual(false);return}
  // 浏览账单返回时保留图表横向位置和已加载的明细。保存或删除后照常重刷。
  if(returnAction&&!force){returnAction();remember();return}
  go(returnPage);
  afterClose?.();
 };
 if(recordPanelOpen)closeRecordPanel(true,done);else done();
}
// 改开关时先标忙、再拉轻量快照：HyperOS 启停无障碍要几百毫秒到几秒，
// 期间按钮保持 aria-busy，避免连点发出两次相反指令。
let settingsPending=null,settingsPendingTimer=null,settingsRefreshTimer=null;
function markPending(key,label){
 settingsPending={key,label:label||'正在更新…'};
 if(settingsPendingTimer)clearTimeout(settingsPendingTimer);
 settingsPendingTimer=setTimeout(()=>{settingsPending=null;settingsPendingTimer=null;drawSettings()},12000);
 drawSettings();
}
function clearPending(){
 if(!settingsPending)return false;
 settingsPending=null;if(settingsPendingTimer)clearTimeout(settingsPendingTimer);settingsPendingTimer=null;return true;
}
function refreshSoon(){
 if(settingsRefreshTimer)clearTimeout(settingsRefreshTimer);
 settingsRefreshTimer=setTimeout(()=>{settingsRefreshTimer=null;syncState()},200);
}
// 设置页只需要开关状态：有 settingsSnapshot 就走轻量路径，其余页面照旧整页刷新。
function applySettingsPayload(payload){
 applyMigrationGate(payload);
 if(payload.channels)channels=payload.channels;
 if(payload.automatic)automatic=payload.automatic;
 if(payload.captureHealth)captureHealth=payload.captureHealth;
 if(payload.automationRunning!==undefined)automationRunning=!!payload.automationRunning;
 if(payload.notificationAuto)notificationAuto=payload.notificationAuto;
 if(payload.screenshotWatch)screenshotWatch=payload.screenshotWatch;
 if(payload.voiceAssistant)voiceAssistant=payload.voiceAssistant;
 if(payload.quickTileSupported!==undefined)quickTileSupported=!!payload.quickTileSupported;
}
function syncState(){
 if(page==='settings'&&native?.settingsSnapshot){
  try{
   const payload=JSON.parse(native.settingsSnapshot());
   if(payload.ok===false)throw Error(payload.error);
   applySettingsPayload(payload);
  }catch(_){ /* 轻量快照失败就退回整页刷新 */ }
  clearPending();drawSettings();return;
 }
 refresh();
}
function setChannel(key,enabled){if(native){markPending(key,enabled?'正在开启…':key==='ocr'?'正在暂停…':'正在关闭…');native.setChannel(key,enabled);refreshSoon()}else notify('系统权限需要在 Android 应用中开启')}
function revokeChannel(key){if(native){markPending(key,'正在撤销…');native.revokeChannel(key);refreshSoon()}else notify('请在 Android 应用中管理系统授权')}
function privacy(){if(native?.privacyFrom)native.privacyFrom(nativeOrigin(document.querySelector('.privacy-banner')));else if(native)native.privacy();else showSheet('截图与账本保存在本机','<p class="sheet-copy">账单、账户、分类和备注，以及新增、修改、删除操作，均在本机完成和保存。</p><p class="sheet-copy">开启自动识别后，仅在所选应用能明确读取付款成功状态和金额、通过隐私检查后截图记录支出；密码、验证和无法确认的页面跳过。摇一摇也须通过隐私检查。识别在本机完成，截图和账本不上传。</p><p class="sheet-copy">你可随时移除允许识别的应用、暂停识别，或撤销系统授权。</p>',{panel:true,full:true})}
function showSheet(title,html,options){
 resetBackupFlow();
 if(manualOpen){interruptManualImport();setManualKeyboard(false)}
 const opts=options||{};
 if(title!=='账单汇总'&&document.getElementById('report-root'))BillReportUI.closed();
 const panel=$('sheet'),wasOpen=panel.open,wasClosing=sheetClosing;sheetClosing=false;panel._categoryBack=null;panel.classList.remove('category-sheet');panel.classList.remove('sheet-closing','capture-viewer','native-picker-sheet','account-editor-sheet','account-picker-sheet','sheet-expanded','sheet-full');panel.style.height='';panel.style.maxHeight='';delete panel.dataset.fileOperation;
 setPanelChrome(!!opts.panel,opts.subtitle||'',!!opts.full);
 RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-title').textContent=title;$('sheet-content').innerHTML=html;$('sheet-content').scrollTop=0;
 if(wasOpen){if(wasClosing||panel._morph)FluidMotion.run(panel,sheetAnchor,false,()=>{},null);return}
 sheetAnchor=clickOrigin()||capsuleBounds();panel._returnControl=lastControl;panel.classList.add('fluid-pending');panel.showModal();
 // Establish the transparent backdrop before removing the pending state.
 getComputedStyle(panel,'::backdrop').opacity;
 // Delay one frame so callers can finish bank fields, image-viewer class and title.
 requestAnimationFrame(()=>{if(panel.open&&!sheetClosing){if(panel.classList.contains('bill-receipt-screen'))FluidMotion.stop(panel);else FluidMotion.run(panel,sheetAnchor,false,()=>{},null)}});
}
// 「我的」六个功能页统一用隐私页那一套：白底、顶部横杠、标题加副标题、没有右上角关闭。
// 横杠可以上下自由拖动改面板高度：跟手，停在松手的位置；只有拖到接近整屏（92%）才吸附满高，
// 其余情况不再强行回弹到内容高度。向上拖动时临时放开 92dvh 的上限，松手后还原。
// full=true 的入口直接铺满整屏（「我的」六个功能页就是这一类）：不加横杠，也就没有拖回半屏的路径。
function setPanelChrome(panelMode,subtitle,full){
 const panel=$('sheet'),handle=$('sheet-handle'),label=$('sheet-subtitle');
 panel.classList.toggle('panel-mode',panelMode);
 panel.classList.toggle('sheet-full',!!panelMode&&!!full);
 const copy=String(subtitle||'').trim();
 label.textContent=copy;label.hidden=!panelMode||!copy;
 handle.hidden=!panelMode||!!full;
}
function sheetViewportHeight(){return (window.visualViewport&&window.visualViewport.height)||window.innerHeight}
function toggleSheetExpanded(force){
 const panel=$('sheet');
 if(!panel.classList.contains('panel-mode')||panel.classList.contains('sheet-full'))return;
 const next=typeof force==='boolean'?force:!panel.classList.contains('sheet-expanded');
 panel.classList.toggle('sheet-expanded',next);
 // 键盘切换走档位，要清掉拖拽留下的内联高度，否则下一次拖动从旧高度起算。
 panel.style.height='';panel.style.maxHeight='';
 $('sheet-handle').setAttribute('aria-label',next?'向下拖动还原面板':'向上拖动放大面板');
}
function bindSheetHandle(){
 const handle=$('sheet-handle'),panel=$('sheet');
 if(!handle||handle._bound)return;
 handle._bound=true;
 let startY=0,startHeight=0,dragging=false;
 const MIN_HEIGHT=180;
 handle.addEventListener('pointerdown',event=>{
  if(!panel.classList.contains('panel-mode')||panel.classList.contains('sheet-full'))return;
  // 接管手势：不 preventDefault 的话 role=button 会拿到焦点，触摸时还会出现系统高亮方块。
  event.preventDefault();
  dragging=true;startY=event.clientY;startHeight=panel.getBoundingClientRect().height;
  panel.style.maxHeight=sheetViewportHeight()+'px';
  panel.classList.add('sheet-resizing');
  handle.setPointerCapture(event.pointerId);handle.classList.add('dragging');
 });
 handle.addEventListener('pointermove',event=>{
  if(!dragging)return;
  const dy=startY-event.clientY;
  const vh=sheetViewportHeight();
  // 上下都给自由空间：最小留出横杠+标题，最大到视口高度，中间跟手不吸附。
  const next=Math.max(MIN_HEIGHT,Math.min(startHeight+dy,vh));
  panel.style.height=next+'px';
  panel.classList.toggle('sheet-expanded',next>=vh-1);
 });
 const finish=()=>{
  if(!dragging)return;dragging=false;
  handle.classList.remove('dragging');
  panel.classList.remove('sheet-resizing');
  const vh=sheetViewportHeight();
  const height=panel.getBoundingClientRect().height;
  // 只在贴近整屏时吸附满高，其余停在松手的位置，不再强行弹回内容高度。
  const full=height>=vh*0.92;
  panel.classList.toggle('sheet-expanded',full);
  panel.style.height=full?'':Math.round(height)+'px';
  panel.style.maxHeight='';
  handle.setAttribute('aria-label',full?'向下拖动还原面板':'向上拖动放大面板');
 };
 handle.addEventListener('pointerup',finish);
 handle.addEventListener('pointercancel',finish);
 handle.addEventListener('keydown',event=>{if(event.key==='Enter'||event.key===' '){event.preventDefault();toggleSheetExpanded()}});
}
bindSheetHandle();
// AI 与商户知识库原来是整屏页面。为了和其它四页长一样，把它们的 .card 节点搬进
// sheet 内容区（同一个节点，事件绑定都在，不会失效），关闭时再搬回原位。
const settingsPanels=new Map();
function openSettingsPanel(sectionId,title,subtitle){
 const section=document.getElementById(sectionId),card=section&&section.querySelector('.card');
 if(!card)return;
 showSheet(title,'',{panel:true,subtitle,full:true});
 settingsPanels.set(sectionId,{card,parent:card.parentElement,next:card.nextElementSibling});
 card.classList.add('in-panel');
 $('sheet-content').appendChild(card);
 const actions=card.querySelector('.vision-ai-actions,.merchant-profiles-actions');
 const footer=$('sheet-footer');
 if(actions){footer.hidden=false;footer.appendChild(actions)}
}
function restoreSettingsPanels(){
 const footer=$('sheet-footer');
 settingsPanels.forEach(({card,parent,next})=>{
  const actions=footer.querySelector('.vision-ai-actions,.merchant-profiles-actions');
  if(actions)card.appendChild(actions);
  card.classList.remove('in-panel');
  if(parent)parent.insertBefore(card,next&&next.parentElement===parent?next:null)
 });
 footer.hidden=true;footer.textContent='';
 settingsPanels.clear();
}
function closeSheet(animate=true){
 const panel=$('sheet');if(!panel?.open)return;if(sheetClosing&&animate)return;if(panel.classList.contains('bill-receipt-screen'))animate=false;BillReportUI.closed();sheetClosing=true;panel.classList.add('sheet-closing');
 resetBackupFlow();
 const finish=()=>{const t=document.querySelector('.toast');if(t&&t.parentElement===panel)document.body.appendChild(t);FluidMotion.stop(panel);panel.close();panel._categoryBack=null;panel.classList.remove('category-sheet');restoreSettingsPanels();RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-content').textContent='';panel.classList.remove('capture-viewer','sheet-closing','native-picker-sheet','sheet-expanded','sheet-resizing','sheet-full');panel.style.height='';panel.style.maxHeight='';sheetClosing=false;if(page==='assistant'&&typeof AssistantScreen!=='undefined'&&typeof AssistantScreen.refresh==='function')AssistantScreen.refresh();if(panel._returnControl?.isConnected)panel._returnControl.focus({preventScroll:true})};
 if(animate)FluidMotion.run(panel,sheetAnchor,true,finish,null);else finish();
}
function backFromSheet(){
 if($('sheet')._categoryBack)$('sheet')._categoryBack();
 else closeSheet();
}
$('sheet').addEventListener('cancel',e=>{e.preventDefault();if(!BillReportUI.back())backFromSheet()});
$('sheet').addEventListener('click',e=>{const panel=$('sheet');if(e.target===panel&&!panel.classList.contains('sheet-full')){const r=panel.getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)closeSheet()}});
function about(){if(native?.aboutFrom)native.aboutFrom(nativeOrigin(document.querySelector('.about-app')));else if(native)native.about();else showSheet('关于拾账','<p class="sheet-copy">拾账 · ShiZhang<br>基于花有谱 · GPL-3.0-only<br>原作者及第三方署名见 NOTICE.md</p>')}
$('popup-editor-entry').onclick=()=>{
 if(native?.openPopupEditor)native.openPopupEditor();
 else notify('请在拾账应用中设置弹窗');
};
$('popup-debug-entry').onclick=()=>{
 if(native?.previewSavedPopup)native.previewSavedPopup();
 else notify('请在拾账应用中试播弹窗');
};
function matchesStoredCategory(values){
 if(!draft?.id)return false;
 const direction=draft._storedDirection??records.find(record=>record.id===draft.id)?.direction??draft.direction;
 return values.direction===direction&&values.category===(draft._storedCategory??draft.category);
}
// 将操作号与待提交内容一起保存在草稿中。桥返回丢失或页面恢复时沿用原号。
function savePayload(operation,values,record=null){
 const choice=operation.choice;
 const explicit=choice&&choice.direction===values.direction&&choice.path===values.category;
 const origin=record?.id?(record.state==='REVIEW'?'REVIEW':'EDIT'):'MANUAL';
 const once=explicit&&origin==='EDIT'&&record.state==='POSTED';
 const payload=JSON.stringify(once?[values,origin,'once']:[values,explicit?origin:null]);
 if(!operation.opId||operation.payload!==payload){
  const random=crypto.getRandomValues(new Uint8Array(16));
  operation.opId=Array.from(random,byte=>byte.toString(16).padStart(2,'0')).join('');
  operation.payload=payload;
 }
 const identity={opId:operation.opId,recordUid:record?.uid??null,expectedRev:record?.expectedRev??'0'};
 const body={...values,...identity};
 if(explicit)body.intent={...identity,key:choice,origin,confirmed:true};
 if(once)body.categoryOnce=true;
 remember();
 return JSON.stringify(body);
}
function submitDraft(confirmDuplicate=false){if(recordPanelClosing||!draft||readOnlyImageReview())return;if(draft?.refund&&draft.state!=='POSTED'){if(draft.netRefund)previewNetRefund();else if(draft.refundCandidateCount>0)chooseRefundTarget();return}if(working){notify('正在识别，请稍候');return}const values=readDraft();
 const type=values.direction==='INCOME'?'income':'expense';
 if(!matchesStoredCategory(values)&&!categoryGroupFor(categoryGroups(type),values.category)){notify('请选择当前收支方向下的可用分类');return}
 $('amount').parentElement.classList.remove('error-field');if(!/^\d+(\.\d{1,2})?$/.test(values.amount)||(Number(values.amount)<0||(Number(values.amount)===0&&!(draft?.refund&&draft.state==='POSTED'&&draft.amountCents===0)))){$('amount').parentElement.classList.add('error-field');$('amount').focus();notify('请输入大于零、最多两位小数的金额');return}if(!Number.isFinite(values.occurredAt)){$('occurred-at').focus();notify('请选择有效交易时间');return}if(!native){notify('请在 Android 应用中保存账单');return}
 if(!draft.operation)draft.operation={};
 const body=savePayload(draft.operation,{...values,id:draft.id||0,recognitionTaskId:draft.recognitionTaskId||0,shareTaskId:draft.shareTaskId||0,confirmDuplicate},draft);
 let result;
 try{result=JSON.parse(native.save(body))}catch(_){notify('未收到保存结果，请重试');return}
 if(result?.duplicateRequired){
  showSheet('疑似重复，仍然保存？','<p class="sheet-copy">这笔账单可能已从其他渠道记录，请核对后再确认。</p><div class="sheet-actions"><button onclick="closeSheet()">返回核对</button><button class="primary" id="confirm-duplicate">仍然保存</button></div>');
  $('confirm-duplicate').onclick=()=>submitDraft(true);return;
 }
 if(result?.ok!==true){notify(result?.error||'保存失败，请重试');return}
 const edited=draft.state==='POSTED',choice=draft.operation.choice;
 // 先完整保存并关闭账单，再用原生回执里的商户和分类确认场景，避免读到旧草稿或动画回收面板。
 const requestScene=edited&&draft.operation.rememberScene&&choice?.direction===values.direction&&choice.path===values.category;
 const {id,uid}=draft;
 if(!manualReview)filter=values.direction==='INCOME'?'income':'expense';
 refresh();
 cancelEditor(true,requestScene?()=>MerchantScenes.fromRecord(result.sceneRecord,id,uid):null);
 if(!requestScene)notify(edited?'修改已保存':'记账成功');
}
function restoreState(state){if(!state)return;month=/^\d{4}-\d{2}$/.test(state.month)?state.month:month;filter=state.filter==='income'?'income':'expense';draft=state.draft||null;editorBaseline=typeof state.editorBaseline==='string'?state.editorBaseline:null;if(draft)updateEditor();previewUrl=state.previewUrl||'';if(state.manual){manualType=state.manual.type==='income'?'income':'expense';manualCategory=state.manual.category||'餐饮';manualOperation=state.manual.operation||{};
 manualOperations={...state.manual.operations};manualCategories={...state.manual.categories};
 $('manual-amount').value=state.manual.amount||'';$('manual-note').value=state.manual.note||'';$('manual-note-count').textContent=$('manual-note').value.length+'/500'}statsReimbursement=['','required','notRequired'].includes(state.statsReimbursement)?state.statsReimbursement:'';assetsHidden=!!state.assetsHidden;go(['ledger','import','settings','manual','stats','assets','account-detail','vision-ai','merchant-profiles','panel-library'].includes(state.page)?state.page:'ledger');shareImport=state.shareImport||null;
 if(shareImport&&!shareImport.interrupted&&!shareImport.finished&&draft?.shareTaskId===shareImport.taskId){working=true;importAi=!!shareImport.ai}
 manualImport=state.manualImport||null;manualReview=!!state.manualReview;refresh();if(draft){updateEditor();if(state.recordPanel)showRecordPanel(null)}if(state.manualPanel)beginManual(false);RecordExperience.restore(state.manualSelection);AccountExperience.restore(state.accountDetail);BillReportUI.restore(state.billReport);remember()}
window.LedgerUI={getState,back(){if(BillReportUI.back())return true;if($('stats-reimbursement').open){$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus();return true}if(window.LedgerSetup?.isOpen()){window.LedgerSetup.close();return true}if($('sheet').open){backFromSheet();return true}if(manualOpen||manualClosing){if(!manualClosing)backManual();return true}if(recordPanelOpen||recordPanelClosing){if(!recordPanelClosing)cancelEditor();return true}if(searching){setSearchOpen(false);return true}if(page==='account-detail'){go('assets');return true}if(page==='vision-ai'){go('settings');return true}if(page==='merchant-profiles'){go('settings');return true}if(page==='panel-library'){go('settings');return true}if(page!=='ledger'){go('ledger');return true}return false},event(type,data){switch(type){case'csvExportPreview':LedgerExport.result(data);break;case'csvExportError':exportError(data);break;case'csvExportCancelled':showBillExport(typeof data==='string'?JSON.parse(data):data);break;case'billReport':BillReportUI.result(data);break;case'reportExport':BillReportUI.exportResult(data);break;case'backupMigrationOpened':case'backupDiscovery':case'backupRestorePreview':handleBackupEvent(type,data);break;case'backupMigrationReceipt':showBackupMigrationReceipt(data);break;case'fileOperation':if(data){showSheet('文件处理中',`<div class="export-progress" role="status"><span class="recognition-spinner" aria-hidden="true"></span><p>${escapeText(data)}…</p></div>`);$('sheet').dataset.fileOperation='true'}else if($('sheet').dataset.fileOperation){closeSheet();delete $('sheet').dataset.fileOperation}break;case'permissionSetup':window.LedgerSetup?.render(data);break;case'fontScale':document.body.classList.toggle('large-text',data>=1.4);document.body.style.setProperty('--scaled-fab-font',`${35/Math.max(1,data)}px`);break;case'refresh':{const listChanged=refresh();if(page==='stats')StatisticsDisplay.refresh(listChanged);if(page==='vision-ai'||settingsPanels.has('vision-ai'))drawVisionAi();if(page==='assistant'&&typeof AssistantScreen!=='undefined'&&typeof AssistantScreen.refresh==='function')AssistantScreen.refresh();if(listChanged){if(page==='assets')drawAssets();if(page==='account-detail')AccountExperience.renderDetail();if(page==='manual'||manualOpen)drawCategories()}break;}case'navigate':go(data);break;case'message':notify(data);break;case'restoreState':restoreState(data);break;case'openRecord':case'preview':case'importStatus':case'importError':handleImportEvent(type,data);break;case'quickEntryParsed':if(typeof LedgerFeatures!=='undefined')LedgerFeatures.onQuickEntryParsed(data);break}}};
document.querySelectorAll('[data-filter]').forEach(b=>b.onclick=()=>{filter=b.dataset.filter;viewLimit=200;refresh();remember()});
document.querySelectorAll('[data-channel]').forEach(s=>s.onclick=()=>setChannel(s.dataset.channel,s.getAttribute('aria-checked')!=='true'));
$('month').onclick=()=>{showSheet('选择账本月份',`<input id="month-picker" class="month-input" type="month" value="${month}" min="2000-01" max="2100-12"/><div class="sheet-actions"><button id="month-prev">上个月</button><button id="month-next">下个月</button><button class="primary" id="month-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');const move=delta=>{const [y,m]=$('month-picker').value.split('-').map(Number),d=new Date(y,m-1+delta,1);const value=localTime(d.getTime()).slice(0,7);if(value>='2000-01'&&value<='2100-12')$('month-picker').value=value};$('month-prev').onclick=()=>move(-1);$('month-next').onclick=()=>move(1);$('month-apply').onclick=()=>{const value=$('month-picker').value;if(value&&$('month-picker').checkValidity()){month=value;viewLimit=200;refresh();closeSheet();remember()}}};
function updateRecordLifestyle(){
 const entry=$('record-life-setting'),path=$('category').dataset.value;
 entry.hidden=!draft?.id||draft.state!=='POSTED'||$('direction').dataset.value!=='EXPENSE'||!path||readOnlyImageReview();
 entry.onclick=entry.hidden?null:()=>LifestyleSettings.open([path],path,accounts);
}
function setRecordCategory(direction,path,explicit=false){
 draft.operation=explicit?{choice:{direction,path}}:{};
 $('direction').dataset.value=direction;
 $('direction').textContent=direction==='INCOME'?'收入':'支出';
 $('category').dataset.value=path;
 updateAmountSign();
 RecordExperience.render();
 MerchantScenes.recordOption();
 updateRecordLifestyle();
}
function openCategorySheet(direction=$('direction').dataset.value){
 // 收支与分类一起确认，关闭或取消新增时保留原编辑值。
 const type=direction==='INCOME'?'income':'expense';
 const current=direction===$('direction').dataset.value?$('category').dataset.value:'';
 const groups=categoryGroups(type),selected=categoryGroupFor(groups,current);
 const directions=draft?.refund?'':`<div class="direction-choices" role="group" aria-label="收支类型">${[['expense','支出'],['income','收入']].map(([value,label])=>`<button type="button" data-direction="${value.toUpperCase()}" class="${type===value?'active':''}" aria-pressed="${type===value}">${label}</button>`).join('')}</div>`;
 showSheet(draft?.refund?'分类':'分类与收支方向',directions+'<div class="category-tools"></div><div class="category-grid" id="record-category-grid"></div>');
 if(draft?.id){
  const more=document.createElement('button');
  more.type='button';more.id='record-more-button';more.className='sheet-row';
  more.textContent='标签与更多信息';
  // 切换方向只是在预览分类，选定分类前不能借此打开收入账单的支出控件。
  more.hidden=direction==='INCOME'||$('direction').dataset.value==='INCOME';
  more.onclick=RecordExperience.showSupplement;
  $('record-category-grid').after(more);
 }
 $('sheet-content').querySelectorAll('[data-direction]').forEach(button=>button.onclick=()=>{
  if(button.dataset.direction!==direction)openCategorySheet(button.dataset.direction);
 });
 renderCategoryPicker($('record-category-grid'),type,groups,current,selected?.name||'',path=>{
  setRecordCategory(direction,path,true);
  closeSheet();remember();
 });
}
$('category').onclick=()=>openCategorySheet();

$('direction').onclick=()=>{
 if(draft?.refund)return;
 const type=$('direction').dataset.value==='INCOME'?'expense':'income';
 const groups=categoryGroups(type),current=$('category').dataset.value;
 if(!groups.length){notify('请选择可用分类');return}
 setRecordCategory(type.toUpperCase(),categoryGroupFor(groups,current)?current:groups[0].name);
 remember();
};
$('time-label').onclick=()=>{showSheet('修改交易时间',`<input id="time-picker" class="month-input" type="datetime-local" value="${$('occurred-at').value}"/><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="time-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');$('time-apply').onclick=()=>{const value=$('time-picker').value;if(value&&$('time-picker').checkValidity()){$('occurred-at').value=value;updateTimeChip();closeSheet();remember()}}};
$('import-form').onsubmit=e=>{e.preventDefault();submitDraft()};$('import-form').oninput=remember;
$('refund-match').onclick=chooseRefundTarget;
function merchantIconExplanation(record){
const reason=record?.iconDetails?.match(/(?:^|;\s*)reason=(\w+)/)?.[1];
const cropReason={image_size:'截图大小不符合裁剪要求',image_dimensions:'截图尺寸无效',out_of_bounds:'图标位置超出截图范围',too_small:'图标区域太小',aspect_ratio:'区域比例不符合图标要求',too_large:'图标区域过大',decode_failed:'截图无法读取',no_detail:'定位区域接近纯色，未保存为图标',encode_failed:'图标保存失败',processing_failed:'图标处理失败'}[reason];
return record?.iconStatus==='crop_rejected'&&cropReason?cropReason:{cached:'已使用本机商家图标',saved:'已提取并保存',missing_field:'未找到图标位置',not_visible:'未找到明确的商家图标',invalid_metadata:'图标位置信息无效',wrong_kind:'区域内容不是商家图标',confidence_low:'图标位置不够明确',invalid_box_or_confidence:'图标坐标、单位或置信度无效',crop_rejected:'定位区域未通过图片校验'}[record?.iconStatus];
}
$('raw-text-button').onclick=()=>{const status=merchantIconExplanation(draft);showSheet('识别原文',`${status?`<p class="sheet-copy">商家图标：${escapeText(status)}</p>`:''}<div class="raw-text">${escapeText(draft?.rawText||'')}</div>`)};
if($('task-diagnostics-button'))$('task-diagnostics-button').onclick=()=>{native?.openDiagnostics()};
function requestDelete(id,task=false){
 if(!task&&id===draft?.id&&readOnlyImageReview())return;
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 const record=task?recognitionTasks.find(t=>t.id===id):records.find(r=>r.id===id);
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(record?.status)){notify('正在识别，请稍后再删除');return}
 showSheet(task?'删除这次识别记录？':'删除这笔账单？',`<p class="sheet-copy">${task?'删除这次未入账的识别记录及本机截图，不影响其他账单。':`${escapeText(record?.merchant||'这笔账单')}${record?' · ¥ '+money(record.amountCents):''}，删除后将重新计算收支汇总。`}</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="danger" id="confirm-delete">确认删除</button></div>`);
 $('confirm-delete').onclick=()=>deleteEntry(id,task);
}
function deleteEntry(id,task=false){
 if(!task&&id===draft?.id&&readOnlyImageReview())return;
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(recognitionTasks.find(t=>t.id===id)?.status)){notify('正在识别，请稍后再删除');return}
 if(!native){notify('请在 Android 应用中删除记录');return}
 try{const result=JSON.parse(task?native.deleteTask(id):native.delete(id));if(!result.ok){notify(result.error||'删除失败');return}closeSheet();closeSwipeRows();viewKey='';refresh();if(page==='stats')drawStats();if(recordPanelOpen&&(task?draft?.recognitionTaskId===id:draft?.id===id))cancelEditor(true);if(!task&&result.expiresAt)showUndo({id,expiresAt:result.expiresAt});else notify('已删除')}catch(_){notify('删除失败，请重试')}
}
$('delete-record').onclick=()=>requestDelete(draft?.recognitionTaskId||draft?.id,!!draft?.recognitionTaskId);
// TODO(T3)：原生快照接入 migrationWritesEnabled 后沿用严格布尔值，缺字段的旧版保持关态。
// 此字段只更新 ZIP 文案。格式识别、确认和写入门禁均由原生负责。
let migrationWritesEnabled=false;
function migrationGateLabel(){return migrationWritesEnabled?'核对后可导入':'仅预览'}
function applyMigrationGate(payload,full=false){
 if(!full&&!Object.hasOwn(payload,'migrationWritesEnabled'))return;
 migrationWritesEnabled=payload.migrationWritesEnabled===true;
 for(const label of $('sheet-content').querySelectorAll('[data-migration-gate]'))label.textContent=migrationGateLabel();
}

// T3/T5 桥契约：请求 ID 由 Web 生成，原生回传同一个 ID。
// openBackupMigration(id) → backupMigrationOpened {requestId,ok}，ok 仅表示向导已打开。
// discoverBackupMigration(id) → backupDiscovery {requestId,status,oldAppVisible?,rows?,unavailableSources?}。
// selectBackupMigrationCandidate(id,discoveryId,candidateId) 使用不透明 ID，URI 及文件内容留在原生。
// openBackupRestore(id) 与候选选择 → backupRestorePreview {requestId,status,summary?}。
// 新协议用关联 requestId 的 CHECKING 表示进度，不复用旧桥的全局 fileOperation 面板。
// cancelBackupRequest(id) 可选。Web 总是先丢弃自己的请求，随后通知原生取消及清理。
let backupFlow=null,backupRequestNumber=0;
const backupSourceLabels=new Map([['DOWNLOADS','下载'],['SAF_TREE','已授权目录']]);
const nextBackupRequest=()=>`backup-${++backupRequestNumber}`;
function cancelNativeBackupRequest(requestId){
 if(!requestId)return;
 try{native?.cancelBackupRequest?.(requestId)}catch(_){/* 请求已在 Web 失效。 */}
}
function resetBackupFlow(){
 const flow=backupFlow;
 backupFlow=null;
 if(!flow)return;
 cancelNativeBackupRequest(flow.operation?.id);
 if(flow.discovery?.active)cancelNativeBackupRequest(flow.discovery.id);
}
function backupEventData(value){
 try{
  const data=typeof value==='string'?JSON.parse(value):value;
  return data&&typeof data==='object'&&!Array.isArray(data)?data:null;
 }catch(_){return null}
}
function reconciliationValue(value,isAmount){
 if(!isAmount)return Number.isSafeInteger(value)&&value>=0?String(value):'未提供';
 if(typeof value!=='string'||!/^-?\d+$/.test(value))return '未提供';
 // 原生传整数分字符串，按位格式化可保留超过 Number 安全范围的金额。
 const digits=value.replace(/^-/,'').padStart(3,'0');
 const integer=digits.slice(0,-2).replace(/\B(?=(\d{3})+(?!\d))/g,',');
 return `${value.startsWith('-')?'−':''}¥${integer}.${digits.slice(-2)}`;
}
function showBackupMigrationReceipt(value){
 const receipt=backupEventData(value);
 if(receipt?.status!=='COMMITTED'||typeof receipt.batchId!=='string'||!receipt.batchId)return;
 const {before,after}=backupEventData(receipt.reconciliation)||{};
 const metrics=[['账单数','billCount'],['支出笔数','expenseCount'],['支出合计','expenseCents'],
  ['收入笔数','incomeCount'],['收入合计','incomeCents'],['分类数','categoryCount'],
  ['截图引用数','screenshotRefCount'],['截图文件数','screenshotFileCount'],['账户数','accountCount']];
 const rows=metrics.map(([label,key])=>{
  const amount=key.endsWith('Cents');
  return `<tr><th scope="row">${label}</th><td>${reconciliationValue(before?.[key],amount)}</td><td>${reconciliationValue(after?.[key],amount)}</td></tr>`;
 }).join('');
 const body=backupEventData(before)||backupEventData(after)?
  `<h3 id="migration-reconciliation-title">迁移前后对账</h3>
   <table aria-labelledby="migration-reconciliation-title"><thead><tr><th scope="col">项目</th><th scope="col">迁移前</th><th scope="col">迁移后</th></tr></thead><tbody>${rows}</tbody></table>`:
  '<p class="sheet-copy">该回执未提供对账数据。</p>';
 restoreSettingsPanels();
 showSheet('迁移完成',`<section class="migration-reconciliation">${body}</section>
  <div class="sheet-actions"><button class="primary" id="migration-receipt-done" type="button">完成</button></div>`,{panel:true,full:true});
 $('migration-receipt-done').onclick=()=>closeSheet();
}
function finishBackupOperation(){
 backupFlow.operation=null;
 $('restore-cancel').hidden=true;
 $('migration-selection-cancel').hidden=true;
 $('restore-backup').removeAttribute('aria-busy');
}
function cancelBackupOperation(message){
 const operation=backupFlow?.operation;
 if(!operation||operation.merging)return;
 finishBackupOperation();
 if(message)$(operation.statusId).textContent=message;
 cancelNativeBackupRequest(operation.id);
}
function beginBackupOperation(kind,statusId,message,candidate){
 cancelBackupOperation('上一次选择已取消，可重新选择备份。');
 const operation={id:nextBackupRequest(),kind,statusId,candidate};
 backupFlow.operation=operation;
 if(backupFlow.discovery)backupFlow.discovery.previewSource=null;
 $(statusId).textContent=message;
 $('legacy-json-preview').hidden=true;
 return operation;
}
function revealMigrationGuide(){
 $('migration-guide').hidden=false;
 $('migration-backup').setAttribute('aria-expanded','true');
}
function openMigrationGuide(){
 if(!backupFlow)return;
 revealMigrationGuide();
 if(typeof native?.discoverBackupMigration==='function'&&typeof native?.selectBackupMigrationCandidate==='function'){
  $('migration-discovery').hidden=false;
  if(!backupFlow.discovery)scanMigrationCandidates();
 }else openManualMigration();
}
function openManualMigration(){
 const flow=backupFlow;
 if(!flow||flow.opening||flow.operation?.merging)return;
 const status=$('migration-status');
 if(flow.discovery?.pending)cancelMigrationScan();
 const opening={};
 flow.opening=opening;
 setTimeout(()=>{if(flow.opening===opening)flow.opening=null},700);
 if(typeof native?.openBackupMigration==='function'){
  const operation=beginBackupOperation('wizard',status.id,'正在打开向导。若未弹出，可再次手动选择。');
  try{native.openBackupMigration(operation.id)}catch(_){
   if(backupFlow?.operation===operation)receiveMigrationOpened({requestId:operation.id,ok:false});
  }
  return;
 }
 cancelBackupOperation('上一次选择已取消，可重新选择备份。');
 $('legacy-json-preview').hidden=true;
 status.textContent='当前版本无法打开迁移向导，未写入账本。请使用支持旧版迁移的拾账版本。';
 try{
  if(typeof native?.backup!=='function')return;
  // 旧桥的无返回值无法确认向导是否已打开，继续提供手选及导出指引。
  const response=native.backup('migration');
  if(backupFlow!==flow)return;
  if(response==null){
   status.textContent=`若未弹出向导，请使用支持旧版迁移的拾账版本。当前${migrationGateLabel()}。`;
   return;
  }
  status.textContent=backupEventData(response)?.ok===true
   ? `迁移向导已打开。当前${migrationGateLabel()}，退出后可重新选择备份。`
   : '迁移未完成，未写入账本。请重新打开向导检查备份。';
 }catch(_){/* 原生异常可能含文件信息。 */}
}
function receiveMigrationOpened(data){
 const operation=backupFlow?.operation;
 if(operation?.kind!=='wizard'||operation.id!==data.requestId)return;
 finishBackupOperation();
 if(data.ok!==true)backupFlow.opening=null;
 $('migration-status').textContent=data.ok===true?'迁移向导已打开。请在向导中核对备份。':'未打开迁移向导。请重试手动选择。';
}
function scanMigrationCandidates(){
 const flow=backupFlow;
 if(!flow)return;
 const previous=flow.discovery;
 const scan={id:nextBackupRequest(),active:true,pending:true,rows:[]};
 flow.discovery=scan;
 if(flow.operation?.kind==='candidate')cancelBackupOperation('备份列表已刷新，请重新选择。');
 if(previous?.active)cancelNativeBackupRequest(previous.id);
 $('legacy-json-preview').hidden=true;
 $('migration-discovery-status').textContent='正在查找本机可访问的备份…';
 renderMigrationCandidates();
 try{native.discoverBackupMigration(scan.id)}catch(_){
  if(backupFlow?.discovery===scan)receiveMigrationDiscovery({requestId:scan.id,status:'ERROR'});
 }
}
function cancelMigrationScan(){
 const scan=backupFlow?.discovery;
 if(!scan?.pending)return;
 receiveMigrationDiscovery({requestId:scan.id,status:'CANCELLED'});
 cancelNativeBackupRequest(scan.id);
}
function receiveMigrationDiscovery(data){
 const scan=backupFlow?.discovery;
 if(!scan?.active||scan.id!==data.requestId)return;
 const {status}=data;
 if(status==='OK'&&!scan.pending)return;
 if(!['OK','CANCELLED','REVOKED','ERROR'].includes(status))return;
 scan.pending=false;
 const unavailable=new Set(Array.isArray(data.unavailableSources)?data.unavailableSources:[]);
 if(status==='OK'){
  const rows=Array.isArray(data.rows)?data.rows:[];
  const ids=new Set();
  for(const row of rows){
   if(!row||typeof row.id!=='string'||!row.id||ids.has(row.id)||typeof row.displayName!=='string'
    ||!backupSourceLabels.has(row.source)||unavailable.has(row.source))continue;
   const {id,displayName,size,modifiedAt,source}=row;
   scan.rows.push({id,displayName,size,modifiedAt,source});
   ids.add(id);
   if(scan.rows.length===30)break;
  }
 }else if(status==='REVOKED'||status==='ERROR'){
  scan.rows=scan.rows.filter(row=>unavailable.size&&!unavailable.has(row.source));
 }else scan.rows=[];
 scan.active=status==='OK'||scan.rows.length>0;
 const operation=backupFlow.operation;
 if(operation?.kind==='candidate'&&!scan.rows.includes(operation.candidate)){
  cancelBackupOperation('备份已不可访问，请刷新或手动选择。');
 }
 if(scan.previewSource&&(status!=='OK'&&(!unavailable.size||unavailable.has(scan.previewSource)))){
  $('legacy-json-preview').hidden=true;
  scan.previewSource=null;
 }
 const appStatus=data.oldAppVisible===true?'已发现花有谱。':'未发现可访问的旧应用。';
 const count=scan.rows.length;
 $('migration-discovery-status').textContent={
  OK:appStatus+(unavailable.size?'部分来源无法访问，可刷新或手动选择。'
   :count?`找到 ${count} 份可选备份。`:'暂无可访问的备份，可手动选择。'),
  CANCELLED:'已取消查找，可刷新或手动选择。',
  REVOKED:'目录授权已失效，可刷新或手动选择。',
  ERROR:'暂时无法读取备份列表，可刷新或手动选择。'
 }[status];
 renderMigrationCandidates();
}
function renderMigrationCandidates(){
 const scan=backupFlow.discovery,list=$('migration-candidates');
 $('migration-refresh').disabled=scan.pending;
 $('migration-scan-cancel').hidden=!scan.pending;
 list.replaceChildren();
 list.hidden=!scan.rows.length;
 for(const row of scan.rows){
  const item=document.createElement('li'),button=document.createElement('button');
  const size=Number.isSafeInteger(row.size)&&row.size>=0?(row.size===0?'0 B':cloudSize(row.size)):'大小未知';
  const date=Number.isSafeInteger(row.modifiedAt)&&row.modifiedAt>0&&row.modifiedAt<=8.64e15?cloudDate(row.modifiedAt):'时间未知';
  button.type='button';
  button.innerHTML=`<b>${escapeText(row.displayName)}</b><small>${size} · ${date} · ${backupSourceLabels.get(row.source)}</small>`;
  button.onclick=()=>{
   if(backupFlow?.discovery!==scan||!scan.rows.includes(row)||backupFlow.operation?.kind==='candidate'||backupFlow.operation?.merging)return;
   const operation=beginBackupOperation('candidate','migration-status','正在检查所选备份…',row);
   $('migration-selection-cancel').hidden=false;
   $('migration-status').after($('legacy-json-preview'));
   try{native.selectBackupMigrationCandidate(operation.id,scan.id,row.id)}catch(_){
    if(backupFlow?.operation===operation)receiveBackupPreview({requestId:operation.id,status:'ERROR'});
   }
  };
  item.append(button);
  list.append(item);
 }
}
function openBackupRestore(){
 if(!backupFlow||backupFlow.operation?.kind==='restore')return;
 if(backupFlow.discovery?.pending)cancelMigrationScan();
 const operation=beginBackupOperation('restore','restore-status','请选择原始 ZIP 或旧版 JSON 文件。');
 $('restore-status').after($('legacy-json-preview'));
 $('restore-backup').setAttribute('aria-busy','true');
 $('restore-cancel').hidden=false;
 try{
  if(typeof native?.openBackupRestore==='function'){native.openBackupRestore(operation.id);return}
  if(typeof native?.backup==='function'){
   const reply=native.backup('restore');
   if(backupFlow?.operation!==operation)return;
   if(reply==null){finishBackupOperation();closeSheet();return}
   const result=backupEventData(reply);
   receiveBackupPreview({...result,requestId:operation.id,status:result?.status||'ERROR'});
   return;
  }
 }catch(_){/* 未取得可用结果时显示本地提示。 */}
 if(backupFlow?.operation===operation)receiveBackupPreview({requestId:operation.id,status:'ERROR'});
}
const backupPreviewErrors=new Map([
 ['E_BAD_UTF8','备份包含损坏的 UTF-8 字节，请重新从旧版导出。'],
 ['E_BAD_ZIP','ZIP 备份已损坏或校验失败，请重新导出原始 ZIP。'],
 ['E_CSV','CSV 只包含账单汇总，请选择旧版导出的完整备份。'],
 ['E_RAW_DB','裸 SQLite 数据库无法直接预览，请选择旧版导出的完整备份。'],
 ['E_BAD_IMAGE','备份图片无法通过校验，请重新导出备份。'],
 ['E_REVOKED','备份授权已失效，请刷新列表或手动选择文件。'],
 ['E_TREE_REVOKED','目录授权已失效，请刷新列表或手动选择文件。'],
 ['E_LOCKED','迁移已锁定，请保留原始备份，重新启动后复核。'],
 ['E_BAD_RECEIPT','迁移回执无法核验，请保留原始备份，等待恢复复核。'],
 ['E_PENDING_RECEIPT','迁移待恢复，请保留原始备份，重新启动后复核。'],
 ['E_UNAVAILABLE','暂时无法核验迁移回执，请稍后重试。'],
 ['E_INVALID','备份无法校验，请选择旧版原始 ZIP 或 JSON。']
]);
const backupPreviewStates=new Map([
 ['CANCELLED','已取消选择，可重新选择备份。'],
 ['REVOKED',backupPreviewErrors.get('E_REVOKED')],
 ['OPENED','请在原生页面继续核对备份。'],
 ['ZIP_PREVIEW','ZIP 已校验，请在原生向导中核对。'],
 ['LEGACY_MERGED','合并完成，采集已暂停。'],
 ['LEGACY_MERGED_PAUSE_FAILED','合并完成，采集暂停失败。请勿重复导入，请检查采集设置。'],
 ['HISTORICAL_COMMITTED','已找到历史对账回执，本次未写入。'],
 ['BAD_RECEIPT',backupPreviewErrors.get('E_BAD_RECEIPT')],
 ['PENDING_RECEIPT',backupPreviewErrors.get('E_PENDING_RECEIPT')]
]);
function receiveBackupPreview(data){
 const operation=backupFlow?.operation;
 if(!operation||operation.kind==='wizard'||operation.id!==data.requestId)return;
 const status=$(operation.statusId);
 if(data.status==='CHECKING'){status.textContent='正在校验备份…';return}
 if(operation.kind==='restore'&&data.status==='CONFIRM_LEGACY_MERGE'){
  if(!operation.merging)status.textContent='请在原生窗口确认合并。';
  return;
 }
 if(operation.kind==='restore'&&data.status==='MERGING_LEGACY_JSON'){
  operation.merging=true;
  $('restore-cancel').hidden=true;
  status.textContent='正在合并旧版账单…';
  return;
 }
 finishBackupOperation();
 if(data.status==='PREVIEW'&&data.summary&&typeof data.summary==='object'&&!Array.isArray(data.summary)){
  status.textContent='';
  if(operation.candidate)backupFlow.discovery.previewSource=operation.candidate.source;
  renderLegacyJsonPreview(data.summary);
  return;
 }
 if(data.status==='REVOKED'&&operation.candidate){
  const scan=backupFlow.discovery;
  if(operation.candidate.source==='SAF_TREE'&&Array.isArray(data.unavailableSources)&&data.unavailableSources.includes('SAF_TREE')){
   receiveMigrationDiscovery({requestId:scan.id,status:'REVOKED',unavailableSources:['SAF_TREE']});
  }else{
   scan.rows=scan.rows.filter(row=>row!==operation.candidate);
   const remaining=scan.rows.length;
   $('migration-discovery-status').textContent=remaining
    ? `有候选已不可访问，还可选择 ${remaining} 份备份。`
    : '暂无可访问的备份，可刷新或手动选择。';
   renderMigrationCandidates();
  }
 }
 status.textContent=backupPreviewErrors.get(data.errorCode)||backupPreviewStates.get(data.status)
  ||'无法预览这个备份。请选择旧版原始 ZIP 或 JSON 后重试。';
}
function renderLegacyJsonPreview(summary){
 const preview=$('legacy-json-preview');
 const balances=Array.isArray(summary.accountBalances)?summary.accountBalances:[];
 const balanceList=balances.filter(row=>row&&typeof row.label==='string').map(row=>{
  const amount=Number.isSafeInteger(row.balanceCents)&&row.status!=='NOT_PROVIDED'?`¥ ${money(row.balanceCents)}`:'';
  const projected=amount&&Number.isSafeInteger(row.projectedBalanceCents)?row.projectedBalanceCents:null;
  const state=row.status==='NOT_PROVIDED'?'备份未提供':projected===null?'无法试算':
   row.status==='VERIFIED'&&projected===row.balanceCents?'试算与来源余额一致':
   projected!==row.balanceCents?'试算与来源余额有差额，尚未核实':'已试算，结论尚未核实';
  const trial=projected===null?'':`试算期末 ¥ ${money(projected)} · `;
  return `<div><dt>${escapeText(row.label)}</dt><dd>${amount?`${amount} · `:''}${trial}${state}</dd></div>`;
 }).join('');
 const details=[
  ['冲突',summary.conflicts],['备份未提供',summary.missing],['版本不适用',summary.notApplicable]
 ].map(([label,values])=>{
  const items=Array.isArray(values)?values.filter(value=>typeof value==='string'&&value.trim()):[];
  return items.length?`<h4>${label}</h4><ul>${items.map(item=>`<li>${escapeText(item)}</li>`).join('')}</ul>`:'';
 }).join('');
 const media=[
  ['Base64 历史截图',summary.embeddedScreenshotCount],['报销标记',summary.reimbursementMarkedCount],
  ['报销附件声明',summary.reimbursementDeclarationCount],['缺原件',summary.reimbursementMissingOriginalCount],
  ['已核验报销原件',summary.reimbursementVerifiedOriginalCount]
 ].map(([label,count])=>`<div><dt>${label}</dt><dd>${Number.isSafeInteger(count)&&count>=0?count:'未提供'}</dd></div>`).join('');
 const originals=(Array.isArray(summary.reimbursementOriginals)?summary.reimbursementOriginals:[])
  .filter(row=>row?.status==='MISSING'&&Number.isSafeInteger(row.ordinal)&&row.ordinal>0).map(row=>{
   const count=Number.isSafeInteger(row.affectedEntityCount)&&row.affectedEntityCount>0?` · 影响 ${row.affectedEntityCount} 项关联资料，无法核对`:' · 无账单关联';
   const accounts=Array.isArray(row.affectedAccounts)?row.affectedAccounts.filter(label=>typeof label==='string').map(escapeText):[];
   return `<li>附件声明 ${row.ordinal} · 缺原件${count}${accounts.length?` · 账户 ${accounts.join('、')}`:''}</li>`;
  }).join('');
 preview.innerHTML=`
  <h3 id="legacy-json-title">旧版 JSON · 仅预览</h3>
  <p>${Number.isSafeInteger(summary.version)&&summary.version>0?`备份版本 v${summary.version}。`:''}带资产关联的旧 JSON 仅供核对。需要迁移时，请用旧版导出的完整 ZIP。</p>
  ${balanceList?`<h4>账户余额</h4><dl>${balanceList}</dl>`:''}
  ${details}
  <h4>历史截图和报销附件</h4><dl>${media}</dl>
  ${originals?`<h4>缺原件明细</h4><ol>${originals}</ol>`:''}`;
 preview.hidden=false;
 preview.focus();
}
function handleBackupEvent(type,value){
 const data=backupEventData(value);
 if(!data||typeof data.requestId!=='string')return;
 if(type==='backupMigrationOpened')receiveMigrationOpened(data);
 else if(type==='backupDiscovery')receiveMigrationDiscovery(data);
 else receiveBackupPreview(data);
}
function showDataTools(){
 showSheet('账单与备份',`
  <button class="sheet-row" id="migration-backup" aria-controls="migration-guide" aria-expanded="false">
   <span><b>从旧版迁移</b><small>选择备份，核对账单与账户余额 · ZIP <span data-migration-gate>${migrationGateLabel()}</span></small></span><span aria-hidden="true">›</span>
  </button>
  <section id="migration-guide" aria-label="旧版迁移指引" hidden>
   <p id="migration-status" role="status"></p>
   <ol>
    <li>在旧版花有谱打开「账单与备份 → 完整备份」，用系统保存界面将 ZIP 存到自己能找到的共享位置。菜单名称可能随旧版版本而异。</li>
    <li>保留旧应用和原 ZIP，先别卸载。回到拾账，选择原 ZIP，无需解压或重新打包。</li>
   </ol>
   <p>CSV、截图和单独的数据库无法完整迁移。只有旧 JSON 时，可以查看余额和缺项。</p>
   <div class="backup-actions">
    <button type="button" id="migration-manual">手动选择备份</button>
    <button type="button" id="migration-selection-cancel" hidden>取消选择</button>
   </div>
   <section id="migration-discovery" aria-labelledby="migration-discovery-title" hidden>
    <h3 id="migration-discovery-title">本机备份候选</h3>
    <p id="migration-discovery-status" role="status"></p>
    <div class="backup-actions">
     <button type="button" id="migration-refresh">刷新列表</button>
     <button type="button" id="migration-scan-cancel" hidden>取消查找</button>
    </div>
    <ul id="migration-candidates" hidden></ul>
   </section>
  </section>
  <button class="sheet-row" id="import-bills"><span><b>导入账单</b><small>通用 CSV / 钱迹模板 / 咔皮记账 Excel · 预览后导入</small></span><span aria-hidden="true">›</span></button>
  <button class="sheet-row" id="export-bills"><span><b>导出账单</b><small>CSV 表格 · 查看或迁移到其他记账应用</small></span><span aria-hidden="true">›</span></button>
  <button class="sheet-row" id="export-backup"><span><b>完整备份</b><small>ZIP · 账单、截图、商户图标及账户</small></span><span aria-hidden="true">›</span></button>
  <button class="sheet-row" id="restore-backup" aria-controls="restore-status"><span><b>恢复备份</b><small>ZIP <span data-migration-gate>${migrationGateLabel()}</span> · 带资产旧版 JSON 仅预览</small></span><span aria-hidden="true">›</span></button>
  <p id="restore-status" role="status"></p>
  <section id="legacy-json-preview" aria-labelledby="legacy-json-title" tabindex="0" hidden></section>
  <div class="backup-actions"><button type="button" id="restore-cancel" hidden>取消选择</button></div>
  <button class="sheet-row" id="cloud-backup-entry"><span><b>云端备份</b><small>WebDAV / S3 兼容存储 · 手动备份与恢复指引</small></span><span aria-hidden="true">›</span></button>`,{panel:true,subtitle:'旧版迁移、账单导入导出与备份',full:true});
 backupFlow={operation:null,discovery:null,opening:null};
 $('migration-backup').onclick=openMigrationGuide;
 $('migration-manual').onclick=openManualMigration;
 $('migration-selection-cancel').onclick=()=>cancelBackupOperation('已取消选择，可重新选择备份。');
 $('migration-refresh').onclick=scanMigrationCandidates;
 $('migration-scan-cancel').onclick=cancelMigrationScan;
 $('import-bills').onclick=()=>{closeSheet();native?.importBills?.()};
 $('export-bills').onclick=()=>showBillExport();
 $('export-backup').onclick=()=>{closeSheet();native?.backup?.('export')};
 $('restore-backup').onclick=openBackupRestore;
 $('restore-cancel').onclick=()=>cancelBackupOperation('已取消选择，可重新选择备份。');
 $('cloud-backup-entry').onclick=()=>{closeSheet();refresh();setTimeout(showCloudBackup,120)};
}
function cloudSize(bytes){if(!bytes)return '大小未知';const units=['B','KB','MB','GB'];let value=bytes,index=0;while(value>=1024&&index<units.length-1){value/=1024;index++}return (index?value.toFixed(1):value)+' '+units[index]}
function cloudDate(at){if(!at)return '时间未知';const d=new Date(at);return `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')} ${String(d.getHours()).padStart(2,'0')}:${String(d.getMinutes()).padStart(2,'0')}`}
function cloudFilesHtml(files){
 if(!files||!files.length)return '<p class="sheet-copy">还没有云端备份。点「立即备份」上传第一份。</p>';
 return files.map((f,index)=>`<div class="sheet-row cloud-file">
  <span><b>${escapeText(f.name)}</b><small>${cloudSize(f.size)} · ${cloudDate(f.modifiedAt)}</small></span>
  <span class="cloud-file-actions">
   <button type="button" data-cloud-restore="${escapeText(f.name)}" aria-expanded="false" aria-controls="cloud-guide-${index}">恢复指引</button>
   <button type="button" data-cloud-delete="${escapeText(f.name)}">删除</button>
  </span>
  <p class="sheet-copy" id="cloud-guide-${index}" hidden>请用 WebDAV 或 S3 客户端将原始 ZIP 保存到本机，无需解压。然后打开拾账「设置 → 账单与备份 → 从旧版迁移」，选择原 ZIP 进行预览。</p>
 </div>`).join('');
}
const S3_PRESETS={
 rustfs:{label:'RustFS',endpointPlaceholder:'http://192.168.1.10:9000',region:'us-east-1',pathStyle:true},
 minio:{label:'MinIO',endpointPlaceholder:'http://192.168.1.10:9000',region:'us-east-1',pathStyle:true},
 r2:{label:'Cloudflare R2',endpointPlaceholder:'https://<account_id>.r2.cloudflarestorage.com',region:'auto',pathStyle:true},
 aws:{label:'AWS / 自定义',endpointPlaceholder:'https://s3.us-east-1.amazonaws.com',region:'us-east-1',pathStyle:false}
};
function showCloudBackup(type){
 const cb=cloudBackup||{},w=cb.webdav||{},s=cb.s3||{};
 const current=type||(cb.type==='S3'?'S3':'WEBDAV');
 const activeLabel=cb.type==='S3'?'S3 兼容':(cb.type==='WEBDAV'?'WebDAV':'未配置');
 const lastTime=cb.lastBackupAt?localTime(cb.lastBackupAt).slice(0,16).replace('T',' '):'';
 const summaryText=cb.lastBackupAt?`最近备份：${lastTime}${cb.lastBackupName?` · ${escapeText(cb.lastBackupName)}`:''}`:(cb.ready?'已配置完成，可随时立即备份':'尚未完成云端存储配置');
 const fields=current==='WEBDAV'?`
   <div class="cloud-form-grid">
    <label class="cloud-span-2">服务器地址<input id="cloud-url" value="${escapeText(w.url||'')}" placeholder="https://dav.example.com/remote.php/dav/files/me"/></label>
    <label>用户名<input id="cloud-user" value="${escapeText(w.username||'')}" autocomplete="username"/></label>
    <label>远端目录<input id="cloud-dir" value="${escapeText(w.remoteDir||'huayoupu')}"/></label>
    <label class="cloud-span-2">密码<div class="cloud-secret-wrap"><input id="cloud-secret" type="${'pass'+'word'}" placeholder="${w.hasSecret?'已保存，留空不修改':'必填'}" autocomplete="${'current-'+'pass'+'word'}"/><button type="button" id="cloud-secret-eye" aria-label="显示或隐藏密钥"><i class="fa-regular fa-eye" aria-hidden="true"></i></button></div></label>
   </div>`:`
   <div class="cloud-presets" role="group" aria-label="S3 服务商预设">
    ${Object.entries(S3_PRESETS).map(([id,p])=>`<button type="button" class="cloud-preset-chip" data-s3-preset="${id}">${escapeText(p.label)}</button>`).join('')}
   </div>
   <div class="cloud-form-grid">
    <label class="cloud-span-2">服务地址<input id="cloud-endpoint" value="${escapeText(s.endpoint||'')}" placeholder="http://192.168.1.10:9000 或 https://s3.example.com"/></label>
    <label>区域<input id="cloud-region" value="${escapeText(s.region||'us-east-1')}"/></label>
    <label>存储桶<input id="cloud-bucket" value="${escapeText(s.bucket||'')}"/></label>
    <label>Access Key<input id="cloud-access" value="${escapeText(s.accessKey||'')}" autocomplete="username"/></label>
    <label>目录前缀<input id="cloud-prefix" value="${escapeText(s.prefix||'huayoupu/')}"/></label>
    <label class="cloud-span-2">Secret Key<div class="cloud-secret-wrap"><input id="cloud-secret" type="${'pass'+'word'}" placeholder="${s.hasSecret?'已保存，留空不修改':'必填'}" autocomplete="${'current-'+'pass'+'word'}"/><button type="button" id="cloud-secret-eye" aria-label="显示或隐藏密钥"><i class="fa-regular fa-eye" aria-hidden="true"></i></button></div></label>
   </div>
   <label class="cloud-check"><input id="cloud-path-style" type="checkbox" ${s.pathStyle!==false?'checked':''}/> 路径风格（RustFS / MinIO / R2 建议勾选）</label>`;
 const status=cb.busy?'处理中…':(cb.testResult||cb.message||'');
 const fileCount=(cb.files||[]).length;
 showSheet('云端备份',`
  <div class="cloud-summary-card">
   <div class="cloud-summary-head"><b>备份状态</b><span class="cloud-badge${cb.ready?' is-ready':''}">${escapeText(activeLabel)}</span></div>
   <p class="sheet-copy" style="margin:0">${summaryText}</p>
   <p class="sheet-copy" style="margin:0">备份包含账单、识别历史、截图、商户图标和账户，仅传往你自己的存储。</p>
  </div>
  <section class="cloud-card">
   <div class="cloud-card-head"><h3>存储配置</h3></div>
   <fieldset class="cloud-type"><legend>存储类型</legend>
    <label><input type="radio" name="cloud-type" value="WEBDAV" ${current==='WEBDAV'?'checked':''}/> WebDAV</label>
    <label><input type="radio" name="cloud-type" value="S3" ${current==='S3'?'checked':''}/> S3 兼容</label>
   </fieldset>
   <div id="cloud-fields">${fields}</div>
   <p class="sheet-copy cloud-status-line" id="cloud-status" role="status">${escapeText(status)}</p>
   <div class="cloud-btn-row"><button type="button" id="cloud-test">测试连接</button><button type="button" class="primary" id="cloud-save">保存配置</button></div>
  </section>
  <section class="cloud-card">
   <div class="cloud-card-head"><h3>备份与同步</h3></div>
   <div class="cloud-btn-row"><button type="button" class="primary" id="cloud-run">立即备份</button><button type="button" id="cloud-list">刷新列表</button></div>
   ${typeof LedgerFeatures!=='undefined'?LedgerFeatures.renderCloudScheduleHtml(cb):''}
  </section>
  <section class="cloud-card">
   <div class="cloud-card-head"><h3>云端备份列表</h3><span class="cloud-count">${fileCount} 份</span></div>
   <div id="cloud-files">${cloudFilesHtml(cb.files||[])}</div>
  </section>`);
 document.querySelectorAll('input[name="cloud-type"]').forEach(input=>input.onchange=()=>showCloudBackup(input.value));
 document.querySelectorAll('[data-s3-preset]').forEach(btn=>btn.onclick=()=>{
  const preset=S3_PRESETS[btn.dataset.s3Preset];
  if(!preset)return;
  document.querySelectorAll('[data-s3-preset]').forEach(el=>el.classList.toggle('is-active',el===btn));
  if($('cloud-endpoint'))$('cloud-endpoint').placeholder=preset.endpointPlaceholder;
  if($('cloud-region'))$('cloud-region').value=preset.region;
  if($('cloud-path-style'))$('cloud-path-style').checked=preset.pathStyle;
 });
 if($('cloud-secret-eye'))$('cloud-secret-eye').onclick=()=>{
  const input=$('cloud-secret'),shown=input.type==='text';
  input.type=shown?'password':'text';
  $('cloud-secret-eye').innerHTML=`<i class="fa-regular fa-eye${shown?'':'-slash'}" aria-hidden="true"></i>`;
 };
 $('cloud-save').onclick=()=>saveCloud(false);
 $('cloud-test').onclick=()=>saveCloud(true);
 $('cloud-run').onclick=()=>cloudAction('backup','');
 $('cloud-list').onclick=()=>cloudAction('list','');
 if(typeof LedgerFeatures!=='undefined')LedgerFeatures.bindCloudSchedule();
 bindCloudFileActions();
}
function cloudFormPayload(){
 const type=document.querySelector('input[name="cloud-type"]:checked')?.value||'WEBDAV';
 if(type==='WEBDAV')return {type,url:$('cloud-url').value,username:$('cloud-user').value,remoteDir:$('cloud-dir').value,secret:$('cloud-secret').value};
 return {type,endpoint:$('cloud-endpoint').value,region:$('cloud-region').value,bucket:$('cloud-bucket').value,accessKey:$('cloud-access').value,prefix:$('cloud-prefix').value,pathStyle:$('cloud-path-style').checked,secret:$('cloud-secret').value};
}
function saveCloud(thenTest){
 if(!native?.saveCloudBackup){notify('请在 Android 应用中设置');return}
 const result=JSON.parse(native.saveCloudBackup(JSON.stringify(cloudFormPayload())));
 if(!result.ok){notify(result.error||'保存失败');return}
 if(thenTest){cloudAction('test','');return}
 refresh();notify('云备份设置已保存');showCloudBackup();
}
function cloudAction(action,name){
 if(!native?.cloudBackupAction){notify('请在 Android 应用中操作');return}
 const result=JSON.parse(native.cloudBackupAction(action,name));
 if(!result.ok){notify(result.error||'操作失败');return}
 refresh();showCloudBackup();setTimeout(pollCloud,400);
}
function pollCloud(){
 if(!document.getElementById('cloud-status'))return;
 refresh();
 const cb=cloudBackup||{},status=$('cloud-status'),files=$('cloud-files');
 if(status)status.textContent=cb.busy?'处理中…':(cb.testResult||cb.message||'');
 if(files){files.innerHTML=cloudFilesHtml(cb.files||[]);bindCloudFileActions()}
 if(cb.busy||cb.testing)setTimeout(pollCloud,700);
}
function bindCloudFileActions(){
 document.querySelectorAll('[data-cloud-restore]').forEach(button=>button.onclick=()=>{
  const guide=$(button.getAttribute('aria-controls'));
  guide.hidden=!guide.hidden;
  button.setAttribute('aria-expanded',String(!guide.hidden));
  if(!guide.hidden)guide.scrollIntoView({block:'nearest'});
 });
 document.querySelectorAll('[data-cloud-delete]').forEach(button=>button.onclick=()=>confirmCloudDelete(button.dataset.cloudDelete));
}
function confirmCloudDelete(name){
 showSheet('删除云端备份？',`<p class="sheet-copy">将从你的存储中删除 ${escapeText(name)}，本机账本不受影响。</p><div class="sheet-actions"><button type="button" onclick="showCloudBackup()">取消</button><button type="button" class="danger" id="cloud-delete-confirm">删除</button></div>`);
 $('cloud-delete-confirm').onclick=()=>cloudAction('delete',name);
}
function showBillExport(initial={}){
 const now=new Date(),today=`${now.getFullYear()}-${String(now.getMonth()+1).padStart(2,'0')}-${String(now.getDate()).padStart(2,'0')}`,monthStart=`${now.getFullYear()}-${String(now.getMonth()+1).padStart(2,'0')}-01`,from=initial.from||monthStart,through=initial.through||today,mode=initial.mode==='range'?'range':'all';
 showSheet('导出账单',`<fieldset class="export-mode"><legend>导出范围</legend><label><input type="radio" name="export-scope-mode" value="all" ${mode==='all'?'checked':''}/>全部账单</label><label><input type="radio" name="export-scope-mode" value="range" ${mode==='range'?'checked':''}/>按时间筛选</label></fieldset><div id="export-range-fields" hidden><label>开始日期<input id="export-from" type="date" value="${escapeText(from)}"/></label><label>结束日期<input id="export-through" type="date" value="${escapeText(through)}"/></label></div><p class="sheet-copy export-scope"></p><fieldset class="export-formats"><legend>选择格式</legend><label class="export-format"><input type="radio" name="export-format" value="general" checked/><span><b>通用账单 CSV</b><small>保留商户、订单号、备注及退款金额</small></span></label><label class="export-format"><input type="radio" name="export-format" value="qianji"/><span><b>钱迹导入模板</b><small>按钱迹官方模板整理，商户保留在备注</small></span></label></fieldset><p class="sheet-copy export-hint">可用 Excel / WPS 打开。金额为最终入账金额；截图请使用完整备份保存。</p><div class="sheet-actions"><button type="button" id="export-return">返回</button><button type="button" class="primary" id="export-start">继续</button></div>`);
 $('export-return').onclick=showDataTools;
 const formatChoices=document.querySelectorAll('input[name="export-format"]'),scopeChoices=document.querySelectorAll('input[name="export-scope-mode"]');
 const syncFormat=()=>formatChoices.forEach(input=>input.closest('.export-format').classList.toggle('is-selected',input.checked));
 const syncScope=()=>{const ranged=document.querySelector('input[name="export-scope-mode"]:checked').value==='range',filtered=ranged&&document.querySelector('input[name="export-format"]:checked').value==='general';$('export-range-fields').hidden=!filtered;$('export-start').textContent=document.querySelector('input[name="export-format"]:checked').value==='general'?'查看导出内容':'选择保存位置';document.querySelector('.export-scope').textContent=filtered?`按账单发生日期筛选 · ${$('export-from').value} 至 ${$('export-through').value}`:'通用 CSV 将导出全部已入账收支；钱迹模板保持原有导出范围';};
 formatChoices.forEach(input=>input.addEventListener('change',()=>{syncFormat();syncScope()}));scopeChoices.forEach(input=>input.addEventListener('change',syncScope));$('export-from').onchange=syncScope;$('export-through').onchange=syncScope;syncFormat();syncScope();
 $('export-start').onclick=()=>{
  const format=document.querySelector('input[name="export-format"]:checked').value,selectedMode=document.querySelector('input[name="export-scope-mode"]:checked').value;
  if(format==='qianji'){if(!native?.exportBills){notify('请在 Android 应用中导出');return}closeSheet();native.exportBills(format);return}
  const selectedFrom=selectedMode==='range' ? $('export-from').value : '',selectedThrough=selectedMode==='range' ? $('export-through').value : '';
  if(selectedMode==='range'&&(!selectedFrom||!selectedThrough||selectedFrom>selectedThrough)){notify('开始日期不能晚于结束日期');return}
  if(!native?.prepareCsvExport){notify('请在 Android 应用中导出');return}
  $('export-start').disabled=true;$('export-start').textContent='正在检查';LedgerExport.prepare(selectedMode,selectedFrom,selectedThrough);
 };
}
$('backup').onclick=showDataTools;
document.querySelectorAll('[data-payment-default-category]').forEach(select=>select.onchange=()=>{
 if(!native?.setPaymentDefaultCategory){notify('请在 Android 应用中设置默认类别');drawSettings();return}
 try{const result=JSON.parse(native.setPaymentDefaultCategory(select.dataset.paymentDefaultCategory,select.value));if(!result.ok)throw Error(result.error);refresh()}catch(e){notify(e.message||'无法保存默认类别');drawSettings()}
});
document.querySelectorAll('[data-payment-app]').forEach(button=>button.onclick=()=>{if(!native?.setPaymentApplication){notify('请在 Android 应用中设置支付自动识别');return}const enabling=button.getAttribute('aria-checked')!=='true';markPending(button.dataset.paymentApp,enabling?'正在开启…':'正在关闭…');native.setPaymentApplication(button.dataset.paymentApp,enabling);refreshSoon()});
if($('notification-auto-toggle'))$('notification-auto-toggle').onclick=()=>{if(!native?.setNotificationAuto){notify('请在 Android 应用中设置通知自动记账');return}const enabling=$('notification-auto-toggle').getAttribute('aria-checked')!=='true';native.setNotificationAuto(enabling);refreshSoon()};
if($('screenshot-watch-toggle'))$('screenshot-watch-toggle').onclick=()=>{if(!native?.setScreenshotWatch){notify('请在 Android 应用中设置截屏自动记账');return}const enabling=$('screenshot-watch-toggle').getAttribute('aria-checked')!=='true';native.setScreenshotWatch(enabling);refreshSoon()};
if($('voice-assistant-setup'))$('voice-assistant-setup').onclick=()=>{if(!native?.openAssistantSettings){notify('请在 Android 应用中设置系统数字助理');return}native.openAssistantSettings()};
if($('legacy-power-disable'))$('legacy-power-disable').onclick=()=>{if(!native?.disableLegacyAccessibility){notify('请在 Android 应用中操作');return}native.disableLegacyAccessibility();refreshSoon()};
if($('quick-tile-add'))$('quick-tile-add').onclick=()=>{if(!native?.requestAddQuickCaptureTile){notify('请在 Android 应用中添加快捷磁贴');return}native.requestAddQuickCaptureTile()};
function openAiCenterPanel(){
 visionFormLoaded=false;
 if($('vision-ai-note'))delete $('vision-ai-note').dataset.sticky;
 if($('vision-ai-models-status'))delete $('vision-ai-models-status').dataset.sticky;
 if($('asst-test-result'))delete $('asst-test-result').dataset.sticky;
 drawVisionAi();
 openSettingsPanel('vision-ai','AI 中心','统一管理模型服务、账本助手与 Token 消耗');
}
$('vision-ai-entry').onclick=openAiCenterPanel;
$('vision-ai-back').onclick=()=>go('settings');
$('merchant-profiles-entry').onclick=openMerchantProfiles;
$('merchant-migration-entry').onclick=openMigratedMerchants;
$('merchant-profiles-back').onclick=()=>go('settings');
if(typeof PanelLibrary!=='undefined')PanelLibrary.init();
if(typeof LedgerFeatures!=='undefined')LedgerFeatures.init();
$('vision-ai-provider').onchange=()=>{const provider=(visionAi?.providers||[]).find(p=>p.id===$('vision-ai-provider').value);if(provider){$('vision-ai-base-url').value=provider.baseUrl;$('vision-ai-model').value=provider.model}invalidateAssistantConsentOnServiceEdit()};
$('vision-ai-base-url').addEventListener('input',invalidateAssistantConsentOnServiceEdit);
$('vision-ai-api-key').addEventListener('input',invalidateAssistantConsentOnServiceEdit);
$('vision-ai-model').addEventListener('input',syncAssistantFormControls);
$('vision-ai-toggle').onclick=()=>{const next=$('vision-ai-toggle').getAttribute('aria-checked')!=='true';if(next&&!$('vision-ai-consent').checked){notify('请先勾选数据发送说明');return}$('vision-ai-toggle').setAttribute('aria-checked',String(next))};
$('vision-ai-capability').onclick=()=>{const next=$('vision-ai-capability').getAttribute('aria-checked')!=='true';$('vision-ai-capability').setAttribute('aria-checked',String(next))};
if($('asst-enabled'))$('asst-enabled').onclick=()=>{
 const next=$('asst-enabled').getAttribute('aria-checked')!=='true';
 $('asst-enabled').setAttribute('aria-checked',String(next));
 syncAssistantFormControls();
};
if($('asst-chat-consent'))$('asst-chat-consent').onchange=()=>{
 if($('asst-test-result'))delete $('asst-test-result').dataset.sticky;
 syncAssistantFormControls();
};
function testAssistantInAiCenter(withTools){
 const resultEl=$('asst-test-result');
 if(!native?.testAssistant){notify('请在 Android 应用中测试');return}
 if(resultEl){delete resultEl.dataset.sticky;resultEl.hidden=false;resultEl.classList.remove('is-error');resultEl.textContent='测试中…'}
 native.testAssistant(withTools);
 const poll=()=>{
  try{
   const latest=JSON.parse(native.assistantSnapshot());
   assistantConfigCache=latest;
   if(resultEl&&latest?.testResult){resultEl.hidden=false;resultEl.textContent=latest.testResult}
  }catch(_){}
 };
 setTimeout(poll,1200);
 setTimeout(poll,4000);
}
if($('asst-test'))$('asst-test').onclick=()=>testAssistantInAiCenter(false);
if($('asst-probe'))$('asst-probe').onclick=()=>testAssistantInAiCenter(true);
if($('ai-open-assistant'))$('ai-open-assistant').onclick=()=>{closeSheet(false);go('assistant')};
if($('vision-ai-key-eye'))$('vision-ai-key-eye').onclick=()=>{const input=$('vision-ai-api-key'),shown=input.type==='text';input.type=shown?'password':'text';$('vision-ai-key-eye').innerHTML=`<i class="fa-regular fa-eye${shown?'':'-slash'}" aria-hidden="true"></i>`};
if($('vision-ai-key-paste'))$('vision-ai-key-paste').onclick=async()=>{
 const input=$('vision-ai-api-key');
 let text='';
 try{
  if(native?.readClipboardText){const res=JSON.parse(native.readClipboardText());if(res?.ok)text=res.text||''}
  else if(navigator.clipboard?.readText){text=(await navigator.clipboard.readText()||'').trim()}
 }catch(_){}
 if(!text){notify('剪贴板为空或无法读取');return}
 input.value=text;input.focus({preventScroll:true});
 invalidateAssistantConsentOnServiceEdit();
 notify('已粘贴 API Key');
};
if($('ai-token-reset'))$('ai-token-reset').onclick=()=>{
 if(!native?.resetAiTokenUsage){notify('请在 Android 应用中重置');return}
 try{
  const result=JSON.parse(native.resetAiTokenUsage());
  notify(result?.ok?'已清空 Token 统计':(result?.error||'重置失败'));
  if(result?.ok){viewKey='';refresh();drawVisionAi()}
 }catch(_){notify('重置失败，请重试')}
};
$('vision-ai-save').onclick=()=>{
 const noteEl=$('vision-ai-note');
 if(!native?.saveVisionAi){notify('请在 Android 应用中设置');return}
 try{
  const baseUrl=$('vision-ai-base-url').value.trim();
  const model=$('vision-ai-model').value.trim();
  const apiKey=$('vision-ai-api-key').value;
  const asstToggle=$('asst-enabled'),asstChatEl=$('asst-chat-consent'),asstSummaryEl=$('asst-summary-consent');
  const hasAsstControls=!!(asstToggle&&asstChatEl&&asstSummaryEl);
  const asstEnabled=hasAsstControls?asstToggle.getAttribute('aria-checked')==='true':false;
  const asstChatConsent=hasAsstControls&&asstEnabled&&asstChatEl.checked;
  const asstSummaryConsent=asstChatConsent&&asstSummaryEl.checked;
  if(asstChatConsent){
   const hasKey=(!!visionAi?.hasApiKey&&!visionAi?.keyBroken)||apiKey.trim().length>0;
   if(!baseUrl||!model||!hasKey){
    const err='开启账本助手对话授权前，请先填写 API 地址、模型名称和 API Key';
    if(noteEl){noteEl.textContent=err;noteEl.dataset.sticky='1'}
    notify(err);
    return;
   }
  }
  const result=JSON.parse(native.saveVisionAi(JSON.stringify({enabled:$('vision-ai-toggle').getAttribute('aria-checked')==='true',consent:$('vision-ai-consent').checked,provider:$('vision-ai-provider').value,baseUrl,model,retries:Number($('vision-ai-retries').value),apiKey,visionEnabled:$('vision-ai-capability').getAttribute('aria-checked')==='true'})));
  if(!result.ok){
   const msg=result.error||'保存失败';
   if(noteEl){noteEl.textContent=msg;noteEl.dataset.sticky='1'}
   notify(msg);
   return;
  }
  let asstError='';
  if(hasAsstControls&&native?.saveAssistant&&native?.assistantSnapshot){
   const latestAsst=JSON.parse(native.assistantSnapshot());
   const asstResult=JSON.parse(native.saveAssistant(JSON.stringify({
    enabled:asstEnabled,
    mode:'auto',
    chatConsent:asstChatConsent,
    summaryConsent:asstSummaryConsent,
    model:latestAsst.model||model,
    baseUrl:latestAsst.baseUrl||'',
    policyRevision:latestAsst.policyRevision,
   })));
   if(!asstResult.ok)asstError=asstResult.error||'账本助手设置保存失败';
  }
  const msg=asstError||'已保存 AI 与账本助手配置';
  if(noteEl){noteEl.textContent=msg;noteEl.dataset.sticky='1'}
  if($('asst-test-result'))delete $('asst-test-result').dataset.sticky;
  notify(msg);
  $('vision-ai-api-key').value='';
  visionFormLoaded=false;viewKey='';refresh();drawVisionAi();
  if(page==='assistant'&&typeof AssistantScreen!=='undefined'&&typeof AssistantScreen.refresh==='function')AssistantScreen.refresh();
 }catch(_){if(noteEl){noteEl.textContent='保存失败，请重试';noteEl.dataset.sticky='1'}notify('保存失败，请重试')}
};
$('vision-ai-test').onclick=()=>{
 const noteEl=$('vision-ai-note');if(noteEl)delete noteEl.dataset.sticky;
 if(!native?.testVisionAi){notify('请在 Android 应用中测试');return}
 native.testVisionAi();if(noteEl)noteEl.textContent='正在测试连接…';notify('正在测试连接…');
};
if($('vision-ai-fetch-models'))$('vision-ai-fetch-models').onclick=()=>{
 const statusEl=$('vision-ai-models-status'),noteEl=$('vision-ai-note');
 const showErr=msg=>{if(statusEl){statusEl.hidden=false;statusEl.classList.add('is-error');statusEl.dataset.sticky='1';statusEl.textContent=msg}if(noteEl)noteEl.textContent=msg;notify(msg)};
 const baseUrl=$('vision-ai-base-url').value.trim();
 const apiKey=$('vision-ai-api-key').value.trim();
 if(!baseUrl){showErr('请先选择服务商或填写 API 地址');return}
 if(!apiKey&&!visionAi?.hasApiKey){showErr('请先填写或粘贴 API Key');return}
 if(!native?.fetchVisionAiModels){showErr('请在 Android 应用中获取模型');return}
 if(statusEl){delete statusEl.dataset.sticky;statusEl.hidden=false;statusEl.classList.remove('is-error');statusEl.textContent='正在向服务商请求模型列表…'}
 if(noteEl)delete noteEl.dataset.sticky;
 try{
  const result=JSON.parse(native.fetchVisionAiModels(JSON.stringify({baseUrl,apiKey})));
  if(!result?.ok)showErr(result?.error||'获取模型失败');
  else notify('正在获取模型列表…');
 }catch(_){showErr('获取模型失败，请重试')}
};
if($('vision-ai-pick-model'))$('vision-ai-pick-model').onclick=()=>{
 const chips=$('vision-ai-model-chips');
 if(chips&&chips.children.length>0)chips.hidden=!chips.hidden;
};
document.querySelectorAll('[data-channel-info]').forEach(b=>b.onclick=()=>{const key=b.dataset.channelInfo,state=channels[key]||{};if(key==='ocr'&&state.enabled&&captureHealth.enabled&&!captureHealth.ready&&native?.repairCapture){native.repairCapture();return}if(key==='ocr'&&state.enabled&&native?.shakeStatus){native.shakeStatus();return}if(!state.enabled&&state.permitted)revokeChannel(key);else setChannel(key,!state.enabled)});
document.querySelector('.scanner').onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();viewOrPickImage()}};
function showCsvExportPreview(result){
 const scope=result.mode==='all'?'全部已入账账单':`${result.from} 至 ${result.through}`;
 const fields=['时间','分类','类型','金额','币种','商户','备注','账单UID','交易订单号','识别来源','来源应用','录入时间','时间来源','原付款金额','已退款金额','退款渠道','退款模式','退款单号','账单状态','标签','需要报销'];
 showSheet('确认导出',`<p class="sheet-copy">范围：${escapeText(scope)}<br/>账单数量：${result.count} 笔</p><p class="sheet-copy">将导出的字段（与 CSV 表头一致）：<br/>${fields.map(escapeText).join(' · ')}</p><div class="sheet-actions"><button type="button" id="export-preview-cancel">取消</button><button type="button" class="primary" id="export-preview-save">选择保存位置</button></div>`);
 $('export-preview-cancel').onclick=()=>showBillExport({mode:result.mode,from:result.from,through:result.through});$('export-preview-save').onclick=()=>{if(!native?.exportPreparedCsv){notify('请在 Android 应用中导出');return}closeSheet();native.exportPreparedCsv(result.token)};
}
window.showCsvExportPreview=showCsvExportPreview;
function exportError(value){let detail=typeof value==='string'?{message:value}:value||{};if(typeof value==='string'){try{detail=JSON.parse(value)}catch(_){}}const initial={mode:detail.mode,from:detail.from,through:detail.through};showBillExport(initial);notify(detail.message||'账单导出失败')}
document.querySelectorAll('i').forEach(i=>i.setAttribute('aria-hidden','true'));

// The second reference adds dedicated manual entry, statistics and local asset accounts.
let manualOperation={},manualOperations={};
let manualType='expense',manualCategory='餐饮',statsType='expense',assetsHidden=false,statsReimbursement='';
const chartColors=['#48b99c','#87baff','#a6d0ff','#a8e4d6','#c5b9ff','#d9deeb'];
let expandedCategory='',manualCategories={};
// 原生树提供一级顺序，旧快照可能只在自定义列表里包含部分分类。
function categoryGroups(type,showStored=false){
 const groups=[...(categoryTree[type]||[])];
 if(!native&&!groups.length){
  if(type==='income')groups.push({name:'工作收入',children:['工资','奖金']},{name:'其他收益'});
  else groups.push({name:'餐饮',children:['三餐','外卖']},{name:'交通'},{name:'购物'},{name:'其他支出'});
 }
 const customKids=new Map();
 for(const item of customCategories[type]||[]){
  if(item.parent){
   if(!customKids.has(item.parent))customKids.set(item.parent,new Set());
   customKids.get(item.parent).add(item.name);
  }else if(!groups.some(group=>group.name===item.name))groups.push({...item,custom:true});
 }
 return groups.filter(group=>showStored||!categoryOff(group.name,type)).map(group=>{
  const custom=customKids.get(group.name)||new Set();
  const names=new Set([...(group.children||[]),...custom]);
  const ordered=new Set([...(group.childOrder||[]),...names]);
  const children=[...ordered].filter(name=>names.has(name)&&(showStored||!categoryOff(categoryValue(group.name,name),type)));
  return {...group,children,customKids:custom};
 });
}
function categoryGroupFor(groups,path){
 return groups.find(group=>group.name===path)||groups.find(group=>group.children.some(child=>categoryValue(group.name,child)===path));
}
// 被「封存」的分类不进选择器，但账单里已有的文本保持原样。
function categoryOff(path,type){return (categoryDisabled[type]||new Set()).has(path)}
function categoryParentGroup(groups,value){
 // 「会员」可能与「会员/通讯」共存。先匹配完整一级名，二级名自身不含斜杠。
 const exact=groups.find(group=>group.name===value);
 if(exact)return exact;
 const separator=value.lastIndexOf('/');
 if(separator>0)return groups.find(group=>group.name===value.slice(0,separator));
}
function categoryLabel(path,direction){
 const type=direction==='INCOME'||direction==='income'?'income':'expense';
 const labels=categoryNames[type]||{},value=String(path||'');
 const parent=categoryGroupingPath(categoryGroups(type,true),value);
 // 分类值仍用于保存、筛选和选择状态，只有可见文字使用改名后的值。
 const name=key=>Object.prototype.hasOwnProperty.call(labels,key)?labels[key]:'';
 const top=name(parent)||parent;
 return parent===value?top:`${top}/${name(value)||value.slice(parent.length+1)}`;
}
function categoryGroupingPath(groups,path){
 const value=String(path||'');
 const separator=value.lastIndexOf('/');
 return categoryParentGroup(groups,value)?.name ?? (separator<0?value:value.slice(0,separator));
}
function customTop(type){return (customCategories[type]||[]).filter(c=>!c.parent&&!categoryOff(c.name,type))}
function categoryValue(parent,child){return child?`${parent}/${child}`:parent}
function beginManual(reset=true){
 interruptShare();
 if(manualOpen)return;if(manualClosing)closeManual(false);closeSheet(false);if(recordPanelOpen)closeRecordPanel(false);
 if(reset){manualOperation={};manualOperations={};manualCategories={};expandedCategory='';manualType='expense';manualCategory='餐饮';$('manual-form').reset();$('manual-note-count').textContent='0/500'}
 if(reset)manualReturnControl=lastControl;manualAnchor=clickOrigin()||capsuleBounds();manualHome=document.createComment('manual-home');$('manual').before(manualHome);$('manual-panel').querySelector('.manual-panel-content').append($('manual'));
 RecordExperience.manualFields(reset);manualOpen=true;$('manual-panel').hidden=false;$('manual-shade').hidden=false;
 drawCategories();if(typeof LedgerFeatures!=='undefined')LedgerFeatures.renderManualTemplates();setManualKeyboard(false);document.querySelector('#manual .manual-scroll').scrollTop=0;$('category-grid').scrollTop=0;
 PanelFocus.activate($('manual-panel'),manualReturnControl);
 FluidMotion.run($('manual-panel'),manualAnchor,false,()=>{$('manual-panel').focus({preventScroll:true})},$('manual-shade'));remember();
}
function closeManual(animate=true){
 if(!manualOpen&&!manualClosing)return;interruptManualImport();manualOpen=false;manualClosing=true;
 const finish=()=>{FluidMotion.stop($('manual-panel'));$('manual-panel').hidden=true;$('manual-shade').hidden=true;if(manualHome){manualHome.replaceWith($('manual'));manualHome=null}manualClosing=false;PanelFocus.release($('manual-panel'));remember()};
 if(animate)FluidMotion.run($('manual-panel'),manualAnchor,true,finish,$('manual-shade'));else finish();
}
function setManualKeyboard(visible){
 const pad=document.querySelector('#manual .entry-keyboard');
 if(visible&&document.activeElement===$('manual-note'))$('manual-note').blur();
 if(visible)document.querySelector('#manual .manual-scroll').scrollTop=0;
 pad.hidden=!visible;
 $('manual-amount').setAttribute('aria-expanded',String(visible));
}
function backManual(){
 if(!document.querySelector('#manual .entry-keyboard').hidden){setManualKeyboard(false);return}
 if(manualOpen)closeManual();else go('ledger');
}
$('manual-shade').onclick=backManual;
$('manual').querySelector('.back').onclick=backManual;
$('manual').addEventListener('click',event=>{
 if(!event.target.closest('.entry-import'))interruptManualImport();
},true);
$('manual-form').addEventListener('focusin',event=>{
 if(event.target.matches('#manual-note,#manual-time')){
  interruptManualImport();setManualKeyboard(false);
 }
});
function syncManualSave(){
 const value=$('manual-amount').value;
 let hint='';
 if(!/^\d+(\.\d{1,2})?$/.test(value)||Number(value)<=0)hint='请输入大于零、最多两位小数的金额';
 else if(!categoryGroupFor(categoryGroups(manualType),manualCategory))hint='请选择可用分类';
 $('manual-hint').textContent=hint;
 document.querySelector('#manual .entry-save').disabled=manualSaving||!!hint;
}
function clearManualAmount(){$('manual-amount').value='';syncManualSave();remember()}
function manualKey(key){const input=$('manual-amount');let value=input.value;if(key==='backspace')value=value.slice(0,-1);else if(key==='.') {if(value.includes('.'))return;value=(value||'0')+'.'}else{const next=value+key;if(next.length>14||next.includes('.')&&next.split('.')[1].length>2)return;value=next.replace(/^0+(?=\d)/,'')}input.value=value;syncManualSave();remember()}

function categoryCaption(path,type,child=false,override=''){
 const full=categoryLabel(path,type),label=override||(child?full.split('/').pop():full);
 const icon=iconForCategory(path,type)||'tag';
 return `<i class="fa-solid fa-${escapeText(icon)}" aria-hidden="true"></i><span>${escapeText(label)}</span>`;
}
// 在一级所在行的末尾插入唯一展开区，让同行按钮保持原位。
function categoryRowEnd(index,columns,count){
 return Math.min(count,Math.ceil((index+1)/columns)*columns)-1;
}
function categoryRows(groups,type,expanded,columns,top,children){
 const group=groups.find(item=>item.name===expanded&&item.children.length);
 const end=group?categoryRowEnd(groups.indexOf(group),columns,groups.length):-1;
 return groups.map((item,index)=>{
  const button=top(item,item===group);
  if(index!==end)return button;
  const label=escapeText(categoryLabel(group.name,type));
  return button+`<div class="category-children" role="group" aria-label="${label}二级分类">${children(group)}</div>`;
 }).join('');
}
function renderCategoryPicker(grid,type,groups,current,expanded,select){
 const tools=grid.previousElementSibling,selected=categoryGroupFor(groups,current);
 const manual=grid.id==='category-grid';
 function choice(path,child,expandable=false,open=false,override=''){
  const value=escapeText(path),active=child?path===current:selected?.name===path;
  const parent=child?'':`data-category-parent="${value}"`;
  const action=expandable?`aria-expanded="${open}"`:`data-category="${value}"`;
  return `<button type="button" class="category-choice${child?' category-child':''}${active?' active':''}" ${parent} ${action} aria-pressed="${active}">${categoryCaption(path,type,child,override)}</button>`;
 }
 function draw(){
  const parent=groups.find(group=>group.name===expanded)||selected;
  const label=categoryLabel(current,type)||'请选择分类';
  tools.innerHTML=`<span aria-live="polite">${escapeText(label)}</span><button type="button" data-category-create="top">＋ 新增分类</button>`+
   (parent?`<button type="button" data-category-create="child" aria-label="在${escapeText(categoryLabel(parent.name,type))}下新增二级">＋ 新增二级</button>`:'');
  grid.innerHTML=categoryRows(groups,type,expanded,4,
   (group,open)=>choice(group.name,false,!!group.children.length,open),
   group=>choice(group.name,true,false,false,'仅选本级')+group.children.map(name=>choice(categoryValue(group.name,name),true)).join('')
  )||'<p class="sheet-copy">暂无可用分类</p>';
  tools.querySelectorAll('[data-category-create]').forEach(button=>button.onclick=()=>{
   const initial=button.dataset.categoryCreate==='child'?parent.name:'';
   quickCreateCategory(type,(path,owner)=>{
    select(path,owner);
    if(manual)closeSheet();
   },initial);
  });
  grid.querySelectorAll('[data-category]').forEach(button=>button.onclick=()=>{
   const path=button.dataset.category;
   select(path,button.dataset.categoryParent?'':expanded);
  });
  grid.querySelectorAll('[aria-expanded]').forEach(button=>button.onclick=()=>{
   const name=button.dataset.categoryParent;
   expanded=expanded===name?'':name;
   if(manual)expandedCategory=expanded;
   draw();
   const target=[...grid.querySelectorAll('[data-category-parent]')].find(item=>item.dataset.categoryParent===name);
   target.focus({preventScroll:true});
   if(expanded){
    const scroller=manual?grid:$('sheet-content');
    scroller.scrollTop+=target.getBoundingClientRect().top-scroller.getBoundingClientRect().top;
   }
  });
 }
 draw();
}
function selectManualCategory(path,parent){
 manualOperation={choice:{direction:manualType.toUpperCase(),path}};
 manualCategory=path;expandedCategory=parent;
 if(!$('sheet').open)setManualKeyboard(true);
 drawCategories();remember();
 const grid=$('category-grid'),active=grid.querySelector('[data-category][aria-pressed="true"]');
 if(!active)return;
 const item=active.getBoundingClientRect(),bounds=grid.getBoundingClientRect();
 if(item.bottom>bounds.bottom)grid.scrollTop+=item.bottom-bounds.bottom;
 else if(item.top<bounds.top)grid.scrollTop+=item.top-bounds.top;
 if($('sheet').open)$('sheet')._returnControl=active;
 else active.focus({preventScroll:true});
}
function drawCategories(){
 const groups=categoryGroups(manualType);
 if(!categoryGroupFor(groups,manualCategory)){manualOperation={};manualCategory=groups[0]?.name||''}
 if(!groups.some(group=>group.name===expandedCategory&&group.children.length))expandedCategory='';
 renderCategoryPicker($('category-grid'),manualType,groups,manualCategory,expandedCategory,selectManualCategory);
 syncManualSave();
 document.querySelectorAll('#manual-type button').forEach(button=>{
  const active=button.dataset.type===manualType;
  button.classList.toggle('active',active);button.setAttribute('aria-pressed',String(active));
 });
}
document.querySelectorAll('#manual-type button').forEach(button=>button.onclick=()=>{
 if(manualType===button.dataset.type)return;
 setManualKeyboard(false);
 manualCategories[manualType]=manualCategory;
 manualOperations[manualType]=manualOperation;
 manualType=button.dataset.type;
 manualOperation=manualOperations[manualType]||{};
 manualCategory=manualCategories[manualType]||(manualType==='income'?'工作收入':'餐饮');
 expandedCategory='';
 drawCategories();$('category-grid').scrollTop=0;remember();
});
$('manual-form').oninput=()=>{
 interruptManualImport();syncManualSave();
 $('manual-note-count').textContent=$('manual-note').value.length+'/500';remember();
};
$('manual-form').onsubmit=e=>{
 e.preventDefault();syncManualSave();
 if(document.querySelector('#manual .entry-save').disabled)return;
 if(!native){notify('请在 Android 应用中保存账单');return}
 manualSaving=true;syncManualSave();
 const values=RecordExperience.manualValues();
 try{
  const result=JSON.parse(native.save(savePayload(manualOperation,{id:0,amount:$('manual-amount').value,
   direction:manualType==='income'?'INCOME':'EXPENSE',merchant:($('manual-merchant')?.value||'').trim(),category:manualCategory,
   ...values,note:$('manual-note').value,confirmDuplicate:false})));
  if(!result.ok){notify(result.error||'保存失败');return}
 }catch(_){notify('保存失败，请重试');return}
 finally{manualSaving=false;syncManualSave()}
 manualOperation={};manualOperations={};manualCategories={};
 month=localMonth(values.occurredAt);filter=manualType;$('manual-form').reset();syncManualSave();refresh();go('ledger');notify('保存成功');
};
$('category-management-entry').onclick=()=>openCategoryManager();
$('manage-category').onclick=()=>openCategoryManager(manualType,true);
const categoryAliases=[
 [/停车|泊车/,'square-parking'],[/高速|路桥|过路|通行/,'road'],[/母婴|亲子|育儿|奶粉|宝宝/,'baby'],[/宠物/,'paw'],
 [/咖啡|茶饮|奶茶/,'mug-saucer'],[/餐|美食|饮食|食品|外卖|零食|吃饭/,'utensils'],[/交通|打车|公交|地铁|出行|车费/,'bus'],
 [/汽车|加油|充电|养车/,'car'],[/购物|网购|数码|电器|淘宝|拼多多/,'bag-shopping'],[/日用|生活用品|超市/,'basket-shopping'],
 [/服饰|衣|鞋|包|配饰/,'shirt'],[/医疗|药|健康|看病/,'briefcase-medical'],[/教育|学习|培训|书/,'graduation-cap'],
 [/居住|住房|房租|物业|家居/,'house'],[/生活缴费|水电|燃气|电费/,'bolt'],[/通讯|通信|话费|网络/,'phone'],[/娱乐|游戏|电影/,'gamepad'],
 [/运动|健身/,'dumbbell'],[/旅行|旅游|酒店/,'suitcase'],[/美容|护肤|美妆/,'spa'],[/红包/,'envelope'],
 [/人情|礼物|礼品|赠/,'gift'],[/转账/,'money-bill-transfer'],[/工资|薪资/,'wallet'],[/奖金|奖励/,'award'],[/退款|退货/,'rotate-left'],
 [/投资|理财|利息/,'chart-line'],[/办公|工作/,'briefcase']
];
// 二级别名单独成表并优先于一级规则，避免“零食”先被一级的“餐”命中。
const childAliases=[
 [/奶茶/,'mug-saucer'],[/咖啡/,'mug-hot'],[/火锅/,'fire-burner'],[/烧烤/,'fire'],[/甜品|蛋糕/,'ice-cream'],[/零食/,'cookie-bite'],
 [/水果/,'apple-whole'],[/食材|买菜/,'carrot'],[/饮品/,'bottle-water'],[/用餐|吃饭/,'utensils'],
 [/房租/,'house'],[/物业/,'building'],[/水电|燃气/,'bolt'],[/话费|网费/,'phone'],[/装修/,'paint-roller'],[/维修/,'screwdriver-wrench'],
 [/健身/,'dumbbell'],[/电影|演出/,'film'],[/游戏/,'gamepad'],[/会员/,'play'],[/旅游|度假/,'suitcase'],
 [/看病|治疗/,'stethoscope'],[/药品|药/,'pills'],[/牙科/,'tooth'],[/医美/,'spa'],[/体检|疫苗/,'syringe'],[/保健/,'heart-pulse'],
 [/学费/,'graduation-cap'],[/培训/,'chalkboard-user'],[/课程/,'book-open'],[/图书/,'book'],[/文具/,'pen-ruler'],[/软件/,'laptop'],
 [/宠物食品/,'bone'],[/宠物用品/,'basket-shopping'],[/宠物医疗/,'briefcase-medical'],[/宠物服务/,'scissors'],
 [/婴幼儿食品/,'bottle-water'],[/母婴用品/,'baby'],[/母婴服务/,'hand-holding-heart'],
 [/红包/,'envelope'],[/送礼/,'gift'],[/请客/,'utensils'],[/公益|捐赠/,'hand-holding-heart'],
 [/保险|险/,'shield-halved'],[/停车|过路/,'square-parking'],[/加油|充电/,'charging-station'],[/保养/,'wrench'],[/打车|租车/,'taxi'],
 [/公共交通/,'bus'],[/骑行/,'bicycle'],[/城际/,'train'],[/数码/,'mobile-screen'],[/家电/,'plug'],[/服饰/,'shirt'],[/美妆|护肤/,'spa'],
 [/快递|运费/,'truck-fast'],[/烟草/,'smoking'],[/个护/,'scissors'],
 [/工资/,'wallet'],[/奖金/,'award'],[/津贴|补贴/,'hand-holding-dollar'],[/加班/,'clock'],[/兼职|副业/,'person-digging'],[/稿酬|劳务/,'pen-nib'],
 [/销售/,'store'],[/服务收入/,'handshake'],[/利息/,'piggy-bank'],[/理财收益/,'chart-line'],[/股息|分红/,'coins'],
 [/礼金/,'envelope'],[/赠与/,'gift'],[/租金/,'house'],[/出售/,'tag'],[/意外/,'wand-magic-sparkles'],[/报销/,'receipt']
];
// 覆盖只匹配同一收支方向的完整路径，一级与二级互不影响。
function customCategoryIcon(path,direction){
 const type=direction==='INCOME'||direction==='income'?'income':'expense',icons=categoryIcons[type]||{};
 return Object.prototype.hasOwnProperty.call(icons,path)?icons[path]:'';
}
function iconForCategory(path,direction){return customCategoryIcon(path,direction)||defaultCategoryIcon(path,direction)}
function defaultCategoryIcon(name,direction){
 const value=String(name||'其他').trim();
 const groups=direction?(categoryTree[direction==='INCOME'||direction==='income'?'income':'expense']||[]):[...(categoryTree.expense||[]),...(categoryTree.income||[])];
 const built=categoryParentGroup(groups,value);
 const [parent,child]=built?[built.name,value.slice(built.name.length+1)]:value.split(/\s*[/／]\s*/);
 const childIcon=child&&childAliases.find(([pattern])=>pattern.test(child))?.[1];
 return childIcon||built?.icon||categoryAliases.find(([pattern])=>pattern.test(parent))?.[1]||categoryAliases.find(([pattern])=>pattern.test(value))?.[1]||'';
}
function categoryBadge(name,direction){const icon=iconForCategory(name,direction),key=icon||String(name||'其他'),tone=Array.from(key).reduce((sum,c)=>sum+c.codePointAt(0),0)%5;return `<span class="circle category-icon category-tone-${tone}">${icon?`<i class="fa-solid fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(String(name||'其他'))[0])}</span>`}</span>`}

function categoryTotals(list){
 const groups=new Map(), directories={expense:categoryGroups('expense',true),income:categoryGroups('income',true)};
 for(const row of list){
  const name=categoryGroupingPath(directories[row.direction==='INCOME'?'income':'expense'],row.category);
  groups.set(name,(groups.get(name)||0)+statisticalAmount(row));
 }
 return [...groups].sort((a,b)=>b[1]-a[1]).map(([name,amount])=>({name,amount}));
}
function drawStats(){drawPeriodStats()}
StatisticsPeriod.bind();
document.querySelectorAll('#stats-reimbursement button').forEach(button=>button.onclick=()=>{statsReimbursement=button.dataset.reimbursement;$('stats-reimbursement').open=false;drawStats();remember();$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})});
$('stats-reimbursement').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();e.stopPropagation();$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})}};
document.addEventListener('click',e=>{if(!e.target.closest('#stats-reimbursement'))$('stats-reimbursement').open=false});
document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>button.onclick=()=>{document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(item=>item.setAttribute('aria-pressed',String(item===button)));document.getElementById('bill-reimbursement-editor').dispatchEvent(new Event('input',{bubbles:true}));remember()});
const accountStyles={bank:['credit-card','#fa5469','#ffe8eb'],alipay:['alipay','#fff','#2199ff'],wechat:['weixin','#fff','#22cc86'],cash:['wallet','#fa6b32','#ffeadf'],custom:['wallet','#2488ed','#e6f1ff']};
function accountBank(kind){return bankOptions.find(bank=>bank.kind===kind)}
function accountSymbol(kind){
 const bank=accountBank(kind);if(bank?.icon)return `<img class="account-bank-logo" src="${escapeText(bank.icon)}" alt="" width="36" height="36"/>`;
 if(kind==='wechat'||kind==='alipay')return `<img class="account-bank-logo" src="payment-brands/${kind==='alipay'?'alipay-square':kind}.png" alt="" width="36" height="36"/>`;
 const [icon,color,bg]=accountStyles[bank?'bank':kind]||accountStyles.custom;
 return `<i class="fa-solid fa-${icon}" style="color:${color}" aria-hidden="true"></i>`;
}
function accountDefaultRoles(account){return [account.isDefault?'通用默认':'',account.isWechatDefault?'微信默认':'',account.isAlipayDefault?'支付宝默认':''].filter(Boolean)}
function drawAssets(){AccountExperience.assets()}
$('hide-assets').onclick=()=>{assetsHidden=!assetsHidden;drawAssets();remember()};
$('add-account').onclick=()=>editAccount();
function editAccount(id=0){AccountExperience.edit(id)}

function applySearch(){clearTimeout(searchTimer);query=$('ledger-search').value.slice(0,200);viewLimit=200;refresh()}
/** 助手卡片跳到账单列表：按卡片的月份、方向和关键词落到同一批账单。 */
function openLedgerFiltered(options={}){
 const targetMonth=String(options.month||'');
 // 账单列表按单月筛选，卡片跨月时落在起始月；原区间仍显示在卡片条件里。
 if(/^\d{4}-\d{2}$/.test(targetMonth))month=targetMonth;
 const wanted=String(options.direction||'').toUpperCase();
 if(wanted==='INCOME'||wanted==='EXPENSE')filter=wanted==='INCOME'?'income':'expense';
 query=String(options.query||'').slice(0,200);
 searching=!!query;
 // 直接摆好搜索条状态，不走 setSearchOpen，避免跳转时弹键盘抢焦点。
 const header=$('search-toggle').closest('header');
 header.classList.toggle('is-searching',searching);$('ledger-search-form').hidden=!searching;
 $('search-toggle').setAttribute('aria-expanded',String(searching));
 $('ledger-search').value=query;$('search-clear').hidden=!query;
 go('ledger');
 viewLimit=200;refresh();remember();
}
function setSearchOpen(open,returnFocus=true){
 clearTimeout(searchTimer);searching=open;
 const header=$('search-toggle').closest('header');
 header.classList.toggle('is-searching',open);$('ledger-search-form').hidden=!open;
 $('search-toggle').setAttribute('aria-expanded',String(open));
 if(open){$('ledger-search').focus();return}
 $('ledger-search').blur();$('ledger-search').value='';$('search-clear').hidden=true;
 query='';viewLimit=200;refresh();
 if(returnFocus)$('search-toggle').focus({preventScroll:true});
}
$('search-toggle').onclick=()=>setSearchOpen(true);
$('search-cancel').onclick=()=>setSearchOpen(false);
$('search-clear').onclick=()=>{$('ledger-search').value='';$('search-clear').hidden=true;applySearch();$('ledger-search').focus()};
$('ledger-search').oninput=()=>{$('search-clear').hidden=!$('ledger-search').value;clearTimeout(searchTimer);searchTimer=setTimeout(applySearch,180)};
$('ledger-search-form').onsubmit=e=>{e.preventDefault();applySearch();$('ledger-search').blur()};
$('ledger-search-form').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();setSearchOpen(false)}};
refresh();drawCategories();drawStats();drawAssets();RecordExperience.init();AccountExperience.init();
const summaryCard=document.querySelector('#ledger .balance');if(summaryCard){summaryCard.setAttribute('role','button');summaryCard.tabIndex=0;summaryCard.onclick=e=>{if(!e.target.closest('button')){lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}};summaryCard.onkeydown=e=>{if((e.key==='Enter'||e.key===' ')&&e.target===summaryCard){e.preventDefault();lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}}}

$('record-shade').onclick=()=>cancelEditor();

BillLabels.bind();
