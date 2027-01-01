import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { main, selectProjects, stableVersion } from './publication.mjs';

const library = (name, version = '2026.11.5.0', dependencies = {}) =>
  ({ name, group: 'io.github.suppierk', artifact: `shoostr-${name}`, version, dependencies });
const http = library('http');
const core = library('core', http.version, { http: http.version });
const mcp = library('mcp', '2026.11.5.1', { core: core.version });

test('calendar versions reject malformed dates and counters', () => {
  assert.equal(stableVersion('2028.2.29.0'), '2028.2.29.0');
  assert.equal(stableVersion('2026.12.25.1'), '2026.12.25.1');

  for (const version of ['2026.2.29.0', '2027.01.1.0', '2026.0.1.0', '2026.13.1.0', '2026.11.05.0', '2026.11.5.01', '1.0.0', '2026.11.5.0\n']) {
    assert.throws(() => stableVersion(version));
  }
});

test('selects only stable unpublished libraries and preserves dependency order', async () => {
  assert.deepEqual(await selectProjects([http, core, mcp, library('test', '1-SNAPSHOT')],
    async project => project.name === 'http'), [core, mcp]);

  await assert.rejects(selectProjects([mcp, core, http], async () => false), /dependencies first/);
  await assert.rejects(selectProjects([http], async () => true), /No unpublished/);
});

test('an independent release requires its exact old dependency binary', async () => {
  const oldCore = '2026.11.3.0';
  const independent = library('mcp', mcp.version, { core: oldCore });
  const queried = [];
  const exists = async project => { queried.push(project); return project.name === 'core' && project.version === oldCore; };

  assert.deepEqual(await selectProjects([library('core', '1-SNAPSHOT'), independent], exists), [independent]);

  assert(queried.some(project => project.name === 'core' && project.version === oldCore));
  await assert.rejects(selectProjects([http, core, independent], async () => false), /Unpublished dependency/);
  await assert.rejects(selectProjects([library('mcp', mcp.version, { missing: oldCore })], exists), /Unknown dependency/);
});

for (const status of [429, 503]) {
  test(`Central lookups wait and try again after HTTP ${status}`, async t => {
    const waits = recordWaits(t);
    const fetch = mockCentral(t, [status, status, 404]);

    assert.deepEqual(await selectProjects([http]), [http]);
    assert.equal(fetch.mock.callCount(), 3);
    assert.deepEqual(waits, [15_000, 30_000]);
  });

  test(`a lasting HTTP ${status} fails instead of selecting an artifact for upload`, async t => {
    const waits = recordWaits(t);
    const fetch = mockCentral(t, [status]);

    await assert.rejects(selectProjects([http]), new RegExp(`HTTP ${status}`));
    assert.equal(fetch.mock.callCount(), 4);
    assert.deepEqual(waits, [15_000, 30_000, 60_000]);
  });
}

test('a version found after a retry is not selected for upload', async t => {
  recordWaits(t);
  mockCentral(t, [429, 200]);

  await assert.rejects(selectProjects([http]), /No unpublished/);
});

test('Central lookup errors that waiting cannot fix fail at once', async t => {
  const waits = recordWaits(t);
  const fetch = mockCentral(t, [403]);

  await assert.rejects(selectProjects([http]), /HTTP 403/);
  assert.equal(fetch.mock.callCount(), 1);
  assert.deepEqual(waits, []);
});

function recordWaits(t) {
  const waits = [];
  t.mock.method(globalThis, 'setTimeout', (resume, milliseconds) => {
    waits.push(milliseconds);
    queueMicrotask(resume);
  });

  return waits;
}

function mockCentral(t, statuses) {
  let lookup = 0;

  return t.mock.method(globalThis, 'fetch', async () =>
    new Response(null, { status: statuses[Math.min(lookup++, statuses.length - 1)] }));
}

test('a BOM release requires its pinned versions even when current library versions differ', async () => {
  const bom = library('bom', '2026.11.27.0', { core: core.version, http: http.version });
  const nextCore = library('core', '2026.11.25.0', { http: http.version });
  const published = project => [core, http].some(item => item.name === project.name && item.version === project.version);

  assert.deepEqual(await selectProjects([http, nextCore, bom], async project => published(project)), [nextCore, bom]);
  await assert.rejects(selectProjects([http, nextCore, bom], async project => project.name === 'http'),
    /Unpublished dependency: core:2026.11.5.0/);
});

test('stages binaries in order and delegates the selected batch to one plugin invocation', async t => {
  const directory = mkdtempSync(join(tmpdir(), 'shoostr-publication-'));
  const previous = process.cwd();
  t.after(() => { process.chdir(previous); rmSync(directory, { recursive: true, force: true }); });
  process.chdir(directory);
  const calls = [];
  const execute = args => recordPublicationStage(calls, args);
  await main('stage', execute, async () => false);

  assert.deepEqual(JSON.parse(readFileSync('build/publication/selected.json')), [http, core, mcp]);
  assert.deepEqual(calls.slice(1).map(args => args.at(-1)),
    [http, core, mcp].map(project => `:${project.name}:publishMavenJavaPublicationToReleaseVerificationRepository`));

  await main('publish', execute);

  assert.deepEqual(calls.at(-1), ['-PpublicationBinaries=true', '-PpublicationModules=http,core,mcp',
    '-PcentralRelease=true', ':http:publishAndReleaseToMavenCentral', ':core:publishAndReleaseToMavenCentral', ':mcp:publishAndReleaseToMavenCentral']);

  await assert.rejects(main('unknown', execute), /Expected stage or publish/);
});

function recordPublicationStage(calls, args) {
    calls.push(args);
    if (args[0] === 'publicationProjects') {
      mkdirSync('build/publication', { recursive: true });
      writeFileSync('build/publication/projects.json', JSON.stringify([http, core, mcp]));
    }

}
