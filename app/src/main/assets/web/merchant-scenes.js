'use strict';

// 场景是独立于默认分类的知识库操作。编辑账单本身绝不提交场景。
const MerchantScenes=(()=>{
 const nonEmpty=v=>typeof v==='string'&&v.trim().length>0;
 const rules=p=>Array.isArray(p?.scenes)?p.scenes.filter(s=>nonEmpty(s?.id)&&nonEmpty(s.path)&&
  Array.isArray(s.keywords)&&s.keywords.length&&s.keywords.every(nonEmpty)):[];
 const count=p=>rules(p).length;
 const side=p=>p.direction==='INCOME'?'收入':'支出';
 const limit=30;
 function matches(p,query){
  return rules(p).some(s=>[s.path,categoryLabel(s.path,p.direction),...s.keywords].some(v=>v.toLowerCase().includes(query)));
 }
 function panel(p){
  if(p.keyOnly)return '';
  if(p.mode==='FORGET')return '<p class="mp-panel-hint">重新设置默认分类后，才能添加场景。</p>';
  const list=rules(p);
  return `<section class="mp-scenes" aria-label="场景规则">
   <div class="mp-scene-head"><strong>场景规则${list.length?' · '+list.length:''}</strong>
    <button type="button" data-scene="new" ${list.length>=limit?'disabled':''}>${list.length>=limit?'已达 30 条上限':'＋ 新建场景'}</button></div>
   ${list.length?list.map((s,i)=>`<div class="mp-scene-row">
    <div><strong>${escapeText(categoryLabel(s.path,p.direction))}</strong><span>${escapeText(s.keywords.join('、'))}</span></div>
    <button type="button" data-scene="edit" data-index="${i}" aria-label="编辑第 ${i+1} 条场景">编辑</button>
    <button type="button" data-scene="delete" data-index="${i}" aria-label="删除第 ${i+1} 条场景">删除</button>
   </div>`).join(''):'<p class="mp-panel-hint">暂无场景。例如，同一家店可以把「早餐」记作餐饮，把「纸巾」记作日用。</p>'}
  </section>`;
 }
 function bind(row,p,expectedRev){
  row.querySelectorAll('[data-scene]').forEach(button=>button.onclick=()=>{
   const {scene,index}=button.dataset;
   const rule=rules(p)[Number(index)];
   if(scene!=='new'&&!rule)return;
   open(p,expectedRev,rule,scene==='delete');
  });
 }
 function recordOption(){
  let toggle=$('record-remember-scene');
  const operation=draft?.operation;
  if(!draft?.id||draft.state!=='POSTED'||!operation?.choice||readOnlyImageReview()||!native?.merchantAction){
   toggle?.remove();return;
  }
  if(!toggle){
   toggle=document.createElement('button');toggle.id='record-remember-scene';toggle.type='button';
   toggle.setAttribute('role','switch');toggle.setAttribute('aria-label','记住这个场景');
   $('category').closest('.reference-field').after(toggle);
  }
  const draw=()=>{
   toggle.setAttribute('aria-checked',String(!!operation.rememberScene));
   toggle.innerHTML=`<span>记住这个场景<small>${operation.rememberScene?'保存账单后，再确认关键词和分类':'默认只改这笔，不改商户默认分类'}</small></span><span class="reference-switch" aria-hidden="true" aria-checked="${!!operation.rememberScene}"></span>`;
  };
  toggle.onclick=()=>{operation.rememberScene=!operation.rememberScene;draw();remember()};
  draw();
 }
 function fromRecord(record,id,uid){
  if(!nonEmpty(record?.merchantKey)||!nonEmpty(record.merchant)||!nonEmpty(record.category)||!nonEmpty(record.uid)||record.uid!==uid||record.id!==id||
     !['EXPENSE','INCOME'].includes(record.direction)){
   notify('账单已保存，未取得有效商户或分类，未添加场景');return;
  }
  const p={key:record.merchantKey,direction:record.direction,name:record.merchant};
  const profile=merchantProfiles.find(item=>item.key===p.key&&item.direction===p.direction);
  if(profile?.keyOnly||profile?.mode==='FORGET'){
   notify('账单已保存，请先在商户知识库恢复该商户的默认分类');return;
  }
  if(count(profile)>=limit){notify('账单已保存，该商户场景已满，请在商户知识库编辑');return}
  open(p,merchantRev,null,false,record);
 }
 function parseWords(text){
  const words=new Map();
  for(const term of text.split(/[,，、\n\r]/)){
   const word=term.trim();if(!word)continue;
   if(word.length>40||/[\x00-\x1f\x7f-\x9f]/.test(word))return {error:'每个关键词限 40 个字符，不能包含控制符'};
   const key=word.replace(/\s/g,'').toLowerCase();
   if(!words.has(key))words.set(key,word);
  }
  if(!words.size||words.size>10)return {error:'请填写 1 至 10 个关键词'};
  return {keywords:Array.from(words.values())};
 }
 function open(p,expectedRev,rule,deleting,record){
  if(!native?.merchantAction||!expectedRev){notify(record?'账单已保存，商户档案暂不可用':'商户档案暂不可用，请重新打开');return}
  const fixed=record?.category||rule?.path;
  const title=deleting?'删除场景？':record?'记住这个场景':rule?'编辑场景':'新建场景';
  const returnToList=()=>{
   openMerchantProfiles();
   $('merchant-profiles-list').querySelector('.is-open [data-scene]:not(:disabled)')?.focus();
  };
  const back=record?()=>closeSheet():returnToList;
  // 知识库卡片与编辑器共用原生 sheet，替换内容前先归位，以便返回原展开项。
  if(settingsPanels.has('merchant-profiles'))restoreSettingsPanels();
  showSheet(title,`<section class="scene-editor">
   <div class="scene-target"><strong>${escapeText(p.name)}</strong><span>${side(p)}</span></div>
   ${deleting||record?`<div class="scene-fixed">${record?'账单已保存 · ':''}分类：${escapeText(categoryLabel(fixed,p.direction))}</div>`:
    `<label>场景分类<select id="scene-path"><option value="">请选择分类</option>${merchantCategoryOptions(p.direction,fixed)}</select></label>`}
   ${deleting?`<p>关键词：${escapeText(rule.keywords.join('、'))}</p><small>删除后不再按这些关键词分类，历史账单和默认分类不变。</small>`:
    `<label>关键词<textarea id="scene-keywords" rows="2" placeholder="例如：早餐、午餐、晚餐" aria-describedby="scene-help"></textarea></label>
    <small id="scene-help">用逗号、顿号或换行分隔，最多 10 个，每个最多 40 字。</small>
    <p id="scene-preview" aria-live="polite"></p>
    <small>只用于这家商户今后的${side(p)}。商品或交易说明包含任一关键词即可，较长的词优先；同长且分类冲突时按默认方式分类。不改默认分类或历史账单。</small>`}
   <p id="scene-error" role="alert"></p>
   <div class="sheet-actions"><button type="button" id="scene-cancel">取消</button><button type="button" id="scene-confirm" class="${deleting?'danger':'primary'}">${deleting?'确认删除':'确认保存场景'}</button></div>
  </section>`,{panel:true,subtitle:'商户知识库'});
  $('sheet')._categoryBack=back;
  $('scene-cancel').onclick=back;
  const confirm=$('scene-confirm'),error=$('scene-error');
  const input=deleting?null:$('scene-keywords'),select=deleting||record?null:$('scene-path');
  const path=()=>select?select.value:fixed;
  function preview(){
   error.textContent='';
   const {keywords}=parseWords(input.value);
   $('scene-preview').textContent=keywords&&path()?`${keywords.join(' / ')} → ${categoryLabel(path(),p.direction)}`:'';
  }
  if(input){
   input.value=rule?rule.keywords.join('，'):'';
   input.oninput=preview;
   if(select)select.onchange=preview;
   preview();
  }
  let pending;
  confirm.onclick=()=>{
   if(confirm.disabled)return;
   if(!pending){
    const payload={action:deleting?'SCENE_DELETE':'SCENE_SAVE',key:p.key,direction:p.direction,
     expectedRev,sceneId:rule?.id||'',confirmed:true};
    if(!deleting){
     if(!path()){error.textContent='请选择可用的场景分类';select?.focus();return}
     const parsed=parseWords(input.value);
     if(parsed.error){error.textContent=parsed.error;input.focus();return}
     payload.path=path();payload.keywords=parsed.keywords;
     if(record){payload.recordId=record.id;payload.recordUid=record.uid}
    }
    payload.opId=Array.from(crypto.getRandomValues(new Uint8Array(16)),b=>b.toString(16).padStart(2,'0')).join('');
    pending=JSON.stringify(payload);
   }
   confirm.disabled=true;
   let result;
   try{result=JSON.parse(native.merchantAction(pending))}catch(_){/* 回执丢失，继续沿用同一操作号。 */}
   if(result?.ok!==true){
    confirm.disabled=false;
    const unknown=result?.ok!==false;
    if(input)input.disabled=unknown;
    if(select)select.disabled=unknown;
    if(!unknown){pending=null;refresh()}
    error.textContent=unknown?'未收到操作结果，请重试。':result.error||'操作失败，请重新打开商户档案';
    return;
   }
   refresh();back();notify(deleting?'场景已删除':'已保存场景，下次识别时生效');
  };
 }
 return {panel,bind,count,matches,recordOption,fromRecord};
})();
