const { createHash } = require('node:crypto');
const { readFileSync } = require('node:fs');

const SHA = /^[0-9a-f]{40}$/;
const DIGEST = /^sha256:[0-9a-f]{64}$/;

function readVersion(gradle, changelog) {
  const name = gradle.match(/^\s*versionName = "(\d+\.\d+\.\d+(?:-[0-9a-z.-]+)?)"\s*$/m)?.[1];
  const code = Number(gradle.match(/^\s*versionCode = ([1-9]\d*)\s*$/m)?.[1]);
  if (!name || !Number.isSafeInteger(code) || code > 2_100_000_000) throw new Error('Invalid Android release version.');
  const sections = changelog.split(/^## /m).slice(1);
  const notes = sections.find((section) => section.split('\n')[0].trim() === name)
    ?.split('\n').slice(1).join('\n').trim();
  if (!notes) throw new Error('The Android version needs a matching CHANGELOG section.');
  const tag = 'v' + name;
  return { name, code, tag, notes, apk: 'WeatherAuto-' + tag + '.apk', prerelease: name.includes('-') };
}

function releaseMarker(sha, code) {
  return '<!-- weather-auto-commit: ' + sha + ' -->\n<!-- weather-auto-version-code: ' + code + ' -->';
}

function decideRelease(releases, version, sha, tagSha) {
  if (!SHA.test(sha) || (tagSha !== null && tagSha !== sha)) {
    throw new Error('The release tag points to a different commit or is not a lightweight tag.');
  }
  const matches = releases.filter((release) => release.tag_name === version.tag);
  if (matches.length > 1) throw new Error('The release version is ambiguous.');
  const existing = matches[0];
  if (existing) {
    if (tagSha !== sha || !existing.body?.includes(releaseMarker(sha, version.code))) {
      throw new Error('This version already has a release with different provenance.');
    }
    if (!existing.draft) {
      if (existing.prerelease !== version.prerelease || ![version.apk, version.apk + '.sha256'].every((name) =>
        existing.assets?.some((asset) => asset.name === name && asset.state === 'uploaded' && DIGEST.test(asset.digest ?? '')))) {
        throw new Error('An existing published release has incomplete or inconsistent assets.');
      }
      return { skip: true, existing };
    }
  }
  for (const release of releases.filter((item) => !item.draft && item !== existing)) {
    const prior = Number(release.body?.match(/<!-- weather-auto-version-code: (\d+) -->/)?.[1]);
    if (!Number.isSafeInteger(prior) || prior < 1) throw new Error('A published release lacks valid versionCode metadata.');
    if (version.code <= prior) throw new Error('New release versionCode must exceed all published version codes.');
  }
  return { skip: false, existing };
}

async function plan(github, context, sha) {
  if (context.ref !== 'refs/heads/main' || context.sha !== sha || !SHA.test(sha)) {
    throw new Error('Expected the immutable commit from a successful main CI run.');
  }
  const repo = context.repo;
  const version = readVersion(readFileSync('app/build.gradle.kts', 'utf8'), readFileSync('CHANGELOG.md', 'utf8'));
  const [releases, tagSha] = await Promise.all([
    github.paginate(github.rest.repos.listReleases, { ...repo, per_page: 100 }),
    github.rest.git.getRef({ ...repo, ref: 'tags/' + version.tag }).then(({ data }) =>
      data.object.type === 'commit' ? data.object.sha : '(annotated tag)',
    ).catch((error) => {
      if (error.status === 404) return null;
      throw error;
    }),
  ]);
  const decision = decideRelease(releases, version, sha, tagSha);
  return { version, tagSha, ...decision };
}

async function publish(github, context, sha, core) {
  const { data: repository } = await github.rest.repos.get(context.repo);
  if (!repository.private) throw new Error('Release requires a private repository.');
  const { version, tagSha, skip, existing } = await plan(github, context, sha);
  if (skip) return core.notice('This commit already has the published release ' + version.tag + '.');
  const repo = context.repo;
  const { data: { object: current } } = await github.rest.git.getRef({ ...repo, ref: 'heads/main' });
  if (current.sha !== sha) throw new Error('Main moved before publication. Run CI for the current head.');

  const assets = [version.apk, version.apk + '.sha256'].map((name) => {
    const data = readFileSync('dist/' + name);
    return { name, data, digest: 'sha256:' + createHash('sha256').update(data).digest('hex') };
  });
  if (assets[1].data.toString('utf8').trim() !== assets[0].digest.slice(7) + '  ' + version.apk) {
    throw new Error('The APK and SHA-256 file do not match.');
  }
  if (!tagSha) await github.rest.git.createRef({ ...repo, ref: 'refs/tags/' + version.tag, sha });
  const release = existing ?? (await github.rest.repos.createRelease({
    ...repo, tag_name: version.tag, target_commitish: sha, name: 'WeatherAuto ' + version.tag,
    draft: true, prerelease: version.prerelease,
    body: version.notes + '\n\n' +
      '[Commit](https://github.com/' + repo.owner + '/' + repo.repo + '/commit/' + sha + ') · ' +
      '[Проверки Android CI](https://github.com/' + repo.owner + '/' + repo.repo + '/actions/runs/' + context.runId + ')\n\n' +
      'Обязательные проверки прошли на итоговом коммите: unit-тесты, Android Lint, манифест, зависимости, ' +
      'проверки APK и инструментальные тесты на 16-КиБ эмуляторе.\n\n' +
      releaseMarker(sha, version.code),
  })).data;
  for (const asset of assets) {
    const prior = release.assets?.find((item) => item.name === asset.name);
    if (prior) {
      if (prior.state !== 'uploaded' || prior.digest !== asset.digest) {
        throw new Error('A draft asset already exists with different bytes. Review the draft before retrying.');
      }
      continue;
    }
    const { data: uploaded } = await github.rest.repos.uploadReleaseAsset({
      ...repo, release_id: release.id, name: asset.name, data: asset.data,
      headers: { 'content-type': 'application/octet-stream', 'content-length': asset.data.length },
    });
    if (uploaded.state !== 'uploaded' || uploaded.digest !== asset.digest) throw new Error('GitHub did not verify the asset digest.');
  }
  const { data: { object: latest } } = await github.rest.git.getRef({ ...repo, ref: 'heads/main' });
  if (latest.sha !== sha) throw new Error('Main moved during upload. The release remains a draft.');
  const { data: published } = await github.rest.repos.updateRelease({
    ...repo, release_id: release.id, draft: false, prerelease: version.prerelease,
  });
  core.notice('Published ' + published.html_url);
}

module.exports = { plan, publish, decideRelease, readVersion, releaseMarker };
