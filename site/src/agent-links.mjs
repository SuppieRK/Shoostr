/** Returns the addresses that agent-docs.mjs publishes for a guide, or nothing for a page without a Markdown copy. */
export function agentLinks({site, url, locals}) {
    if (!site || locals.starlightRoute.entry.id === '404') return;

    const base = import.meta.env.BASE_URL.replace(/\/$/, '');
    return {
        markdown: new URL('index.md', url).href,
        index: new URL(`${base}/llms.txt`, site).href,
    };
}
