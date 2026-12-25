import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import process from 'node:process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { changedFiles, selectJobs } from './changes.mjs';

const everything = { validation: true, documentation: true };
const siteOnly = { validation: false, documentation: true };
const nothing = { validation: false, documentation: false };

for (const [label, files, jobs] of [
  ['the root README', ['README.md'], nothing],
  ['maintainer guides', ['CONTRIBUTING.md', 'SECURITY.md', '.github/pull_request_template.md'], nothing],
  ['module and example READMEs', ['site/README.md', 'examples/10-streaming/sse/README.md'], nothing],
  ['no files', [], nothing],
  ['a site guide', ['site/src/content/docs/start/api.mdx'], siteOnly],
  ['site Markdown content', ['site/src/content/docs/start/api.md'], siteOnly],
  ['site dependencies', ['site/package-lock.json', 'README.md'], siteOnly],
  ['library code', ['core/src/main/java/Request.java'], everything],
  ['a Markdown test resource', ['core/src/test/resources/page.md'], everything],
  ['an example', ['examples/01-hello/src/main/java/Hello.java'], everything],
  ['the build', ['gradle.properties'], everything],
  ['the workflow', ['.github/workflows/ci.yml'], everything],
  ['a new top-level folder', ['new-module/build.gradle'], everything],
  ['a README beside code', ['README.md', 'http/build.gradle'], everything],
  ['a similar folder name', ['site-tools/run.mjs'], everything],
  ['unknown changes', undefined, everything],
]) {
  test(`job selection follows ${label}`, () => assert.deepEqual(selectJobs(files), jobs));
}

test('a pull request reports its own changes, including both names of a moved file', t => {
  const repository = fixture(t);
  const base = repository.commit('code.txt', 'old');
  repository.git('checkout', '-qb', 'feature');
  repository.git('mv', 'code.txt', 'moved.txt');
  const head = repository.commit('README.md', 'text');
  repository.git('checkout', '-q', 'main');
  const advanced = repository.commit('unrelated.txt', 'main only');

  assert.deepEqual(changedFiles(repository.pullRequest(base, head), repository.directory),
    ['README.md', 'code.txt', 'moved.txt']);
  assert.deepEqual(changedFiles(repository.pullRequest(advanced, head), repository.directory),
    ['README.md', 'code.txt', 'moved.txt']);
});

test('a pull request with unusable revisions fails instead of skipping jobs', t => {
  const repository = fixture(t);
  const head = repository.commit('README.md', 'text');

  assert.throws(() => changedFiles(repository.pullRequest('main', head), repository.directory), /Invalid PR revisions/);
  assert.throws(() => changedFiles(repository.pullRequest('a'.repeat(40), head), repository.directory));
});

test('a pull request into another branch runs everything', t => {
  const repository = fixture(t);
  const base = repository.commit('code.txt', 'unmerged');
  const head = repository.commit('README.md', 'text');

  assert.equal(changedFiles(repository.pullRequest(base, head, 'feature'), repository.directory), undefined);
});

test('a main push includes every change since the last revision that passed', t => {
  const repository = fixture(t);
  const passed = repository.commit('code.txt', 'passed');
  repository.commit('code.txt', 'failed');
  const head = repository.commit('README.md', 'text');

  assert.deepEqual(changedFiles(push(head, passed), repository.directory), ['README.md', 'code.txt']);
});

test('a main push runs everything without an earlier revision that passed', t => {
  const repository = fixture(t);
  const failed = repository.commit('code.txt', 'failed');
  const fixed = repository.commit('code.txt', 'fixed');

  for (const passed of [undefined, '', 'main', 'a'.repeat(40), fixed]) {
    assert.equal(changedFiles(push(failed, passed), repository.directory), undefined, String(passed));
  }
});

test('a manual run checks everything', () => {
  assert.equal(changedFiles({ GITHUB_EVENT_NAME: 'workflow_dispatch' }), undefined);
});

test('the command writes job outputs and builds the site for every main push', t => {
  const repository = fixture(t);
  const passed = repository.commit('code.txt', 'passed');
  const head = repository.commit('README.md', 'text');

  assert.equal(repository.select(repository.pullRequest(passed, head)), 'validation=false\ndocumentation=false\n');
  assert.equal(repository.select(push(head, passed)), 'validation=false\ndocumentation=true\n');
  assert.equal(repository.select(push(head, '')), 'validation=true\ndocumentation=true\n');
});

function push(head, passed) {
  return { GITHUB_EVENT_NAME: 'push', GITHUB_SHA: head, LAST_PASSED_REVISION: passed };
}

function fixture(t) {
  const directory = mkdtempSync(join(tmpdir(), 'shoostr-changes-'));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  const git = (...command) => execFileSync('git', [
    '-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', '-c', 'commit.gpgsign=false',
    '-c', 'core.autocrlf=false', ...command,
  ], { cwd: directory, encoding: 'utf8' }).trim();
  git('init', '-q', '-b', 'main');

  return {
    directory,
    git,
    commit(file, contents) {
      writeFileSync(join(directory, file), contents);
      git('add', '-A');
      git('commit', '-qm', file);
      return git('rev-parse', 'HEAD');
    },
    pullRequest(base, head, target = 'main') {
      const event = join(directory, '.git', 'event.json');
      writeFileSync(event, JSON.stringify({ pull_request: { base: { ref: target, sha: base }, head: { sha: head } } }));
      return { GITHUB_EVENT_NAME: 'pull_request', GITHUB_EVENT_PATH: event };
    },
    select(environment) {
      const result = spawnSync(process.execPath, [fileURLToPath(new URL('changes.mjs', import.meta.url))], {
        cwd: directory, encoding: 'utf8', env: { ...process.env, ...environment },
      });
      assert.equal(result.status, 0, result.stderr);
      return result.stdout;
    },
  };
}
