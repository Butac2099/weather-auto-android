const assert = require('node:assert/strict');
const test = require('node:test');
const { readVersion, decideRelease, releaseMarker } = require('./release.cjs');

const version = readVersion('versionCode = 2\nversionName = "0.1.1-alpha"\n', '# Changes\n\n## 0.1.1-alpha\n\n- JPEG optimizations\n');
const sha = 'a'.repeat(40);
const other = 'b'.repeat(40);
const digest = 'sha256:' + 'a'.repeat(64);

test('alpha version has the installable filename and new versionCode', () => {
  assert.equal(version.apk, 'WeatherAuto-v0.1.1-alpha.apk');
  assert.equal(version.code, 2);
  assert.equal(version.prerelease, true);
  assert.deepEqual(decideRelease([], version, sha, null), { skip: false, existing: undefined });
});

test('only the same complete published release is an idempotent skip', () => {
  const release = {
    tag_name: version.tag,
    body: releaseMarker(sha, version.code),
    draft: false,
    prerelease: true,
    assets: [version.apk, version.apk + '.sha256'].map((name) => ({ name, state: 'uploaded', digest })),
  };
  assert.equal(decideRelease([release], version, sha, sha).skip, true);
  assert.throws(() => decideRelease([release], version, other, sha), /different commit/);
  assert.throws(() => decideRelease([{ ...release, assets: [] }], version, sha, sha), /incomplete/);
  assert.throws(() => decideRelease([{ ...release, body: 'external release' }], version, sha, sha), /provenance/);
});

test('requires monotonic versionCode and a matching changelog', () => {
  assert.throws(() => decideRelease([
    { tag_name: 'v0.1.0-alpha', body: releaseMarker(other, 2), draft: false },
  ], version, sha, null), /must exceed/);
  assert.throws(() => readVersion('versionCode = 2\nversionName = "0.1.1-alpha"\n', '# Empty'), /CHANGELOG/);
});
