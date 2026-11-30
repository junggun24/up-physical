"""Exercise actual HTTP handler bytes without binding a network socket."""
import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest

from research.motion_lab.server import LocalPlayerHandler


class Socket:
    def __init__(self, request):
        self.request = io.BytesIO(request)
        self.response = io.BytesIO()
    def makefile(self, mode, *args):
        return self.request
    def sendall(self, data):
        self.response.write(data)


def request(root, path='/video.mp4', range_header=None, method='GET', host='127.0.0.1:8788', origin=None):
    header = '' if range_header is None else 'Range: ' + range_header + '\r\n'
    origin_header = '' if origin is None else 'Origin: ' + origin + '\r\n'
    wire = f'{method} {path} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n{header}{origin_header}\r\n'.encode()
    socket = Socket(wire)
    LocalPlayerHandler(socket, ('127.0.0.1', 1234), SimpleNamespace(package_root=Path(root).resolve(), server_port=8788))
    head, body = socket.response.getvalue().split(b'\r\n\r\n', 1)
    lines = head.decode().split('\r\n')
    headers = dict(line.split(': ', 1) for line in lines[1:] if ': ' in line)
    return int(lines[0].split()[1]), headers, body


class RangeServerTests(unittest.TestCase):
    def test_range_returns_206_and_only_requested_bytes(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d)/'video.mp4').write_bytes(bytes(range(256))*4)
            code, headers, body = request(d, range_header='bytes=10-19')
            self.assertEqual(code, 206)
            self.assertEqual(headers['Accept-Ranges'], 'bytes')
            self.assertEqual(headers['Content-Range'], 'bytes 10-19/1024')
            self.assertEqual(headers['Content-Length'], '10')
            self.assertEqual(headers['Content-Type'], 'video/mp4')
            self.assertEqual(body, bytes(range(10, 20)))
            self.assertEqual(request(d, range_header='bytes=1020-')[2], bytes(range(252, 256)))
            self.assertEqual(request(d, range_header='bytes=-4')[2], bytes(range(252, 256)))

    def test_head_full_and_unsatisfiable_ranges(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d)/'video.mp4').write_bytes(b'0123456789')
            code, headers, body = request(d, method='HEAD', range_header='bytes=3-5')
            self.assertEqual((code, headers['Content-Length'], body), (206, '3', b''))
            self.assertEqual(request(d)[2], b'0123456789')
            for value in ('bytes=10-', 'bytes=5-2', 'bytes=-0', 'bytes=0-1,3-4', 'nonsense'):
                code, headers, body = request(d, range_header=value)
                self.assertEqual(code, 416)
                self.assertEqual(headers['Content-Range'], 'bytes */10')
                self.assertEqual(body, b'')

    def test_foreign_host_or_origin_cannot_read_local_video(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d)/'video.mp4').write_bytes(b'private local video')
            self.assertEqual(request(d, host='attacker.example:8788')[0], 403)
            self.assertEqual(request(d, origin='https://attacker.example')[0], 403)
            self.assertEqual(request(d, origin='http://127.0.0.1:8788')[0], 200)

    def test_no_listing_traversal_or_symlink_escape(self):
        with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as outside:
            root = Path(d)
            (root/'index.html').write_text('local review')
            (Path(outside)/'secret').write_text('private')
            (root/'video.mp4').symlink_to(Path(outside)/'secret')
            self.assertEqual(request(d, '/')[2], b'local review')
            for path in ('/../secret', '/%2e%2e/secret', '/video.mp4', '/vendor/', '/.git/config'):
                self.assertEqual(request(d, path)[0], 404)
            self.assertEqual(request(d, method='POST')[0], 405)

    def test_explicit_raw_comparison_package_serves_index_assets_and_ranges(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            raw = root/'raw'
            (raw/'vendor/three/build').mkdir(parents=True)
            (root/'index.html').write_text('constraint review')
            (raw/'index.html').write_text('raw TCN review')
            (raw/'video.mp4').write_bytes(b'0123456789')
            (raw/'vendor/three/build/three.module.js').write_text('export const raw=1;')
            self.assertEqual(request(root, '/raw/')[2], b'raw TCN review')
            self.assertEqual(request(root, '/raw/index.html')[2], b'raw TCN review')
            self.assertEqual(request(root, '/raw/vendor/three/build/three.module.js')[0], 200)
            code, headers, body = request(root, '/raw/video.mp4', range_header='bytes=2-5')
            self.assertEqual((code, headers['Content-Range'], body), (206, 'bytes 2-5/10', b'2345'))
            self.assertEqual(request(root, '/raw/video.mp4', method='HEAD')[0], 200)
            self.assertEqual(request(root, '/raw/video.mp4', host='attacker.example:8788')[0], 403)
            self.assertEqual(request(root, '/raw/video.mp4', origin='https://attacker.example')[0], 403)

    def test_raw_subpackage_cannot_escape_its_own_boundary_or_allow_arbitrary_files(self):
        with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as outside:
            root = Path(d)
            raw = root/'raw'
            (raw/'vendor/three/build').mkdir(parents=True)
            (root/'index.html').write_text('root only')
            (root/'secret').write_text('private root data')
            (Path(outside)/'video.mp4').write_text('private external data')
            (raw/'video.mp4').symlink_to(root/'secret')
            (raw/'athlete.glb').symlink_to(Path(outside)/'video.mp4')
            (raw/'vendor/three/build/three.module.js').symlink_to(root/'secret')
            for name in ('raw/.git/config', 'raw/raw/index.html', 'other/index.html',
                         'raw/private.json', 'raw/vendor/three/secrets.txt', 'vendor/three/secrets.txt'):
                file = root/name
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('must not be exposed')
            for path in ('/raw/video.mp4', '/raw/athlete.glb', '/raw/vendor/three/build/three.module.js',
                         '/raw/../index.html', '/raw/%2e%2e/index.html', '/raw/vendor/three/../../../secret',
                         '/raw/.git/config', '/raw/raw/index.html', '/other/index.html', '/raw/private.json',
                         '/raw/vendor/three/secrets.txt', '/vendor/three/secrets.txt', '/raw/vendor/'):
                with self.subTest(path=path):
                    self.assertEqual(request(root, path)[0], 404)

    def test_raw_package_directory_cannot_be_a_symlink_alias(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            (root/'other').mkdir()
            (root/'other/index.html').write_text('must not be exposed as raw')
            (root/'raw').symlink_to(root/'other', target_is_directory=True)
            self.assertEqual(request(root, '/raw/')[0], 404)


if __name__ == '__main__':
    unittest.main()
