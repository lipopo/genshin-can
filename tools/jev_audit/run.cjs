/* Offline JVM probes, pinned to the control flow of 547cca5. No Android SDK,
 * Gradle build or network. Usage: node tools/jev_audit/run.cjs
 * JDK 17+ on PATH or JAVA_HOME. Set GRADLE_LIB_DIR to a Gradle 8.9 lib folder
 * if it isn't in the local wrapper cache. The compiler and JSON jars come from it.
 */
'use strict';
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');

const root = path.resolve(__dirname, '../..');
const app = path.join(root, 'app/src/main');
const src = path.join(app, 'java/com/teyvat/companion/core/shizuku');
const assets = path.join(app, 'assets');
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin/java') : 'java';
const cache = path.join(process.env.GRADLE_USER_HOME || path.join(os.homedir(), '.gradle'), 'wrapper/dists');
function findLib() {
  if (process.env.GRADLE_LIB_DIR) return path.resolve(process.env.GRADLE_LIB_DIR);
  if (fs.existsSync(cache)) {
    for (const family of fs.readdirSync(cache).filter(x => /^gradle-8\.9-/.test(x))) {
      for (const id of fs.readdirSync(path.join(cache, family))) {
        const lib = path.join(cache, family, id, 'gradle-8.9/lib');
        if (fs.existsSync(lib)) return lib;
      }
    }
  }
  throw Error('Please set GRADLE_LIB_DIR to the lib directory of a local Gradle 8.9 installation.');
}
const lib = findLib();
const cp = fs.readdirSync(lib).filter(x => /^(kotlin-stdlib-|kotlinx-serialization-(core|json)-jvm-).+\.jar$/.test(x))
  .map(x => path.join(lib, x)).join(path.delimiter);

function read(file) { return fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n'); }
function section(file, start, end, expected) {
  const out = read(path.join(src, file + '.kt')).split('\n').slice(start - 1, end).join('\n');
  if (!out.includes(expected)) throw Error(file + ' has changed. Check the extraction ranges before rerunning.');
  return out;
}
function run(args) {
  const r = spawnSync(java, ['-Dfile.encoding=UTF-8', ...args], {stdio: 'inherit', windowsHide: true});
  if (r.error) throw r.error;
  if (r.status !== 0) throw Error('JVM probe failed with exit status ' + r.status);
}

const brain = 'AgentWorkflowBrain', cnn = 'TinyVisualTraversabilityNet';
const extractor = 'GenshinFeatureExtractor';
const template = read(path.join(__dirname, 'Probe.kt.in'));
const pieces = {
  ROUTER: section(brain, 20, 156, 'fun decideRoute('),
  EXTRACTOR: section(extractor, 24, 210, 'fun reset()') + '\n' + section(extractor, 226, 1100, 'fun extract('),
  CLASSIFIER: section('GenshinScreenStateClassifier', 13, 900, 'fun classifyPixels('),
  CNN: [section(cnn, 22, 304, 'fun predictFromTensor('), section(cnn, 311, 342, 'fun fromJson(')].join('\n'),
  BUTTONS: section('UhidVirtualGamepad', 204, 225, 'const val BTN_RB'),
  RADIUS: section('GuidedJevNavigator', 927, 927, 'ARRIVAL_RADIUS_UNITS'),
  GUIDED: section('GuidedJevNavigator', 434, 662, 'when (jevDec.mode)'),
  DIRECT: section('../../data/repository/ShizukuAutomationRepository', 1098, 1100, 'val safeMask'),
  FUSION: section(brain, 1489, 1595, 'fun fuse3dVisionIntoFeatures('),
  ARBITRATION: section(brain, 909, 1152, 'val decision = policy.decide(fusedFeat)')
};
const generated = template.replace(/\/\/ INSERT (\w+)/g, (_, key) => {
  if (!pieces[key]) throw Error('Unknown source block ' + key);
  return pieces[key];
});
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'jev-audit-'));
const fixture = path.join(tmp, 'Probe.kt'), jar = path.join(tmp, 'audit.jar');
try {
  fs.writeFileSync(fixture, generated);
  const sources = ['JevTraversalPolicy','JevRlReplayLogger','TeyvatNavigationPlanner','TeyvatTerrainCostGrid']
    .map(x => path.join(src, x + '.kt'));
  run(['-cp', path.join(lib, '*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-nowarn',
    '-no-reflect', '-no-stdlib', '-classpath', cp, '-d', jar, fixture, ...sources]);
  const p = JSON.parse(read(path.join(assets, 'models/jev_traversal_policy.json')));
  const v = JSON.parse(read(path.join(assets, 'models/jev_visual_traversability_cnn.json')));
  const count = layers => Object.values(layers).reduce((n, t) =>
    n + (Array.isArray(t) ? t.length : (t.w || t.g).length + t.b.length), 0);
  console.log(p.version, count(p.weights), v.version, count(v.layers));
  run(['-cp', [jar, cp].join(path.delimiter), 'com.teyvat.companion.core.shizuku.ProbeKt', assets]);
} finally {
  for (const file of [fixture, jar]) if (fs.existsSync(file)) fs.unlinkSync(file);
  fs.rmdirSync(tmp);
}
