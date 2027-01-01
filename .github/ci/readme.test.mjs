import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import test from 'node:test';

const languages = [
  ['README.md', 'English', ''],
  ['README.zh-CN.md', '简体中文', 'zh-cn/'],
  ['README.ja.md', '日本語', 'ja/'],
  ['README.ko.md', '한국어', 'ko/'],
  ['README.ru.md', 'Русский', 'ru/'],
  ['README.es.md', 'Español', 'es/'],
  ['README.de.md', 'Deutsch', 'de/'],
  ['README.fr.md', 'Français', 'fr/'],
];
const site = 'https://suppierk.github.io/Shoostr/';
const english = readFileSync('README.md', 'utf8');
const example = readFileSync(
  'examples/01-hello/src/main/java/io/github/suppierk/shoostr/example/hello/HelloExample.java', 'utf8');

for (const [file, , prefix] of languages) {
  const readme = readFileSync(file, 'utf8');

  test(`${file} links to every README using native language names`, () => {
    for (const [target, name] of languages) {
      assert.ok(readme.includes(`[${name}](${target})`), target);
    }
  });

  test(`${file} preserves inline code and matches the tested hello example`, () => {
    const inline = /`[^`\r\n]+`/g;
    assert.deepEqual(readme.match(inline)?.sort(), english.match(inline)?.sort());
    const [, shown] = /```java\r?\n([\s\S]*?)```/.exec(readme);
    assert.deepEqual(statements(shown), statements(example));
  });

  test(`${file} preserves links and points to existing guides in its language`, () => {
    const base = site + prefix;
    const links = destinations(readme);
    const expected = destinations(english).map(link => link.replace(site, base));
    assert.deepEqual(links.sort(), expected.sort());

    const guides = links.filter(link => link.startsWith(base));
    assert.ok(guides.length > 0);
    for (const link of guides) {
      const guide = link.slice(base.length).replace(/\/$/, '') || 'index';
      assert.ok(existsSync(`site/src/content/docs/${prefix}${guide}.mdx`), link);
    }
    for (const link of links.filter(link => !/^https?:\/\//.test(link))) assert.ok(existsSync(link), link);
  });
}

function destinations(markdown) {
  return [...markdown.matchAll(/\]\(([^)\s]+)\)|<(https?:\/\/[^>\s]+)>/g)].map(([, link, url]) => link ?? url);
}

// The example explains each step in comments; the README shows the same code without them.
function statements(source) {
  return source.replace(/\/\*[\s\S]*?\*\//g, '').split('\n')
    .map(line => line.trim())
    .filter(line => line && !line.startsWith('//') && !line.startsWith('package '));
}
