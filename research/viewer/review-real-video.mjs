// Verify the real-video UI separately from its explicitly limited consistency gates.
import {chromium} from 'playwright-core';
import {mkdir,writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import path from 'node:path';
import assert from 'node:assert/strict';

const[url,output,expected='any']=process.argv.slice(2);
if(!url||!output||new URL(url).hostname!=='127.0.0.1'||!['passed','failed','any'].includes(expected)){
 throw Error('usage: node research/viewer/review-real-video.mjs http://127.0.0.1:PORT/ OUTPUT [passed|failed|any]');
}
await mkdir(output,{recursive:true});
const browser=await chromium.launch({executablePath:process.env.MOTION_CHROME_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,
 args:['--autoplay-policy=no-user-gesture-required','--use-angle=swiftshader','--enable-unsafe-swiftshader']});
const errors=[],external=[],checks=[],samples=[];
const page=await browser.newPage({viewport:{width:1400,height:1100},deviceScaleFactor:1});
page.on('pageerror',e=>errors.push(e.message));
page.on('request',r=>{const u=r.url();if(/^https?:/.test(u)&&new URL(u).origin!==new URL(url).origin)external.push(u);});
await page.route('**/*',route=>{const u=route.request().url();return /^https?:/.test(u)&&new URL(u).origin!==new URL(url).origin?route.abort():route.continue();});
let report,sourceStart=0;
async function seek(time){
 await page.evaluate(t=>window.motionPlayer.seek(t),time);
 await page.waitForFunction(t=>Math.abs(window.motionPlayer.snapshot().sourceTimeUs-t*1e6)<50000,time+sourceStart);
 await page.waitForTimeout(180);
 return page.evaluate(()=>window.motionPlayer.snapshot());
}
try{
 await page.goto(url,{waitUntil:'networkidle'});
 await page.waitForFunction(()=>window.motionPlayer?.snapshot().ready,null,{timeout:30000});
 const data=await page.evaluate(()=>JSON.parse(document.querySelector('#reconstruction').textContent));
 assert.equal(data.reconstruction_method,'canonical_tcn_v2');
 assert.equal(data.review_display.raw_model_positions_changed,false);
 assert.equal(data.review_display.accuracy_verified,false);
 assert.match(data.review_display.coordinate_mapping,/determinant \+1/);
 assert.match(await page.locator('h1').innerText(),/학습에 쓰지 않은 실제 영상/);
 if(data.viewer_geometry_summary?.warning){
  assert.match(await page.locator('#quality-warning').innerText(),/3D 골격 길이 불안정 관찰/);
 }
 sourceStart=data.range.start_us/1e6;const duration=data.duration_us/1e6;
 // Inspect several actual decoded times. A bad pose is a model diagnostic,
 // never silently reclassified as a failed playback implementation.
 for(const[fraction,name]of [[.1,'early'],[.5,'middle'],[.8,'late']]){
  const s=await seek(duration*fraction);assert(s.ready);
  if(s.sampleTimeUs!==null)assert(Math.abs(s.sourceTimeUs-sourceStart*1e6-s.sampleTimeUs)<=100000,'source/model clock drift');
  const frame=s.frameIndex>=0?data.frames[s.frameIndex]:null;
  if(frame?.joints_3d){
   await page.locator('#show-skeleton').check();
   const positions=await page.evaluate(()=>window.motionPlayer.skeletonPositions());
   const edges=[[0,1],[1,2],[2,3],[0,4],[4,5],[5,6],[0,7],[7,8],[8,9],[9,10],[8,11],[11,12],[12,13],[8,14],[14,15],[15,16]];
   const truth=edges.flatMap(edge=>edge.flatMap(j=>frame.joints_3d[j]));
   assert.equal(positions.length,truth.length);
   assert(Math.max(...positions.map((v,i)=>Math.abs(v-truth[i])))<1e-5,'raw skeleton axes/coordinates changed');
  }else assert(!s.characterVisible,'missing model output must not show character');
  let directions=null;
  if(s.characterVisible){
   directions=await page.evaluate(()=>window.motionPlayer.snapshotDirections());
   assert.equal(directions.compared_limb_segments,8);
   assert(directions.max_limb_direction_error_degrees<.001,'character limb directions differ from raw XYZ');
  }
  await page.screenshot({path:path.join(output,`${name}.png`),fullPage:true});
  samples.push({fraction,snapshot:s,directions});
 }
 checks.push('source PTS/video clock','raw native-RH skeleton positions','raw character limb directions where visible','missing frames hide character');
 const inferred=data.frames.filter(f=>f.status==='inferred');
 if(inferred.length)await seek(inferred[Math.floor(inferred.length/2)].timestamp_us/1e6);
 await page.locator('#show-skeleton').uncheck();
 assert.equal(await page.evaluate(()=>window.motionPlayer.snapshot().skeletonVisible),false);
 const overlayA=await page.locator('#overlay').screenshot();
 await page.locator('#show-projection').uncheck();
 assert.equal(await page.evaluate(()=>window.motionPlayer.snapshot().projectionVisible),false);
 await page.locator('#show-overlay').uncheck();
 const overlayEmpty=await page.locator('#overlay').screenshot();
 assert.equal(await page.evaluate(()=>window.motionPlayer.snapshot().observationVisible),false);
 await page.locator('#show-projection').check();await page.locator('#show-overlay').check();
 // Pixel changes only establish the toggle, never reconstruction quality.
 const overlayChanged=createHash('sha256').update(overlayA).digest('hex')!==createHash('sha256').update(overlayEmpty).digest('hex');
 if(inferred.length)assert(overlayChanged,'overlay toggle did not change visible observed/model points');
 await page.locator('#speed').selectOption('.5');
 assert.equal(await page.locator('#video').evaluate(v=>v.playbackRate),.5);
 const before=await seek(Math.min(.1,duration/5));
 await page.locator('#play').click();
 await page.waitForFunction(t=>window.motionPlayer.snapshot().sourceTimeUs>t+100000,before.sourceTimeUs);
 await page.evaluate(()=>window.motionPlayer.pause());
 const bounds=await page.locator('#stage').boundingBox();
 await page.mouse.move(bounds.x+bounds.width*.5,bounds.y+bounds.height*.5);await page.mouse.down();
 await page.mouse.move(bounds.x+bounds.width*.7,bounds.y+bounds.height*.55,{steps:10});await page.mouse.up();await page.locator('#reset').click();
 checks.push('observation/projection/skeleton toggles','speed and playback','orbit/reset');
 assert.equal(errors.length,0,'page errors: '+errors.join('; '));assert.equal(external.length,0,'external network requests');
 const d=data.real_video_diagnostics;
 const diagnosticState=d?.status||'not_available';
 const expectedMet=expected==='any'||(expected==='passed'&&d?.passed===true)||(expected==='failed'&&d?.passed===false);
 report={status:d?.passed===false?'real_video_consistency_targets_failed':'functional_checks_passed',
  functional_checks_status:'passed',diagnostic_status:diagnosticState,expected_diagnostic:expected,expected_diagnostic_met:expectedMet,
  accuracy_verified:false,scope:'Frozen learned model on unlabelled RGB; image consistency and functional checks do not verify true 3D depth',
  checkpoint:data.checkpoint,diagnostics:d,geometry_summary:data.viewer_geometry_summary,samples,checks,overlay_toggle_changes_pixels:overlayChanged,
  externalRequests:external,pageErrors:errors,rendering:'installed headless Chrome with SwiftShader; not a GPU FPS benchmark'};
 await writeFile(path.join(output,'review.json'),JSON.stringify(report,null,2)+'\n');
 console.log(JSON.stringify({status:report.status,functional_checks_status:report.functional_checks_status,diagnostic_status:diagnosticState,accuracy_verified:false,samples:samples.map(s=>s.snapshot)},null,2));
 assert(expectedMet,'unexpected real-video consistency diagnostic');
}catch(error){
 if(!report)await writeFile(path.join(output,'review.json'),JSON.stringify({status:'review_failed',error:error.message,pageErrors:errors,externalRequests:external,completed_samples:samples},null,2)+'\n');
 throw error;
}finally{await browser.close();}
