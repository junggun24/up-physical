"""Frozen RGB-only white-flash repair for five-frame research windows.

Source videos, labels, clocks and window membership remain unchanged. Only a
copy of the window's cropped/resized RGB is interpolated. The native inference
bundle binds this extra preprocessing so the E1 crop-only loader cannot silently
omit it. This is not a person detector, learned repair model or real-time claim.
"""
from __future__ import annotations

import copy
import hashlib
import importlib
import json
from pathlib import Path

import numpy as np
import torch
from torch.utils.data import Dataset

from .rgb_recovery import FixedROIDataset, crop_native_rgb, _validated_preprocessing
from .rgb_training import load_rgb_checkpoint

QUALITY_SCHEMA = 'motion-lab-rgb-white-flash-five-frame-v1'
BUNDLE_SCHEMA = 'motion-lab-rgb-quality-bound-bundle-v1'
_MODULES = ('rgb_quality', 'rgb_recovery', 'rgb_training', 'structured_body', 'runtime')


def make_quality_config():
    """One preregistered predicate and repair rule, not tunable thresholds."""
    return {'schema_version': QUALITY_SCHEMA, 'window_size': 5,
        'normalized_mean_min': .98, 'normalized_std_max': .03,
        'white_channel_uint8_min': 250, 'white_pixel_fraction_min': .99,
        'predicate': 'mean_ge_and_std_le_and_all_RGB_white_pixel_fraction_ge',
        'statistics': 'all_RGB_values_float64_divide255_population_std',
        'repair': 'linear_nearest_valid_within_same_window_endpoint_nearest_valid',
        'rounding': 'uint8_half_up', 'all_bad_policy': 'raise',
        'input': 'cropped_resized_uint8_RGB_window',
        'target_input_used': False, 'frame_index_input_used': False,
        'original_data_changed': False}


def _quality_config(value):
    expected = make_quality_config()
    if value is None:
        return expected
    if not isinstance(value, dict) or value != expected:
        raise ValueError('unsupported frozen RGB quality config')
    return copy.deepcopy(expected)


def _crop_config(value):
    try:
        config = _validated_preprocessing(value)
    except (TypeError, ValueError) as exc:
        raise ValueError('invalid native RGB crop config') from exc
    if config['window_size'] != 5:
        raise ValueError('RGB quality repair requires exactly five frames')
    return copy.deepcopy(config)


def repair_rgb_window(frames, quality=None):
    """Return a repaired RGB copy and explicit flags; accepts no pose/index input.

    A white pixel requires all three RGB channels to be >=250. All three window
    predicates must hold for a frame to be bad. Interpolation uses original valid
    frames only; an already repaired frame is never a new interpolation anchor.
    """
    config = _quality_config(quality)
    if (not isinstance(frames, np.ndarray) or frames.dtype != np.uint8
            or frames.ndim != 4 or frames.shape[0] != 5 or frames.shape[-1] != 3
            or not 1 <= frames.shape[1] <= 4096 or not 1 <= frames.shape[2] <= 4096):
        raise ValueError('five finite-sized uint8 RGB frames required')
    statistics = []
    bad = []
    for frame in frames:
        normalized = frame.astype(np.float64) / 255.
        mean = float(normalized.mean())
        std = float(normalized.std())
        white = float(np.all(frame >= config['white_channel_uint8_min'], axis=-1).mean())
        statistics.append({'normalized_mean': mean, 'normalized_std': std,
                           'white_pixel_fraction': white})
        bad.append(mean >= config['normalized_mean_min']
                   and std <= config['normalized_std_max']
                   and white >= config['white_pixel_fraction_min'])
    if all(bad):
        raise ValueError('all five RGB frames are bad; no valid interpolation anchor')
    repaired = frames.copy()
    good = np.flatnonzero(~np.asarray(bad, dtype=bool))
    neighbors = []
    for index in np.flatnonzero(bad):
        left = good[good < index]
        right = good[good > index]
        l = int(left[-1]) if len(left) else int(right[0])
        r = int(right[0]) if len(right) else int(left[-1])
        weight = float(index-l) / (r-l) if l != r else 0.
        if l == r:
            repaired[index] = frames[l]
        else:
            value = (1-weight)*frames[l].astype(np.float64) + weight*frames[r].astype(np.float64)
            repaired[index] = np.floor(value+.5).clip(0, 255).astype(np.uint8)
        neighbors.append({'frame_in_window': int(index), 'left_valid_frame': l,
                          'right_valid_frame': r, 'right_weight': weight})
    flags = {'schema_version': QUALITY_SCHEMA, 'state': 'repaired' if any(bad) else 'unchanged',
        'bad_frames': bad, 'repaired_frames': bad.copy(), 'frame_statistics': statistics,
        'repair_neighbors': neighbors, 'target_input_used': False,
        'frame_index_input_used': False, 'source_data_mutated': False}
    return repaired, flags


def _uint8_window(rgb):
    if (not isinstance(rgb, torch.Tensor) or rgb.dtype != torch.float32
            or rgb.ndim != 4 or rgb.shape[:2] != (5, 3)
            or not torch.isfinite(rgb).all().item() or (rgb < 0).any().item()
            or (rgb > 1).any().item()):
        raise ValueError('E1 normalized float32 five-frame RGB required')
    original = rgb.detach().cpu()
    pixels = np.rint(original.permute(0, 2, 3, 1).numpy()*255).astype(np.uint8)
    canonical = torch.from_numpy(pixels).permute(0, 3, 1, 2).float()/255.
    if not torch.equal(canonical, original):
        raise ValueError('E1 RGB must preserve normalized uint8 pixels')
    return pixels


class RGBQualityDataset(Dataset):
    """Wrap E1 input only; preserve every original target/time/mask/source field."""
    def __init__(self, base, quality=None):
        if not isinstance(base, FixedROIDataset):
            raise ValueError('RGB quality dataset must wrap the native FixedROIDataset')
        self.base = base
        self._preprocessing = _crop_config(base.preprocessing)
        self._quality = _quality_config(quality)
        self.windows = list(base.windows)
        if not self.windows or any(end-start != 5 for start, end in self.windows):
            raise ValueError('unchanged five-frame E1 windows required')
        self.audits = copy.deepcopy(base.audits)
        for audit in self.audits:
            audit['rgb_quality_preprocessing'] = copy.deepcopy(self._quality)
            audit['rgb_quality_flags_explicit'] = True
            audit['labels_clocks_windows_changed'] = False
        self._reports = []
        before_cache_hash = hashlib.sha256(base.rgb.detach().cpu().contiguous().numpy().tobytes()).hexdigest()
        fields_unchanged = True
        for index in range(len(base)):
            before = base[index]
            after = self[index]
            self._reports.append(copy.deepcopy(after['rgb_quality']))
            for key, value in before.items():
                if key == 'rgb':
                    continue
                if isinstance(value, torch.Tensor):
                    fields_unchanged &= torch.equal(value, after[key])
                else:
                    fields_unchanged &= value == after[key]
        if not fields_unchanged:
            raise ValueError('RGB quality wrapper changed a non-RGB source field')
        after_cache_hash = hashlib.sha256(base.rgb.detach().cpu().contiguous().numpy().tobytes()).hexdigest()
        self._cache_hashes = {'before': before_cache_hash, 'after': after_cache_hash}
        if before_cache_hash != after_cache_hash:
            raise ValueError('RGB quality wrapper changed the source RGB cache')
        self.identity_checks = {'all_non_rgb_fields_unchanged': bool(fields_unchanged),
            'windows_unchanged': self.windows == base.windows,
            'source_rgb_cache_not_modified': before_cache_hash == after_cache_hash}

    @property
    def preprocessing(self):
        return copy.deepcopy(self._preprocessing)

    @property
    def quality_config(self):
        return copy.deepcopy(self._quality)

    @property
    def window_quality_reports(self):
        return copy.deepcopy(self._reports)

    @property
    def source_rgb_cache_hashes(self):
        return copy.deepcopy(self._cache_hashes)

    def __len__(self):
        return len(self.base)

    def __getitem__(self, index):
        item = dict(self.base[index])
        repaired, flags = repair_rgb_window(_uint8_window(item['rgb']), self._quality)
        item['rgb'] = torch.from_numpy(repaired).permute(0, 3, 1, 2).float()/255.
        item['rgb_quality'] = flags
        return item


def _digest(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as handle:
        for chunk in iter(lambda: handle.read(1024*1024), b''):
            value.update(chunk)
    return value.hexdigest()


def _module_hashes():
    package = __package__
    return {name+'.py': _digest(importlib.import_module(package+'.'+name).__file__)
            for name in _MODULES}


def _write_new_json(path, value):
    with Path(path).open('x') as handle:
        handle.write(json.dumps(value, indent=2, sort_keys=True)+'\n')


def write_rgb_quality_bundle(run_dir, preprocessing, quality=None):
    """Bind own Tiny checkpoint, crop, quality and modules; never overwrite E1."""
    root = Path(run_dir)
    crop = _crop_config(preprocessing)
    quality = _quality_config(quality)
    paths = [root/'native-crop.json', root/'rgb-quality.json', root/'quality-bundle.json']
    if any(path.exists() for path in paths) or (root/'recovery-bundle.json').exists():
        raise FileExistsError('quality bundle already exists or crop-only E1 bundle would bypass quality')
    if not (root/'checkpoint.pt').is_file():
        raise ValueError('trained own checkpoint required')
    load_rgb_checkpoint(root/'checkpoint.pt', device='cpu')
    _write_new_json(paths[0], crop)
    _write_new_json(paths[1], quality)
    wire = {'schema_version': BUNDLE_SCHEMA, 'checkpoint_file': 'checkpoint.pt',
        'checkpoint_sha256': _digest(root/'checkpoint.pt'),
        'native_crop_file': 'native-crop.json', 'native_crop_sha256': _digest(paths[0]),
        'rgb_quality_file': 'rgb-quality.json', 'rgb_quality_sha256': _digest(paths[1]),
        'module_sha256': _module_hashes(), 'model_family': 'motion-lab-tiny-rgb-fk-v1',
        'inference_entrypoint': 'load_rgb_quality_bundle.predict_native_rgb_with_quality',
        'scope': 'training_reproduction_only_no_held_out_accuracy',
        'commercial_use_allowed': False}
    _write_new_json(paths[2], wire)
    return copy.deepcopy(wire)


class _QualityBoundPredictor:
    def __init__(self, model, offsets, crop, quality):
        self._model = model
        self._offsets = offsets
        self._crop = copy.deepcopy(crop)
        self._quality = copy.deepcopy(quality)

    @property
    def preprocessing(self):
        return copy.deepcopy(self._crop)

    @property
    def quality_config(self):
        return copy.deepcopy(self._quality)

    def predict_native_rgb_with_quality(self, frames):
        c = self._crop
        w, h = c['native_size']
        if (not isinstance(frames, np.ndarray) or frames.dtype != np.uint8
                or frames.shape != (5, h, w, 3)):
            raise ValueError('exact native uint8 RGB five-frame window required by quality bundle')
        small = np.stack([crop_native_rgb(frame, c) for frame in frames])
        repaired, flags = repair_rgb_window(small, self._quality)
        rgb = torch.from_numpy(repaired).permute(0, 3, 1, 2).float().unsqueeze(0)/255.
        with torch.no_grad():
            points = self._model(rgb.to(self._offsets.device), self._offsets)[0].detach().cpu()
        return {'prediction_3d': points, 'rgb_quality': flags}

    def predict_native_rgb(self, frames):
        return self.predict_native_rgb_with_quality(frames)['prediction_3d']


def load_rgb_quality_bundle(run_dir, *, device='cpu'):
    root = Path(run_dir)
    wire = json.loads((root/'quality-bundle.json').read_text())
    expected = {'schema_version', 'checkpoint_file', 'checkpoint_sha256', 'native_crop_file',
        'native_crop_sha256', 'rgb_quality_file', 'rgb_quality_sha256', 'module_sha256',
        'model_family', 'inference_entrypoint', 'scope', 'commercial_use_allowed'}
    if (not isinstance(wire, dict) or set(wire) != expected
            or wire.get('schema_version') != BUNDLE_SCHEMA
            or wire.get('checkpoint_file') != 'checkpoint.pt'
            or wire.get('native_crop_file') != 'native-crop.json'
            or wire.get('rgb_quality_file') != 'rgb-quality.json'
            or wire.get('model_family') != 'motion-lab-tiny-rgb-fk-v1'
            or wire.get('inference_entrypoint') != 'load_rgb_quality_bundle.predict_native_rgb_with_quality'
            or wire.get('scope') != 'training_reproduction_only_no_held_out_accuracy'
            or wire.get('commercial_use_allowed') is not False
            or (root/'recovery-bundle.json').exists()):
        raise ValueError('unsupported RGB quality bundle or unsafe crop-only bypass')
    for file, field in [('checkpoint.pt', 'checkpoint_sha256'),
                        ('native-crop.json', 'native_crop_sha256'),
                        ('rgb-quality.json', 'rgb_quality_sha256')]:
        if _digest(root/file) != wire[field]:
            raise ValueError(file+' hash mismatch')
    if wire['module_sha256'] != _module_hashes():
        raise ValueError('quality inference module hash mismatch; use frozen source snapshot')
    crop = _crop_config(json.loads((root/'native-crop.json').read_text()))
    quality = _quality_config(json.loads((root/'rgb-quality.json').read_text()))
    model, offsets, _ = load_rgb_checkpoint(root/'checkpoint.pt', device=device)
    return _QualityBoundPredictor(model, offsets, crop, quality)
