"""Device selection is explicit; requested GPUs never silently become CPU runs."""
from __future__ import annotations

import platform
import time

import numpy as np
import torch


def select_device(requested: str) -> torch.device:
    if requested not in {"cpu", "cuda", "mps", "auto"}:
        raise ValueError("device must be cpu, cuda, mps or auto")
    if requested == "auto":
        requested = "cuda" if torch.cuda.is_available() else "mps" if torch.backends.mps.is_available() else "cpu"
    if requested == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested but is unavailable; inspect driver and compatible PyTorch build")
    if requested == "mps" and not torch.backends.mps.is_available():
        raise RuntimeError("MPS was requested but is unavailable in this process; inspect macOS/PyTorch/device access")
    return torch.device(requested)


def synchronize(device: torch.device) -> None:
    if device.type == "cuda":
        torch.cuda.synchronize(device)
    elif device.type == "mps":
        torch.mps.synchronize()


def memory_usage(device: torch.device) -> dict:
    if device.type == "cuda":
        return {"allocated_bytes": torch.cuda.memory_allocated(device),
                "peak_allocated_bytes": torch.cuda.max_memory_allocated(device)}
    if device.type == "mps":
        return {"allocated_bytes": torch.mps.current_allocated_memory(),
                "driver_allocated_bytes": torch.mps.driver_allocated_memory(),
                "peak_allocated_bytes": None}
    return {"allocated_bytes": None, "peak_allocated_bytes": None}


def doctor(requested: str = "auto") -> dict:
    result = {
        "python_version": platform.python_version(), "platform": platform.platform(),
        "torch_version": str(torch.__version__), "numpy_version": np.__version__,
        "mps_built": torch.backends.mps.is_built(), "mps_available": torch.backends.mps.is_available(),
        "cuda_available": torch.cuda.is_available(), "torch_cuda_version": torch.version.cuda,
        "requested_device": requested,
    }
    device = select_device(requested)
    result["selected_device"] = str(device)
    if device.type == "cuda":
        result["cuda_device_name"] = torch.cuda.get_device_name(device)
        result["cuda_compute_capability"] = list(torch.cuda.get_device_capability(device))
        result["cuda_compiled_arches"] = torch.cuda.get_arch_list()
        torch.cuda.reset_peak_memory_stats(device)
    synchronize(device)
    started = time.perf_counter()
    x = torch.randn(32, 32, device=device, requires_grad=True)
    loss = (x @ x.T).square().mean()
    loss.backward()
    synchronize(device)
    if not torch.isfinite(loss).item() or not torch.isfinite(x.grad).all().item():
        raise RuntimeError("device forward/backward produced nonfinite values")
    result.update({"probe": "forward_backward_finite", "probe_seconds": time.perf_counter() - started,
                   "tensor_device": str(x.device), "memory": memory_usage(device)})
    return result
