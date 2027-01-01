export function translationReport({site, url, locals}, defaultLanguage) {
    const {entry, entryMeta, isFallback} = locals.starlightRoute;
    const {lang} = entryMeta;
    if (isFallback || entry.id === '404' || lang === defaultLanguage) return;

    const report = new URL('https://github.com/SuppieRK/Shoostr/issues/new');
    report.searchParams.set('template', 'translation.yml');
    report.searchParams.set('title', `[Translation: ${lang}] ${entry.data.title}`);
    report.searchParams.set('page', site ? new URL(url.pathname, site).href : url.pathname);
    report.searchParams.set('language', lang);
    return report.href;
}
