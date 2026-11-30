"""Own fixed-offset rotation rig. This is NOT the v2 midpoint landmark schema.

Column-vector convention, right handed XYZ (Y up). A joint's local rotation
rotates its descendants; its attachment offset is in its parent's rest frame.
Offsets describe one body and are shared across all frames and batch items.
No anatomical joint limits, skin mesh, contact solver, or inferred metric scale.
"""
from __future__ import annotations

import torch

RIG_SCHEMA = 'motion-lab-rotation-rig-v1'
PARENTS = (-1, 0, 1, 2, 0, 4, 5, 0, 7, 8, 9, 8, 11, 12, 8, 14, 15)


def identity_6d(shape=(), *, device=None, dtype=torch.float32):
    """First two COLUMNS of an identity rotation, flattened column by column."""
    return torch.tensor([1., 0., 0., 0., 1., 0.], device=device, dtype=dtype).expand(*shape, 6).clone()


def default_offsets(*, device=None, dtype=torch.float32):
    """Illustrative authored T-pose in metres, NOT measured anthropometry."""
    return torch.tensor([
        [0, 0, 0], [-.09, 0, 0], [0, -.43, 0], [0, -.43, 0],
        [.09, 0, 0], [0, -.43, 0], [0, -.43, 0], [0, .23, 0],
        [0, .23, 0], [0, .10, 0], [0, .15, 0], [.18, 0, 0],
        [.28, 0, 0], [.25, 0, 0], [-.18, 0, 0], [-.28, 0, 0], [-.25, 0, 0],
    ], device=device, dtype=dtype)


def _finite_float(value, name):
    if not isinstance(value, torch.Tensor) or not value.is_floating_point() or not torch.isfinite(value).all().item():
        raise ValueError(f'{name} must be a finite floating tensor')


def rotation_6d_to_matrix(six):
    """Differentiable Gram-Schmidt map; reject zero/collinear invalid bases.

    This map yields determinant +1 by construction, so it cannot introduce the
    single-axis reflection that previously reversed forward bending in a viewer.
    """
    _finite_float(six, 'rotation_6d')
    if six.shape[-1:] != (6,):
        raise ValueError('rotation_6d must end in 6')
    a, b = six[..., :3], six[..., 3:]
    norm = torch.linalg.vector_norm(a, dim=-1, keepdim=True)
    if not torch.isfinite(norm).all().item() or (norm < 1e-6).any().item():
        raise ValueError('rotation_6d has a degenerate first axis')
    x = a / norm
    orthogonal = b - (x * b).sum(dim=-1, keepdim=True) * x
    other_norm = torch.linalg.vector_norm(orthogonal, dim=-1, keepdim=True)
    if not torch.isfinite(other_norm).all().item() or (other_norm < 1e-6).any().item():
        raise ValueError('rotation_6d has collinear axes')
    y = orthogonal / other_norm
    z = torch.linalg.cross(x, y, dim=-1)
    return torch.stack((x, y, z), dim=-1)


def forward_kinematics(local_rotations_6d, root_translation, offsets):
    """Decode (...,17,6), (...,3), (17,3) into (...,17,3).

    A time-varying offset tensor is deliberately not accepted: shape is fixed
    outside the per-frame pose representation.
    """
    if not isinstance(local_rotations_6d, torch.Tensor) or local_rotations_6d.shape[-2:] != (17, 6):
        raise ValueError('local rotations must have shape (...,17,6)')
    _finite_float(root_translation, 'root_translation')
    _finite_float(offsets, 'offsets')
    if root_translation.shape != local_rotations_6d.shape[:-2] + (3,):
        raise ValueError('root_translation must match the pose leading dimensions')
    if (offsets.shape != (17, 3) or offsets[0].abs().max().item() != 0
            or not torch.isfinite(offsets[1:].norm(dim=-1)).all().item()
            or (offsets[1:].norm(dim=-1) <= 1e-6).any().item()):
        raise ValueError('offsets must be one (17,3) fixed body with zero root and nonzero bones')
    if any(x.device != local_rotations_6d.device or x.dtype != local_rotations_6d.dtype for x in (root_translation, offsets)):
        raise ValueError('pose, root and offsets must use the same device and dtype')
    local = rotation_6d_to_matrix(local_rotations_6d)
    positions, global_rotations = [root_translation], [local[..., 0, :, :]]
    for j, parent in enumerate(PARENTS[1:], 1):
        positions.append(positions[parent] + (global_rotations[parent] @ offsets[j, :, None]).squeeze(-1))
        global_rotations.append(global_rotations[parent] @ local[..., j, :, :])
    result = torch.stack(positions, dim=-2)
    if not torch.isfinite(result).all().item():
        raise ValueError('decoded positions overflowed; check input scale')
    return result
