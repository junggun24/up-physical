import * as THREE from 'three';
import { mergeGeometries } from 'three/addons/utils/BufferGeometryUtils.js';
const v=(x,y,z)=>new THREE.Vector3(x,y,z);
const up=v(0,1,0);
function stick(a,b,radius,radial = 8,upper = radius) {
  const d = b.clone().sub(a);
  const geo = new THREE.CylinderGeometry(upper,radius,d.length(),radial);
  geo.applyQuaternion(new THREE.Quaternion().setFromUnitVectors(up,d.normalize()));
  geo.translate(...a.clone().add(b).multiplyScalar(.5).toArray());
  return geo;
}

export function makeRacket() {
  // Generic 68.5 cm adult racket. The grip is centered at the palm, the hoop center 44.6 cm above it.
  const racket = new THREE.Group();
  racket.name = 'ServeRacket';
  function part(name,geometries,color,roughness) {
    const mat = new THREE.MeshStandardMaterial({color,roughness});
    const mesh = new THREE.Mesh(mergeGeometries(geometries),mat);
    mesh.name = name; racket.add(mesh);
  }
  const hoop = new THREE.Curve();
  const radiusX=.129, radiusY=.169, center=.446;
  hoop.getPoint = (t,target=v(0,0,0)) => target.set(radiusX*Math.sin(2*Math.PI*t),center-radiusY*Math.cos(2*Math.PI*t),0);
  part('CarbonHoop',[new THREE.TubeGeometry(hoop,78,.009,8,true)],0xf09535,.42);
  const fork=[stick(v(0,.095,0),v(-.071,.306,0),.010,10,.009),stick(v(0,.095,0),v(.071,.306,0),.010,10,.009),
    stick(v(-.071,.306,0),v(.071,.306,0),.006)];
  part('Yoke',fork,0x263433,.48);
  part('Grip',[stick(v(0,-.061,0),v(0,.106,0),.0175,8,.015),stick(v(0,-.070,0),v(0,-.061,0),.020,8,.018)],0xeae6d8,.9);
  const wraps=[];
  for(let y=-.049;y<.097;y+=.017)wraps.push(stick(v(0,y,0),v(0,y+.0018,0),.0172-(y+.049)*.015,8));
  part('GripWrap',wraps,0xa2a097,.85);
  const strings=[];
  const rx=radiusX-.005,ry=radiusY-.005;
  for(let i=1;i<=14;i++){
    const x=rx*(i/15*2-1),dy=ry*Math.sqrt(1-(x/rx)**2);
    strings.push(stick(v(x,center-dy,0),v(x,center+dy,0),.00145,5));
  }
  for(let i=1;i<=17;i++){
    const y=ry*(i/18*2-1),dx=rx*Math.sqrt(1-(y/ry)**2);
    strings.push(stick(v(-dx,center+y,.0008),v(dx,center+y,.0008),.00145,5));
  }
  part('StringBed',strings,0xe1d58d,.78);
  return racket;
}
