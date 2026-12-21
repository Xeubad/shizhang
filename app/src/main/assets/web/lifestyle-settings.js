'use strict';
// 画像偏好只按原始分类路径和账户 UID 关联，不写入账单或账户。
const LifestyleSettings = (() => {
  const key = 'shizhang.lifestyle.v1';
  const names = {unknown:'未归层', essential:'生存', growth:'成长', joy:'享乐', excluded:'不计入'};
  const presets = new Map();
  // 必须精确匹配内置完整路径：「会员/通讯」本身是一级，新建的同名子类不继承。
  const add = (layer, paths, food = false) => paths.forEach(path => presets.set(path, {layer, food}));
  add('essential', ['餐饮/三餐','餐饮/柴米油盐','餐饮/食材'], true);
  add('essential', ['餐饮','购物/日常','交通','交通/公交地铁','交通/打车','交通/私家车','交通/共享单车',
    '交通/飞机','交通/火车','交通/加油','住宿','住宿/房租','住宿/物业水电','日常','日常/快递',
    '会员/通讯','会员/通讯/话费','会员/通讯/宽带']);
  add('growth', ['娱乐/健身','医疗','医疗/药品','医疗/治疗','医疗/就诊','医疗/住院']);
  add('joy', ['餐饮/零食','餐饮/奶茶咖啡','购物/包包','购物/美妆','人情','人情/送礼','人情/发红包',
    '人情/孝心','人情/请客','人情/亲密付','娱乐','娱乐/休闲','娱乐/电影','娱乐/游戏','娱乐/演唱会',
    '旅行','旅行/景点门票','旅行/酒店','旅行/团费','旅行/伴手礼','会员/通讯/视频会员','会员/通讯/购物会员']);

  const defaults = () => ({layers:Object.create(null), accounts:Object.create(null), thresholdCents:5000, goal:null});
  const entries = value => value && typeof value === 'object' && !Array.isArray(value) ? Object.entries(value) : [];
  const validKey = value => typeof value === 'string' && value.trim().length > 0;
  const validThreshold = n => Number.isInteger(n) && n >= 1 && n <= 99999999;
  const validGoal = n => Number.isFinite(n) && n >= 0 && n <= 100;
  function resolve(path, prefs) {
    const value = prefs?.layers?.[path];
    if (typeof value?.layer === 'string' && Object.prototype.hasOwnProperty.call(names, value.layer)) {
      return {layer:value.layer, food:value.layer === 'essential' && value.food === true};
    }
    return {...(presets.get(path) || {layer:'unknown',food:false})};
  }
  function assign(prefs, path, choice) {
    const preset = resolve(path);
    if (choice.layer === preset.layer && choice.food === preset.food) delete prefs.layers[path];
    else prefs.layers[path] = choice;
  }
  function read() {
    const prefs = defaults();
    let saved;
    try { saved = JSON.parse(localStorage.getItem(key)); }
    catch (_) { return prefs; }
    if (validThreshold(saved?.thresholdCents)) prefs.thresholdCents = saved.thresholdCents;
    if (validGoal(saved?.goal)) prefs.goal = saved.goal;
    for (const [uid, included] of entries(saved?.accounts)) {
      if (validKey(uid) && typeof included === 'boolean') prefs.accounts[uid] = included;
    }
    for (const [path, value] of entries(saved?.layers)) {
      if (validKey(path) && typeof value?.food === 'boolean') assign(prefs, path, resolve(path, saved));
    }
    return prefs;
  }

  function open(extraPaths = [], focusPath = null, accountList = accounts) {
    let prefs = read();
    const paths = new Set();
    for (const group of categoryGroups('expense', true)) {
      paths.add(group.name);
      for (const child of group.children) paths.add(`${group.name}/${child}`);
    }
    const rows = [...new Set([...paths, ...extraPaths, focusPath])].filter(validKey).map(path => {
      const label = categoryLabel(path, 'expense') || path;
      return {path, label, search:`${label}\n${path}`.toLowerCase()};
    });
    const items = accountList.filter(a => validKey(a.uid));
    const options = Object.entries(names).map(([value, name]) =>
      `<option value="${value}"${value === 'unknown' ? ' disabled' : ''}>${name}</option>`).join('');
    const categories = rows.map(({path, label}, i) => `
      <div id="ls-row-${i}" class="ls-category${path === focusPath ? ' ls-current' : ''}">
        <label for="ls-layer-${i}">${escapeText(label)}${paths.has(path) ? '' : '<small>历史分类</small>'}</label>
        <select id="ls-layer-${i}">${options}</select>
        <label id="ls-food-label-${i}" class="ls-check"><input id="ls-food-${i}" type="checkbox" aria-label="${escapeText(label)} · 基本食品">基本食品</label>
      </div>`).join('');
    const accountRows = items.map((a, i) => `
      <label class="ls-account"><span>${escapeText(a.name)}<small>${a.type === 'LIABILITY' ? '负债' : '资产'} · 默认${a.includedInAssets === false ? '不' : ''}计入</small></span>
        <input id="ls-account-${i}" type="checkbox" role="switch"></label>`).join('');

    showSheet('生活画像设置', `
      <section id="ls-settings">
        <div class="ls-intro"><p>仅保存在本机。所有历史周期都会按新设置重算，不改动账单。</p><button type="button" id="ls-reset">还原默认</button></div>
        <label class="ls-field">拿铁因子 · 单笔上限（元）<input id="ls-threshold" inputmode="decimal" autocomplete="off"></label>
        <label class="ls-field">享乐占比 · 个人上限（%）<input id="ls-goal" inputmode="decimal" placeholder="留空关闭" autocomplete="off"></label>
        <details class="ls-accounts"><summary>生存月数 · 账户选择（${items.length}）</summary>
          <p>默认跟随「计入总资产」。在这里单独调整，不影响资产页。</p>
          ${accountRows || '<p>暂无可选账户</p>'}
        </details>
        <h3>支出分层</h3>
        <p>一级和二级分类分别设置。只有生存层可以标记为基本食品。</p>
        <div class="ls-filters">
          <input type="search" id="ls-search" aria-label="搜索分类" placeholder="搜索分类" autocomplete="off">
          <label class="ls-check"><input type="checkbox" id="ls-unknown">仅未归层</label>
        </div>
        ${categories}<p id="ls-empty" hidden>没有符合条件的分类</p>
        <div class="ls-actions">
          <p id="ls-status" role="status"></p>
          <div class="sheet-actions"><button type="button" id="ls-cancel">取消</button><button type="button" class="primary" id="ls-save">保存设置</button></div>
        </div>
      </section>`, {panel:true, full:true});

    const threshold = $('ls-threshold'), goal = $('ls-goal'), status = $('ls-status');
    const search = $('ls-search'), unknown = $('ls-unknown');
    // 筛选只隐藏行，已编辑的分类和食品勾选保留在同一批表单控件中。
    function filter() {
      const term = search.value.trim().toLowerCase();
      let visible = 0;
      rows.forEach((row, i) => {
        const show = row.search.includes(term) && (!unknown.checked || $(`ls-layer-${i}`).value === 'unknown');
        $(`ls-row-${i}`).hidden = !show;
        if (show) visible++;
      });
      $('ls-empty').hidden = visible > 0;
    }
    function populate() {
      threshold.value = String(prefs.thresholdCents / 100);
      goal.value = String(prefs.goal ?? '');
      items.forEach((a, i) => { $(`ls-account-${i}`).checked = prefs.accounts[a.uid] ?? (a.includedInAssets !== false); });
      rows.forEach(({path}, i) => {
        const value = resolve(path, prefs), select = $(`ls-layer-${i}`);
        select.value = value.layer;
        $(`ls-food-${i}`).checked = value.food;
        // 在「仅未归层」中完成分层后，先保留该行以供勾选基本食品或纠正误选。
        select.onchange = () => { $(`ls-food-label-${i}`).hidden = select.value !== 'essential'; };
        select.onchange();
      });
      filter();
    }
    function invalid(input, message) {
      status.textContent = message;
      input.focus();
      input.scrollIntoView({block:'center'});
    }
    search.oninput = unknown.onchange = filter;
    $('ls-reset').onclick = () => {
      prefs = defaults();
      search.value = ''; unknown.checked = false;
      populate();
      status.textContent = '已还原默认设置，保存后生效';
    };
    $('ls-cancel').onclick = () => closeSheet();
    $('ls-save').onclick = () => {
      const amount = threshold.value.trim(), limit = goal.value.trim();
      const cents = Math.round(Number(amount) * 100);
      if (!/^\d+(\.\d{1,2})?$/.test(amount) || !validThreshold(cents)) {
        return invalid(threshold, '请输入 0.01 至 999999.99 元，最多两位小数');
      }
      if (limit && (!/^\d+(\.\d+)?$/.test(limit) || !validGoal(Number(limit)))) {
        return invalid(goal, '请输入 0 至 100 的百分数，或留空关闭');
      }
      prefs.thresholdCents = cents;
      prefs.goal = limit ? Number(limit) : null;
      items.forEach((a, i) => {
        const checked = $(`ls-account-${i}`).checked;
        if (checked === (a.includedInAssets !== false)) delete prefs.accounts[a.uid];
        else prefs.accounts[a.uid] = checked;
      });
      rows.forEach(({path}, i) => {
        const layer = $(`ls-layer-${i}`).value;
        assign(prefs, path, {layer, food:layer === 'essential' && $(`ls-food-${i}`).checked});
      });
      try { localStorage.setItem(key, JSON.stringify(prefs)); }
      catch (_) { status.textContent = '无法保存到本机，请检查存储空间后重试'; return; }
      closeSheet();
      if (typeof page === 'undefined' || page === 'stats') drawStats();
    };
    populate();
    const index = rows.findIndex(row => row.path === focusPath);
    if (index >= 0) {
      $(`ls-layer-${index}`).focus({preventScroll:true});
      $(`ls-row-${index}`).scrollIntoView({block:'center'});
    }
  }
  return {read, resolve, open};
})();
