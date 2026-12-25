'use strict';

// 管理目录保留全部节点。一级名本身可能含斜杠，父子身份只来自目录。
function categoryDirectory(type){
 const nodes = new Map();
 const entries = [];
 const custom = new Set((customCategories[type] || []).filter(item => !item.parent).map(item => item.name));
 function add(name, parent, custom){
  const path = parent ? categoryValue(parent.path, name) : name;
  const labels = categoryNames[type] || {};
  const title = Object.prototype.hasOwnProperty.call(labels, path) ? labels[path] : name;
  const ownDisabled = categoryOff(path, type);
  const inherited = !!parent?.ownDisabled;
  const locked = !parent && name === (type === 'income' ? '其他收益' : '其他支出');
  const node = {name, title, path, parent, custom, locked, ownDisabled, inherited,
   disabled: ownDisabled || inherited, children: []};
  entries.push(node);
  return node;
 }
 const roots = categoryGroups(type, true).map(group => {
  const root = add(group.name, null, !!group.custom || custom.has(group.name));
  root.children = group.children.map(name => add(name, root, group.customKids.has(name)));
  return root;
 });
 const ambiguous = new Set();
 for (const node of entries) {
  if (nodes.has(node.path)) ambiguous.add(node.path);
  nodes.set(node.path, node);
 }
 for (const node of entries) node.ambiguous = ambiguous.has(node.path);
 // 路径重复时保留两个目录节点可见，所有按路径的操作只能查到唯一节点。
 for (const path of ambiguous) nodes.delete(path);
 return {roots, nodes, entries};
}

const categorySortable = node => !node.disabled && !node.ambiguous && !node.parent?.ambiguous;

function categoryNameError(directory, name, parent, current){
 const restoringRoot = current && !current.custom && !current.parent && !parent && name === current.name;
 if (!name || /[／\u0000-\u001f]/.test(name) || (name.includes('/') && !restoringRoot) || name.length > 40) return '请输入不含斜杠的分类名称，最多 40 个字';
 const path = parent ? categoryValue(parent.path, name) : name;
 for (const node of directory.entries) {
  if (node === current) continue;
  if (node.path === path || (node.parent === parent && [node.name, node.title].includes(name))) return '同级分类已使用这个名称';
  if ((!current || current.custom) && node.custom && node.name === name) return '已有同名自定义分类';
 }
 return '';
}

function categoryError(message){
 $('category-error').textContent = message;
}
function categoryCall(method, ...args){
 if (typeof native?.[method] !== 'function') throw Error('当前版本暂不支持此操作，请更新拾账');
 let result;
 try { result = JSON.parse(native[method](...args)); }
 catch (_) { throw Error('暂时无法核对分类，请刷新后重试'); }
 if (result?.ok !== true) throw Error(result?.error || '分类操作失败，请刷新后重试');
 return result;
}
function categoryNameField(value = ''){
 return `<label for="new-category-name">分类名称</label><input class="month-input" id="new-category-name" maxlength="40" required placeholder="输入分类名称" value="${escapeText(value)}">`;
}
function categoryParentField(roots, fixed = false){
 return `<label for="new-category-parent">归属</label><select class="month-input" id="new-category-parent" ${fixed ? 'disabled' : ''}><option value="">作为一级分类</option>${roots.filter(n => !n.disabled && !n.ambiguous).map(n => `<option value="${escapeText(n.path)}">${escapeText(n.title)} 下</option>`).join('')}</select>`;
}
function addNewCategory(type, directory){
 const name = $('new-category-name').value.trim();
 const owner = $('new-category-parent').value;
 const parent = directory.nodes.get(owner) || null;
 if (owner && (!parent || parent.parent || parent.disabled)) throw Error('请选择可用的一级分类');
 const error = categoryNameError(directory, name, parent);
 if (error) throw Error(error);
 categoryCall('addCategory', name, type, owner);
 viewKey = '';
 refresh();
 const path = owner ? categoryValue(owner, name) : name;
 // 写入已确认，读取失败时补齐刚创建的节点，避免再次提交。
 if (!categoryGroupFor(categoryGroups(type), path)) {
  if (customCategories[type] == null) customCategories[type] = [];
  const custom = customCategories[type];
  if (!custom.some(item => item.name === name && (item.parent || '') === owner)) custom.push({name, parent:owner});
  categoryDisabled[type].delete(path);
  viewKey = '';
  notify('分类已创建，列表待刷新，无需重复添加');
 }
 return {path, owner};
}
function quickCreateCategory(type, onCreated, initialParent){
 const directory = categoryDirectory(type);
 showSheet(`新增分类 · ${type === 'income' ? '收入' : '支出'}`, `<form id="category-editor">
  ${categoryNameField()}${categoryParentField(directory.roots)}
  <p id="category-error" class="recognition-error" role="status"></p>
  <div class="sheet-actions"><button type="button" id="category-editor-back">返回</button><button class="primary" id="save-category" type="submit">保存</button></div></form>`);
 $('category-editor-back').onclick = () => closeSheet();
 $('new-category-parent').value = initialParent;
 $('new-category-name').focus({preventScroll:true});
 $('category-editor').onsubmit = event => {
  event.preventDefault();
  try {
   const {path, owner} = addNewCategory(type, directory);
   onCreated(path, owner);
  } catch (error) { categoryError(error.message); }
 };
}

function openCategoryManager(type = 'expense', fromManual = false){
 let directory = categoryDirectory(type);
 let expanded = '', stored = false, scroll = 0;
 const panel = $('sheet');
 const key = path => ({direction:type.toUpperCase(), path});
 const label = path => categoryLabel(path, type);
 const icon = name => `<i class="fa-solid fa-${escapeText(name)}" aria-hidden="true"></i>`;
 const action = (id, text, danger = false) => `<button type="button" class="cat-action${danger ? ' cat-danger' : ''}" id="category-${id}">${text}${icon('chevron-right')}</button>`;
 function page(title, body, back, footer = ''){
  showSheet(title, `<div id="category-manager">
   <header><button type="button" id="category-back" aria-label="返回">${icon('chevron-left')}</button><h2>${escapeText(title)}</h2></header>
   <div class="cat-scroll">${body}</div>
   <div id="category-error" role="alert"></div><footer>${footer}</footer></div>`, {panel:true, full:true});
  panel.classList.add('category-sheet');
  panel._categoryBack = back;
  $('category-back').onclick = () => panel._categoryBack();
  $('category-back').focus({preventScroll:true});
 }
 function form(title, body, back, submitLabel, save){
  page(title, `<form class="cat-card cat-form" id="category-editor">${body}</form>`, back,
   `<button id="category-editor-back">取消</button><button class="primary" id="save-category" form="category-editor" type="submit">${submitLabel}</button>`);
  $('category-editor-back').onclick = back;
  $('category-editor').onsubmit = event => {
   event.preventDefault();
   try { save(); } catch (error) { categoryError(error.message); }
  };
 }
 function focusRow(path, attr = 'categoryOpen'){
  const buttons = $('category-manager').querySelectorAll('button');
  const target = [...buttons].find(button => button.dataset[attr] === path);
  if (!target) return;
  target.focus({preventScroll:true});
  target.scrollIntoView({block:'nearest'});
 }
 function afterSave(path, message, mapping = null, created = false){
  if (mapping) {
   const mapped = value => Object.prototype.hasOwnProperty.call(mapping, value) ? mapping[value] : value;
   // 只迁移原先明确选择的分类。新路径对应新提交，不能复用旧操作号和载荷。
   function mappedOperation(operation, previous, next){
    const choice = operation?.choice;
    if (!next || choice?.direction !== type.toUpperCase() || choice.path !== previous) return {};
    return {choice:key(next)};
   }
   expanded = mapped(expanded);
   const cached = manualCategories[type];
   const nextCached = mapped(cached);
   if (cached !== nextCached) {
    manualOperations[type] = mappedOperation(manualOperations[type], cached, nextCached);
    manualCategories[type] = nextCached;
   }
   const next = mapped(manualCategory);
   if (manualType === type && manualCategory !== next) {
    manualOperation = mappedOperation(manualOperation, manualCategory, next);
    manualCategory = next;
    expandedCategory = mapped(expandedCategory);
   }
  }
  if (!created) {
   viewKey = '';
   if (!refresh()) {
    page('分类管理', '<p>更改已保存，暂时无法读取最新分类。</p>', () => closeSheet(), '<button id="category-reload" class="primary">重新读取</button>');
    $('category-reload').onclick = () => afterSave(path, message);
    return;
   }
  }
  directory = categoryDirectory(type);
  const node = directory.nodes.get(path);
  if (node?.parent && !node.disabled) expanded = node.parent.path;
  if (fromManual) { drawCategories(); remember(); }
  list(path);
  notify(message);
 }
 function create(parent){
  const back = () => {
   list();
   if (parent) focusRow(parent.path, 'categoryChild');
   else $('category-create').focus();
  };
  form(`新增${parent ? '子' : '一级'}分类 · ${type === 'income' ? '收入' : '支出'}`,
   categoryNameField() + categoryParentField(directory.roots, true), back, '保存', () => {
    const {path} = addNewCategory(type, directory);
    afterSave(path, '分类已创建', null, true);
   });
  $('new-category-parent').value = parent?.path || '';
  $('new-category-name').focus();
 }
 function row(node){
  const path = escapeText(node.path), title = escapeText(node.title);
  const open = expanded === node.path;
  const reason = node.ambiguous ? '历史分类路径冲突' : node.inherited ?
   (node.ownDisabled ? '自身及因父级封存' : '因父级封存') : '自身封存';
  const sortable = categorySortable(node);
  const caption = node.disabled && node.parent ? label(node.path) : node.title;
  return `<div class="category-manager-row${node.parent ? ' cat-child' : ''}" ${sortable ? `data-drag-path="${path}"` : ''}>
   <button data-category-open="${path}" ${node.ambiguous ? 'disabled' : ''}>${categoryCaption(node.path, type, !!node.parent, caption)}</button>
   ${node.disabled || node.ambiguous ? `<small>${reason}</small>` : ''}
   ${sortable ? `<div class="cat-moves" hidden><button aria-label="上移${title}" data-step="-1">↑</button><button aria-label="下移${title}" data-step="1">↓</button></div>` : ''}
   ${node.parent || node.disabled || node.ambiguous ? '' : `<button data-category-child="${path}" aria-label="在${title}下新增子分类">＋子分类</button>`}
   ${node.parent && node.custom && !node.locked && !node.disabled && !node.ambiguous && !node.children.length ? `<button data-category-move="${path}" aria-label="移动${title}">移动</button>` : ''}
   ${node.parent || node.disabled ? '' : `
    <button data-category-expand="${path}" aria-label="${open ? '收起' : '展开'}${title}" aria-expanded="${open}">${icon(open ? 'chevron-down' : 'chevron-right')}</button>`}</div>`;
 }
 function list(restore = '', attr = 'categoryOpen', sorting = null){
  const hidden = directory.entries.filter(n => n.disabled);
  const branches = directory.roots.filter(n => !n.disabled).map(n => {
   const children = expanded === n.path ? n.children.filter(c => !c.disabled).map(row).join('') : '';
   return `<section class="category-branch cat-card">${row(n)}${expanded === n.path ? `<div class="cat-kids">${children || '<small>暂无启用的子分类</small>'}</div>` : ''}</section>`;
  });
  page('分类管理', `<div class="cat-direction" role="group" aria-label="收支类型">
   <button data-kind="expense" aria-pressed="${type === 'expense'}">支出</button><button data-kind="income" aria-pressed="${type === 'income'}">收入</button></div>
   <div class="cat-branches">${branches.join('') || '<p>暂无启用的分类</p>'}</div>
   <div class="cat-card"><button id="category-stored" aria-expanded="${stored}">${icon('box-archive')}已封存 · ${hidden.length}${icon(stored ? 'chevron-up' : 'chevron-down')}</button>
   ${stored ? hidden.map(row).join('') || '<p>暂无封存分类</p>' : ''}</div>`, () => closeSheet(),
   '<button class="primary" id="category-create">＋一级分类</button>');
  const root = $('category-manager'), pane = root.querySelector('.cat-scroll');
  pane.scrollTop = scroll;
  pane.onscroll = () => { if (pane.isConnected) scroll = pane.scrollTop; };
  $('category-create').onclick = () => create(null);
  $('category-stored').onclick = () => { stored = !stored; list(); $('category-stored').focus(); };
  root.querySelectorAll('[data-kind]').forEach(button => button.onclick = () => {
   if (type === button.dataset.kind) return;
   type = button.dataset.kind;
   directory = categoryDirectory(type);
   expanded = ''; stored = false; scroll = 0;
   list(type, 'kind');
  });
  root.querySelectorAll('[data-category-expand]').forEach(button => button.onclick = () => {
   const path = button.dataset.categoryExpand;
   expanded = expanded === path ? '' : path;
   list(path, 'categoryExpand');
  });
  root.querySelectorAll('[data-category-child]').forEach(button => button.onclick = () => create(directory.nodes.get(button.dataset.categoryChild)));
  root.querySelectorAll('[data-category-move]').forEach(button => button.onclick = () => {
   const targetNode = directory.nodes.get(button.dataset.categoryMove);
   if (targetNode) changeTarget(targetNode, 'REPARENT', () => list(targetNode.path));
  });
  root.querySelectorAll('[data-category-open]:enabled').forEach(button => button.onclick = () => details(directory.nodes.get(button.dataset.categoryOpen)));
  bindCategorySort(root, directory, sorting, list, (parent, names, path) => {
   categoryCall('saveCategoryOrder', type, parent, JSON.stringify(names));
   afterSave(path, '分类顺序已保存');
  });
  if (restore) focusRow(restore, sorting ? 'sortFocus' : attr);
 }
 function details(node, focusId){
  const {path, parent, custom, locked} = node;
  const back = () => list(path);
  const context = parent ? `二级分类 · ${parent.title}` : `一级分类 · ${node.children.length} 个子分类`;
  const canMove = custom && !locked && !node.children.length;
  const status = locked ? '兜底分类，始终启用' : node.inherited ? '父级已封存，恢复父级后生效' : '关闭后从记账选项中隐藏';
  page(label(path), `<p class="cat-context">${escapeText(context)}</p>
   <div class="cat-card"><div class="cat-toggle"><div>启用分类<small>${status}</small></div><button class="switch" role="switch" aria-label="启用分类" id="category-enabled" aria-checked="${!node.ownDisabled}" ${locked ? 'disabled' : ''}></button></div>
   ${action('rename','修改名称')}${action('icon','修改图标')}</div>
   <div class="cat-card">${categorySortable(node) ? action('sort','同级排序') : ''}
   ${canMove && !parent ? action('demote','转为子分类') : ''}
   ${canMove && parent ? action('promote','升为一级分类') + action('reparent','移动 / 更换父级') : ''}
   ${!custom && parent && !locked ? '<p class="cat-context cat-inline-hint">内置二级分类暂不支持移动结构，可使用「迁移账单」调整账单归属。</p>' : ''}
   ${action('bills','迁移账单')}${custom && !locked ? action('delete','删除分类', true) : ''}</div>`, back,
   '<button id="category-cancel">取消</button><button class="primary" id="save-category" disabled>保存</button>');
  const toggle = $('category-enabled');
  toggle.onclick = () => {
   const enabled = toggle.getAttribute('aria-checked') !== 'true';
   toggle.setAttribute('aria-checked', String(enabled));
   const dirty = enabled === node.ownDisabled;
   $('save-category').disabled = !dirty;
   // 开关单独保存，避免进入另一操作时静默丢弃草稿。
   panel.querySelectorAll('.cat-action').forEach(button => button.disabled = dirty);
  };
  $('category-cancel').onclick = back;
  $('save-category').onclick = () => {
   try {
    categoryCall('setCategoryDisabled', type, path, !node.ownDisabled);
    if (!parent && node.ownDisabled && node.children.length) expanded = path;
    afterSave(path, node.ownDisabled ? '已启用分类' : '已封存分类');
   } catch (error) { categoryError(error.message); }
  };
  function bind(id, handler){
   const button = $('category-' + id);
   if (!button) return;
   button.onclick = () => handler(() => details(node, id));
   if (focusId === id) button.focus();
  }
  bind('sort', () => list(path, '', node));
  bind('rename', back => rename(node, back));
  bind('icon', back => changeIcon(node, back));
  bind('bills', back => changeTarget(node, 'BILLS', back));
  bind('demote', back => changeTarget(node, 'DEMOTE', back));
  bind('reparent', back => changeTarget(node, 'REPARENT', back));
  bind('promote', back => {
   const error = categoryNameError(directory, node.name, null, node);
   if (error) return categoryError(error);
   preview(node, 'PROMOTE', node.name, {kind:'PROMOTE', sourceKey:key(path), targetParent:null}, back);
  });
  bind('delete', back => preview(node, 'DELETE', null, key(path), back));
 }
 function rename(node, back, value = node.custom ? node.name : node.title){
  const hint = node.custom ? '更名将同步更新历史账单和相关设置。' : `原名「${node.name}」，修改显示名称会保留账单的原分类。`;
  form('修改名称', `${categoryNameField(value)}<small>${escapeText(hint)}</small>`, back, node.custom ? '预览变更' : '保存', () => {
   const name = $('new-category-name').value.trim();
   if (name === (node.custom ? node.name : node.title)) return back();
   const error = categoryNameError(directory, name, node.parent, node);
   if (error) return categoryError(error);
   if (!node.custom) {
    categoryCall('editCategory', node.path, type, name, customCategoryIcon(node.path, type));
    return afterSave(node.path, '显示名称已保存');
   }
   const target = node.parent ? categoryValue(node.parent.path, name) : name;
   preview(node, 'RENAME', target, {kind:'RENAME', sourceKey:key(node.path), newName:name}, () => rename(node, back, name));
  });
  $('new-category-name').focus();
 }
 function changeIcon(node, back){
  let selected = customCategoryIcon(node.path, type);
  const fallback = defaultCategoryIcon(node.path, type) || 'tag';
  const choices = [{id:'', label:'默认'}, ...categoryIconChoices];
  form('修改图标', `<fieldset class="category-icon-picker"><legend>${escapeText(label(node.path))}</legend><div class="category-icon-grid">
   ${choices.map(({id,label}) => `<button type="button" data-icon-choice="${escapeText(id)}" aria-label="${escapeText(label)}" aria-pressed="${selected === id}">${icon(id || fallback)}${id ? '' : '<span>默认</span>'}</button>`).join('')}</div></fieldset>`, back, '保存', () => {
    if (selected === customCategoryIcon(node.path, type)) return back();
    categoryCall('editCategory', node.path, type, '', selected);
    afterSave(node.path, '分类图标已保存');
   });
  const buttons = panel.querySelectorAll('[data-icon-choice]');
  buttons.forEach(button => button.onclick = () => {
   selected = button.dataset.iconChoice;
   buttons.forEach(item => item.setAttribute('aria-pressed', String(item === button)));
  });
 }
 function changeTarget(node, kind, back, draft = {}){
  const bills = kind === 'BILLS';
  const targets = [...directory.nodes.values()].filter(target => !target.disabled && target !== node &&
   (bills || (!target.parent && target !== node.parent)));
  const options = targets.map(target => `<option value="${escapeText(target.path)}">${escapeText(label(target.path))}</option>`).join('');
  const period = `<label for="category-period">时间范围</label><select id="category-period"><option value="all">全部时间</option><option value="range">指定日期（含首尾）</option></select>
   <div id="category-dates" hidden><label>开始日期<input type="date" id="category-from"></label><label>结束日期<input type="date" id="category-through"></label></div>
   ${node.children.length ? '<label class="cat-check"><input type="checkbox" id="category-children">包含子分类账单</label>' : ''}
   <small>仅迁移已入账账单，保留原分类和商户偏好。</small>`;
  form(categoryChangeTitles[kind], `<small>当前分类 · ${escapeText(label(node.path))}</small>
   <label for="category-target">${bills ? '目标分类' : '新的一级归属'}</label><select required id="category-target"><option value="">${targets.length ? '请选择' : '暂无可用目标'}</option>${options}</select>${bills ? period : ''}`,
   back, bills ? '预览迁移' : '预览变更', () => {
    const target = targets.find(t => t.path === $('category-target').value);
    if (!target) return categoryError('请选择可用的目标分类');
    if (!bills) {
     const conflict = categoryNameError(directory, node.name, target, node);
     if (conflict) return categoryError(conflict);
     const request = {kind, sourceKey:key(node.path), targetParent:key(target.path)};
     return preview(node, kind, categoryValue(target.path, node.name), request, () => changeTarget(node, kind, back, {target:target.path}));
    }
    const range = $('category-period').value === 'range';
    const fromDate = range ? $('category-from').value : null;
    const throughDate = range ? $('category-through').value : null;
    if (range && (!fromDate || !throughDate || fromDate > throughDate)) return categoryError('请按先后顺序选择开始和结束日期');
    const request = {fromKey:key(node.path), toKey:key(target.path), fromDate, throughDate,
     includeChildren:!!$('category-children')?.checked, states:['POSTED']};
    preview(node, kind, target.path, request, () => changeTarget(node, kind, back, {target:target.path, ...request}));
   });
  $('category-target').value = draft.target || '';
  $('save-category').disabled = !targets.length;
  if (!bills) return;
  $('category-period').value = draft.fromDate ? 'range' : 'all';
  $('category-period').onchange = () => { $('category-dates').hidden = $('category-period').value !== 'range'; };
  $('category-period').onchange();
  $('category-from').value = draft.fromDate || '';
  $('category-through').value = draft.throughDate || '';
  if ($('category-children')) $('category-children').checked = !!draft.includeChildren;
 }
 function preview(node, kind, target, request, back){
  const bills = kind === 'BILLS', deleting = kind === 'DELETE';
  let result;
  try {
   const method = bills ? 'previewBills' : deleting ? 'deleteBlockers' : 'previewChange';
   if (typeof native?.applyChange !== 'function') throw Error('当前版本暂不支持确认分类变更');
   result = categoryCall(method, JSON.stringify(request));
   validateCategoryPlan(result, node, kind, key(node.path).direction, target, request.includeChildren);
  } catch (error) { categoryError(error.message); return; }
  const {data, rev} = result;
  const blockers = {...data.blockers};
  // 即使返回的阻断摘要漏项，本地已知的子项和计划中非零引用也必须挡住删除。
  if (deleting) {
   if (node.children.length) blockers.CHILDREN = node.children.length;
   for (const counts of [data.countsByState, data.references]) {
    for (const [name, count] of Object.entries(counts)) if (count) blockers[name] = count;
   }
  }
  const blocked = Object.values(blockers).some(Boolean);
  const empty = bills && !data.countsByState.POSTED;
  const headline = deleting ? `删除「${node.path}」` : `${node.path} → ${target}`;
  const mapping = Object.entries(data.mapping).filter(([path]) => path !== node.path)
   .map(([from, to]) => `<p>${escapeText(from)} → ${escapeText(to)}</p>`).join('');
  const range = request.fromDate ? `${request.fromDate} 至 ${request.throughDate}（含首尾）` : '全部时间';
  const summary = bills ? `<small>${escapeText(range)} · ${request.includeChildren ? '含子分类' : '仅直属'}</small>
   ${data.items.map(item => `<p>${escapeText(item.path)} · ${item.count} 笔 · ${categoryMoney(item.amountCents)} 元</p>`).join('')}
   <p>共 ${data.countsByState.POSTED} 笔已入账账单</p>` : mapping;
  const note = blocked ? '请先处理以下项目，再重新预览。' : empty ? '该范围没有可迁移的账单。' : deleting ? '此分类没有子分类或业务引用，删除后无法恢复。' :
   bills ? '仅更新以上账单的分类，保留余额、金额和商户偏好。' : '确认后将同步更新全部历史账单及相关设置。';
  page(`${categoryChangeTitles[kind]} · 核对`, `<div class="cat-card cat-summary"><strong>${escapeText(headline)}</strong>${summary}</div>
   ${!bills && !deleting ? categoryCounts('受影响账单', data.countsByState) + categoryCounts('相关引用', data.references) : ''}
   <p>${note}</p>${blocked ? categoryCounts('暂时无法操作', blockers) : ''}`, back,
   `<button id="category-cancel">取消</button>${blocked || empty ? '' : `<button id="category-confirm" class="primary${deleting ? ' cat-delete' : ''}">${deleting ? '确认删除' : bills ? '确认迁移' : '确认变更'}</button>`}`);
  $('category-cancel').onclick = back;
  const confirm = $('category-confirm');
  if (!confirm) return;
  confirm.onclick = () => {
   if (confirm.disabled || !confirm.isConnected) return;
   confirm.disabled = true;
   try {
    const receipt = categoryCall('applyChange', JSON.stringify({planId:data.planId, expectedRev:rev}));
    if (!categoryResponseValid(receipt)) throw Error('保存结果待核对，请刷新后重新预览');
    const mapping = bills ? null : deleting ? {[node.path]:''} : data.mapping;
    afterSave(bills ? node.path : target, `${categoryChangeTitles[kind]}成功`, mapping);
   } catch (error) { categoryError(error.message); }
  };
 }
 list();
}

const categoryChangeTitles = {RENAME:'修改名称', DEMOTE:'转为子分类', REPARENT:'更换父级', PROMOTE:'升为一级分类', BILLS:'迁移账单', DELETE:'删除分类'};
function categoryCounts(title, counts){
 const labels = new Map(Object.entries({POSTED:'已入账', REVIEW:'待核', TRASH:'回收站', CHILDREN:'子分类',
  MERCHANT:'商户偏好', CHANNEL:'渠道默认分类', UNDO:'撤销快照', REFUND:'退款', HISTORY:'历史账单', BRAND:'品牌偏好', CHOICE:'手选偏好'}));
 const rows = Object.entries(counts).filter(([,count]) => count > 0).map(([name,count]) => `<div><span>${escapeText(labels.get(name) || name)}</span><b>${count}</b></div>`);
 return `<div class="cat-card cat-summary"><strong>${title}</strong>${rows.join('') || '<small>无</small>'}</div>`;
}
function categoryMoney(cents){
 const digits = cents.replace(/^-/, '').padStart(3, '0');
 return `${cents.startsWith('-') ? '−' : ''}${digits.slice(0,-2)}.${digits.slice(-2)}`;
}
function categoryObject(value){
 return !!value && typeof value === 'object' && !Array.isArray(value);
}
function categoryResponseValid(result){
 return result.code === 'OK' && typeof result.rev === 'string' && /^(0|[1-9]\d{0,18})$/.test(result.rev) &&
  (result.rev.length < 19 || result.rev <= '9223372036854775807') && categoryObject(result.data);
}
function validateCategoryPlan(result, node, kind, direction, target, includeChildren){
 const check = condition => { if (!condition) throw Error('分类预览不完整或与请求不符，请重新预览'); };
 const matches = (key, path) => key?.direction === direction && key.path === path;
 const isCount = n => Number.isInteger(n) && n >= 0 && n <= 2147483647;
 check(categoryResponseValid(result));
 const data = result.data;
 check(data.kind === kind && matches(data.sourceKey, node.path));
 check(target === null ? data.targetKey === null : matches(data.targetKey, target));
 for (const counts of [data.countsByState, data.references, data.blockers]) check(categoryObject(counts) && Object.values(counts).every(isCount));
 check(typeof data.planId === 'string' && (data.planId.trim() || Object.values(data.blockers).some(Boolean)));
 check(categoryObject(data.mapping));
 if (kind === 'DELETE') return check(!Object.keys(data.mapping).length);
 if (kind === 'BILLS') {
  const paths = new Set([node.path]);
  if (includeChildren) node.children.forEach(child => paths.add(child.path));
  check(Array.isArray(data.items));
  check(Object.entries(data.mapping).every(([from, to]) => paths.has(from) && to === target));
  check(Object.entries(data.countsByState).every(([state, count]) => state === 'POSTED' || count === 0));
  let count = 0;
  for (const item of data.items) {
   check(paths.delete(item?.path) && isCount(item.count) && item.count > 0);
   check(typeof item.amountCents === 'string' && /^-?\d+$/.test(item.amountCents));
   count += item.count;
  }
  return check(count === data.countsByState.POSTED);
 }
 check(Object.keys(data.mapping).length === node.children.length + 1 && data.mapping[node.path] === target);
 for (const child of node.children) check(data.mapping[child.path] === categoryValue(target, child.name));
}

function bindCategorySort(root, directory, initial, list, save){
 const pane = root.querySelector('.cat-scroll');
 const nodeOf = row => directory.nodes.get(row.dataset.dragPath);
 let active = null, drag = null;
 const eligible = row => nodeOf(row).parent === active.parent;
 const rows = () => [...pane.querySelectorAll('[data-drag-path]')].filter(eligible);
 const unit = row => active.parent ? row : row.closest('.category-branch');
 function move(row, other, down){
  if (down) unit(other).after(unit(row));
  else unit(other).before(unit(row));
  const lane = rows();
  lane.forEach((item, index) => {
   item.querySelector('[data-step="-1"]').disabled = index === 0;
   item.querySelector('[data-step="1"]').disabled = index === lane.length - 1;
  });
 }
 function cancel(){
  release();
  list(active.path);
 }
 function start(node){
  if (active) return;
  active = node;
  $('sheet')._categoryBack = cancel;
  root.querySelector('h2').textContent = node.parent ? `${node.parent.title} · 子分类排序` : '一级分类排序';
  pane.querySelectorAll('button').forEach(button => button.disabled = true);
  const lane = rows();
  lane.forEach((row, index) => {
   row.classList.add('cat-sortable');
   const open = row.querySelector('[data-category-open]');
   open.onclick = null;
   open.disabled = false;
   open.dataset.sortFocus = row.dataset.dragPath;
   row.querySelector('.cat-moves').hidden = false;
   row.querySelectorAll('[data-step]').forEach(button => {
    const step = Number(button.dataset.step);
    button.disabled = !lane[index + step];
    button.onclick = () => {
     const current = rows();
     const other = current[current.indexOf(row) + step];
     if (other) move(row, other, step > 0);
     (button.disabled ? open : button).focus();
    };
   });
  });
  root.querySelector('footer').innerHTML = '<button id="category-cancel">取消</button><button id="category-done" class="primary">完成</button>';
  $('category-cancel').onclick = cancel;
  $('category-done').onclick = () => {
   if (drag) return;
   const siblings = node.parent?.children || directory.roots;
   const visible = rows().map(nodeOf);
   let index = 0;
   // 按完整目录回填，封存项及路径冲突项占据原槽。
   const names = siblings.map(item => categorySortable(item) ? visible[index++].name : item.name);
   if (names.every((name, i) => name === siblings[i].name)) return cancel();
   try { save(node.parent?.path || '', names, node.path); }
   catch (error) { categoryError(error.message); }
  };
 }
 if (initial) start(initial);
 function release(event){
  if (!drag || (event && event.pointerId !== drag.id)) return;
  const {row, timer, frame} = drag;
  drag = null;
  clearTimeout(timer);
  cancelAnimationFrame(frame);
  window.removeEventListener('pointermove', pointerMove, true);
  window.removeEventListener('pointerup', release, true);
  window.removeEventListener('pointercancel', release, true);
  if (row.classList.contains('dragging')) {
   row.classList.remove('dragging');
   if (event?.type === 'pointercancel' && root.isConnected) cancel();
  }
 }
 function reposition(){
  const {row, y} = drag;
  const lane = rows();
  const index = lane.indexOf(row);
  const target = lane.findIndex(item => {
   const rect = unit(item).getBoundingClientRect();
   return y >= rect.top && y <= rect.bottom;
  });
  if (target >= 0 && target !== index) move(row, lane[target], target > index);
 }
 function edgeScroll(){
  if (!root.isConnected) return release();
  const bounds = pane.getBoundingClientRect();
  const delta = drag.y < bounds.top + 32 ? -7 : drag.y > bounds.bottom - 32 ? 7 : 0;
  if (delta) {
   pane.scrollTop += delta;
   reposition();
  }
  drag.frame = requestAnimationFrame(edgeScroll);
 }
 function pointerMove(event){
  if (event.pointerId !== drag.id) return;
  if (!drag.row.classList.contains('dragging')) {
   if (Math.hypot(event.clientX - drag.x, event.clientY - drag.y) > 9) release();
   return;
  }
  drag.y = event.clientY;
  reposition();
 }
 pane.addEventListener('touchmove', event => {
  if (drag?.row.classList.contains('dragging') && event.cancelable) event.preventDefault();
 }, {passive:false});
 pane.oncontextmenu = event => { if (event.target.closest('[data-drag-path]')) event.preventDefault(); };
 pane.onpointerdown = event => {
  const row = event.target.closest('[data-category-open]')?.closest('[data-drag-path]');
  if (!row || event.button !== 0 || drag || (active && !eligible(row))) return;
  drag = {row, id:event.pointerId, x:event.clientX, y:event.clientY};
  drag.timer = setTimeout(() => {
   if (!root.isConnected) return release();
   start(nodeOf(row));
   row.classList.add('dragging');
   drag.frame = requestAnimationFrame(edgeScroll);
  }, 380);
  window.addEventListener('pointermove', pointerMove, true);
  window.addEventListener('pointerup', release, true);
  window.addEventListener('pointercancel', release, true);
 };
}
