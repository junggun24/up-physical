"""Local capture inventory and paired-training metadata gate.

Declarations are not legal review or proof of physical RGB/3D alignment. No
media decoder, teacher model, network access, or automatic split assignment is
used here. IDs must refer to original captures/people, not cropped filenames.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path

SCHEMA = 'motion-lab-capture-manifest-v1'
MAX_BYTES = 8 * 1024 * 1024
MAX_CLIPS = 10000
ROLES = {'rgb', 'pose_3d', 'calibration', 'synchronization'}
PAIRING_KEYS = {'joint_definition', 'units', 'axes', 'original_pts_preserved',
                'sync_method', 'sync_max_residual_us', 'calibration_review'}
AXES = 'right_handed_x_right_y_up_z_forward'


def _text(value):
    return isinstance(value, str) and bool(value.strip())


def _keys(value, expected, name):
    if not isinstance(value, dict) or set(value) != expected:
        raise ValueError(f'{name}: unknown or missing fields')


def _asset_path(base, value):
    if not _text(value) or '://' in value or '\\' in value:
        raise ValueError('asset path must be a relative local path')
    relative = Path(value)
    if relative.is_absolute() or '..' in relative.parts or not relative.parts:
        raise ValueError('asset path must remain within the manifest directory')
    result = (base / relative).resolve()
    if not result.is_relative_to(base):
        raise ValueError('asset symlink escapes manifest directory')
    return result


def _hash_file(path):
    digest = hashlib.sha256()
    with path.open('rb') as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def load_manifest(path):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f'duplicate JSON key {key}')
            result[key] = value
        return result

    def reject(value):
        raise ValueError(f'nonfinite JSON number {value}')

    with Path(path).open('rb') as handle:
        raw = handle.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise ValueError('manifest exceeds 8 MiB limit')
    return json.loads(raw, object_pairs_hook=unique, parse_constant=reject)


def audit_manifest(manifest, base_directory, *, require_ready=False):
    """Validate declared groups, hash actual assets, and report missing metadata.

    In draft mode nonexistent assets can be inventoried, but corrupt present
    files, path escapes, malformed fields and declared split leaks always fail.
    `metadata_ready` only describes this checklist. It does not inspect file
    contents for valid video, calibration accuracy, synchronization or consent.
    """
    _keys(manifest, {'schema_version', 'clips'}, 'manifest')
    if manifest['schema_version'] != SCHEMA:
        raise ValueError('unsupported capture manifest schema')
    clips = manifest['clips']
    if not isinstance(clips, list) or len(clips) > MAX_CLIPS:
        raise ValueError('clips must be a list of at most 10000 entries')
    base = Path(base_directory).resolve(strict=True)
    if not base.is_dir():
        raise ValueError('manifest base must be a directory')
    seen_clips, groups, diagnostics = set(), {}, {}
    issues = [] if clips else ['no clips inventoried']
    verified = 0
    kinds = {}
    for clip in clips:
        _keys(clip, {'clip_id', 'capture_id', 'subject_group_id', 'scene_id', 'camera_id',
                     'split', 'label_kind', 'rights', 'pairing', 'assets', 'source_hashes'}, 'clip')
        for field in ('clip_id', 'capture_id', 'subject_group_id'):
            if not _text(clip[field]) or clip[field] != clip[field].strip():
                raise ValueError(f'{field} must identify original data; do not invent IDs')
        name = clip['clip_id']
        if name in seen_clips:
            raise ValueError(f'duplicate clip_id {name}')
        seen_clips.add(name)
        split = clip['split']
        if not isinstance(split, str) or split not in {'train', 'validation', 'test', 'unassigned'}:
            raise ValueError('unknown split')
        kind = clip['label_kind']
        if not isinstance(kind, str) or kind not in {'measured_rgb_3d', 'mocap_only', 'mocap_projected', 'estimated'}:
            raise ValueError('unknown label_kind')
        kinds[kind] = kinds.get(kind, 0) + 1
        prefix = f'{name}: '
        if kind != 'measured_rgb_3d':
            issues.append(prefix + 'measured_rgb_3d required for paired RGB training')
        if split == 'unassigned':
            issues.append(prefix + 'split is unassigned')
        raw_hashes = clip['source_hashes']
        if (not isinstance(raw_hashes, list) or len(raw_hashes) > 16
                or any(not isinstance(digest, str) or len(digest) != 64
                       or any(c not in '0123456789abcdef' for c in digest)
                       for digest in raw_hashes)):
            raise ValueError('source_hashes must contain up to 16 raw SHA256 digests')
        for digest in raw_hashes:
            if split != 'unassigned':
                previous = groups.setdefault(('source_sha256', digest), split)
                if previous != split:
                    raise ValueError(f'original source hash {digest} leaks across {previous}/{split}')
        _keys(clip['rights'], {'status', 'basis'}, 'rights')
        rights = clip['rights']
        if (not isinstance(rights['status'], str)
                or rights['status'] not in {'pending', 'approved', 'rejected'}
                or not _text(rights['basis'])):
            raise ValueError('rights require explicit status and review basis')
        if rights['status'] != 'approved':
            issues.append(prefix + 'rights review not approved by manifest author')

        for field in ('capture_id', 'subject_group_id', 'scene_id', 'camera_id'):
            value = clip[field]
            if value is not None and (not _text(value) or value != value.strip()):
                raise ValueError(f'{field} must be a nonempty string or null')
            if value is None:
                issues.append(prefix + field + ' is unknown')
            elif split != 'unassigned':
                token = (field, value)
                if field in {'capture_id', 'subject_group_id'}:
                    previous = groups.setdefault(token, split)
                    if previous != split:
                        raise ValueError(f'{field} {value!r} leaks across {previous}/{split}')
                else:
                    diagnostics.setdefault(token, set()).add(split)

        pairing = clip['pairing']
        if not isinstance(pairing, dict) or not set(pairing).issubset(PAIRING_KEYS):
            raise ValueError('pairing contains unknown fields')
        residual = pairing.get('sync_max_residual_us')
        if residual is not None and (type(residual) not in (int, float)
                                     or not math.isfinite(residual) or residual < 0):
            raise ValueError('sync_max_residual_us must be finite nonnegative measured residual')
        if (set(pairing) != PAIRING_KEYS or not _text(pairing.get('joint_definition'))
                or pairing.get('units') != 'meters' or pairing.get('axes') != AXES
                or pairing.get('original_pts_preserved') is not True
                or not _text(pairing.get('sync_method')) or residual is None
                or not _text(pairing.get('calibration_review'))):
            issues.append(prefix + 'paired coordinate/PTS/calibration/sync metadata incomplete')
        assets = clip['assets']
        if not isinstance(assets, list) or len(assets) > len(ROLES):
            raise ValueError('assets must be a list with at most four roles')
        roles = set()
        for asset in assets:
            _keys(asset, {'role', 'path', 'sha256'}, 'asset')
            role, digest = asset['role'], asset['sha256']
            if not isinstance(role, str) or role not in ROLES or role in roles:
                raise ValueError('unknown or duplicate asset role')
            roles.add(role)
            if (not isinstance(digest, str) or len(digest) != 64
                    or any(c not in '0123456789abcdef' for c in digest)):
                raise ValueError('sha256 must contain 64 lowercase hexadecimal digits')
            path = _asset_path(base, asset['path'])
            if path.exists():
                if not path.is_file() or _hash_file(path) != digest:
                    raise ValueError(prefix + f'{role} asset hash mismatch or non-file')
                verified += 1
            else:
                issues.append(prefix + f'{role} asset file missing')
            # Calibration/sync documents may legitimately be shared. RGB and
            # pose bytes identify source material even under a different name.
            if role in {'rgb', 'pose_3d'} and split != 'unassigned':
                token = ('source_sha256', digest)
                previous = groups.setdefault(token, split)
                if previous != split:
                    raise ValueError(f'source hash {digest} leaks across {previous}/{split}')
        if roles != ROLES:
            issues.append(prefix + 'paired assets missing: ' + ', '.join(sorted(ROLES - roles)))
    warnings = [{'field': field, 'value': value, 'splits': sorted(splits)}
                for (field, value), splits in sorted(diagnostics.items()) if len(splits) > 1]
    result = {'schema_version': SCHEMA, 'clip_count': len(clips), 'label_kinds': kinds,
              'verified_assets': verified, 'metadata_ready': not issues,
              'physical_alignment_verified': False, 'legal_rights_verified': False,
              'readiness_issues': issues, 'overlap_warnings': warnings,
              'scope': 'declared metadata and byte integrity only; not model quality or rights approval'}
    if require_ready and issues:
        raise ValueError('paired training metadata not ready: ' + '; '.join(issues))
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('manifest', type=Path)
    parser.add_argument('--require-ready', action='store_true',
                        help='fail unless every entry passes paired RGB+3D metadata checks')
    args = parser.parse_args(argv)
    try:
        result = audit_manifest(load_manifest(args.manifest), args.manifest.resolve().parent,
                                require_ready=args.require_ready)
    except (ValueError, OSError) as error:
        parser.exit(1, f'Capture manifest rejected: {error}\n')
    print(json.dumps(result, ensure_ascii=False, allow_nan=False, indent=2))


if __name__ == '__main__':
    main()
