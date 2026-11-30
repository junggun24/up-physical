"""Estimated HUM4D camera/clock diagnostics with separate fit and check frames.

MediaPipe XY is estimated evidence, not measured ground truth. These tools do
not alter the established paired-capture gate or claim publisher calibration.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET

import cv2
import numpy as np

from .capture_manifest import load_manifest, _hash_file, _asset_path
from .structured_fit import publish_json

FIT_LABEL_ROWS=(0,24,48,72,96,120,144,168)
CHECK_LABEL_ROWS=(12,36,60,84,108,132,156,180)
DIRECT_JOINTS=(1,2,3,4,5,6,11,12,13,14,15,16)


def read_rgb_calibration(path):
    result={}
    tree=ET.parse(path)
    for node in tree.getroot().findall('param'):
        name=node.attrib['name']
        if name in result:raise ValueError('duplicate camera calibration parameter')
        values=[float(x.text) for x in node.findall('value')]
        if not np.isfinite(values).all():raise ValueError('nonfinite camera parameter')
        result[name]=values
    return result


def intrinsics_hypotheses(values, image_size):
    """Two explicitly unverified ways an 800-high sensor image became 720-high."""
    original=np.asarray(values['ResolutionRGB'],float)
    actual=np.asarray(image_size,float)
    if original.shape!=(2,) or actual.shape!=(2,) or (original<=0).any() or (actual<=0).any():
        raise ValueError('positive native and actual image sizes required')
    fx,fy=values['FocalLengthRGB'];cx,cy=values['PrincipalPointRGB']
    k=np.array([[fx,0,cx],[0,fy,cy],[0,0,1.]],float)
    distortion=np.asarray(values['DistortionRGB'],float)
    if distortion.shape!=(5,) or not np.isfinite(k).all() or not np.isfinite(distortion).all() or min(fx,fy)<=0:
        raise ValueError('finite positive RGB intrinsics and five Brown distortion values required')
    sx,sy=actual/original
    scale=np.array([[sx,0,(sx-1)/2],[0,sy,(sy-1)/2],[0,0,1.]])
    crop=np.eye(3);crop[0,2]=-(original[0]-actual[0])/2;crop[1,2]=-(original[1]-actual[1])/2
    return {name:{'K':transform@k,'distortion':distortion.copy(),'source_verified':False,
                  'image_size':list(map(int,image_size))}
            for name,transform in [('center_crop',crop),('vertical_resize',scale)]}


def _points(world, xy):
    world=np.asarray(world,float);xy=np.asarray(xy,float)
    if (world.ndim!=2 or world.shape[1:]!=(3,) or xy.shape!=(len(world),2)
            or len(world)<6 or not np.isfinite(world).all() or not np.isfinite(xy).all()
            or np.linalg.matrix_rank(world-world.mean(0))<2):
        raise ValueError('at least six finite non-collinear 3D/2D correspondences required')
    return np.ascontiguousarray(world),np.ascontiguousarray(xy)


def fit_camera(world, xy, k, distortion):
    world,xy=_points(world,xy);k=np.asarray(k,float);distortion=np.asarray(distortion,float)
    if k.shape!=(3,3) or distortion.shape!=(5,) or not np.isfinite(k).all() or not np.isfinite(distortion).all():
        raise ValueError('finite K3x3 and Brown distortion5 required')
    success,rvec,tvec=cv2.solvePnP(world,xy,k,distortion,flags=cv2.SOLVEPNP_EPNP)
    if not success:raise ValueError('camera PnP initialization failed')
    success,rvec,tvec=cv2.solvePnP(world,xy,k,distortion,rvec,tvec,True,flags=cv2.SOLVEPNP_ITERATIVE)
    if not success or not np.isfinite(rvec).all() or not np.isfinite(tvec).all():raise ValueError('camera PnP failed')
    rotation=cv2.Rodrigues(rvec)[0]
    if not np.isclose(np.linalg.det(rotation),1.,atol=1e-6):raise ValueError('estimated camera must be proper rotation')
    return {'K':k,'distortion':distortion,'rvec':rvec.reshape(3),'tvec':tvec.reshape(3),'R':rotation}


def project_camera(world, camera):
    world=np.asarray(world,float)
    if world.ndim<2 or world.shape[-1]!=3 or not np.isfinite(world).all():raise ValueError('finite world points required')
    shape=world.shape[:-1];flat=np.ascontiguousarray(world.reshape(-1,3))
    xy=cv2.projectPoints(flat,np.asarray(camera['rvec'],float),np.asarray(camera['tvec'],float),
                         np.asarray(camera['K'],float),np.asarray(camera['distortion'],float))[0].reshape(*shape,2)
    rotation=cv2.Rodrigues(np.asarray(camera['rvec'],float))[0]
    if ('R' in camera and (np.asarray(camera['R']).shape!=(3,3)
                          or not np.allclose(camera['R'],rotation,atol=1e-6,rtol=0))):
        raise ValueError('stored camera R and projection rvec disagree')
    depth=(flat@rotation.T+camera['tvec'])[:,2].reshape(shape)
    if not np.isfinite(xy).all():raise ValueError('projection is nonfinite')
    return xy,depth>1e-6


def evaluate_reprojection(predicted, observed, valid, body_height_px):
    predicted=np.asarray(predicted,float);observed=np.asarray(observed,float);valid=np.asarray(valid)
    if (predicted.shape!=observed.shape or predicted.shape[-1:]!=(2,) or valid.shape!=predicted.shape[:-1]
            or valid.dtype!=np.bool_ or not np.isfinite(predicted).all() or not np.isfinite(observed).all()
            or not np.isfinite(body_height_px) or body_height_px<=0):raise ValueError('finite matching XY/mask and body height required')
    errors=np.linalg.norm(predicted-observed,axis=-1)[valid]
    if not len(errors):return {'passed':False,'count':0,'median_px':None,'p95_px':None}
    median,p95=np.percentile(errors,[50,95]);ratio=np.array([median,p95])/body_height_px
    return {'passed':bool(ratio[0]<=.03 and ratio[1]<=.05),'count':len(errors),
            'median_px':float(median),'p95_px':float(p95),'body_height_px':float(body_height_px),
            'median_body_height_ratio':float(ratio[0]),'p95_body_height_ratio':float(ratio[1])}


def fit_and_check_camera(world, xy, mask, k, distortion, fit_indices, check_indices, body_height_px):
    """Fit only nominated frames, score withheld frames without refitting.

    A spatial consistency pass is not temporal identification or manual GT.
    Missing joints remain in coverage/depth denominators, never disappear.
    """
    world=np.asarray(world,float);xy=np.asarray(xy,float);mask=np.asarray(mask)
    if (world.ndim!=3 or world.shape[1:]!=(17,3) or xy.shape!=world.shape[:-1]+(2,)
            or mask.shape!=world.shape[:-1] or mask.dtype!=np.bool_
            or not np.isfinite(world).all() or not np.isfinite(xy).all()):
        raise ValueError('finite frame-major 17-joint world/XY and boolean mask required')
    for values in (fit_indices,check_indices):
        if (not isinstance(values,(list,tuple)) or not values or len(set(values))!=len(values)
                or any(type(i) is not int or not 0<=i<len(world) for i in values)):
            raise ValueError('distinct in-range native frame indices required')
    if set(fit_indices)&set(check_indices):raise ValueError('fit and check frames must be disjoint')
    direct=list(DIRECT_JOINTS);fitmask=mask[np.ix_(fit_indices,direct)]
    fit_world=world[np.ix_(fit_indices,direct)];fit_xy=xy[np.ix_(fit_indices,direct)]
    fit_eligible=np.sum(fitmask,axis=1)>=8
    if fit_eligible.sum()<6:raise ValueError('at least six fit frames with eight direct joints required')
    camera=fit_camera(fit_world[fitmask],fit_xy[fitmask],k,distortion)
    projected,positive=project_camera(world,camera)
    checkmask=mask[np.ix_(check_indices,direct)]
    checkpositive=positive[np.ix_(check_indices,direct)]
    check=evaluate_reprojection(projected[np.ix_(check_indices,direct)],xy[np.ix_(check_indices,direct)],
                                checkmask&checkpositive,body_height_px)
    eligible=int((checkmask.sum(axis=1)>=8).sum())
    positive_fraction=float(checkpositive.mean())
    coverage=float(checkmask.mean())
    passed=check['passed'] and eligible>=6 and positive_fraction>=.95 and coverage>=.75
    fitted=evaluate_reprojection(projected[np.ix_(fit_indices,direct)],fit_xy,fitmask,body_height_px)
    return {'camera':{name:np.asarray(value).tolist() for name,value in camera.items()},
            'fit':fitted,'check':check,'fit_indices':list(fit_indices),'check_indices':list(check_indices),
            'check_eligible_frames':eligible,'check_direct_joint_coverage':coverage,
            'check_positive_depth_fraction':positive_fraction,'spatial_check_passed':bool(passed),
            'experimental_registration_accepted':False,
            'scope':'Held-out spatial consistency only; time/target association and independent image check are separate.'}


def rank_camera_time_hypotheses(points, records, intrinsics, original_image_count, fit_label_rows,
                                *, rates=(1.,.625,.5,.25), offset_step=4):
    """Rank finite camera/clock proposals using FIT observations only.

    Coarse records can be sparse. We pair their actual indices with interpolated
    source rows, and report the distance from the nominated fit phases. Check
    coordinates never enter selection. No result here approves registration.
    """
    from .hum4d_timing import sample_pose_rows
    points=np.asarray(points,float)
    if (points.ndim!=3 or points.shape[1:]!=(17,3) or not np.isfinite(points).all()
            or type(original_image_count) is not int or original_image_count<2
            or type(offset_step) is not int or offset_step<=0):raise ValueError('invalid bounded search inputs')
    # A global pixel partition is required for camera/clock hyperparameter
    # selection. A frame cannot become "held out" merely by choosing an offset
    # for which it wasn't one of that candidate's nominated fit phases.
    records=[record for record in records if record['source_index']%4==0]
    indexes=np.array([record['source_index'] for record in records],int)
    if len(indexes)<8 or np.any(np.diff(indexes)<=0):raise ValueError('ordered distinct source image observations required')
    allxy=np.array([record['xy_px'] for record in records],float)
    allmask=np.array([record['observed'] for record in records])
    if allxy.shape!=(len(records),17,2) or allmask.shape!=(len(records),17) or allmask.dtype!=np.bool_:
        raise ValueError('17-point estimated image observations required')
    phases=np.asarray(fit_label_rows,float)
    if phases.ndim!=1 or len(phases)<6 or np.any(phases<0) or np.any(phases>=len(points)):
        raise ValueError('at least six in-range fixed source fit phases required')
    source_mask=np.ones(points.shape[:-1],bool);source_mask[:,9:11]=False
    direct=list(DIRECT_JOINTS);ranked=[]
    for rate in rates:
        if not np.isfinite(rate) or rate<=0:raise ValueError('finite positive image-frame-per-label rate required')
        maximum=int(np.floor(original_image_count-1-rate*(len(points)-1)))
        for offset in range(0,maximum+1,offset_step):
            desired=offset+rate*phases
            chosen=np.array([int(np.argmin(np.abs(indexes-index))) for index in desired])
            actual=indexes[chosen]
            if len(set(actual.tolist()))!=len(phases) or np.max(np.abs(actual-desired))>2:continue
            world,world_mask,details=sample_pose_rows(points,source_mask,actual,rate=1/rate,offset_rows=-offset/rate)
            xy=allxy[chosen];mask=allmask[chosen]&world_mask
            direct_mask=mask[:,direct]
            if (direct_mask.sum(axis=1)>=8).sum()<6 or direct_mask.mean()<.75:continue
            for name,intrinsic in intrinsics.items():
                try:
                    camera=fit_camera(world[:,direct][direct_mask],xy[:,direct][direct_mask],intrinsic['K'],intrinsic['distortion'])
                    projected,positive=project_camera(world,camera)
                    if positive[:,direct].mean()<.95:continue
                    error=np.linalg.norm(projected[:,direct]-xy[:,direct],axis=-1)[direct_mask]
                except (ValueError,cv2.error):continue
                ranked.append({'image_frames_per_label':float(rate),'image_row_offset':offset,
                    'intrinsics_hypothesis':name,'fit_rms_px':float(np.sqrt(np.mean(error**2))),
                    'fit_median_px':float(np.median(error)),'fit_p95_px':float(np.percentile(error,95)),
                    'nominal_fit_label_rows':phases.tolist(),'actual_fit_rgb_indices':actual.tolist(),
                    'effective_fit_label_rows':details['source_rows'],
                    'max_coarse_quantization_rgb_frames':float(np.max(np.abs(actual-desired))),
                    'fit_rgb_partition':'original_rgb_index_mod4_equals0',
                    'fit_direct_joint_coverage':float(direct_mask.mean()),
                    'camera':{key:np.asarray(value).tolist() for key,value in camera.items()},
                    'experimental_registration_accepted':False})
    return sorted(ranked,key=lambda record:record['fit_rms_px'])


def crop_image_xy(xy, roi):
    xy=np.asarray(xy,float);roi=np.asarray(roi,float)
    if (xy.ndim!=2 or xy.shape[1:]!=(2,) or roi.shape!=(4,) or not np.isfinite(xy).all()
            or not np.isfinite(roi).all() or (roi[:2]<0).any() or (roi[2:]<=roi[:2]).any()):
        raise ValueError('finite normalized XY and positive crop rectangle required')
    return xy*(roi[2:]-roi[:2])+roi[:2]


def extract_estimated_2d(manifest_path, model_path, output, *, roi_config=None):
    """Read ONLY MediaPipe image XY, choosing the largest image-space body.

    No detector z or world landmarks enter fitting. The criterion selects an
    active foreground body by area, not identity recognition.
    """
    from .video import map_landmarks
    import mediapipe as mp
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision
    manifest_path=Path(manifest_path).resolve();model_path=Path(model_path)
    if Path(output).exists():raise FileExistsError(output)
    wire=load_manifest(manifest_path);base=manifest_path.parent
    options=vision.PoseLandmarkerOptions(base_options=mp_python.BaseOptions(
        model_asset_path=str(model_path),delegate=mp_python.BaseOptions.Delegate.CPU),
        running_mode=vision.RunningMode.IMAGE,num_poses=4,output_segmentation_masks=False)
    clips=[];snapshot={manifest_path:_hash_file(manifest_path),model_path:_hash_file(model_path)}
    with vision.PoseLandmarker.create_from_options(options) as detector:
        for clip in wire['clips']:
            records=[]
            for i,frame in enumerate(clip['frames']):
                path=_asset_path(base,frame['path'])
                if _hash_file(path)!=frame['sha256']:raise ValueError('RGB source changed')
                snapshot[path]=frame['sha256']
                rgb=cv2.cvtColor(cv2.imread(str(path)),cv2.COLOR_BGR2RGB);h,w=rgb.shape[:2]
                roi=(roi_config or {}).get(clip['capture_id'],[0,0,w,h])
                if (not isinstance(roi,list) or len(roi)!=4 or any(type(x) is not int for x in roi)
                        or not 0<=roi[0]<roi[2]<=w or not 0<=roi[1]<roi[3]<=h):
                    raise ValueError('detector image-only ROI must stay inside original image')
                cropped=rgb[roi[1]:roi[3],roi[0]:roi[2]]
                result=detector.detect(mp.Image(image_format=mp.ImageFormat.SRGB,data=np.ascontiguousarray(cropped)))
                choices=[]
                for pose in result.pose_landmarks:
                    raw=[{'x':float(x.x),'y':float(x.y),'visibility':float(x.visibility or 0),
                          'presence':float(x.presence or 0)} for x in pose]
                    xy,scores,mask=map_landmarks(raw,.5);xy=np.asarray(xy,float);mask=np.array(mask,bool)
                    direct=np.array(DIRECT_JOINTS);good=mask[direct]
                    area=float(np.prod(np.ptp(xy[direct][good],axis=0))) if good.sum()>=8 else 0.
                    choices.append((area,xy,np.asarray(scores),mask,raw))
                choices.sort(key=lambda x:x[0],reverse=True)
                eligible=bool(choices and choices[0][0]>0 and (len(choices)<2 or choices[0][0]>1.5*choices[1][0]))
                if choices:
                    _,xy,scores,mask,raw=choices[0];mask=mask&eligible
                else:xy=np.zeros((17,2));scores=np.zeros(17);mask=np.zeros(17,bool);raw=None
                mask[9:11]=False
                candidates=[{'area_fraction':area,'xy_px':crop_image_xy(candidate_xy,roi).tolist(),
                             'confidence':candidate_scores.tolist(),'observed':candidate_mask.tolist()}
                            for area,candidate_xy,candidate_scores,candidate_mask,_ in choices]
                records.append({'source_index':frame.get('source_index',i),'label_index':frame.get('label_index'),
                    'image_timestamp_us':frame['timestamp_us'],'path':str(path),'sha256':frame['sha256'],
                    'image_size':[w,h],'detector_roi_xyxy':roi,'xy_px':crop_image_xy(xy,roi).tolist(),'confidence':scores.tolist(),
                    'observed':mask.tolist(),'detected_people':len(choices),'foreground_unambiguous':eligible,
                    'raw_image_landmarks':raw,'person_candidates':candidates,
                    'target_association_verified':False})
            clips.append({'capture_id':clip['capture_id'],'records':records})
    report={'schema_version':'hum4d-estimated-image-2d-v1','source_type':'estimated_mediapipe_image_xy',
            'manifest_sha256':_hash_file(manifest_path),'model_sha256':_hash_file(model_path),
            'model_name':'MediaPipe PoseLandmarker Full','source_3d_used':False,'clips':clips,
            'image_only_roi_config':roi_config,'raw_landmark_space':'detector_roi_normalized',
            'fit_or_check_selection_performed':False,
            'scope':'Estimated foreground XY only, not independent manual ground truth.'}
    for path,digest in snapshot.items():
        if _hash_file(path)!=digest:raise ValueError('source changed during 2D preparation')
    publish_json(report,output)
    return report


def create_raw_contact_sheets(manifest_path, output_dir):
    manifest_path=Path(manifest_path);wire=load_manifest(manifest_path);out=Path(output_dir)
    out.mkdir(parents=True,exist_ok=False);mapping=[]
    for c,clip in enumerate(wire['clips']):
        canvas=np.full((760,1280,3),255,np.uint8)
        for tile,index in enumerate((4,20,36,52)):
            frame=clip['frames'][index];path=manifest_path.parent/frame['path'];rgb=cv2.imread(str(path))
            x=(tile%2)*640;y=(tile//2)*380
            canvas[y:y+360,x:x+640]=cv2.resize(rgb,(640,360))
            cv2.putText(canvas,f'source index {index}; original1280x720; display0.5',(x+8,y+377),cv2.FONT_HERSHEY_SIMPLEX,.42,(0,0,0),1)
            mapping.append({'capture_id':clip['capture_id'],'source_index':index,'original_path':str(path),
                            'display_scale':.5,'tile_origin':[x,y]})
        destination=out/f'capture-{c}-raw.png';cv2.imwrite(str(destination),canvas)
    publish_json(mapping,out/'mapping.json')
    return str(out)


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--manifest',required=True)
    p.add_argument('--output',required=True);p.add_argument('--model',default='research/data/models/pose_landmarker_full.task')
    p.add_argument('--roi-config')
    args=p.parse_args(argv);roi_config=load_manifest(args.roi_config) if args.roi_config else None
    report=extract_estimated_2d(args.manifest,args.model,args.output,roi_config=roi_config)
    print(json.dumps({'clips':len(report['clips']),'frames':sum(len(x['records']) for x in report['clips'])}))


if __name__=='__main__':main()
