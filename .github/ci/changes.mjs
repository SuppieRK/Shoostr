import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import process from 'node:process';
import { pathToFileURL } from 'node:url';

const revision = /^[a-f0-9]{40}$/;
// A fixed location keeps other programs on the search path from answering for Git.
const gitProgram = process.platform === 'win32' ? 'C:/Program Files/Git/cmd/git.exe' : '/usr/bin/git';

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const jobs = selectJobs(changedFiles(process.env));
  // A main run that a newer commit supersedes leaves the site to the newer run, so each one builds it.
  if (process.env.GITHUB_EVENT_NAME !== 'pull_request') jobs.documentation = true;
  for (const [job, run] of Object.entries(jobs)) console.log(`${job}=${run}`);
}

/** Returns undefined when the changes are unknown and every job must run. */
export function changedFiles(environment, directory = '.') {
  if (environment.GITHUB_EVENT_NAME === 'pull_request') {
    const { base, head } = JSON.parse(readFileSync(environment.GITHUB_EVENT_PATH, 'utf8')).pull_request;
    assert(revision.test(base.sha) && revision.test(head.sha), 'Invalid PR revisions');
    // Changing the target to main later starts no new run, so the result must already cover main.
    if (base.ref !== 'main') return undefined;
    return difference(base.sha, head.sha, directory);
  }

  // Comparing with the last main revision that passed keeps earlier failures from being skipped.
  const { GITHUB_EVENT_NAME: event, GITHUB_SHA: head, LAST_PASSED_REVISION: passed } = environment;
  if (event !== 'push' || !revision.test(passed) || !revision.test(head)) return undefined;
  if (git(directory, 'merge-base', '--is-ancestor', passed, head).status !== 0) return undefined;
  return difference(passed, head, directory);
}

/** Unknown files run every job. */
export function selectJobs(files) {
  const built = files?.filter(affectsBuild);
  return {
    validation: built?.some(file => !file.startsWith('site/')) ?? true,
    documentation: built ? built.length > 0 : true,
  };
}

/** Markdown outside source folders is only for people who read the repository. */
export function affectsBuild(file) {
  return !file.endsWith('.md') || /(^|\/)src\//.test(file);
}

function difference(base, head, directory) {
  const changed = git(directory, 'diff', '--name-only', '--no-renames', '-z', `${base}...${head}`);
  assert.equal(changed.status, 0, changed.stderr || 'Cannot determine changed files');
  return changed.stdout.split('\0').filter(Boolean);
}

function git(directory, ...command) {
  return spawnSync(gitProgram, command, { cwd: directory, encoding: 'utf8' });
}
