import {expect, test} from '@playwright/test';
import {readdir, readFile, stat} from 'node:fs/promises';
import {join, sep} from 'node:path';
import process from 'node:process';
import {fileURLToPath} from 'node:url';
import {parseFrontmatter} from '@astrojs/markdown-remark';
import sidebar from '../sidebar.mjs';
import {translationReport} from '../src/translation-report.mjs';

const output = fileURLToPath(new URL('../dist/', import.meta.url));
const basePath = process.env.BASE_PATH || '/';
const published = new URL(basePath, process.env.SITE_URL || 'https://suppierk.github.io');
const languages = {
    'zh-CN': '简体中文', ja: '日本語', ko: '한국어', ru: 'Русский',
    es: 'Español', de: 'Deutsch', fr: 'Français',
};

const localizedControls = {
    'zh-CN': {copy: '复制到剪贴板', section: title => `标题为“${title}”的章节`},
    ja: {copy: 'クリップボードにコピー', section: title => `「${title}」セクション`},
    ko: {copy: '클립보드로 복사', section: title => `섹션 제목: “${title}”`},
    ru: {copy: 'Копировать', section: title => `Заголовок раздела «${title}»`},
    es: {copy: 'Copiar al portapapeles', section: title => `Sección titulada «${title}»`},
    de: {copy: 'In Zwischenablage kopieren', section: title => `Abschnitt betitelt „${title}“`},
    fr: {copy: 'Copier dans le presse-papiers', section: title => `Section intitulée « ${title} »`},
};

test.beforeEach(async ({page}) => {
    await page.route('https://static.cloudflareinsights.com/beacon.min.js', route =>
        route.fulfill({contentType: 'text/javascript', body: ''}));
});

test('published pages keep their links and assets inside the hosting path', async ({page}) => {
    test.setTimeout(120_000);
    const files = await readdir(output, {recursive: true});
    const pages = files.filter(file => file.endsWith('.html') && !file.startsWith(`javadoc${sep}`));

    expect(pages.length).toBeGreaterThan(1);
    expect(files).toContain('404.html');
    expect(files).toContain(join('pagefind', 'pagefind.js'));
    expect(files).toContain('sitemap-index.xml');

    const destinations = new Set();
    const anchors = new Map();
    const fragments = [];
    for (const file of pages) {
        const html = await readFile(join(output, file), 'utf8');
        const {references, ids} = await page.evaluate(source => {
            const document = new DOMParser().parseFromString(source, 'text/html');
            // Canonical metadata can name the logical 404 route; Pages serves 404.html instead.
            const references = [...document.querySelectorAll('[href]:not([rel="canonical"]), [src]')].flatMap(element =>
                ['href', 'src'].map(attribute => element.getAttribute(attribute)).filter(Boolean));
            return {references, ids: [...document.querySelectorAll('[id]')].map(element => element.id)};
        }, html);
        const pageURL = new URL(file.replaceAll('\\', '/'), published);
        anchors.set(pageURL.pathname.replace(/index\.html$/, ''), new Set(ids));
        for (const reference of references) {
            const url = new URL(reference, pageURL);
            if (url.origin !== published.origin) continue;

            if (url.hash && url.pathname.endsWith('/')) fragments.push({file, url});
            if (destinations.has(url.pathname)) continue;
            destinations.add(url.pathname);
            expect(url.pathname.startsWith(basePath), `${file}: ${reference}`).toBe(true);

            const path = join(output, decodeURIComponent(url.pathname.slice(basePath.length)));
            const destination = url.pathname.endsWith('/') ? join(path, 'index.html') : path;

            expect((await stat(destination)).isFile(), `${file}: ${reference}`).toBe(true);
        }
    }
    for (const {file, url} of fragments) {
        expect(anchors.get(url.pathname), `${file}: ${url}`).toContain(decodeURIComponent(url.hash.slice(1)));
    }
});

test('every language has the same guides and uses the same Java examples, tests and commands', async () => {
    const source = new URL('../src/content/docs/', import.meta.url);
    const guides = await guideSlugs();
    const imports = text => [...text.matchAll(/from ['"](?:\.\.\/)+(examples\/[^'"]+\?raw)['"]/g)]
        .map(match => match[1]).sort();
    const commands = text => [...text.matchAll(/<Code code="([^"]+)" lang="sh" \/>/g)].map(match => match[1]);
    for (const tag of Object.keys(languages)) {
        const directory = new URL(`${tag.toLowerCase()}/`, source);
        const translated = await readdir(directory, {recursive: true});
        expect(translated.filter(file => file.endsWith('.mdx')).map(file => file.replaceAll(sep, '/')).sort())
            .toEqual(guides.map(slug => `${slug}.mdx`).sort());
        for (const slug of guides) {
            const name = `${slug}.mdx`;
            const original = await readFile(new URL(name, source), 'utf8');
            const localized = await readFile(new URL(name, directory), 'utf8');
            expect(imports(localized), `${tag}/${name}`).toEqual(imports(original));
            expect(commands(localized), `${tag}/${name}`).toEqual(commands(original));
            const code = /`[^`]+`/g;
            expect(localized.match(code)?.sort(), `${tag}/${name}`).toEqual(original.match(code)?.sort());
        }
    }
});

test('switching languages keeps the guide and opens a translation report for that page', async ({page}) => {
    const guide = 'start/first-request/';
    const issue = 'https://github.com/SuppieRK/Shoostr/issues/new';
    const report = page.locator(`footer a[href^="${issue}"]`);
    await page.goto(guide);
    await expect(report).toHaveCount(0);
    for (const [tag, label] of Object.entries(languages)) {
        const path = `${tag.toLowerCase()}/${guide}`;
        await page.locator('starlight-lang-select select:visible').selectOption({label});
        await expect(page).toHaveURL(url => url.pathname === basePath + path);
        await expect(page.locator('html')).toHaveAttribute('lang', tag);
        await expect(page.locator('main')).toHaveAttribute('lang', tag);
        const {copy, section} = localizedControls[tag];
        const content = page.locator('main .sl-markdown-content');
        await expect(content.getByRole('button', {name: copy, exact: true})).toHaveCount(3);
        const headings = content.locator('.sl-heading-wrapper');
        await expect(headings).toHaveCount(4);
        for (const heading of await headings.all()) {
            const title = await heading.getByRole('heading').innerText();
            await expect(heading.getByRole('link')).toHaveAccessibleName(section(title));
        }
        await expect(page.locator('link[type="text/markdown"]')).toHaveCount(0);
        await expect(report).toBeVisible();
        const strings = JSON.parse(await readFile(new URL(`../src/content/i18n/${tag}.json`, import.meta.url), 'utf8'));
        await expect(report).toHaveAccessibleName(strings['shoostr.reportTranslation']);
        const url = new URL(await report.getAttribute('href'));
        expect(url.origin + url.pathname).toBe(issue);
        expect(Object.fromEntries(url.searchParams)).toEqual({
            template: 'translation.yml',
            title: `[Translation: ${tag}] ${await page.locator('h1').innerText()}`,
            page: new URL(path, published).href,
            language: tag,
        });
    }
    await page.locator('starlight-lang-select select:visible').selectOption({label: 'English'});
    await expect(page).toHaveURL(url => url.pathname === basePath + guide);
    await expect(report).toHaveCount(0);
});

test('translation reports omit English fallback pages and missing pages', () => {
    const route = {entry: {id: 'index'}, entryMeta: {lang: 'fr'}, isFallback: true};
    const locals = {starlightRoute: route};
    expect(translationReport({locals}, 'en')).toBeUndefined();
    route.isFallback = false;
    route.entry.id = '404';
    expect(translationReport({locals}, 'en')).toBeUndefined();
});

test('readers can find dependencies and Javadocs from the documentation build', async ({page, request}) => {
    await page.goto('./');
    const main = page.locator('main');
    const beforeStarting = main.getByRole('region', {name: 'Before you start'});
    const install = beforeStarting.getByRole('link', {name: 'Install Shoostr with Maven or Gradle', exact: true});
    await expect(install).toBeVisible();
    await expect(beforeStarting.getByRole('link', {name: /Java API reference|GitHub|Maven Central/})).toHaveCount(0);
    await install.click();
    await main.getByRole('link', {name: 'The Java API reference', exact: true}).click();
    await expect(page.getByRole('heading', {level: 1})).toHaveText('Look up the Java API');

    const moduleLinks = await main.getByRole('table').last().getByRole('link').all();
    expect(moduleLinks).toHaveLength(8);
    for (const link of moduleLinks) {
        const index = await request.get(await link.getAttribute('href'));
        expect(index.ok()).toBe(true);
    }
    const integrationTypes = [
        'Pac4j', 'MicrometerMetrics', 'OpenTelemetryTracing', 'OpenApi', 'OpenApiOperation',
        'Mcp', 'McpHttpSecurity', 'McpIdentity', 'McpSessionLimits',
    ];
    for (const type of integrationTypes) {
        const link = main.getByRole('link', {name: type, exact: true});
        const javadoc = await request.get(await link.getAttribute('href'));
        expect(javadoc.ok(), `Javadoc for ${type}`).toBe(true);
        expect(await javadoc.text()).toMatch(new RegExp(`<h1 title="[^"]+ ${type}"`));
    }
    await main.getByRole('link', {name: 'Shoostr', exact: true}).click();
    await expect(page.getByRole('heading', {level: 1})).toHaveText('Class Shoostr');
});

test('the agent index states key facts and links every guide to its Markdown', async ({request}) => {
    const agentIndex = await request.get('llms.txt');
    expect(agentIndex.ok()).toBe(true);
    const index = await agentIndex.text();
    const [introduction, ...sections] = index.split('\n## ');
    expect(introduction).toContain('> Shoostr is a Java 21 web framework on Jetty for HTTP APIs.');
    expect(introduction).toContain(`\n\nBase URL: ${published}\n\n`);
    for (const module of ['core', 'test']) {
        expect(introduction).toContain(`\`io.github.suppierk:shoostr-${module}:${await expectedVersion(module)}\``);
    }
    expect(introduction).toContain('The public API is stable');
    await expectPublishedLinks(introduction, published);

    // One fetch tool cut a longer index to 14,321 characters, which hid the guides listed last.
    expect(index.length).toBeLessThan(14_321);

    const guides = await guideSlugs();
    const entries = index.split('\n').filter(line => line.includes('/index.md): ') || line.includes('(index.md): '));
    expect(entries).toHaveLength(guides.length);
    expect(entries[0]).toContain('(start/libraries/index.md)');
    expect(entries[1]).toContain('(index.md)');
    for (const slug of guides) {
        const {title, description} = await guideMetadata(slug);
        const topic = sidebar.find(group => group.items?.some(item => item.slug === slug))?.label ?? 'Start here';
        const section = sections.find(section => section.startsWith(`${topic}\n`));
        expect(section).toContain(`- [${title}](${markdownPath(slug)}): ${description}`);
    }
});

test('every guide has a Markdown copy beside it whose links work from any location', async ({request}) => {
    const complete = await request.get('llms-full.txt');
    expect(complete.ok()).toBe(true);
    const full = await complete.text();
    const guides = await guideSlugs();
    const sources = full.split('\n').filter(line => line.startsWith('Source: '));
    expect(sources).toHaveLength(guides.length);
    expect(sources.slice(0, 2)).toEqual([`Source: ${new URL('start/libraries/', published)}`, `Source: ${published}`]);

    for (const slug of guides) {
        const markdown = await readFile(join(output, markdownPath(slug)), 'utf8');
        const [, source, pointer] = markdown.split('\n\n');
        expect(source).toBe(`Source: ${guideURL(slug)}`);
        expect(pointer, slug).toContain(`(${new URL('llms.txt', published)})`);
        expect(markdown).not.toContain('[Section titled');
        expect(full).toContain(markdown.trimEnd());
        await expectPublishedLinks(markdown);
    }

    const installation = await readFile(join(output, markdownPath('start/libraries')), 'utf8');
    expect(installation).toContain(`(${new URL('start/libraries/index.md#bill-of-materials', published)})`);
    expect(installation).toContain(`(${new URL('start/first-request/index.md#test', published)})`);

    const files = await readdir(output);
    expect(files).not.toContain('llms-small.txt');
    expect(files).not.toContain('llms');

    const home = await request.get('index.md');
    expect(home.ok()).toBe(true);
    const homeMarkdown = await home.text();
    expect(homeMarkdown).toContain('# Your HTTP API, written in plain Java.');
    expect(homeMarkdown).toContain('## Before you start');
    expect(homeMarkdown).toContain('.get("/hello", (req, res) -> res.text("Hi!"))');
    expect(homeMarkdown).toContain('.sse("/ticks", (req, res) -> {');

    const firstRequest = await request.get('start/first-request/index.md');
    expect(firstRequest.ok()).toBe(true);
    const text = (await firstRequest.text()).replaceAll('\r\n', '\n').replaceAll(/[ \t]+$/gm, '');
    for (const [scope, name] of [['main', 'HelloExample'], ['test', 'HelloExampleTest']]) {
        const source = await readFile(new URL(
            `../../examples/01-hello/src/${scope}/java/io/github/suppierk/shoostr/example/hello/${name}.java`,
            import.meta.url), 'utf8');
        expect(text).toContain(source.replaceAll('\r\n', '\n').replaceAll(/[ \t]+$/gm, '').trimEnd());
    }
});

test('pages lead agents to their Markdown copy and the agent index', async ({page}) => {
    const index = new URL('llms.txt', published).href;
    for (const slug of ['index', 'start/first-request', 'mcp/interactions']) {
        const markdown = new URL(markdownPath(slug), published).href;
        await page.goto(slug === 'index' ? './' : `${slug}/`);
        await expect(page.locator('head link[rel="alternate"][type="text/markdown"]')).toHaveAttribute('href', markdown);
        await expect(page.locator('head link[rel="describedby"]')).toHaveAttribute('href', index);
        const main = page.locator('main');
        for (const [name, destination] of [['Markdown', markdown], ['llms.txt', index]]) {
            const href = await main.getByRole('link', {name, exact: true}).getAttribute('href');
            expect(new URL(href, guideURL(slug)).href).toBe(destination);
        }
    }

    await page.goto('404.html');
    await expect(page.locator('link[type="text/markdown"]')).toHaveCount(0);
    await expect(page.locator('main').getByRole('link', {name: 'Markdown', exact: true})).toHaveCount(0);
});

async function guideSlugs() {
    const files = await readdir(new URL('../src/content/docs/', import.meta.url), {recursive: true});
    const locales = Object.keys(languages).map(tag => tag.toLowerCase());
    return files.filter(file => file.endsWith('.mdx') && !locales.includes(file.split(sep)[0]))
        .map(file => file.slice(0, -4).replaceAll(sep, '/'));
}

async function guideMetadata(slug) {
    const source = new URL(`../src/content/docs/${slug}.mdx`, import.meta.url);
    return parseFrontmatter(await readFile(source, 'utf8')).frontmatter;
}

function guideURL(slug) {
    return new URL(slug === 'index' ? './' : `${slug}/`, published).href;
}

function markdownPath(slug) {
    return slug === 'index' ? 'index.md' : `${slug}/index.md`;
}

async function expectPublishedLinks(markdown, baseURL) {
    const prose = markdown.replaceAll(/^```[\s\S]*?^```/gm, '');
    for (const [, target] of prose.matchAll(/\]\(((?:\\.|[^\\()\s])+)/g)) {
        // Without a base URL, parsing fails unless the link is absolute.
        const url = new URL(target.replaceAll(/\\([()])/g, '$1'), baseURL);
        if (url.origin !== published.origin) continue;

        expect(url.pathname.startsWith(basePath), target).toBe(true);
        const path = decodeURIComponent(url.pathname.slice(basePath.length));
        expect((await stat(join(output, path))).isFile(), target).toBe(true);
        expect(path.startsWith('javadoc/') || path.endsWith('.md') || path === 'llms.txt', target).toBe(true);
        if (path.endsWith('.md') && url.hash) {
            const page = await readFile(join(output, path.replace(/\.md$/, '.html')), 'utf8');
            expect(page, target).toContain(`id="${decodeURIComponent(url.hash.slice(1))}"`);
        }
    }
}

test('installation, Javadocs and Markdown use the versions declared in Gradle', async ({page, request}) => {
    await page.goto('start/libraries/');
    const main = page.locator('main');
    await expect(main.getByRole('columnheader', {name: 'Version', exact: true})).toHaveCount(1);
    const modules = ['core', 'http', 'test', 'pac4j', 'micrometer', 'opentelemetry', 'openapi', 'mcp'];
    const versions = new Map(await Promise.all([...modules, 'bom'].map(async module =>
        [module, await expectedVersion(module)])));
    for (const module of modules) {
        const cells = libraryRow(page, module).getByRole('cell');
        await expect.soft(cells.nth(1), `Gradle version for shoostr-${module}`).toHaveText(versions.get(module));
    }

    const lines = await main.locator('.ec-line .code').allTextContents();
    const code = lines.map(line => line.trim()).join('\n');
    const markdown = await request.get('start/libraries/index.md');
    expect(markdown.ok()).toBe(true);
    const installation = await markdown.text();
    for (const module of ['core', 'test', 'bom']) {
        const version = versions.get(module);
        const coordinate = `io.github.suppierk:shoostr-${module}:${version}`;
        expect.soft(code).toContain(`<artifactId>shoostr-${module}</artifactId>\n<version>${version}</version>`);
        expect.soft(code).toContain(`"${coordinate}"`);
        expect.soft(code).toContain(`'${coordinate}'`);
        expect.soft(installation).toContain(coordinate);
    }
    await expect(main.getByRole('heading', {name: 'Import the BOM with Gradle (Kotlin DSL)', exact: true})).toBeVisible();
    expect.soft(code).toContain(`implementation(platform("io.github.suppierk:shoostr-bom:${versions.get('bom')}"))`);
    await expect(main.getByText('Use the explicit versions above until Maven Central lists BOM version')).toHaveCount(0);

    await page.goto('start/api/');
    for (const module of modules) {
        const version = versions.get(module);
        const link = libraryRow(page, module).getByRole('link');
        await expect.soft(link).toHaveText(version);
        await expect.soft(link).toHaveAttribute('href', `${basePath}javadoc/${module}/latest/index.html`);
    }
});

function libraryRow(page, module) {
    const name = page.getByRole('cell', {name: `shoostr-${module}`, exact: true});
    return page.locator('main').getByRole('row').filter({has: name});
}

async function expectedVersion(module) {
    const source = await readFile(new URL(`../../${module}/build.gradle`, import.meta.url), 'utf8');
    const declaration = source.split(/\r?\n/).find(line => /^\s*version\s*=/.test(line));
    const version = declaration?.split(/['"]/)[1];
    expect(version, `${module}/build.gradle should declare its version`).toBeTruthy();
    return version;
}

test('the landing page shows the App route registration example', async ({page}) => {
    await page.goto('./');

    const excerpt = page.locator('#first-route pre code');
    await expect(excerpt).toBeVisible();
    const lines = (await excerpt.locator('.ec-line .code').allTextContents()).map(line => line.trimEnd());

    expect(lines).toEqual([
        'import io.github.suppierk.shoostr.Shoostr;',
        '',
        'public class App {',
        '  public static void main(String[] args) throws Exception {',
        '    new Shoostr()',
        '      .routes(routes -> routes',
        '        .get("/hello", (req, res) -> res.text("Hi!")))',
        '      .start();',
        '  }',
        '}',
    ]);
});

test('homepage excerpts emphasize their key lines unless the reader asks for more contrast', async ({page}) => {
    const excerpt = page.locator('.landing-reasons .expressive-code').first();
    const colorOf = line => excerpt.locator('.ec-line').nth(line).locator('span').first()
        .evaluate(element => getComputedStyle(element).color);

    await page.goto('./');
    const supporting = await colorOf(0);
    const key = await colorOf(2);

    await page.emulateMedia({contrast: 'more'});
    await page.reload();
    expect(await colorOf(0)).not.toBe(supporting);
    expect(await colorOf(2)).toBe(key);
});

test('project links in the header and the mobile menu open a new tab', async ({page}) => {
    await page.goto('start/first-request/');

    for (const area of ['header.header', '.mobile-preferences']) {
        for (const [name, destination] of [
            ['GitHub', 'https://github.com/SuppieRK/Shoostr'],
            ['Maven Central', 'https://central.sonatype.com/artifact/io.github.suppierk/shoostr-core'],
        ]) {
            const link = page.locator(area).locator('a').filter({hasText: `${name} (opens in a new tab)`});
            await expect(link).toHaveAttribute('href', destination);
            await expect(link).toHaveAttribute('target', '_blank');
        }
    }
});

test('the homepage and guides publish search, ownership and social metadata', async ({page, request}) => {
    const imageUrl = new URL('shoostr-social.png', published).href;
    const head = page.locator('head');

    for (const {path, title, heading, type} of [
        {path: './', title: 'Java web framework for HTTP APIs', heading: 'Your HTTP API, written in plain Java.', type: 'website'},
        {path: 'mcp/interactions/', title: 'MCP client input and resource subscriptions', heading: 'Request MCP client input and enable resource subscriptions', type: 'article'},
    ]) {
        await page.goto(path);
        await expect(page.getByRole('heading', {level: 1})).toHaveText(heading);
        await expect(page).toHaveTitle(`${title} | Shoostr`);
        await expect(head.locator('title')).toHaveCount(1);
        await expect(head.locator('link[rel="canonical"]')).toHaveAttribute('href', new URL(path, published).href);
        await expect(head.locator('meta[property="og:type"]')).toHaveAttribute('content', type);
        await expect(head.locator('meta[property="og:image"]')).toHaveAttribute('content', imageUrl);
        await expect(head.locator('meta[name="twitter:image"]')).toHaveAttribute('content', imageUrl);
        for (const owner of ['google-site-verification', 'msvalidate.01']) {
            await expect(head.locator(`meta[name="${owner}"]`)).toHaveAttribute('content', /\S/);
        }
        await expect(head.locator('script[type="application/ld+json"]')).toHaveCount(type === 'website' ? 1 : 0);
        await expect(page.locator('site-search .pagefind-ui__search-input')).toBeAttached();
    }

    const image = await request.get('./shoostr-social.png');
    expect(image.ok()).toBe(true);
    expect(image.headers()['content-type']).toContain('image/png');
    const png = await image.body();
    expect([png.readUInt32BE(16), png.readUInt32BE(20)]).toEqual([1200, 630]);
});

test('following links from the homepage reveals the selected page in a collapsed sidebar group', async ({page}) => {
    const startHere = page.locator('#starlight__sidebar details').filter({
        has: page.getByText('Start here', {exact: true}),
    });
    const summary = startHere.locator('summary');
    const activeGuide = startHere.getByRole('link', {name: 'Look up the Java API', exact: true});
    const install = page.locator('main').getByRole('link', {name: 'Install Shoostr with Maven or Gradle', exact: true});
    const reference = page.locator('main').getByRole('link', {name: 'The Java API reference', exact: true});

    await page.goto('start/first-request/');
    await expect(page.locator('main').getByRole('link', {name: 'Java API reference', exact: true})).toHaveCount(0);
    await summary.click();
    await expect(startHere).toHaveJSProperty('open', false);

    await page.goto('./');
    await install.click();
    await expect(startHere).toHaveJSProperty('open', true);
    await reference.click();
    await expect(activeGuide).toHaveAttribute('aria-current', 'page');
    await expect(activeGuide).toBeVisible({timeout: 2_000});

    await page.evaluate(() => history.replaceState({...history.state, example: 'preserved'}, ''));
    await summary.click();
    expect(await page.evaluate(() => history.state.example)).toBe('preserved');
    await page.reload();
    await expect(startHere).toHaveJSProperty('open', false);
    await page.goBack();
    await page.goForward();
    await expect(startHere).toHaveJSProperty('open', false);

    await page.goto('./');
    await install.click();
    await reference.click();
    await expect(activeGuide).toBeVisible();
});

for (const width of [1440, 390]) {
    test(`the sidebar remembers expanded and collapsed groups at ${width}px`, async ({page}) => {
        await page.setViewportSize({width, height: 850});
        const sidebar = page.locator('#starlight__sidebar');
        const group = name => sidebar.locator('details').filter({
            has: page.getByText(name, {exact: true}),
        });
        const routes = group('Routes');
        const responses = group('Responses');
        const security = group('Security');

        await page.goto('start/first-request/');
        if (width < 800) await page.locator('button.sl-menu-button').click();

        await expect(routes).toHaveJSProperty('open', true);
        await expect(responses).toHaveJSProperty('open', false);
        await expect(security).toHaveJSProperty('open', false);
        await routes.locator('summary').press('Enter');
        await responses.locator('summary').click();

        await page.reload();
        await expect(routes).toHaveJSProperty('open', false);
        await expect(responses).toHaveJSProperty('open', true);

        await page.goto('security/authentication/');
        await expect(routes).toHaveJSProperty('open', false);
        await expect(responses).toHaveJSProperty('open', true);
        await expect(security).toHaveJSProperty('open', true);

        if (width < 800) await page.locator('button.sl-menu-button').click();
        await responses.locator('summary').click();
        await page.goBack();
        await expect(responses).toHaveJSProperty('open', false);
    });
}

for (const {width, path, reducedMotion, input} of [
    {width: 1440, path: './', reducedMotion: 'no-preference', input: 'keyboard'},
    {width: 1440, path: 'lifecycle/hooks/', reducedMotion: 'no-preference', input: 'mouse'},
    {width: 390, path: 'lifecycle/hooks/', reducedMotion: 'reduce', input: 'keyboard'},
]) {
    test(`readers can scroll to the top by ${input} on ${path} at ${width}px`, async ({page}) => {
        await page.setViewportSize({width, height: 850});
        await page.emulateMedia({reducedMotion});
        await page.goto(path);
        const button = page.locator('#scroll-to-top');
        await expect(button).toBeHidden();

        await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
        await expect(page.getByRole('button', {name: 'Scroll to top'})).toBeInViewport();
        if (input === 'mouse') await button.click({timeout: 5_000});
        else await button.press('Enter');

        await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0);
        await expect(page.locator('main h1')).toBeFocused();
        await expect(button).toBeHidden();
    });
}

for (const width of [1440, 390, 320]) {
    for (const theme of ['light', 'dark']) {
        test(`readers can find and copy a recipe at ${width}px in ${theme} mode`, async ({page}) => {
            await page.setViewportSize({width, height: 900});
            const failures = [];
            page.on('pageerror', error => failures.push(error.message));
            page.on('response', response => {
                if (response.status() >= 400) failures.push(`${response.status()}: ${response.url()}`);
            });

            await page.goto('./');
            // Starlight initializes search on idle; finish initialization before leaving each page.
            await expect(page.locator('site-search .pagefind-ui__search-input')).toBeAttached();
            await page.locator('starlight-theme-select select:visible').first().selectOption(theme);
            await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
            await page.evaluate(() => history.replaceState(null, '', '?review=language#first-route'));
            await checkEnglishSelectorAndLayout(page);
            await expect(page.locator('.site-title')).toHaveCSS('letter-spacing', 'normal');
            await expect(page.locator('.landing-hero h1')).toHaveCSS('letter-spacing', 'normal');

            await page.getByRole('link', {name: 'Build your first endpoint', exact: true}).first().click();
            await expect(page).toHaveURL(new RegExp(`${basePath}start/first-request/$`));
            await expect(page.locator('link[rel="canonical"]')).toHaveAttribute(
                'href', new URL('start/first-request/', published).href);

            if (width < 800) await page.locator('button.sl-menu-button').click();
            await page.locator('starlight-theme-select select:visible').first().selectOption(theme);
            await checkEnglishSelectorAndLayout(page);
            if (width < 800) await page.locator('button.sl-menu-button').click();
            await expect(page.locator('html')).toHaveAttribute('data-theme', theme);

            const content = page.locator('main');
            await expect(content).toContainText('public final class HelloExample');
            await expect(content).toContainText('class HelloExampleTest');

            const recipe = content.locator('.expressive-code').filter({hasText: 'HelloExample.java'});
            const copy = recipe.getByRole('button', {name: /Copy to clipboard/i});
            await copy.focus();
            await expect(copy).toBeFocused();

            await copy.click();
            await expect(recipe.locator('.feedback')).toHaveText('Copied!');

            await expect(page.locator('site-search .pagefind-ui__search-input')).toBeAttached();
            await page.locator('main').getByRole('link', {name: /register HTTP methods/i}).first().click();
            await expect(page).toHaveURL(new RegExp(`${basePath}routing/methods/$`));
            await expect(page.locator('site-search .pagefind-ui__search-input')).toBeAttached();
            await page.locator('main').getByRole('link', {name: /match paths and capture parameters/i}).first().click();
            await expect(page).toHaveURL(new RegExp(`${basePath}routing/patterns/$`));

            await expect(page.locator('site-search .pagefind-ui__search-input')).toBeAttached();
            await page.locator('site-search button').first().click();
            await page.locator('site-search dialog input').first().fill('application/problem+json');
            const result = page.locator('.pagefind-ui__result-link').first();
            await expect(result).toContainText(/problem details/i);
            await result.click();
            await expect(page).toHaveURL(new RegExp(`${basePath}errors/problem-details/`));
            await expect(page.getByRole('heading', {level: 1})).toContainText(/problem details/i);

            expect(failures).toEqual([]);
        });
    }
}

test('missing pages return a usable 404 page with the correct hosting path', async ({page}) => {
    const response = await page.goto('missing-publication-page/');

    expect(response.status()).toBe(404);

    await expect(page.getByRole('heading', {level: 1})).toContainText('404');
    await expect(page.locator('header a').first()).toHaveAttribute('href', basePath);
    await expect(page.locator('link[hreflang], starlight-lang-select, a[href*="issues/new"]')).toHaveCount(0);
});

/** @param {import('@playwright/test').Page} page */
async function checkEnglishSelectorAndLayout(page) {
    const selector = page.getByRole('combobox', {name: 'Select language', exact: true});
    await expect(selector).toBeVisible();
    await expect(selector.locator('option')).toHaveText(['English', ...Object.values(languages)]);
    await expect(page.locator('html')).toHaveAttribute('lang', 'en');

    await selector.focus();
    await expect(selector).toBeFocused();

    const currentURL = page.url();
    // selectOption dispatches a change event even for an unchanged option, unlike a keyboard selection.
    await selector.press('Home');
    await expect(selector.locator('option:checked')).toHaveText('English');
    await expect(page).toHaveURL(currentURL);

    const layout = await page.evaluate(measurePageLayout);

    expect(layout).toEqual({overflow: false, clippedTitle: false, coveredHeading: false});
}

function measurePageLayout() {
    const title = document.querySelector('.title-wrapper');
    const header = document.querySelector('header.header');
    const heading = document.querySelector('main h1');

    return {
        overflow: document.documentElement.scrollWidth > window.innerWidth + 1,
        clippedTitle: title.scrollWidth > title.clientWidth + 1,
        coveredHeading: heading.getBoundingClientRect().top < header.getBoundingClientRect().bottom,
    };
}
