const REPOSITORY = 'Butac2099/weather-auto-android';
const AUTHOR_ID = 135645620;
const SHA = /^[a-f0-9]{40}$/;
const VALIDATION_TITLE = /^Validate PR #([1-9][0-9]*) at ([a-f0-9]{40})$/;
const REQUIRED_JOBS = {
  'Validate CI request': ['Verify CI inputs'],
  'APK, unit tests, lint': [
    'Check out tested commit', 'Verify tested commit', 'Build APK', 'Verify APK compatibility', 'Verify manifest and security', 'Verify dependency resolution',
    'Run unit tests', 'Run Android Lint', 'Test automation policies',
  ],
  'Android instrumented tests': [
    'Check out tested commit', 'Verify tested commit', 'Run Android instrumented tests',
  ],
};

const succeeded = (item) => item?.status === 'completed' && item.conclusion === 'success';

function trustedRepository(context) {
  const repository = context.payload.repository;
  if (repository?.full_name === REPOSITORY && Number.isSafeInteger(repository.id)
      && context.ref === 'refs/heads/main' && SHA.test(context.sha ?? '')) {
    return repository.id;
  }
  return null;
}

function eligibleSource(pr, repoId) {
  return pr.state === 'open' && pr.draft === false && pr.user?.login === 'Butac2099'
    && pr.user?.id === AUTHOR_ID && pr.base?.ref === 'main' && pr.base?.repo?.id === repoId
    && pr.head?.repo?.id === repoId && SHA.test(pr.head?.sha ?? '');
}

async function dispatchValidation(github, context, core) {
  const repoId = trustedRepository(context);
  const candidate = context.payload.pull_request;
  if (repoId === null || !candidate || !Number.isSafeInteger(candidate.number)
      || candidate.number < 1 || !eligibleSource(candidate, repoId)) {
    return core.notice('Only eligible owner pull requests can request trusted validation.');
  }

  const repo = context.repo;
  const { data: pr } = await github.rest.pulls.get({ ...repo, pull_number: candidate.number });
  if (!eligibleSource(pr, repoId) || pr.head.sha !== candidate.head.sha) {
    return core.notice('The pull request changed before validation could be dispatched.');
  }

  await github.rest.actions.createWorkflowDispatch({
    ...repo, workflow_id: 'android.yml', ref: 'main',
    inputs: { candidate_pr: String(candidate.number), candidate_sha: pr.head.sha },
  });
  core.notice('Requested trusted validation of PR #' + candidate.number + ' at ' + pr.head.sha + '.');
}

function verifiedRun(run, event, repoId, workflowId, base) {
  return succeeded(run) && run.id === event.id && run.event === 'workflow_dispatch'
    && run.workflow_id === workflowId && run.run_attempt === event.run_attempt
    && run.head_sha === base && run.head_branch === 'main' && run.display_title === event.display_title
    && run.repository?.id === repoId && run.head_repository?.id === repoId;
}

function verifiedJobs(jobs, base) {
  return Object.entries(REQUIRED_JOBS).every(([name, steps]) => {
    const [job, ...duplicates] = jobs.filter((job) => job.name === name);
    return !duplicates.length && succeeded(job) && job.head_sha === base && steps.every((step) => {
      const matches = job.steps?.filter((item) => item.name === step);
      return matches?.length === 1 && succeeded(matches[0]);
    });
  });
}

function eligiblePull(pr, repoId, head, base) {
  return eligibleSource(pr, repoId) && pr.base.sha === base && pr.head.sha === head
    && pr.mergeable === true && pr.mergeable_state === 'clean';
}

async function mergeIfEligible(github, context, core) {
  const event = context.payload.workflow_run;
  const repoId = trustedRepository(context);
  const base = context.sha;
  const candidate = VALIDATION_TITLE.exec(event?.display_title ?? '');
  const number = Number(candidate?.[1]);
  const head = candidate?.[2];
  if (repoId === null || !succeeded(event) || event.event !== 'workflow_dispatch'
      || event.head_repository?.id !== repoId || event.head_branch !== 'main' || event.head_sha !== base
      || !Number.isSafeInteger(event.id) || !Number.isSafeInteger(event.run_attempt)
      || !Number.isSafeInteger(number) || head === base) {
    return core.notice('Expected successful validation from main for a specific pull request and commit.');
  }

  const repo = context.repo;
  let phase = 'validate the trusted Android CI run';
  try {
    const { actions, pulls, git, repos } = github.rest;
    const runRequest = { ...repo, run_id: event.id };
    const [{ data: workflow }, { data: run }] = await Promise.all([
      actions.getWorkflow({ ...repo, workflow_id: 'android.yml' }),
      actions.getWorkflowRun(runRequest),
    ]);
    if (!verifiedRun(run, event, repoId, workflow.id, base)) {
      return core.notice('CI workflow, attempt or main commit does not match the trusted validation.');
    }
    const jobs = await github.paginate(actions.listJobsForWorkflowRunAttempt, {
      ...runRequest, attempt_number: event.run_attempt, per_page: 100,
    });
    if (!verifiedJobs(jobs, base)) return core.notice('One or more required Android jobs or steps did not succeed.');

    phase = 'check candidate ancestry';
    const prRequest = { ...repo, pull_number: number };
    const mainRequest = { ...repo, ref: 'heads/main' };
    const [{ data: pr }, { data: main }, { data: relation }] = await Promise.all([
      pulls.get(prRequest), git.getRef(mainRequest),
      repos.compareCommitsWithBasehead({ ...repo, basehead: base + '...' + head, per_page: 1 }),
    ]);
    if (main.object.sha !== base || !eligiblePull(pr, repoId, head, base)) {
      return core.notice('PR state, author, source, head, main or mergeability did not pass.');
    }
    if (relation.status !== 'ahead' || relation.behind_by !== 0 || relation.merge_base_commit?.sha !== base) {
      return core.notice('The checked PR head does not include current main.');
    }

    phase = 'check changes to trusted workflow and build entry points';
    const files = await github.paginate(pulls.listFiles, { ...prRequest, per_page: 100 });
    const guarded = /^(?:\.github\/|gradle\/wrapper\/|gradlew(?:\.bat)?$)/;
    if (files.length >= 3000 || files.some((file) => guarded.test(file.filename) || guarded.test(file.previous_filename ?? ''))) {
      return core.notice('Changes to CI policy or the Gradle wrapper require owner review and manual merge.');
    }

    phase = 'read the verified candidate tree';
    const { data: checkedCommit } = await git.getCommit({ ...repo, commit_sha: head });
    if (!SHA.test(checkedCommit.tree?.sha ?? '')) return core.setFailed('GitHub did not return the candidate tree.');

    phase = 'revalidate PR, main and CI immediately before merging';
    const [{ data: latestPr }, { data: latestMain }, { data: latestRun }] = await Promise.all([
      pulls.get(prRequest), git.getRef(mainRequest), actions.getWorkflowRun(runRequest),
    ]);
    if (!eligiblePull(latestPr, repoId, head, base) || latestMain.object.sha !== base
        || !verifiedRun(latestRun, event, repoId, workflow.id, base)) {
      return core.notice('The PR, main, or the verified CI attempt changed before merge.');
    }

    phase = 'merge the verified pull request';
    const { data: result } = await pulls.merge({ ...prRequest, sha: head, merge_method: 'merge' });
    if (!result.merged || !SHA.test(result.sha ?? '')) {
      return core.setFailed('GitHub did not confirm the merge with a valid commit SHA.');
    }

    phase = 'verify the resulting merge commit';
    const { data: commit } = await git.getCommit({ ...repo, commit_sha: result.sha });
    if (commit.parents?.length !== 2 || commit.parents[0].sha !== base || commit.parents[1].sha !== head) {
      return core.setFailed('Main changed concurrently. The merge was recorded by GitHub, but publication was not dispatched.');
    }
    if (commit.tree?.sha !== checkedCommit.tree.sha) {
      return core.setFailed('The merge tree differs from the verified candidate. Publication was not dispatched.');
    }
    core.setOutput('merge-sha', result.sha);
    core.notice('Merged PR #' + number + ' at tested head ' + head + '.');
  } catch (error) {
    core.setFailed('Could not ' + phase + ' (HTTP ' + (Number.isInteger(error.status) ? error.status : 'unknown') + ').');
  }
}

module.exports = { dispatchValidation, mergeIfEligible, REQUIRED_JOBS };
