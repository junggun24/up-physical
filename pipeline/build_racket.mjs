// Bundle with the same Three.js dependency version as render_serve_review.mjs, then run
// node <bundle.mjs> <output.glb>. This asset contains equipment geometry only.
import { writeFile } from 'node:fs/promises';
import { GLTFExporter } from 'three/addons/exporters/GLTFExporter.js';
import { makeRacket } from './racket_model.mjs';
globalThis.FileReader=class {
  readAsArrayBuffer(blob){blob.arrayBuffer().then(result=>{this.result=result;this.onloadend();});}
};
const bytes=await new GLTFExporter().parseAsync(makeRacket(),{binary:true});
await writeFile(process.argv[2], Buffer.from(bytes));
