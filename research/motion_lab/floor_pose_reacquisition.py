"""Recover additional RGB poses with local crops and in-plane rotations."""

from __future__ import annotations

import numpy as np

from .person_tracking import BODY
from .person_tracking_floor import (
    _ROIMatrix, map_roi_result, rotate_roi_image, sample_native_roi,
)

TORSO = np.array([11, 12, 23, 24])


def pose_pixels(points, shape):
    xy = np.array([[p.x, p.y] for p in points], dtype=np.float64)
    confidence = np.array([min(float(p.presence or 0), float(p.visibility or 0)) for p in points])
    keep = np.isfinite(xy).all(-1) & (xy >= 0).all(-1) & (xy <= 1).all(-1) & (confidence >= .5)
    return xy * np.array(shape[::-1]), keep


def eligible_landmarks(points):
    if len(points) != 33:
        return False
    _, keep = pose_pixels(points, (1, 1))
    return keep[TORSO].sum() >= 3 and keep[BODY].sum() >= 6


def _same_person(left, right, shape):
    xy, a = pose_pixels(left, shape)
    uv, b = pose_pixels(right, shape)
    common = a[TORSO] & b[TORSO]
    if common.sum() < 2:
        return False
    # Use each person's torso size to avoid suppressing nearby distinct people.
    scale = max(12., min(np.linalg.norm(np.ptp(xy[TORSO][a[TORSO]],axis=0)),
                         np.linalg.norm(np.ptp(uv[TORSO][b[TORSO]],axis=0))))
    return float(np.linalg.norm(xy[TORSO][common]-uv[TORSO][common],axis=-1).mean()) <= .32 * scale


def add_unique_poses(primary, proposals, shape):
    result = list(primary)
    for pose in proposals:
        if eligible_landmarks(pose) and not any(_same_person(other,pose,shape) for other in result):
            result.append(pose)
    return result


def _torso_owns_box(pose, bbox, shape):
    xy, mask = pose_pixels(pose, shape)
    if mask[TORSO].sum() < 3:
        return False
    part = xy[TORSO][mask[TORSO]]
    center = (bbox[:2]+bbox[2:])/2
    half = np.maximum(8.,(bbox[2:]-bbox[:2])/2)
    return bool((np.abs(part.mean(0)-center)<=.80*half).all())


def _supported_pose(pose, bbox, shape):
    if not eligible_landmarks(pose) or not _torso_owns_box(pose,bbox,shape):
        return False
    pixels, valid = pose_pixels(pose,shape)
    margin = (bbox[2:]-bbox[:2])*.22
    inside = (pixels >= bbox[:2]-margin).all(-1) & (pixels <= bbox[2:]+margin).all(-1)
    return bool(inside[BODY][valid[BODY]].mean() >= .70)


class FloorPoseReacquisition:
    """Try fresh detections only when the primary frame is missing a person."""

    def __init__(self, image_detector, person_detector):
        self.image_detector=image_detector
        self.person_detector=person_detector

    def __call__(self,rgb,primary,expected_people):
        if not 1 <= expected_people <= 4:
            raise ValueError('between one and four target people required')
        shape=rgb.shape[:2]
        poses=[p for p in primary if eligible_landmarks(p)]
        if len(poses) >= expected_people:
            return poses
        shape_limit=max(shape)
        detection_rgb=rgb
        if shape_limit>960:
            import cv2
            detection_rgb=cv2.resize(rgb,tuple(round(d*960/shape_limit) for d in shape[::-1]),
                                     interpolation=cv2.INTER_AREA)
        resize=np.array(shape[::-1])/np.array(detection_rgb.shape[:2][::-1])
        boxes=[np.asarray(entry['bbox_xyxy'],np.float64)*np.tile(resize,2)
               for entry in self.person_detector(detection_rgb) if entry['category']=='person']
        for bbox in boxes[:4]:
            if any(_torso_owns_box(p,bbox,shape) for p in poses):
                continue
            center=(bbox[:2]+bbox[2:])/2
            half=max(bbox[2:]-bbox[:2])*.8
            crop,transform=sample_native_roi(rgb,np.r_[center-half,center+half])
            for angle in (0,90,-90):
                oriented,matrix=rotate_roi_image(crop,transform,angle)
                fresh=map_roi_result(self.image_detector(oriented),matrix,shape).pose_landmarks
                updated=add_unique_poses(poses,[p for p in fresh if _supported_pose(p,bbox,shape)],shape)
                if len(updated)>len(poses):
                    poses=updated
                    break
            if len(poses)>=expected_people:
                return poses
        if detection_rgb is rgb:
            base=_ROIMatrix(np.eye(3),shape[::-1])
        else:
            # Reference the same pixel-center convention as local crops.
            scale=1/resize
            base=_ROIMatrix([[scale[0],0,(scale[0]-1)/2],[0,scale[1],(scale[1]-1)/2],[0,0,1]],
                            detection_rgb.shape[:2][::-1])
        for angle in (90,-90):
            oriented,matrix=rotate_roi_image(detection_rgb,base,angle)
            fresh=map_roi_result(self.image_detector(oriented),matrix,shape).pose_landmarks
            poses=add_unique_poses(poses,fresh,shape)
            if len(poses)>=expected_people:
                break
        return poses
