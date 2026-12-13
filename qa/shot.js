const {chromium}=require('/home/hatch/workspace/_verify-mb/node_modules/playwright-core');
(async()=>{
 const browser=await chromium.launch();
 for(const [name,w,h] of [['desktop',1440,1000],['mobile',390,844]]){
  const page=await browser.newPage({viewport:{width:w,height:h}});
  const errors=[]; page.on('console',m=>{if(m.type()==='error')errors.push(m.text())}); page.on('pageerror',e=>errors.push(String(e)));
  await page.goto('http://127.0.0.1:8791/index.html',{waitUntil:'networkidle'});
  await page.waitForTimeout(500);
  const overflow=await page.evaluate(()=>document.documentElement.scrollWidth-document.documentElement.clientWidth);
  await page.screenshot({path:`/home/hatch/workspace/youtube-brave-app/qa/neo-${name}-top.png`});
  await page.screenshot({path:`/home/hatch/workspace/youtube-brave-app/qa/neo-${name}-full.png`,fullPage:true});
  console.log(name,'overflow',overflow,'errors',errors);
  await page.goto('http://127.0.0.1:8791/docs.html',{waitUntil:'networkidle'});
  await page.screenshot({path:`/home/hatch/workspace/youtube-brave-app/qa/neo-${name}-docs.png`});
 }
 await browser.close();
})();
