import assert from 'node:assert/strict';
import {readFile, rm, writeFile} from 'node:fs/promises';
import {parseFrontmatter} from '@astrojs/markdown-remark';
import starlightLlmsTxt from 'starlight-llms-txt';
import {loadDependencyVersions} from './dependency-versions.mjs';
import {routeExample} from './src/homepage-example.mjs';

const separator = '\n\n<!-- shoostr-guide -->\n\n';
const decimal = new Intl.NumberFormat('en-US');

export function agentDocs(sidebar, siteRoot, description) {
    const [overview, start, ...topics] = sidebar;
    const [installation, ...startItems] = start.items;
    const groups = [{label: start.label, items: [installation, overview, ...startItems]}, ...topics];
    const slugs = groups.flatMap(group => group.items.map(item => item.slug || 'index'));
    assert.equal(new Set(slugs).size, slugs.length, 'The agent index needs unique guide slugs');

    return {
        plugin: starlightLlmsTxt({
            promote: slugs,
            pageSeparator: separator,
            customSelectors: {all: ['.sl-anchor-link']},
        }),
        integration: {
            name: 'shoostr-agent-docs',
            hooks: {'astro:build:done': ({dir}) => publish(dir, siteRoot, description, groups, slugs)},
        },
    };
}

async function publish(dir, siteRoot, description, groups, slugs) {
    const guides = await Promise.all(slugs.map(slug => guideMetadata(siteRoot, slug)));
    const indexURL = new URL('llms.txt', siteRoot);
    const fullFile = new URL('llms-full.txt', dir);
    const pages = guidePages(await readFile(fullFile, 'utf8'), guides, indexURL);
    const fullText = pages.join('\n\n') + '\n';
    const {libraries} = await loadDependencyVersions();

    await Promise.all([
        ...guides.map(({path}, i) => writeFile(new URL(path, dir), pages[i] + '\n')),
        writeFile(fullFile, fullText),
        writeFile(new URL('llms.txt', dir), indexText(siteRoot, description, libraries, groups, guides, fullText)),
        // The plugin always writes this file. It is almost as long as the full one and loses tables and headings.
        rm(new URL('llms-small.txt', dir)),
    ]);
}

async function guideMetadata(siteRoot, slug) {
    const source = new URL(`./src/content/docs/${slug}.mdx`, import.meta.url);
    const {frontmatter} = parseFrontmatter(await readFile(source, 'utf8'));
    const {title, description, hero} = frontmatter;
    assert(title && description, `Missing title or description in ${slug}.mdx`);

    const url = new URL(slug === 'index' ? './' : `${slug}/`, siteRoot);
    const markdownURL = new URL('index.md', url);
    const path = markdownURL.href.slice(siteRoot.href.length);
    return {slug, title, description, url, markdownURL, path, heading: `# ${hero?.title || title}`};
}

function guidePages(exportText, guides, indexURL) {
    const [preamble, ...pages] = exportText.trimEnd().split(separator);
    assert.match(preamble, /^<SYSTEM>[^\n]*<\/SYSTEM>$/, 'Unexpected Starlight export preamble');
    assert.equal(pages.length, guides.length, 'The Starlight export and sidebar must cover the same guides');
    const markdownURLs = new Map(guides.map(({url, markdownURL}) => [url.href, markdownURL]));

    return guides.map(({slug, heading, url}, i) => {
        const [actualHeading, introduction, ...body] = absoluteLinks(pages[i], url, markdownURLs).split('\n\n');
        assert.equal(actualHeading, heading, `Unexpected export heading for ${slug}`);

        const content = [heading, `Source: ${url}`, `The [documentation index](${indexURL}) lists every guide.`, introduction];
        if (slug === 'index') content.push(`\`\`\`java\n${routeExample}\n\`\`\``);
        return [...content, ...body].join('\n\n');
    });
}

// Agents resolve links against the Markdown file, paste it elsewhere or read it from disk, so relative links break.
function absoluteLinks(markdown, pageURL, markdownURLs) {
    // The first two alternatives consume code, which can contain text that looks like a link.
    return markdown.replaceAll(/^```[^]*?^```|`[^`\n]+`|\]\(((?:\\.|[^\\()\s])+)/gm, (match, target) => {
        if (!target) return match;

        const url = new URL(target.replaceAll(/\\([()])/g, '$1'), pageURL);
        const {hash} = url;
        url.hash = '';
        const destination = (markdownURLs.get(url.href) ?? url).href + hash;
        return `](${destination.replaceAll(/[()]/g, '\\$&')}`;
    });
}

function indexText(siteRoot, description, versions, groups, guides, full) {
    const bySlug = new Map(guides.map(guide => [guide.slug, guide]));

    return [
        '# Shoostr',
        `> ${description}`,
        `Base URL: ${siteRoot}`,
        'Guide links lead to Markdown. Each task guide includes complete example and test classes.',
        keyFacts(versions),
        ...groups.map(group => indexSection(group, bySlug)),
        '## Complete documentation',
        `- [All guides in one file](llms-full.txt): ${byteCount(full)}. Many fetch tools cut off a file this long, so prefer single guides.`,
    ].join('\n\n') + '\n';
}

// The linked guides own these rules. Update a fact when its guide changes.
function keyFacts({core, test}) {
    return [
        '### Key facts',
        '',
        `- Shoostr needs Java 21 or later. Use \`io.github.suppierk:shoostr-core:${core}\` to serve HTTP and \`io.github.suppierk:shoostr-test:${test}\` in test scope. The [installation guide](start/libraries/index.md) lists the other libraries and the BOM.`,
        '- The public API is stable, and new releases continue to support it. Start with your [first HTTP request](start/first-request/index.md).',
        '- Register handlers through the [fluent Java API](index.md). There are no framework annotations.',
        '- Configure the application and register routes before `start()`. [Successful route compilation](lifecycle/shutdown/index.md) closes registration.',
        '- An ordinary `GET` route handles only `GET`. [Register `HEAD` and `OPTIONS` explicitly](routing/methods/index.md) where you need them.',
        '- Supply a thread-safe [`Codec`](json/codec/index.md) before you register typed JSON routes.',
        '- Use `Request` and `Response` only during request handling, on the [thread that currently owns them](lifecycle/executors/index.md).',
        '- [Close every application](lifecycle/shutdown/index.md) you create, even if you never start it. Closing `TestServer` closes the application it owns.',
        '- Check types, signatures and exceptions in the [Javadocs](start/api/index.md).',
    ].join('\n');
}

function indexSection({label, items}, bySlug) {
    const links = items.map(({slug}) => {
        const {title, path, description} = bySlug.get(slug || 'index');
        return `- [${title}](${path}): ${description}`;
    });
    return `## ${label}\n\n${links.join('\n')}`;
}

function byteCount(text) {
    return `${decimal.format(Buffer.byteLength(text))} bytes`;
}
