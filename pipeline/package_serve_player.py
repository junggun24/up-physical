"""Package the viewer, its JS dependencies and a GLB into a single offline HTML file."""
import argparse
import base64
import os
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
for k in ("esbuild","deps","animation","output"):
    parser.add_argument("--"+k,required=True,type=Path)
a = parser.parse_args()
template = Path(__file__).with_name("serve_player.html").read_text()
before, script = template.split('<script type="module">', 1)
js, after = script.split('</script>', 1)
bundle = subprocess.run(
    [str(a.esbuild), "--bundle", "--minify", "--format=iife", "--target=es2020", "--legal-comments=inline"],
    input=js,text=True,capture_output=True,check=True,
    env={**os.environ,"NODE_PATH":str(a.deps.resolve())},
).stdout.replace("</script", "<\\/script")
payload = base64.b64encode(a.animation.read_bytes()).decode("ascii")
a.output.write_text(before.replace("__GLB__",payload) + "<script>" + bundle + "</script>" + after)
