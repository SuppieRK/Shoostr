/** Returns the addresses that agent-docs.mjs publishes for a guide, or nothing for a page without a Markdown copy. */
export function agentLinks({site, url, locals}) {
    // The Markdown exporter publishes only the default language.
    const {entry, locale} = locals.starlightRoute;
    if (!site || locale || entry.id === '404') return;

    const base = import.meta.env.BASE_URL.replace(/\/$/, '');
    return {
        markdown: new URL('index.md', url).href,
        index: new URL(`${base}/llms.txt`, site).href,
    };
}
