"""Bounded, deterministic RGB/3D windows with original decoded video clocks.

This first loader eagerly snapshots short local clips on CPU. It is not a
streaming large-dataset loader. A live pairing audit is required each time a
dataset is constructed; a previously saved passing report is never trusted.
"""
from __future__ import annotations

import json
from pathlib import Path

import numpy as np
import torch
from torch.nn import functional as F
from torch.utils.data import Dataset


def resize_intrinsics(matrix, original_size, image_size):
    """Full-image resize using align_corners=False pixel-centre coordinates.

    Sizes are (width,height). No crop, reflection, or random augmentation occurs.
    A pixel centre u maps to sx*(u+.5)-.5, consistently for K and 2D labels.
    """
    matrix = np.asarray(matrix, dtype=np.float64)
    if matrix.shape != (3, 3) or not np.isfinite(matrix).all():
        raise ValueError('intrinsics must be finite 3x3')
    for size in (original_size, image_size):
        if (not isinstance(size, (tuple, list)) or len(size) != 2
                or any(type(n) is not int or not 1 <= n <= 8192 for n in size)):
            raise ValueError('image sizes must be (width,height), each 1..8192')
    sx, sy = np.asarray(image_size) / np.asarray(original_size)
    transform = np.array([[sx, 0, (sx - 1) / 2], [0, sy, (sy - 1) / 2], [0, 0, 1.]])
    return transform @ matrix


def temporal_window_indices(times, valid_roots, window_size, stride, max_gap_us):
    times, valid_roots = np.asarray(times), np.asarray(valid_roots)
    if (times.ndim != 1 or times.dtype.kind not in 'iu' or not len(times)
            or valid_roots.shape != times.shape or valid_roots.dtype != np.bool_
            or any(not -(2 ** 63) <= int(t) < 2 ** 63 for t in times)
            or any(int(b) <= int(a) for a, b in zip(times, times[1:]))):
        raise ValueError('strictly increasing integer frame times and boolean root mask required')
    if (type(window_size) is not int or not 1 <= window_size <= 1000
            or type(stride) is not int or not 1 <= stride <= 1000
            or type(max_gap_us) not in (int, float) or not np.isfinite(max_gap_us) or max_gap_us <= 0):
        raise ValueError('positive window/stride and finite max_gap_us required')
    return [(start, start + window_size)
            for start in range(0, len(times) - window_size + 1, stride)
            if valid_roots[start:start + window_size].all()
            and all(int(b) - int(a) <= max_gap_us for a, b in
                    zip(times[start:start + window_size - 1], times[start + 1:start + window_size]))]


class RGBPoseDataset(Dataset):
    """Load one immutable manifest collection, selecting one declared split.

    Every supplied descriptor is validated against its entire manifest before
    split selection. Supply descriptors for every clip in the selected split.
    A single manifest is required so separate files cannot conceal cross-split
    subject/capture/raw-source leakage. Synthetic fixtures require explicit opt-in
    and always remain marked unready for measured-data training.
    """
    def __init__(self, descriptor_paths, *, split, window_size=5, stride=1,
                 image_size=(128, 128), allow_synthetic=False,
                 max_rgb_bytes=256 * 1024 * 1024):
        from .paired_capture import (load_capture, decode_video_frames, audit_capture,
                                     map_video_times, normalize_pose_at_times, project_points)
        if split not in ('train', 'validation', 'test'):
            raise ValueError('split must be train, validation or test')
        if type(allow_synthetic) is not bool:
            raise ValueError('allow_synthetic must be explicit boolean')
        if type(max_rgb_bytes) is not int or not 1 <= max_rgb_bytes <= 1024 ** 3:
            raise ValueError('max_rgb_bytes must be 1..1GiB')
        # Validate resize/window options even before looking for candidate clips.
        resize_intrinsics(np.eye(3), (1, 1), image_size)
        temporal_window_indices(np.array([0], np.int64), np.ones(1, bool), window_size, stride, 1)
        # Bound one resized float32 sample as well as the eager uint8 cache.
        # DataLoader batch/workers and temporary resize buffers add overhead.
        if window_size * 3 * image_size[0] * image_size[1] * 4 > max_rgb_bytes:
            raise ValueError('resized float RGB sample exceeds memory budget')
        paths = list(descriptor_paths)
        if not paths or len(paths) > 1000:
            raise ValueError('provide 1..1000 paired capture descriptors')
        captures = [load_capture(path, allow_synthetic=allow_synthetic) for path in paths]
        manifest_paths = {Path(capture.manifest_path).resolve() for capture in captures}
        if len(manifest_paths) != 1:
            raise ValueError('one complete manifest is required to check all split leakage')
        clip_ids = [capture.clip['clip_id'] for capture in captures]
        if len(set(clip_ids)) != len(clip_ids):
            raise ValueError('duplicate capture descriptor clip_id')
        expected = {clip['clip_id'] for clip in captures[0].manifest['clips'] if clip['split'] == split}
        selected = [capture for capture in captures if capture.clip['split'] == split]
        if not selected or {capture.clip['clip_id'] for capture in selected} != expected:
            raise ValueError('selected split is empty or missing its paired descriptors')
        if len({capture.clip['pairing']['joint_definition'] for capture in selected}) != 1:
            raise ValueError('one consistent joint_definition is required per dataset')
        self.clips, self.windows, self.audits = [], [], []
        self.image_size, self.split = tuple(image_size), split
        total_bytes = 0
        for capture in selected:
            frames = []
            for frame in decode_video_frames(capture):
                total_bytes += frame['rgb'].nbytes
                if total_bytes > max_rgb_bytes:
                    raise ValueError('decoded RGB exceeds bounded eager-loader memory budget')
                frame = dict(frame)
                frame['rgb'] = np.array(frame['rgb'], copy=True)
                frames.append(frame)
            audit = audit_capture(capture, frames=frames)
            if not audit.get('paired_gate_passed', False):
                raise ValueError('live RGB/3D alignment audit failed: ' + json.dumps(audit, ensure_ascii=False))
            self.audits.append(audit)
            times = np.asarray([frame['video_timestamp_us'] for frame in frames], np.int64)
            pose_times = map_video_times(times, capture.synchronization)
            points, valid, details = normalize_pose_at_times(
                capture.sequence, pose_times, capture.policy['max_pose_gap_us'])
            points = np.asarray(points)
            valid = np.asarray(valid).copy()
            # Existing canonical-v2 head/neck are display proxies, not matching
            # anatomical observations. This initial 17-joint loader excludes them.
            supervision = valid.copy(); supervision[:, 9:11] = False
            relative_valid = supervision & valid[:, :1]
            relative = points - points[:, :1]
            relative[~relative_valid] = 0
            points = points.copy(); points[~valid] = 0
            projected, depth_valid = project_points(points, capture.calibration)
            original_size = tuple(capture.calibration['image_size'])
            resized_k = resize_intrinsics(capture.calibration['K'], original_size, self.image_size)
            sx, sy = np.asarray(self.image_size) / np.asarray(original_size)
            scaled_projection = (np.asarray(projected) + .5) * [sx, sy] - .5
            annotations = {frame['video_timestamp_us']: frame for frame in capture.annotations['frames']}
            xy, xy_mask = [], []
            for timestamp in times:
                annotation = annotations.get(int(timestamp))
                xy.append((np.asarray(annotation['xy_px']) + .5) * [sx, sy] - .5
                          if annotation else np.zeros((17, 2)))
                xy_mask.append(annotation['valid_mask'] if annotation else [False] * 17)
            clip_index = len(self.clips)
            self.clips.append({'capture': capture, 'frames': frames, 'times': times,
                               'pose_times': np.asarray(pose_times), 'points': points,
                               'valid': valid, 'supervision': supervision,
                               'relative': relative, 'relative_valid': relative_valid,
                               'projection': scaled_projection,
                               'projection_valid': np.asarray(depth_valid) & valid,
                               'xy': np.asarray(xy), 'xy_mask': np.asarray(xy_mask, bool),
                               'K': resized_k, 'original_size': original_size})
            indices = temporal_window_indices(times, valid[:, 0], window_size, stride,
                                              capture.policy['max_video_gap_us'])
            self.windows.extend((clip_index, start, end) for start, end in indices)
        if not self.windows:
            raise ValueError('no complete temporal windows satisfy timestamp/root-mask policy')

    def __len__(self):
        return len(self.windows)

    def __getitem__(self, index):
        clip_index, start, end = self.windows[index]
        item = self.clips[clip_index]
        capture, span = item['capture'], slice(start, end)
        images = np.stack([frame['rgb'] for frame in item['frames'][span]])
        rgb = torch.from_numpy(images).permute(0, 3, 1, 2).float() / 255.
        if (images.shape[2], images.shape[1]) != self.image_size:
            rgb = F.interpolate(rgb, size=self.image_size[::-1], mode='bilinear', align_corners=False)
        frames = item['frames'][span]
        annotation_supervision = item['xy_mask'][span].copy()
        projection_supervision = item['projection_valid'][span].copy()
        annotation_supervision[:, 9:11] = False
        projection_supervision[:, 9:11] = False
        return {
            'rgb': rgb, 'joints_3d_world': torch.tensor(item['points'][span], dtype=torch.float32),
            'valid_mask': torch.tensor(item['valid'][span]),
            'supervision_mask': torch.tensor(item['supervision'][span]),
            'joints_3d_root_relative': torch.tensor(item['relative'][span], dtype=torch.float32),
            'root_relative_mask': torch.tensor(item['relative_valid'][span]),
            'video_timestamps_us': torch.tensor(item['times'][span]),
            'pose_timestamps_us': torch.tensor(item['pose_times'][span], dtype=torch.float64),
            'decoded_pts': torch.tensor([frame['pts'] for frame in frames], dtype=torch.int64),
            'decoded_time_base': torch.tensor([frame['time_base'] for frame in frames], dtype=torch.int64),
            'camera_K': torch.tensor(item['K'], dtype=torch.float32),
            'camera_R_world_to_camera': torch.tensor(capture.calibration['R_world_to_camera'], dtype=torch.float32),
            'camera_t_world_to_camera_m': torch.tensor(capture.calibration['t_world_to_camera_m'], dtype=torch.float32),
            'projected_xy_px': torch.tensor(item['projection'][span], dtype=torch.float32),
            'projection_valid': torch.tensor(item['projection_valid'][span]),
            'projection_supervision_mask': torch.tensor(projection_supervision),
            'annotations_xy_px': torch.tensor(item['xy'][span], dtype=torch.float32),
            'annotations_valid_mask': torch.tensor(item['xy_mask'][span]),
            'annotations_supervision_mask': torch.tensor(annotation_supervision),
            'original_image_size': torch.tensor(item['original_size']),
            'image_size': torch.tensor(self.image_size),
            'clip_id': capture.clip['clip_id'], 'capture_id': capture.clip['capture_id'],
            'subject_group_id': capture.clip['subject_group_id'], 'split': self.split,
            'joint_definition': capture.clip['pairing']['joint_definition'],
            'world_axes': capture.calibration['world_axes'],
            'camera_axes': capture.calibration['camera_axes'],
            'synthetic_fixture': capture.descriptor['purpose'] == 'synthetic_fixture',
            'measured_training_ready': bool(self.audits[clip_index].get('measured_training_ready', False)),
            'source_hashes_json': json.dumps(capture.asset_hashes, sort_keys=True),
        }
