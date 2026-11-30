# Court Athlete

The mobile asset is `app/app/src/main/assets/athlete.glb`. Its skeleton uses the
MakeHuman hm08 A pose in metres, with +Y up, +Z forward, and +X on the athlete's
left. The paired hip landmarks define its origin. All bind node rotations are
identity and joint offsets are in the GLB. The skin has four influences per vertex.

The base body, fitted clothing proxy, skeleton joint locations and original skin
weights are from [MakeHuman](https://github.com/makehumancommunity/makehuman/tree/a8bc2d54ff0ac92e78ff71431b1023eda42bf482).
The OBJ header and the weight file explicitly identify these assets as
[CC0](https://github.com/makehumancommunity/makehuman/blob/a8bc2d54ff0ac92e78ff71431b1023eda42bf482/LICENSE.ASSETS.md).
The generator reduces the weight palette, cuts and shapes the jersey and shorts,
adds eyes, hair, cap, trainers, sleeve trim and lettering, and generates vertex
deltas for shoulder lift and elbow flexion.

From the repository root with Python 3 and NumPy installed:

```sh
curl -fL https://raw.githubusercontent.com/makehumancommunity/makehuman/a8bc2d54ff0ac92e78ff71431b1023eda42bf482/makehuman/data/3dobjs/base.obj -o /tmp/up-athlete-base.obj
curl -fL https://raw.githubusercontent.com/makehumancommunity/makehuman/a8bc2d54ff0ac92e78ff71431b1023eda42bf482/makehuman/data/rigs/default_weights.mhw -o /tmp/up-athlete-weights.json
python3 pipeline/build_athlete.py /tmp/up-athlete-base.obj /tmp/up-athlete-weights.json app/app/src/main/assets/athlete.glb
```

Add `--preview /tmp/athlete.png` for front/back views with Pillow. The GLB
can also be imported into Blender for inspection. Target order is
`LeftShoulderLift`, `RightShoulderLift`, `LeftElbowBend`, `RightElbowBend`.
These correctives represent a display convention to maintain joint volume, and
have zero weight in the bind pose.
