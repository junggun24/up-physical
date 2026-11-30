/**
 * Local-only rendering. Requires Node 22+, three 0.180, puppeteer-core 24, Chrome, ffmpeg.
 * Example: node render_serve_review.mjs --deps ./node_modules --chrome /path/to/chrome
 *   --raw raw-playback.json --grounded grounded-playback.json --ground grounding-report.json
 *   --racket racket.json --face racket-face.json --index raw/index.json --athlete athlete.glb --out review
 *   --landing 3.75,4.35 --swing 3.10,3.70
 * Detail bounds are fixed for their entire selected interval. Each rendered frame is reused
 * four/two times in the landing/racket video, without generating extra motion samples.
 */
import { createServer } from 'node:http';
import { readFile, writeFile, mkdir, rename } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { parseArgs } from 'node:util';

const keys=['deps','chrome','raw','grounded','ground','racket','face','index','athlete','out','landing','swing'];
const {values:args}=parseArgs({options:Object.fromEntries(keys.map(k=>[k,{type:'string'}]))});
for(const k of keys)if(!args[k])throw Error('--'+k+' is required');
const out=path.resolve(args.out),deps=path.resolve(args.deps);
const require=createRequire(path.join(deps,'..','package.json'));
const puppeteer=require('puppeteer-core');
const source=fileURLToPath(new URL('serve_review.mjs',import.meta.url));
const input=JSON.parse(await readFile(args.index,'utf8'));
const [racket,face,ground] = await Promise.all([args.racket,args.face,args.ground].map(async file=>JSON.parse(await readFile(file,'utf8'))));
if([racket,face,ground].some(s=>s.source_sha256!==input.source_sha256))throw Error('Original source identities differ');
const sha256=async file=>createHash('sha256').update(await readFile(file)).digest('hex');
if(ground.asset_sha256!==await sha256(args.athlete) || ground.playback_sha256!==await sha256(args.raw))throw Error('Ground reference was computed from a different rig or baseline');
const routes=new Map([['/serve_review.mjs',source],['/racket_model.mjs',fileURLToPath(new URL('racket_model.mjs',import.meta.url))],['/athlete.glb',args.athlete]]);
for(const k of ['raw','grounded','ground','racket','face'])routes.set('/'+k+'.json',args[k]);
const html='<!doctype html><meta charset="utf-8"><link rel="icon" href="data:,"><script type="importmap">'+
    JSON.stringify({imports:{three:'/three/build/three.module.js','three/addons/':'/three/examples/jsm/'}})+
    '</script><canvas width="1280" height="720"></canvas><script>window.sourceDurationUs='+Number(input.duration_us)+
    '</script><script type="module" src="/serve_review.mjs"></script>';
const server=createServer(async(req,res)=>{
  try{
    const name=new URL(req.url,'http://localhost').pathname;
    if(name==='/'){res.setHeader('Content-Type','text/html; charset=utf-8');res.end(html);return;}
    let file=routes.get(name);
    if(!file && name.startsWith('/three/')){
      const root=path.join(deps,'three'),p=path.resolve(root,name.substring('/three/'.length));
      if(p.startsWith(root+path.sep))file=p;
    }
    if(!file){res.writeHead(404);res.end();return;}
    const bytes=await readFile(file);
    res.setHeader('Content-Type',name.endsWith('.json')?'application/json':name.endsWith('.glb')?'model/gltf-binary':'text/javascript');
    res.end(bytes);
  }catch(e){res.writeHead(404);res.end();console.error(e.message);}
});
function interval(s){
  const vals=s.split(',').map(v=>Math.round(Number(v)*1e6));
  if(vals.length!==2 || !vals.every(Number.isFinite) || vals[0]<0 || vals[1]<=vals[0] || vals[1]>input.duration_us)throw Error('Invalid interval '+s);
  return vals;
}
await mkdir(out,{recursive:true});server.listen(0,'127.0.0.1');await once(server,'listening');
let browser;
try{
 browser=await puppeteer.launch({executablePath:args.chrome,headless:true,args:['--use-angle=swiftshader','--enable-unsafe-swiftshader','--disable-background-networking','--disable-sync','--no-default-browser-check']});
 const page=await browser.newPage();
 page.on('pageerror',e=>console.error(e.message));
 const errors=[];page.on('console',m=>{if(m.type()==='error'){errors.push(m.text());console.error(m.text());}});
 await page.goto('http://127.0.0.1:'+server.address().port+'/');await page.waitForFunction('window.ready');
 for(const [mode,start,end,repeat,name] of [
   ['full',0,input.duration_us,1,'serve-full'],['landing',...interval(args.landing),4,'serve-landing'],['racket',...interval(args.swing),2,'serve-racket']]){
   const indices=await page.evaluate((...a)=>window.prepare(...a),mode,start,end);
   const temp=path.join(out,name+'.partial.mp4');
   const ff=spawn('ffmpeg',['-v','error','-f','image2pipe','-framerate','30','-i','pipe:0','-an','-c:v','libx264','-preset','fast','-crf','18','-pix_fmt','yuv420p','-movflags','+faststart','-y',temp],{stdio:['pipe','ignore','inherit']});
   const finished=once(ff,'close');
   try{
     for(const i of indices){
       const bytes=Buffer.from(await page.evaluate((i,m)=>window.drawFrame(i,m),i,mode),'base64');
       for(let n=0;n<repeat;n++)if(!ff.stdin.write(bytes))await once(ff.stdin,'drain');
     }
     ff.stdin.end();if((await finished)[0]!==0)throw Error('ffmpeg failed');
   }finally{ff.kill();}
   await rename(temp,path.join(out,name+'.mp4'));
   console.log(mode,indices.length*repeat,'output frames');
 }
 const exportBytes=Buffer.from(await page.evaluate(()=>window.exportClip()),'base64');
 if(exportBytes.toString('ascii',0,4)!=='glTF' || exportBytes.length!==exportBytes.readUInt32LE(8))throw Error('Invalid GLB envelope');
 if(errors.length)throw Error(errors.join('\n'));
 await writeFile(path.join(out,'serve-animation.glb'),exportBytes);
 console.log('GLB',exportBytes.length,'bytes');
}finally{await browser?.close();server.close();}
