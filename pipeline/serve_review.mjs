import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { GLTFExporter } from 'three/addons/exporters/GLTFExporter.js';
import { clone } from 'three/addons/utils/SkeletonUtils.js';
import { makeRacket } from './racket_model.mjs';

const v = (x,y,z) => new THREE.Vector3(x,y,z);
const ball = a => new THREE.Vector3().fromArray(a);
const handOffset = v(-.0046,-.0311,.0510); // Weighted mid-palm vertices, 6–8 cm from the bind wrist.
const normal = v(0,0,1);
function makeStage(groundY) {
  const scene = new THREE.Scene();
  scene.add(new THREE.HemisphereLight(0xfff5e9,0xa8c2cb,1.65));
  for(const [x,y,z,power] of [[-2,4,3,2.1],[3,1,1,.9],[1,3,-4,2]]){
    const light=new THREE.DirectionalLight(0xfff5e9,power);light.position.set(x,y,z);scene.add(light);
  }
  // Grid only: a depth-writing solid plane would conceal genuine shoe penetration in the baseline.
  const grid = new THREE.GridHelper(5,25,0x708273,0x394b42);
  grid.name='CourtReferenceGrid';grid.position.y=groundY; scene.add(grid);
  const marker = new THREE.Mesh(new THREE.RingGeometry(.039,.051,48),
    new THREE.MeshBasicMaterial({color:0xb4e6ab,side:THREE.DoubleSide}));
  marker.name='EstimatedSupportAnchor';marker.rotation.x=-Math.PI/2;scene.add(marker);
  const soleMarker=new THREE.Mesh(new THREE.SphereGeometry(.016,12,8),new THREE.MeshBasicMaterial({color:0xffc67a,depthTest:false}));
  soleMarker.renderOrder=1;scene.add(soleMarker);
  return {scene,marker,soleMarker};
}

const [before,after,ground,racketData,faceData] = await Promise.all(['raw','grounded','ground','racket','face'].map(async k=>{
  const r=await fetch('/'+k+'.json');if(!r.ok)throw Error(k+' '+r.status);return r.json();
}));
if(!before.length || after.length!==before.length || ground.frames.length!==before.length ||
  before.some((f,i)=>[after[i],ground.frames[i]].some(g=>!g || g.t!==f.t))) {
  throw Error('Pose/ground/racket playback timestamps differ');
}
const racketFrames=before.map(p=>{
  const candidates=racketData.frames.filter(f=>Math.abs(f.t-p.t)<=1);
  if(candidates.length!==1)throw Error('Missing or ambiguous racket PTS at '+p.t);
  return candidates[0];
});
const faceFrames=before.map(p=>{
  const candidates=faceData.frames.filter(f=>Math.abs(f.t-p.t)<=1);
  if(candidates.length!==1)throw Error('Missing or ambiguous racket-face PTS at '+p.t);
  return candidates[0];
});
const asset=await new GLTFLoader().loadAsync('/athlete.glb');
const players=[clone(asset.scene),asset.scene].map(model=>{
  const {scene,marker,soleMarker}=makeStage(ground.ground_y_m);scene.add(model);
  const bones=new Map();model.traverse(o=>{bones.set(o.name,o);o.frustumCulled=false;});
  return {model,bones,scene,marker,soleMarker};
});
const racket=makeRacket();
players[1].scene.add(racket);
function applyPose(player,data) {
  player.model.visible=Object.keys(data.rig).length>0;
  for(const [name,mat] of Object.entries(data.rig)){
    const n=player.bones.get(name);if(!n)throw Error('Missing joint '+name);
    n.matrix.fromArray(mat).decompose(n.position,n.quaternion,n.scale);
  }
  player.model.traverse(n=>{if(n.morphTargetInfluences)n.morphTargetInfluences.forEach((_,j)=>{n.morphTargetInfluences[j]=data.morph[j]||0;});});
  player.model.updateMatrixWorld(true);
}
function updateFrame(i) {
  const g=ground.frames[i],r=racketFrames[i];
  for(const [j,player] of players.entries()){
    applyPose(player,j?after[i]:before[i]);
    player.marker.visible=Boolean(g.support && g.anchor_xyz_m);
    if(player.marker.visible)player.marker.position.copy(ball(g.anchor_xyz_m)).y=ground.ground_y_m+.002;
    const sole=j?g.sole_after_xyz_m:g.sole_before_xyz_m;
    player.soleMarker.visible=Boolean(g.support && sole);
    if(player.soleMarker.visible)player.soleMarker.position.copy(ball(sole));
  }
  racket.visible=Boolean(r.axis && r.status!=='unknown' && players[1].model.visible);
  if(racket.visible){
    if(!['RightHand','LeftHand'].includes(r.hand))throw Error('Invalid grip hand');
    const hand=players[1].bones.get(r.hand);
    const local=handOffset.clone();if(r.hand==='LeftHand')local.x*=-1;
    racket.position.copy(hand.localToWorld(local));
    const y=ball(r.axis).normalize();
    // Local butt is at y=-0.070. Late in the clip the athlete carries the frame by its throat.
    const attachment=r.attachmentFromButtM;
    if(!Number.isFinite(attachment)||attachment<.04||attachment>.35)throw Error('Missing/invalid annotated racket grasp');
    racket.position.addScaledVector(y,.070-attachment);
    const z=normal.clone().addScaledVector(y,-normal.dot(y)).normalize();
    if(!Number.isFinite(y.lengthSq()) || y.lengthSq()<.99 || z.lengthSq()<.99)throw Error('Invalid planar racket axis');
    const x = y.clone().cross(z).normalize();
    racket.quaternion.setFromRotationMatrix(new THREE.Matrix4().makeBasis(x,y,z));
    // A single camera constrains apparent face width, not the sign of roll. Use positive roll
    // as the visual convention, about the LOCAL shaft, preserving grip position and long axis.
    const roll=faceFrames[i].rollDeg;
    if(roll!=null){
      if(!Number.isFinite(roll)||roll<0||roll>90)throw Error('Invalid face-width roll');
      racket.rotateY(THREE.MathUtils.degToRad(roll));
    }
  }
  racket.updateMatrixWorld(true);
}

function buildCamera(center,halfHeight) {
  const c=new THREE.OrthographicCamera(-halfHeight*640/580,halfHeight*640/580,halfHeight,-halfHeight,.05,20);
  c.position.set(center.x,center.y+.55,center.z+4);c.lookAt(center);c.updateMatrixWorld();return c;
}
function bounds(indices,mode){
  const total=new THREE.Box3();
  for(const i of indices){
    updateFrame(i);
    if(mode==='landing'){
      for(const f of [before[i],after[i]])for(const foot of ['LeftFoot','RightFoot']){
        const p=f.endpoints[foot];if(p)total.expandByPoint(ball(p));
      }
    }else if(mode==='racket' && racket.visible){
      total.expandByObject(racket,true);
      total.expandByPoint(players[1].bones.get('Head').getWorldPosition(v(0,0,0)));
    }
  }
  if(total.isEmpty())throw Error('Empty detail camera bounds: '+mode);
  const center=total.getCenter(v(0,0,0)),size=total.getSize(v(0,0,0));
  const half=Math.max(mode==='landing'?.38:.37, size.y*.5+.16,size.x*.5*580/640+.13);
  if(mode==='landing'){center.y=Math.max(ground.ground_y_m+.18,center.y+.035);}
  return buildCamera(center,half);
}
const canvas=document.querySelector('canvas'),ctx=canvas.getContext('2d'), renderer=new THREE.WebGLRenderer({antialias:true,preserveDrawingBuffer:true});
renderer.setSize(1280,580,false);renderer.setClearColor(0x17241e);
const cameras = new Map();
const all=before.map((_,i)=>i);
let fullExtent=1.22, yCenter=.15;
for(const i of all){
  updateFrame(i);
  for(const f of [before[i],after[i]])for(const pt of Object.values(f.endpoints)){
    fullExtent=Math.max(fullExtent,Math.abs(pt[1]-yCenter)+.22,Math.abs(pt[0])*580/640+.18);
  }
  if(!racket.visible)continue;
  const b=new THREE.Box3().setFromObject(racket,true);
  fullExtent=Math.max(fullExtent,Math.abs(b.min.y-yCenter)+.1,Math.abs(b.max.y-yCenter)+.1,
     Math.abs(b.min.x)*580/640+.11,Math.abs(b.max.x)*580/640+.11);
}
cameras.set('full',buildCamera(v(0,yCenter,0),fullExtent));
const words=(s,x,y,size,color='#deebe1',weight=500)=>{ctx.font=weight+' '+size+'px "Apple SD Gothic Neo", Helvetica, sans-serif';ctx.fillStyle=color;ctx.fillText(s,x,y);};
window.prepare=(mode,start,end)=>{
  const indices=all.filter(i=>before[i].t>=start && before[i].t<end);
  if(!indices.length)throw Error('Empty detail range');
  if(mode==='landing')cameras.set(mode,bounds(indices,mode));
  return indices;
};
window.drawFrame=(i,mode)=>{
  updateFrame(i);const g=ground.frames[i],r=racketFrames[i];
  renderer.setScissorTest(true);
  for(let j=0;j<2;j++){
    const player=players[mode==='racket'?1:j];
    let camera=cameras.get(mode==='racket'?'full':mode);
    player.soleMarker.visible=mode==='landing' && Boolean(g.support);
    if(mode==='racket' && j===1){
      // Dedicated inspection inset: fixed scale/orientation and a translating center, never
      // used to evaluate grounding or to compare two trajectories.
      const target=racket.visible?racket.localToWorld(v(0,.25,0)):player.bones.get('RightHand').getWorldPosition(v(0,0,0));
      camera=buildCamera(target,.44);
    }
    renderer.setViewport(j*640,0,640,580);renderer.setScissor(j*640,0,640,580);renderer.render(player.scene,camera);
  }
  ctx.fillStyle='#101915';ctx.fillRect(0,0,1280,720);ctx.drawImage(renderer.domElement,0,76);
  words(mode==='racket'?'Mac · 서브 전체':'갤럭시 0.11.1',36,49,30,'#def0e6',650);
  words(mode==='racket'?'Mac · 손과 라켓 확대':'Mac 보정',678,49,30,'#def0e6',650);
  ctx.fillStyle='#375047';ctx.fillRect(639,17,2,620);
  const phase=mode==='landing'?'착지  ·  0.25배속':mode==='racket'?'라켓  ·  0.5배속':'서브';
  words(phase+'   '+(before[i].t/1e6).toFixed(2)+'초',35,699,24,'#cde9d8',650);
  const evidence={observed:'영상에서 확인',interpolated:'사이 장면 보간',unknown:'방향 미확인 · 숨김'}[r.status];
  if(!evidence)throw Error('Racket provenance missing: '+r.status);
  if(g.support){
    words((g.support==='LeftFoot'?'왼발':'오른발')+' 지지 추정',374,685,19,'#b5d3ba');
    if(mode==='landing')words('점은 발바닥 · 원은 지지점',374,708,15,'#b5d3ba');
  }
  words('라켓 '+evidence,678,688,20,'#dcdfc7',600);
  if(r.status!=='unknown')words(faceFrames[i].rollDeg!=null?'면의 폭 추정 · 깊이와 앞뒷면 미측정':'깊이·라켓면 방향 미측정',678,710,16,'#c0c6b7');
  return canvas.toDataURL('image/jpeg',.94).split(',')[1];
};
// Export the same sampled pose and independent world-space racket transform. STEP visibility keeps
// a missing direction hidden and cannot fade an interpolated racket into an unobserved stretch.
window.exportClip=async()=>{
  const player=players[1], model=player.model;
  const timeline=before.map(f=>f.t/1e6);
  // Hold the final sample to the source recording duration stored in the racket/driver metadata.
  const duration=window.sourceDurationUs/1e6;
  if(duration<timeline.at(-1))throw Error('Duration precedes final sample');
  const indices=all.slice();
  if(duration>timeline.at(-1)){timeline.push(duration);indices.push(all.at(-1));}
  const trackValues=new Map(),names=[...Object.keys(after.find(f=>Object.keys(f.rig).length).rig)];
  function append(key,values){if(!trackValues.has(key))trackValues.set(key,[]);trackValues.get(key).push(...values);}
  const skinned=[];model.traverse(n=>{if(n.isSkinnedMesh)skinned.push(n);});
  const quatLast=new Map();
  function rotation(name,quat){
    const q=quat.clone();
    if(quatLast.has(name)&&q.dot(quatLast.get(name))<0)q.set(-q.x,-q.y,-q.z,-q.w);
    quatLast.set(name,q);append(name+'.quaternion',q.toArray());
  }
  for(const i of indices){
    updateFrame(i);
    if(!player.model.visible)throw Error('GLB export requires visible athlete pose for this clip');
    for(const name of names){
      const b=player.bones.get(name);append(name+'.position',b.position.toArray());rotation(name,b.quaternion);
    }
    for(const m of skinned)if(m.morphTargetInfluences)append(m.name+'.morphTargetInfluences',m.morphTargetInfluences);
    append(racket.name+'.position',racket.position.toArray());rotation(racket.name,racket.quaternion);
    append(racket.name+'.scale',racket.visible?[1,1,1]:[0,0,0]);
    append(player.marker.name+'.position',player.marker.position.toArray());
    append(player.marker.name+'.scale',player.marker.visible?[1,1,1]:[0,0,0]);
  }
  const tracks=[];
  for(const [key,values] of trackValues){
    let type=THREE.VectorKeyframeTrack;
    if(key.endsWith('.quaternion'))type=THREE.QuaternionKeyframeTrack;
    if(key.endsWith('.morphTargetInfluences'))type=THREE.NumberKeyframeTrack;
    tracks.push(new type(key,timeline,values,key.endsWith('.scale')?THREE.InterpolateDiscrete:THREE.InterpolateLinear));
  }
  updateFrame(0);
  const exportRoot=new THREE.Scene();exportRoot.name='MacServe';
  const savedParent=model.parent,grid=savedParent.getObjectByName('CourtReferenceGrid');
  exportRoot.add(model,racket,player.marker,grid);racket.visible=true;player.marker.visible=true;
  exportRoot.userData={
    sourceSha256:racketData.source_sha256,durationUs:window.sourceDurationUs,
    racket:'Generic 0.685 m racket; image-plane axis from the labeled palm. Apparent width yields unsigned roll on labeled frames only; depth and which face points forward unmeasured.',
    racketStatus: racketFrames.map(f=>f.status), racketStatusTimeUs:before.map(f=>f.t), racketUnsignedRollDeg:faceFrames.map(f=>f.rollDeg),
    groundY:ground.ground_y_m, ground:'Relative ground/pelvis correction; not court-position tracking.'
  };
  const clip=new THREE.AnimationClip('Serve',duration,tracks);
  const bytes=await new GLTFExporter().parseAsync(exportRoot,{binary:true,animations:[clip],onlyVisible:false});
  savedParent.add(model,racket,player.marker,grid);
  return new Promise((resolve,reject)=>{const reader=new FileReader();reader.onload=()=>resolve(reader.result.split(',')[1]);reader.onerror=reject;reader.readAsDataURL(new Blob([bytes]));});
};
window.frameTimes=before.map(f=>f.t);
window.ready=true;
