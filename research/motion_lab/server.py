"""Loopback-only static review server with bounded single-byte-range responses.

Python's basic static server may return a whole movie to Range requests. Browser
seeking needs actual 206 responses; no source data is uploaded by this server.
"""
from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path, PurePosixPath
import re
from urllib.parse import unquote, urlsplit

MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024
ALLOWED_TOP_LEVEL = {'index.html', 'video.mp4', 'athlete.glb', 'manifest.json',
                     'reconstruction.json', 'observations.json', 'NOTICE.txt'}
# Only files emitted by build_player. Never expose arbitrary files merely
# because they happen to live below vendor/three or a nested review directory.
ALLOWED_VENDOR_FILES = {
    ('vendor', 'three', *name.split('/')) for name in (
        'build/three.module.js', 'build/three.core.js',
        'examples/jsm/loaders/GLTFLoader.js', 'examples/jsm/controls/OrbitControls.js',
        'examples/jsm/utils/BufferGeometryUtils.js', 'LICENSE', 'package.json')
}
CONTENT_TYPES = {'.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
                 '.json': 'application/json', '.mp4': 'video/mp4', '.glb': 'model/gltf-binary',
                 '.txt': 'text/plain; charset=utf-8'}


class LocalPlayerHandler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    server_version = 'MotionLabLocal/1'

    def log_message(self, format, *args):
        pass  # Do not log source filenames or query data.

    def _empty(self, code, *, size=None):
        self.send_response(code)
        self.send_header('Content-Length', '0')
        self.send_header('Cache-Control', 'no-store')
        if size is not None:
            self.send_header('Content-Range', f'bytes */{size}')
            self.send_header('Accept-Ranges', 'bytes')
        self.end_headers()

    def _path(self):
        try:
            path = unquote(urlsplit(self.path).path, errors='strict')
            if '\x00' in path or '\\' in path or not path.startswith('/'):
                return None
            parts = PurePosixPath(path).parts[1:]
            if '..' in parts:
                return None
            root = self.server.package_root
            # One explicitly named comparison package, not general recursive
            # directory serving. Keep its symlinks within its own boundary.
            if parts and parts[0] == 'raw':
                root = root/'raw'
                if root.is_symlink() or not root.is_dir():
                    return None
                root = root.resolve(strict=True)
                parts = parts[1:]
            if not parts:
                parts = ('index.html',)
            if not ((len(parts) == 1 and parts[0] in ALLOWED_TOP_LEVEL)
                    or parts in ALLOWED_VENDOR_FILES):
                return None
            result = root.joinpath(*parts).resolve(strict=True)
            if not result.is_relative_to(root) or not result.is_file():
                return None
            return result
        except (ValueError, OSError, RuntimeError, UnicodeError):
            return None

    def _serve(self, head=False):
        port = self.server.server_port
        expected_host = '127.0.0.1' if port == 80 else f'127.0.0.1:{port}'
        host = self.headers.get('Host')
        origin = self.headers.get('Origin')
        if host not in {expected_host, f'127.0.0.1:{port}'} or (origin is not None and origin not in {f'http://{expected_host}', f'http://127.0.0.1:{port}'}):
            self.close_connection = True
            self._empty(403)
            return
        path = self._path()
        if path is None:
            self._empty(404)
            return
        try:
            with path.open('rb') as handle:
                size = path.stat().st_size
                if size > MAX_FILE_BYTES:
                    self._empty(413)
                    return
                start, end, status = 0, size - 1, 200
                value = self.headers.get('Range')
                if value is not None:
                    match = re.fullmatch(r'bytes=(\d*)-(\d*)', value.strip())
                    if not match or (not match[1] and not match[2]) or size == 0:
                        self._empty(416, size=size)
                        return
                    first, last = match.groups()
                    if max(len(first), len(last)) > 20:
                        self._empty(416, size=size)
                        return
                    if first:
                        start = int(first)
                        end = min(int(last), size-1) if last else size-1
                    else:
                        suffix = int(last)
                        if suffix == 0:
                            self._empty(416, size=size)
                            return
                        start = max(0, size-suffix)
                    if start >= size or end < start:
                        self._empty(416, size=size)
                        return
                    status = 206
                length = max(0, end-start+1)
                self.send_response(status)
                self.send_header('Content-Type', CONTENT_TYPES.get(path.suffix.lower(), 'application/octet-stream'))
                self.send_header('Content-Length', str(length))
                self.send_header('Accept-Ranges', 'bytes')
                self.send_header('Cache-Control', 'no-store')
                self.send_header('X-Content-Type-Options', 'nosniff')
                self.send_header('Cross-Origin-Resource-Policy', 'same-origin')
                self.send_header('Referrer-Policy', 'no-referrer')
                if status == 206:
                    self.send_header('Content-Range', f'bytes {start}-{end}/{size}')
                self.end_headers()
                if head:
                    return
                handle.seek(start)
                remaining = length
                while remaining:
                    block = handle.read(min(64*1024, remaining))
                    if not block:
                        self.close_connection = True  # Source changed; do not claim a full body.
                        return
                    self.wfile.write(block)
                    remaining -= len(block)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True  # Normal cancellation when a browser seeks.
        except (OSError, ValueError):
            self.close_connection = True

    def do_GET(self):
        self._serve()

    def do_HEAD(self):
        self._serve(head=True)

    def do_POST(self):
        self.close_connection = True
        self._empty(405)

    do_PUT = do_POST
    do_DELETE = do_POST
    do_PATCH = do_POST


def serve_player(package_dir, *, port=8788):
    """Block while serving one built package, bound strictly to 127.0.0.1."""
    if type(port) is not int or not 1 <= port <= 65535:
        raise ValueError('port must be an integer in 1..65535')
    root = Path(package_dir).resolve(strict=True)
    if not root.is_dir() or not (root/'index.html').is_file():
        raise ValueError('directory is not a built player package')
    manifest = root/'manifest.json'
    if not manifest.is_file() or manifest.stat().st_size > 64*1024:
        raise ValueError('bounded player manifest is required')
    if json.loads(manifest.read_text()).get('schema_version') != 'motion-lab-player-v1':
        raise ValueError('unsupported player manifest')
    with ThreadingHTTPServer(('127.0.0.1', port), LocalPlayerHandler) as server:
        server.daemon_threads = True
        server.package_root = root
        print(f'Local review: http://127.0.0.1:{server.server_port}/', flush=True)
        server.serve_forever()
