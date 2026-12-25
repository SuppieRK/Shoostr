import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import test from 'node:test';

const readme = readFileSync('README.md', 'utf8');

test('README application matches the tested hello example', () => {
  const [, shown] = /```java\r?\n([\s\S]*?)```/.exec(readme);
  const example = readFileSync(
    'examples/01-hello/src/main/java/io/github/suppierk/shoostr/example/hello/HelloExample.java', 'utf8');

  assert.deepEqual(statements(shown), statements(example));
});

test('README links lead to existing guides and repository files', () => {
  const links = [...readme.matchAll(/\]\(([^)\s]+)\)/g)].map(([, link]) => link);
  const site = 'https://suppierk.github.io/Shoostr/';

  const guides = links.filter(link => link.startsWith(site)).map(link => link.slice(site.length).replace(/\/$/, ''));
  const files = links.filter(link => !link.startsWith('https://'));

  assert(guides.length > 0 && files.length > 0);
  for (const guide of guides) assert.ok(existsSync(`site/src/content/docs/${guide || 'index'}.mdx`), guide);
  for (const file of files) assert.ok(existsSync(file), file);
});

// The example explains each step in comments; the README shows the same code without them.
function statements(source) {
  return source.replace(/\/\*[\s\S]*?\*\//g, '').split('\n')
    .map(line => line.trim())
    .filter(line => line && !line.startsWith('//') && !line.startsWith('package '));
}
