"""Build the skinned athlete from the pinned CC0 MakeHuman hm08 mesh and artist weights.

Python 3 + NumPy. See athlete.md for source downloads. Coordinates use glTF metres.
"""
import argparse
import hashlib
import json
import math
import struct
from collections import defaultdict
from pathlib import Path

import numpy as np


def source(path, sha):
    raw = Path(path).read_bytes()
    if hashlib.sha256(raw).hexdigest() != sha:
        raise ValueError(f"Unexpected source revision: {path}")
    return raw.decode("utf8")


def read_obj(text):
    vertices, faces = [], defaultdict(list)
    for line in text.splitlines():
        cols = line.split()
        if not cols:
            continue
        if cols[0] == "v":
            vertices.append([float(x) for x in cols[1:4]])
        elif cols[0] == "g":
            group = cols[1]
        elif cols[0] == "f":
            poly = [int(x.split("/")[0]) - 1 for x in cols[1:]]
            faces[group].extend((poly[0], poly[i], poly[i+1]) for i in range(1, len(poly)-1))
    return np.array(vertices), faces


def joint_name(name):
    stem, _, side = name.partition(".")
    prefix = {"L": "Left", "R": "Right"}.get(side, "")
    for src, dest in [
        ("shoulder", "Clavicle"), ("clavicle", "Clavicle"), ("upperarm", "UpperArm"),
        ("lowerarm", "Forearm"), ("finger", "Hand"), ("metacarpal", "Hand"), ("wrist", "Hand"),
        ("upperleg", "Thigh"), ("lowerleg", "Shin"), ("toe", "Foot"), ("foot", "Foot")]:
        if stem.startswith(src):
            return prefix + dest
    if stem.startswith("neck"):
        return "Neck"
    if stem in ("root", "pelvis", "spine05", "spine04"):
        return "Hips"
    if stem.startswith(("spine", "breast")):
        return "Chest"
    return "Head"


def srgb(rgb):
    v = np.frombuffer(bytes.fromhex(rgb), dtype=np.uint8) / 255.
    return np.where(v < .04045, v/12.92, ((v+.055)/1.055)**2.4)


class Athlete:
    def __init__(self, points, faces, weights):
        self.points = points
        self.faces = faces
        self.positions, self.colors, self.weights, self.tris = [], [], [], []
        self.joints = {}
        def joint(name, parent, group):
            center = points[np.unique(faces["joint-"+group])].mean(0)
            self.joints[name] = (parent, center)
        for name,parent,group in [("Hips",None,"pelvis"), ("Chest","Hips","spine-2"),
                                  ("Neck","Chest","neck"), ("Head","Neck","head")]:
            joint(name,parent,group)
        for side, s in (("Left","l-"),("Right","r-")):
            for name,parent,group in [
                ("Clavicle","Chest","clavicle"),("UpperArm",side+"Clavicle","shoulder"),
                ("Forearm",side+"UpperArm","elbow"),("Hand",side+"Forearm","hand"),
                ("Thigh","Hips","upper-leg"),("Shin",side+"Thigh","knee"),("Foot",side+"Shin","ankle")]:
                joint(side+name, parent, s+group)
        self.names = list(self.joints)
        self.skin = np.zeros((len(points),len(self.names)))
        for source_bone, assignments in weights.items():
            index = self.names.index(joint_name(source_bone))
            for vertex,value in assignments:
                self.skin[vertex,index] += value
        self.scale = 1.79 / np.ptp(points[np.unique(faces["body"]),1])
        self.origin = (self.joints["LeftThigh"][1] + self.joints["RightThigh"][1])*.5
        self.joints["Hips"] = (None, self.origin)

    def vertex(self, xyz, color, weights):
        self.positions.append(xyz)
        self.colors.append(srgb(color))
        self.weights.append(weights)
        return len(self.positions)-1

    def patch(self, cols, rows, position, color, bone):
        """Parametric surface, wrapped in longitude; give both pole rings a small radius."""
        w = np.eye(len(self.names))[self.names.index(bone)]
        start = len(self.positions)
        for j in range(rows+1):
            for i in range(cols):
                u,v = i*2*math.pi/cols,j/rows
                self.vertex(position(u,v),color(u,v),w)
        for j in range(rows):
            for i in range(cols):
                a = start+j*cols+i
                b = start+j*cols+(i+1)%cols
                self.tris.extend([(a,a+cols,b), (b,a+cols,b+cols)])

    def ellipsoid(self, center, radii, color, bone, rows=14, cols=28):
        center,radii = np.array(center),np.array(radii)
        def position(u,v):
            angle = math.pi*(v-.5)*.9999
            return center+radii*np.array([math.cos(angle)*math.cos(u),math.sin(angle),math.cos(angle)*math.sin(u)])
        self.patch(cols,rows,position,color if callable(color) else lambda u,v:color,bone)

    def body(self):
        p = self.points
        for group in ["body","helper-tights"]:
            mapping = {}
            cloth = group == "helper-tights"
            def material(pos):
                x,y,z=pos
                ax=abs(x)
                cuff=max(2.25, 2.49 + .85*(y-4.34))
                neckline=5.88 - .30*max(0,z-.15) + .26*ax
                if cloth:
                    if ax>cuff or y>neckline or y< -1.52: return None
                    if y < .35:
                        color = "153449" if ax < 1.65 else "24666C"
                        if y < -1.38: color="285158"
                    elif y < .53: color="203F47"
                    elif ax>cuff-.13: color="E9BE68"
                    elif y > neckline-.17: color="184C51"
                    elif ax > 1.41 and y < 4.5: color="17686C"
                    elif y>4.55+.27*x: color="DCEFE8"
                    elif y>4.43+.27*x: color="F3B950"
                    else: color="298A86"
                else:
                    if (ax<cuff-.19 and -1.36<y<neckline-.30) or y< -7.30: return None
                    color="BC805F"
                    if y < -5.83: color="F2EFDE" if y < -6.07 or y > -5.96 else "1C616B"
                    if ax>3.94 and 2.36<y<2.64: color="D6E5D2"
                return color

            # Cut triangles along the actual garment hems and panel seams. Assigning a
            # material per coarse base face produces serrated sleeves and neck openings.
            cuts = ([lambda q:q[1]+1.52, lambda q:q[1]+1.38, lambda q:q[1]-.35,
                     lambda q:q[1]-.53, lambda q:abs(q[0])-1.65, lambda q:abs(q[0])-1.41,
                     lambda q:q[1]-4.50, lambda q:q[1]-4.55-.27*q[0], lambda q:q[1]-4.43-.27*q[0],
                     lambda q:abs(q[0])-max(2.25,2.49+.85*(q[1]-4.34)),
                     lambda q:abs(q[0])-max(2.25,2.49+.85*(q[1]-4.34))+.13,
                     lambda q:q[1]-5.88+.30*max(0,q[2]-.15)-.26*abs(q[0]),
                     lambda q:q[1]-5.71+.30*max(0,q[2]-.15)-.26*abs(q[0])]
                    if cloth else [lambda q:q[1]+5.83,lambda q:q[1]+5.96,lambda q:q[1]+6.07,
                                   lambda q:q[1]-2.36,lambda q:q[1]-2.64,lambda q:abs(q[0])-3.94])
            def emit(poly):
                center = np.mean([pt for pt,w in poly],axis=0)
                color=material(center)
                if color is None: return
                ids = []
                for pt,w in poly:
                    key = tuple(pt.round(6)),color
                    if key not in mapping:
                        pos = pt.copy()
                        if cloth:
                            # Add ease to the shorts and shirt without changing joint placement.
                            if pos[1] < .5:
                                legcenter = math.copysign(1.12,pos[0])
                                pos[0] += .10*(pos[0]-legcenter)
                                pos[2] = .15 + (pos[2]-.15)*1.13
                            else:
                                pos[0] *= 1.035
                                pos[2] = .22+(pos[2]-.22)*1.055
                        mapping[key] = self.vertex(pos,color,w)
                    ids.append(mapping[key])
                self.tris.extend((ids[0],ids[i],ids[i+1]) for i in range(1,len(ids)-1))
            for tri in self.faces[group]:
                polys = [[(p[idx],self.skin[idx]) for idx in tri]]
                for cut in cuts:
                    pieces=[]
                    for poly in polys:
                        values=[cut(q) for q,w in poly]
                        if min(values)>=-1.e-8 or max(values)<=1.e-8:
                            pieces.append(poly)
                            continue
                        above,below=[],[]
                        for i,(pt,w) in enumerate(poly):
                            d=values[i]
                            if d>=0: above.append((pt,w))
                            if d<=0: below.append((pt,w))
                            nxt=(i+1)%len(poly)
                            if d*values[nxt]<0:
                                t=d/(d-values[nxt])
                                q2,w2=poly[nxt]
                                cutpoint=(pt+t*(q2-pt),w+t*(w2-w))
                                above.append(cutpoint)
                                below.append(cutpoint)
                        pieces.extend((above,below))
                    polys=pieces
                for poly in polys:
                    emit(poly)

    def accessories(self):
        for side,sign in [("Left",1),("Right",-1)]:
            eye = self.points[np.unique(self.faces["joint-"+side[0].lower()+"-eye"])].mean(0)
            self.ellipsoid(eye,(.14,.14,.14),"E5DCCD","Head")
            iris = eye+np.array([0,.004,.125])
            self.ellipsoid(iris,(.070,.068,.022),"47392D","Head")
            self.ellipsoid(iris+[0,0,.019],(.029,.033,.010),"211E20","Head")
            self.ellipsoid(iris+[.020,.022,.025],(.009,.009,.005),"FEF6D9","Head")
            self.ellipsoid(eye+[0,.19,-.017],(.19,.036,.082),"49392F","Head")
            foot = side+"Foot"
            cx = self.joints[foot][1][0]
            def trainer(u,v):
                a = math.pi*(v-.5)*.9999
                radial = max(.001,math.cos(a))
                return [cx+.54*radial*math.cos(u), max(-8.29,-7.83+.57*math.sin(a)-.09*math.sin(u)),
                        .61+1.47*radial*math.sin(u)]
            def shoe_color(u,v):
                if v < .29: return "243A3D"
                if v < .39: return "E0DDC9"
                if abs(math.cos(u))>.79 and .46<v<.58: return "22918B"
                return "D1DCCA" if math.sin(u)<.55 else "F4F2E2"
            self.patch(40,19,trainer,shoe_color,foot)
            for i in range(4):
                self.ellipsoid([cx,-7.33-i*.047,.40+i*.18],[.24-i*.012,.028,.030],"EFF5E8",foot,6,18)
        # A fitted sports cap, with a curved bill above the eyes.
        def hair(u,v):
            angle=v*math.pi*.4999
            lower = 7.22+.39*math.sin(u)
            return [1.005*math.cos(angle)*math.cos(u),lower+(8.48-lower)*math.sin(angle),
                    .35+1.14*math.cos(angle)*math.sin(u)]
        self.patch(64,12,hair,lambda u,v:"43342C","Head")
        def crown(u,v):
            a=v*math.pi*.4999
            y=7.49+1.13*math.sin(a)+.13*math.sin(u)*math.cos(a)
            return [1.00*math.cos(a)*math.cos(u),y,.36+1.16*math.cos(a)*math.sin(u)]
        self.patch(64,18,crown,lambda u,v:"0F484B" if v<.08 else "226869","Head")
        self.ellipsoid([0,7.65,1.36],[.88,.066,.73],"1B5557","Head")
        self.ellipsoid([0,8.62,.36],[.06,.035,.06],"E8B75D","Head",6,16)

    def jersey_print(self):
        # Sample the front/back of the shirt to bind the printed details to the identical skin.
        fabric = np.array(self.faces["helper-tights"])
        surface = self.points[fabric].copy()
        surface[:,:,0] *= 1.035
        surface[:,:,2] = .22+(surface[:,:,2]-.22)*1.055
        a,b,c = surface.transpose(1,0,2)
        ab,ac=b-a,c-a
        det=ab[:,0]*ac[:,1]-ac[:,0]*ab[:,1]
        det[np.abs(det)<1e-9]=np.nan
        def stamp(x,y,w,h,slant,front,color):
            ids=[]
            for j in range(5):
                for i in range(4):
                    px,py=x+i*w/3+slant*j/4,y+j*h/4
                    if not front: px=-px
                    dx,dy=px-a[:,0],py-a[:,1]
                    u=(dx*ac[:,1]-dy*ac[:,0])/det
                    v=(ab[:,0]*dy-ab[:,1]*dx)/det
                    candidates=np.flatnonzero((u>=0)&(v>=0)&(u+v<=1))
                    assert candidates.size
                    z=a[candidates,2]+u[candidates]*ab[candidates,2]+v[candidates]*ac[candidates,2]
                    k=candidates[z.argmax() if front else z.argmin()]
                    f=self.skin[fabric[k]]
                    weight=f[0]*(1-u[k]-v[k])+u[k]*f[1]+v[k]*f[2]
                    pos=[px,py,a[k,2]+ab[k,2]*u[k]+ac[k,2]*v[k]+(.012 if front else -.012)]
                    ids.append(self.vertex(pos,color,weight))
            for j in range(4):
                for i in range(3):
                    k=j*4+i
                    for tri in ((ids[k],ids[k+1],ids[k+4]),(ids[k+1],ids[k+5],ids[k+4])):
                        self.tris.append(tri)
        for i in range(3):
            stamp(.46+i*.10,4.95,.06,.08+.045*i,.045,True,"25585C")
        for x,y,w,h in [(-.56,3.49,.30,.065),(-.56,2.97,.30,.065),(-.56,3,.06,.53),
                          (-.32,3,.06,.53),(-.14,3.49,.36,.065)]:
            stamp(x,y,w,h,0,False,"D8E9D9")
        stamp(-.14,2.97,.07,.52,.28,False,"D8E9D9")

    def export(self, dest):
        positions = ((np.array(self.positions)-self.origin)*self.scale).astype("<f4")
        triangles = np.array(self.tris, dtype="<u2")
        assert len(positions) < 65536
        # Weld normals across material boundaries. Seams retain independent vertex colors.
        a,b,c = positions[triangles].transpose(1,0,2)
        surface = np.cross(b-a,c-a)
        _, weld = np.unique(np.round(positions,6),axis=0,return_inverse=True)
        sums = np.zeros((max(weld)+1,3))
        for side in range(3):
            np.add.at(sums,weld[triangles[:,side]],surface)
        normals = sums[weld]
        magnitude=np.linalg.norm(normals,axis=1)
        normals[magnitude>1e-15] /= magnitude[magnitude>1e-15,None]
        # A zero-area seam can collapse at float32 precision.
        normals[magnitude<=1e-15] = [0,1,0]
        weights = np.array(self.weights)
        joints = np.argsort(-weights,axis=1)[:,:4]
        weights = np.take_along_axis(weights,joints,axis=1)
        assert np.all(weights.sum(axis=1)>0)
        weights /= weights.sum(axis=1,keepdims=True)
        data = bytearray()
        accessors,views = [],[]
        def accessor(array, kind, component, bounds=False):
            while len(data)%4: data.append(0)
            array=np.ascontiguousarray(array)
            view = len(views)
            views.append(dict(buffer=0,byteOffset=len(data),byteLength=array.nbytes))
            data.extend(array.tobytes())
            item = dict(bufferView=view,componentType=component,count=len(array),type=kind)
            if bounds: item.update(min=array.min(0).tolist(),max=array.max(0).tolist())
            accessors.append(item)
            return len(accessors)-1
        attributes = dict(POSITION=accessor(positions,"VEC3",5126,True),
                          NORMAL=accessor(normals.astype("<f4"),"VEC3",5126),
                          COLOR_0=accessor(np.array(self.colors,"<f4"),"VEC3",5126),
                          JOINTS_0=accessor(joints.astype("u1"),"VEC4",5121),
                          WEIGHTS_0=accessor(weights.astype("<f4"),"VEC4",5126))
        targets = []
        names = ["LeftShoulderLift","RightShoulderLift","LeftElbowBend","RightElbowBend"]
        for target in names:
            shoulder = "Shoulder" in target
            bone = ("Left" if target.startswith("Left") else "Right")+("UpperArm" if shoulder else "Forearm")
            offset = positions - (self.joints[bone][1]-self.origin)*self.scale
            # Localized corrective restores volume on the deltoid / elbow at large bend angles.
            radius = .095 if shoulder else .055
            falloff = np.exp(-np.sum(offset**2,axis=1)/(radius**2))
            if shoulder: falloff *= np.clip(1.2+offset[:,1]/.07,0,1)
            delta = normals * falloff[:,None] * (.019 if shoulder else .012)
            targets.append({"POSITION":accessor(delta.astype("<f4"),"VEC3",5126,True)})
        indices = accessor(triangles.reshape(-1),"SCALAR",5123)
        nodes, inverse = [],[]
        for name,(parent,point) in self.joints.items():
            origin = self.origin if parent is None else self.joints[parent][1]
            node = dict(name=name,translation=((point-origin)*self.scale).tolist())
            children = [i for i,k in enumerate(self.joints) if self.joints[k][0]==name]
            if children: node["children"]=children
            nodes.append(node)
            matrix = np.eye(4)
            matrix[:3,3]=-(point-self.origin)*self.scale
            inverse.append(matrix.T.flatten())
        mesh_node = len(nodes)
        nodes.append(dict(name="Court Athlete",mesh=0,skin=0))
        ibm = accessor(np.array(inverse,"<f4"),"MAT4",5126)
        doc = dict(asset=dict(version="2.0",generator="UP Physical / build_athlete.py",
                              copyright="MakeHuman hm08 mesh and weights CC0; UP Physical athlete kit"),
                   scenes=[dict(nodes=[0,mesh_node])],scene=0,nodes=nodes,
                   skins=[dict(name="Athlete rig",skeleton=0,joints=list(range(mesh_node)),inverseBindMatrices=ibm)],
                   meshes=[dict(name="Court Athlete",extras=dict(targetNames=names),weights=[0.0]*4,
                                primitives=[dict(attributes=attributes,indices=indices,targets=targets,material=0)])],
                   materials=[dict(name="Court kit",doubleSided=True,pbrMetallicRoughness=dict(metallicFactor=0,roughnessFactor=.82))],
                   accessors=accessors,bufferViews=views,buffers=[dict(byteLength=len(data))])
        metadata=json.dumps(doc,separators=(",",":")).encode()
        metadata+=b" "*(-len(metadata)%4)
        data.extend(b"\0"*(-len(data)%4))
        glb=struct.pack("<4sII",b"glTF",2,28+len(metadata)+len(data))
        glb+=struct.pack("<I4s",len(metadata),b"JSON")+metadata
        glb+=struct.pack("<I4s",len(data),b"BIN\0")+data
        Path(dest).write_bytes(glb)
        print(f"{dest}: {len(positions)} vertices, {len(triangles)} triangles, {len(nodes)-1} joints")

    def preview(self, output):
        """Two orthographic bind-pose views; optional local asset inspection with Pillow."""
        from PIL import Image, ImageDraw
        im = Image.new("RGB",(1120,760),"#17272e")
        draw = ImageDraw.Draw(im)
        tri = np.array(self.tris)
        linear = np.array(self.colors)[tri].mean(1)
        for col,angle in enumerate([.21, 2.88]):
            rot = np.array([[math.cos(angle),0,math.sin(angle)],[0,1,0],[-math.sin(angle),0,math.cos(angle)]])
            points = np.array(self.positions) @ rot.T
            a,b,c = points[tri].transpose(1,0,2)
            n = np.cross(b-a,c-a)
            n /= np.maximum(1e-8,np.linalg.norm(n,axis=1,keepdims=True))
            light=.66 + .32*np.clip(n@[-.44,.70,.56],0,1)
            colors=(np.clip(1.055*(linear*light[:,None])**(1/2.4)-.055,0,1)*255).astype(int)
            xy = (points[:,:2]*[41,-41]+[280+col*560,385]).astype(int)
            for i in np.argsort(points[tri,2].mean(axis=1)):
                draw.polygon(list(map(tuple,xy[tri[i]])),fill=tuple(colors[i]))
        im.save(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("obj", "weights", "output"):
        parser.add_argument(arg)
    parser.add_argument("--preview",help="Optional PNG of the skinned asset at rest")
    args = parser.parse_args()
    obj=source(args.obj,"8e761e6624b8f54536409135d1636da63b32486a90d4897f84e121d144f6fb4c")
    palette=json.loads(source(args.weights,"0f3641d651ae3d00ad6b4ccee43142edb109d3bd909d27d9e4139ef1beed8625"))
    athlete=Athlete(*read_obj(obj),palette["weights"])
    athlete.body()
    athlete.accessories()
    athlete.jersey_print()
    athlete.export(args.output)
    if args.preview:
        athlete.preview(args.preview)
