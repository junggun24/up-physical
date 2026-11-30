// Local paired-mocap review with installed Chrome; no upload or browser download.
import {chromium} from 'playwright-core';
import {mkdir,writeFile} from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';

const [url,output,expected='passed']=process.argv.slice(2);
if(!url||!output||new URL(url).hostname!=='127.0.0.1'||!['passed','any'].includes(expected)){
 throw Error('usage: node research/viewer/review-reproduction.mjs http://127.0.0.1:PORT/ OUTPUT [passed|any]');
}
await mkdir(output,{recursive:true});
const browser=await chromium.launch({executablePath:process.env.MOTION_CHROME_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,
 args:['--use-angle=swiftshader','--enable-unsafe-swiftshader']});
const errors=[],external=[],checks=[],clips=[];
const page=await browser.newPage({viewport:{width:1440,height:1100},deviceScaleFactor:1});
page.on('pageerror',e=>errors.push(e.message));
page.on('request',r=>{const u=r.url();if(/^https?:/.test(u)&&new URL(u).origin!==new URL(url).origin)external.push(u);});
await page.route('**/*',route=>{const u=route.request().url();return /^https?:/.test(u)&&new URL(u).origin!==new URL(url).origin?route.abort():route.continue();});
let payload,report;
async function seek(t){
 await page.evaluate(s=>window.motionReproduction.seek(s),t);
 await page.waitForFunction(s=>Math.abs(window.motionReproduction.snapshot().timeUs/1e6-s)<.001,t);
 await page.waitForTimeout(180);return page.evaluate(()=>window.motionReproduction.snapshot());
}
try{
 await page.goto(url,{waitUntil:'networkidle'});
 await page.waitForFunction(()=>window.motionReproduction?.snapshot().ready,null,{timeout:30000});
 payload=await page.evaluate(()=>JSON.parse(document.querySelector('#reproduction').textContent));
 assert.equal(payload.schema_version,'motion-lab-reproduction-v1');
 assert.equal(payload.display.source_rgb_available,false);
 assert.equal(payload.display.raw_predicted_positions_changed,false);
 assert(payload.clips.length>=2,'expected at least two actual motion clips');
 assert.match(await page.locator('.scope').innerText(),/학습에 사용한 동작/);
 for(let i=0;i<payload.clips.length;i++){
  await page.locator('#clip').selectOption(String(i));
  const clip=payload.clips[i],duration=(clip.timestamps_us.at(-1)-clip.timestamps_us[0])/1e6;
  const first=await seek(duration*.20),second=await seek(duration*.70);
  assert.equal(first.clipIndex,i);assert.equal(second.clipIndex,i);
  assert(first.referenceVisible&&first.predictionVisible&&second.referenceVisible&&second.predictionVisible,'a character is hidden on a valid clip');
  assert(second.sampleTimeUs>first.sampleTimeUs,'seeking did not change the paired motion sample');
  assert(second.timeUs-second.sampleTimeUs<=100000,'shared clock drift exceeds a sample interval');
  const directions=await page.evaluate(()=>window.motionReproduction.directions());
  for(const d of directions)assert(d&&d.compared_limb_segments===8&&d.max_limb_direction_error_degrees<.001,'rendered limb directions do not follow paired raw 3D');
  await page.screenshot({path:path.join(output,`clip-${i+1}.png`),fullPage:true});
  const m=clip.reproduction_metrics;
  clips.push({source_id:clip.source_id,input_sha256:clip.input_sha256,metrics:m.metrics,gates:m.gates,status:m.status,first,second,directions});
 }
 checks.push('all motion selections','paired sample synchronization','visible skinned characters','raw model and label limb directions');
 await page.locator('#skeleton').uncheck();
 assert.equal(await page.evaluate(()=>window.motionReproduction.snapshot().skeletonVisible),false);
 await page.locator('#skeleton').check();
 assert.equal(await page.evaluate(()=>window.motionReproduction.snapshot().skeletonVisible),true);
 await page.locator('#speed').selectOption('.5');
 const before=await seek(.1);
 await page.locator('#play').click();
 await page.waitForFunction(t=>window.motionReproduction.snapshot().timeUs>t+150000,before.timeUs);
 await page.evaluate(()=>window.motionReproduction.pause());
 const after=await page.evaluate(()=>window.motionReproduction.snapshot());
 assert(after.renderedFrames>before.renderedFrames,'render clock did not advance');
 const bounds=await page.locator('#reference').boundingBox();
 await page.mouse.move(bounds.x+bounds.width*.5,bounds.y+bounds.height*.5);await page.mouse.down();
 await page.mouse.move(bounds.x+bounds.width*.7,bounds.y+bounds.height*.55,{steps:10});await page.mouse.up();
 await page.locator('#reset').click();
 checks.push('skeleton toggle','playback clock advances','speed control','orbit/reset controls');
 assert.equal(errors.length,0,'browser page errors: '+errors.join('; '));assert.equal(external.length,0,'external network request');
 const qualityPassed=clips.every(c=>c.status==='passed');
 report={status:qualityPassed?'reproduction_targets_passed':'reproduction_targets_not_met',functional_checks_status:'passed',
  scope:payload.scope,generalization_verified:false,expected_quality:expected,expected_quality_met:expected==='any'||qualityPassed,
  clips,checks,pageErrors:errors,externalRequests:external,rendering:'headless installed Chrome with SwiftShader; functional inspection, not real-time GPU performance'};
 await writeFile(path.join(output,'review.json'),JSON.stringify(report,null,2)+'\n');
 console.log(JSON.stringify({status:report.status,functional_checks_status:report.functional_checks_status,clips:clips.map(c=>({source_id:c.source_id,status:c.status,metrics:c.metrics}))},null,2));
 assert(report.expected_quality_met,'one or more declared reproduction targets failed');
}catch(error){
 if(!report)await writeFile(path.join(output,'review.json'),JSON.stringify({status:'review_failed',error:error.message,pageErrors:errors,externalRequests:external,completed_clips:clips},null,2)+'\n');
 throw error;
}finally{await browser.close();}
