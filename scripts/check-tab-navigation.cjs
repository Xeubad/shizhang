/* Browser-only synthetic data; checks fixed tabs while entering scrolled screens. */
'use strict';
const assert=require('node:assert/strict'),path=require('node:path'),{pathToFileURL}=require('node:url');
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');
(async()=>{
 const browser=await chromium.launch({headless:true,...(process.env.CHROME_PATH?{executablePath:process.env.CHROME_PATH}:{})});
 try {
  for(const reducedMotion of ['no-preference','reduce'])for(const width of [320,393,740]){
   const page=await browser.newPage({offline:true,viewport:{width,height:852},reducedMotion,colorScheme:reducedMotion==='reduce'?'dark':'light'});
   const errors=[];page.on('pageerror',e=>errors.push(e.message));
   await page.goto(pathToFileURL(path.resolve(__dirname,'../app/src/main/assets/web/index.html')).href);
   assert.match(await page.title(),/拾账.*ShiZhang/);
   const centers=page.locator('.bottom-nav .nav-add');
   assert.deepEqual((await centers.allTextContents()).map(text=>text.trim()),Array(4).fill('＋记账'));
   const theme=await page.evaluate(()=>{
    const luminance=color=>{
     const [r,g,b]=color.match(/\d+/g).slice(0,3).map(channel=>{
      const c=Number(channel)/255;
      return c<=0.04045?c/12.92:Math.pow((c+0.055)/1.055,2.4);
     });
     return .2126*r+.7152*g+.0722*b;
    };
    const ratio=(a,b)=>(Math.max(luminance(a),luminance(b))+.05)/(Math.min(luminance(a),luminance(b))+.05);
    const center=getComputedStyle(document.querySelector('.nav-add'));
    const nav=getComputedStyle(document.querySelector('.bottom-nav'));
    const active=document.querySelector('#ledger .nav-item.active');
    active.focus();
    const selected=getComputedStyle(active);
    const body=getComputedStyle(document.body);
    return {page:body.backgroundColor,body:ratio(body.color,body.backgroundColor),
     weight:Number(selected.fontWeight),outline:parseFloat(selected.outlineWidth),
     // The bottom nav is transparent; compare its focus ring with the page canvas.
     focus:ratio(selected.outlineColor,body.backgroundColor),
     center:ratio(center.color,body.backgroundColor),ring:ratio(center.borderTopColor,body.backgroundColor),
     tabs:[...document.querySelectorAll('#ledger .nav-item')].map(el=>ratio(getComputedStyle(el).color,body.backgroundColor))};
   });
   assert.equal(theme.page,reducedMotion==='reduce'?'rgb(35, 27, 23)':'rgb(251, 247, 240)');
   assert(theme.body>=4.5&&theme.center>=4.5&&theme.ring>=3&&theme.tabs.every(x=>x>=4.5),JSON.stringify(theme));
   assert(theme.weight>=700&&theme.outline>=2&&theme.focus>=3,JSON.stringify(theme));
   await page.evaluate(()=>{document.body.classList.add('native-app');records=Array.from({length:30},(_,i)=>({id:900000+i,state:'POSTED',source:'MANUAL',amountCents:100,occurredAt:Date.now(),direction:'EXPENSE',merchant:'合成商户',category:'分类'+i}));render();go('stats')});
   const push=await page.evaluate(()=>{
    const content=document.querySelector('#stats-type');
    const animation=content.getAnimations().find(a=>a.animationName==='page-settle');
    if(!animation)return 0;
    animation.pause();animation.currentTime=0;
    const before=content.getBoundingClientRect();
    animation.finish();
    const after=content.getBoundingClientRect();
    return Math.hypot(before.x-after.x,before.y-after.y);
   });
   if(reducedMotion==='reduce')assert.equal(push,0);
   else assert(push>=4&&push<=16,`页面应短距推入，实测 ${push}px`);
   await page.waitForTimeout(200);
   await page.evaluate(()=>document.querySelector('#stats').scrollTop=900);
   await page.getByRole('button',{name:'首页',exact:true}).filter({visible:true}).click();
   await page.getByRole('button',{name:'统计',exact:true}).filter({visible:true}).click();
   // Observe several actual animation frames, not only the final settled layout.
   const samples=await page.evaluate(()=>new Promise(resolve=>{const values=[];function sample(){const e=document.querySelector('#stats'),r=e.querySelector('.bottom-nav').getBoundingClientRect();values.push({scroll:e.scrollTop,bottom:r.bottom,height:innerHeight});if(values.length<8)requestAnimationFrame(sample);else resolve(values)}requestAnimationFrame(sample)}));
   samples.forEach(s=>{assert(s.scroll>100);assert(Math.abs(s.bottom-s.height)<2,JSON.stringify({width,reducedMotion,...s}))});
   await page.locator('#stats-type [data-type="income"]').click();
   assert.equal(await page.locator('#analysis-total').textContent(),'¥ 0');
   assert.equal(await page.locator('#stats-type [data-type="income"]').getAttribute('aria-pressed'),'true');
   assert(await page.evaluate(()=>Math.abs(document.querySelector('#stats .bottom-nav').getBoundingClientRect().bottom-innerHeight)<2));
   await page.locator('#stats-type [data-type="expense"]').click();
   assert.equal(await page.locator('#analysis-total').textContent(),'¥ 30');
   await page.getByRole('button',{name:'资产',exact:true}).filter({visible:true}).click();
   await page.getByRole('button',{name:'添加账户',exact:true}).click();
   await page.locator('#account-form').waitFor({state:'visible'});
   assert.equal(await page.locator('#account-name').count(),1);
   assert.deepEqual(errors,[]);
   console.log(`PASS width=${width} motion=${reducedMotion}: scrolled tabs stay fixed; asset plus opens editor`);
   await page.close();
  }
 } finally {await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1});
