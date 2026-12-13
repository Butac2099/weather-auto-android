const assert = require('node:assert/strict');
const test = require('node:test');
const { dispatchValidation, mergeIfEligible, REQUIRED_JOBS } = require('./trusted-pr-merge.cjs');

const head = 'a'.repeat(40);
const base = 'b'.repeat(40);
const merged = 'c'.repeat(40);
const tree = 'd'.repeat(40);
const repo = { id: 1, full_name: 'Butac2099/weather-auto-android' };

function fixture() {
  const ci = {
    id: 22, workflow_id: 11, event: 'workflow_dispatch', status: 'completed', conclusion: 'success',
    run_attempt: 2, head_sha: base, head_branch: 'main', repository: repo, head_repository: repo,
    display_title: 'Validate PR #8 at ' + head,
  };
  const pr = {
    number: 8, state: 'open', draft: false, mergeable: true, mergeable_state: 'clean',
    user: { id: 135645620, login: 'Butac2099' },
    base: { ref: 'main', repo, sha: base }, head: { ref: 'feature', repo, sha: head },
  };
  const prCi = { ...ci, id: 21, event: 'pull_request', head_sha: head, head_branch: 'feature', display_title: 'Android CI' };
  const jobs = Object.entries(REQUIRED_JOBS).map(([name, steps]) => ({
    name, status: 'completed', conclusion: 'success', head_sha: base,
    steps: steps.map((name) => ({ name, status: 'completed', conclusion: 'success' })),
  }));
  const listJobs = () => ({ data: jobs });
  const data = {
    ci, pr, jobs, dispatchCalls: [], mergeCalls: [], output: {}, notes: [], failures: [],
    relation: { status: 'ahead', behind_by: 0, merge_base_commit: { sha: base } },
    parents: [{ sha: base }, { sha: head }], mergedTree: tree,
  };
  const github = {
    paginate: async (route, input) => {
      assert.equal(route, listJobs);
      assert.equal(input.attempt_number, 2);
      return data.jobs;
    },
    rest: {
      actions: {
        getWorkflow: async ({ workflow_id }) => {
          assert.equal(workflow_id, 'android.yml');
          return { data: { id: 11 } };
        },
        getWorkflowRun: async ({ run_id }) => ({ data: run_id === prCi.id ? prCi : data.ci }),
        listJobsForWorkflowRunAttempt: listJobs,
        createWorkflowDispatch: async (args) => { data.dispatchCalls.push(args); },
      },
      pulls: {
        list: async () => ({ data: [data.pr] }),
        get: async () => ({ data: data.pr }),
        merge: async (args) => {
          data.mergeCalls.push(args);
          return { data: { merged: true, sha: merged } };
        },
      },
      git: {
        getRef: async () => ({ data: { object: { sha: base } } }),
        getCommit: async ({ commit_sha }) => {
          if (commit_sha === head) return { data: { tree: { sha: tree } } };
          assert.equal(commit_sha, merged);
          return { data: { parents: data.parents, tree: { sha: data.mergedTree } } };
        },
      },
      repos: {
        compareCommitsWithBasehead: async ({ basehead }) => {
          assert.equal(basehead, base + '...' + head);
          return { data: data.relation };
        },
      },
    },
  };
  const context = {
    repo: { owner: 'Butac2099', repo: 'weather-auto-android' },
    ref: 'refs/heads/main', sha: base,
    payload: { repository: repo, workflow_run: structuredClone(ci), pull_request: structuredClone(pr) },
  };
  const core = {
    notice: (value) => data.notes.push(value),
    setFailed: (value) => data.failures.push(value),
    setOutput: (key, value) => { data.output[key] = value; },
  };
  return {
    ...data, data, github, context, core, run: () => mergeIfEligible(github, context, core),
    dispatch: (overrides = {}) => dispatchValidation(github, {
      ...context,
      payload: { repository: repo, workflow_run: { ...prCi, ...overrides } },
    }, core),
  };
}

test('requests validation using the workflow on main and the exact owner commit', async () => {
  const f = fixture();
  await f.dispatch();
  assert.deepEqual(f.dispatchCalls, [{
    owner: 'Butac2099', repo: 'weather-auto-android', workflow_id: 'android.yml', ref: 'main',
    inputs: { candidate_pr: '8', candidate_sha: head },
  }]);
  assert.deepEqual(f.mergeCalls, []);
});

const rejectedDispatches = [
  ['fork', (pr) => { pr.head.repo = { id: 2 }; }],
  ['different author', (pr) => { pr.user.id = 42; }],
  ['draft', (pr) => { pr.draft = true; }],
  ['moved candidate', (pr) => { pr.head.sha = merged; }],
];
for (const [name, modify] of rejectedDispatches) {
  test('does not dispatch validation for ' + name, async () => {
    const f = fixture();
    modify(f.pr);
    await f.dispatch();
    assert.deepEqual(f.dispatchCalls, []);
    assert.ok(f.notes.length > 0);
  });
}

test('a failed or spoofed ordinary run cannot request trusted validation', async () => {
  for (const overrides of [{ conclusion: 'failure' }, { event: 'workflow_dispatch' },
                           { head_sha: merged }, { head_repository: { id: 2 } }]) {
    const f = fixture();
    await f.dispatch(overrides);
    assert.deepEqual(f.dispatchCalls, []);
  }
});

test('merges the verified owner candidate without excluding workflows or automation', async () => {
  const f = fixture();
  await f.run();
  assert.deepEqual(f.mergeCalls, [{
    owner: 'Butac2099', repo: 'weather-auto-android', pull_number: 8, sha: head, merge_method: 'merge',
  }]);
  assert.equal(f.output['merge-sha'], merged);
  assert.deepEqual(f.failures, []);
});

const negative = [
  ['missing trusted policy job', (f) => { f.jobs.splice(f.jobs.findIndex(j => j.name === 'Check candidate workflow policy'), 1); }],
  ['skipped trusted checkout', (f) => {
    f.jobs.find(j => j.name === 'Check candidate workflow policy').steps[1].conclusion = 'skipped';
  }],
  ['closed PR', (f) => { f.pr.state = 'closed'; }],
  ['draft', (f) => { f.pr.draft = true; }],
  ['wrong target', (f) => { f.pr.base.ref = 'other'; }],
  ['fork PR', (f) => { f.pr.head.repo = { id: 2 }; }],
  ['untrusted author ID', (f) => { f.pr.user.id = 123; }],
  ['untrusted author login', (f) => { f.pr.user.login = 'someone'; }],
  ['conflicts', (f) => { f.pr.mergeable = false; }],
  ['unknown mergeability', (f) => { f.pr.mergeable = null; }],
  ['blocked by repository policy', (f) => { f.pr.mergeable_state = 'blocked'; }],
  ['obsolete tested HEAD', (f) => { f.pr.head.sha = merged; }],
  ['unexpected workflow', (f) => { f.ci.workflow_id = 12; }],
  ['ordinary PR workflow even with successful checks', (f) => {
    f.ci.event = f.context.payload.workflow_run.event = 'pull_request';
  }],
  ['validation dispatched on the feature branch', (f) => {
    f.ci.head_branch = f.context.payload.workflow_run.head_branch = 'feature';
  }],
  ['validation dispatched from an earlier main', (f) => { f.context.sha = merged; }],
  ['mismatched run and event identity', (f) => { f.ci.id = 23; }],
  ['mismatched candidate bound to the run', (f) => { f.ci.display_title = 'Validate PR #8 at ' + merged; }],
  ['malformed validation title', (f) => { f.context.payload.workflow_run.display_title += ' trailing'; }],
  ['failed input verification', (f) => { f.jobs.find(j => j.name === 'Validate CI request').steps[0].conclusion = 'failure'; }],
  ['failed checkout', (f) => { f.jobs.find(j => j.name === 'APK, unit tests, lint').steps[0].conclusion = 'failure'; }],
  ['missing unit test step', (f) => { f.jobs.find(j => j.name === 'APK, unit tests, lint').steps = f.jobs.find(j => j.name === 'APK, unit tests, lint').steps.filter((s) => s.name !== 'Run unit tests'); }],
  ['missing APK build', (f) => { f.jobs.find(j => j.name === 'APK, unit tests, lint').steps = f.jobs.find(j => j.name === 'APK, unit tests, lint').steps.filter((s) => s.name !== 'Build APK'); }],
  ['failed Lint', (f) => { f.jobs.find(j => j.name === 'APK, unit tests, lint').steps.find((s) => s.name === 'Run Android Lint').conclusion = 'failure'; }],
  ['skipped instrumentation', (f) => { f.jobs.find(j => j.name === 'Android instrumented tests').conclusion = 'skipped'; }],
  ['missing instrumentation job', (f) => { f.jobs.pop(); }],
  ['required job belongs to a different workflow commit', (f) => { f.jobs.find(j => j.name === 'APK, unit tests, lint').head_sha = merged; }],
  ['duplicate required job', (f) => { f.jobs.push(f.jobs.find(j => j.name === 'APK, unit tests, lint')); }],
  ['pending rerun', (f) => { f.ci.run_attempt = 3; f.ci.status = 'in_progress'; }],
  ['branch behind main', (f) => { f.relation.behind_by = 1; }],
  ['main changes during the final check', (f) => {
    let reads = 0;
    f.github.rest.git.getRef = async () => ({ data: { object: { sha: ++reads === 1 ? base : merged } } });
  }],
  ['head changes during the final check', (f) => {
    let reads = 0;
    f.github.rest.pulls.get = async () =>
      ({ data: ++reads === 1 ? f.pr : { ...f.pr, head: { ...f.pr.head, sha: merged } } });
  }],
];
for (const [name, modify] of negative) {
  test('refuses ' + name, async () => {
    const f = fixture();
    modify(f);
    await f.run();
    assert.deepEqual(f.mergeCalls, []);
    assert.equal(f.output['merge-sha'], undefined);
    assert.ok(f.notes.length + f.failures.length > 0);
  });
}

test('does not dispatch publication after GitHub rejects the exact-head merge', async () => {
  const f = fixture();
  f.github.rest.pulls.merge = async () => { throw Object.assign(new Error('Head changed'), { status: 409 }); };
  await f.run();
  assert.match(f.failures[0], /HTTP 409/);
  assert.equal(f.output['merge-sha'], undefined);
});

test('does not dispatch publication if the merge used a different base', async () => {
  const f = fixture();
  f.data.parents[0].sha = merged;
  await f.run();
  assert.equal(f.mergeCalls.length, 1);
  assert.match(f.failures[0], /Main changed concurrently/);
  assert.equal(f.output['merge-sha'], undefined);
});

test('does not dispatch publication if the merge changed the verified tree', async () => {
  const f = fixture();
  f.data.mergedTree = merged;
  await f.run();
  assert.equal(f.mergeCalls.length, 1);
  assert.match(f.failures[0], /merge tree differs/);
  assert.equal(f.output['merge-sha'], undefined);
});
