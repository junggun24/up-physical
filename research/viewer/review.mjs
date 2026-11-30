// Verify a packaged local viewer with an already installed Chrome, without uploads.
import { chromium } from 'playwright-core';
import { mkdir, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import path from 'node:path';

const [url, output, expectedQuality = 'any'] = process.argv.slice(2);
if (!url || !output || !['127.0.0.1', 'localhost'].includes(new URL(url).hostname)) {
  throw new Error('usage: node research/viewer/review.mjs http://127.0.0.1:PORT/ OUTPUT_DIR [passed|failed|any]');
}
if (!['passed', 'failed', 'any'].includes(expectedQuality)) throw new Error('expected quality must be passed, failed or any');
await mkdir(output, { recursive: true });
const browser = await chromium.launch({
  executablePath: process.env.MOTION_CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true,
  args: ['--autoplay-policy=no-user-gesture-required', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'],
});
const errors = [], requests = [], external = [];
const page = await browser.newPage({ viewport: { width: 1360, height: 1000 }, deviceScaleFactor: 1 });
page.on('pageerror', e => errors.push(e.message));
page.on('request', request => {
  const u = request.url(); requests.push(u);
  if (/^https?:/.test(u) && new URL(u).origin !== new URL(url).origin) external.push(u);
});
await page.route('**/*', route => {
  const u = route.request().url();
  if (/^https?:/.test(u) && new URL(u).origin !== new URL(url).origin) return route.abort();
  return route.continue();
});
function assert(ok, message) { if (!ok) throw new Error(message); }
async function seek(seconds) {
  await page.evaluate(t => window.motionPlayer.seek(t), seconds);
  await page.waitForFunction(t => Math.abs(document.querySelector('#video').currentTime - t) < .05 &&
    Math.abs(window.motionPlayer.snapshot().sourceTimeUs / 1e6 - t) < .05, seconds);
  await page.waitForTimeout(150);
  return page.evaluate(() => window.motionPlayer.snapshot());
}
let report;
try {
  await page.goto(url, { waitUntil: 'networkidle' });
  await page.waitForFunction(() => window.motionPlayer?.snapshot().ready, null, { timeout: 30000 });
  const first = await seek(.5);
  assert(first.characterVisible, 'character is not visible at a valid inferred sample');
  const imageA = await page.locator('#stage').screenshot({ path: path.join(output, 'character-0.5s.png') });
  const second = await seek(5);
  assert(second.characterVisible && second.sampleTimeUs > first.sampleTimeUs, 'seek did not update character sample');
  const directions = await page.evaluate(() => window.motionPlayer.snapshotDirections());
  assert(directions.compared_limb_segments === 8 && directions.max_limb_direction_error_degrees < .001,
    'rendered limb bone directions differ from the learned 3D output');
  assert(Math.abs(directions.spine_up_angle_degrees - directions.authored_bind_spine_up_angle_degrees) < .001,
    'display pelvis basis distorts the authored spine offset');
  const imageB = await page.locator('#stage').screenshot({ path: path.join(output, 'character-5s.png') });
  assert(createHash('sha256').update(imageA).digest('hex') !== createHash('sha256').update(imageB).digest('hex'),
    'character render did not change between distinct video times');
  assert(Math.abs(second.sourceTimeUs - second.sampleTimeUs) <= 100000, 'source and avatar time drift exceeds sample interval');
  await page.screenshot({ path: path.join(output, 'player.png'), fullPage: true });
  const bounds = await page.locator('#stage').boundingBox();
  await page.mouse.move(bounds.x + bounds.width * .5, bounds.y + bounds.height * .5);
  await page.mouse.down();
  await page.mouse.move(bounds.x + bounds.width * .75, bounds.y + bounds.height * .57, { steps: 12 });
  await page.mouse.up();
  await page.waitForTimeout(400);
  const orbited = await page.locator('#stage').screenshot({ path: path.join(output, 'character-orbit.png') });
  assert(createHash('sha256').update(imageB).digest('hex') !== createHash('sha256').update(orbited).digest('hex'), 'orbit did not change rendered view');
  await page.locator('#reset').click();
  await page.locator('#speed').selectOption('.5');
  assert(await page.locator('#video').evaluate(v => v.playbackRate) === .5, 'playback speed did not reach video clock');
  await page.locator('#play').click();
  await page.waitForFunction(() => document.querySelector('#video').currentTime > 5.3);
  await page.evaluate(() => window.motionPlayer.pause());
  const afterPlay = await page.evaluate(() => window.motionPlayer.snapshot());
  assert(afterPlay.renderedFrames > second.renderedFrames, 'render loop did not advance');
  assert(errors.length === 0, 'browser errors: ' + errors.join('; '));
  assert(external.length === 0, 'viewer attempted external requests');
  const quality = await page.evaluate(() => {
    const q = JSON.parse(document.querySelector('#reconstruction').textContent).quality_diagnostics;
    if (!q) return null;
    // The packaged reconstruction retains the full per-frame diagnostic data.
    const {per_frame, ...anatomy} = q.anatomy || {};
    const {per_frame_pixels_per_meter, ...camera} = q.camera_assumptions || {};
    return {...q, anatomy, camera_assumptions: camera};
  });
  const qualityGateStatus = quality?.status || 'not_available';
  const qualityExpectationMet = expectedQuality === 'any' ||
    (expectedQuality === 'passed' && quality?.passed === true) ||
    (expectedQuality === 'failed' && qualityGateStatus === 'diagnostic_failed');
  report = { status: qualityGateStatus === 'diagnostic_failed' ? 'quality_gate_failed' : 'functional_checks_passed',
    functional_checks_status: 'passed', quality_gate_status: qualityGateStatus,
    assessment_scope: 'playback+2dconsistency;true3daccuracyunvalidated',
    expected_quality: expectedQuality, quality_expectation_met: qualityExpectationMet,
    quality_diagnostics: quality, first, second, afterPlay, directions, statusText: await page.locator('#status').innerText(),
    externalRequests: external, pageErrors: errors, localRequestCount: requests.length,
    checks: ['visible skinned character', 'seek and source timestamp alignment', 'pose changes over time',
      'display bone directions follow raw 3D', 'anatomical display basis preserves trunk up',
      'orbit', 'reset', 'speed', 'playback clock advances', 'local-only network'],
    rendering: 'headless installed Chrome with SwiftShader; not an interactive GPU FPS benchmark' };
  await writeFile(path.join(output, 'review.json'), JSON.stringify(report, null, 2) + '\n');
  process.stdout.write(JSON.stringify(report, null, 2) + '\n');
  // Save the actual measurements even when an expectation fails.
  assert(qualityExpectationMet, 'unexpected quality diagnostic status: ' + qualityGateStatus);
} finally { await browser.close(); }
