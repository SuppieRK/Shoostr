export default {
    themes: ['github-dark', 'github-light'],
    // Starlight's default mistakes the base path for the language, which leaves the copy button in English.
    getBlockLocale: ({file}) => file.url?.pathname.slice(import.meta.env.BASE_URL.length).split('/')[0],
    styleOverrides: {
        borderColor: 'var(--line)',
        borderRadius: '10px',
        // Literal colors let Expressive Code check the contrast of the syntax colors. Keep them equal to --code-background in src/styles/brand.css.
        codeBackground: ({theme}) => theme.type === 'dark' ? '#1d1b1a' : '#ecebe7',
        codePaddingBlock: '1.05rem',
        codePaddingInline: '1.25rem',
        uiPaddingInline: '1.25rem',
        // The homepage emphasizes marked lines by paling the others.
        textMarkers: {
            markBackground: 'transparent',
            markBorderColor: 'transparent',
        },
        frames: {
            frameBoxShadowCssValue: 'none',
            editorTabBarBackground: 'var(--code-background)',
            editorTabBarBorderColor: 'var(--line)',
            editorTabBarBorderBottomColor: 'transparent',
            editorActiveTabBackground: 'transparent',
            editorActiveTabForeground: 'var(--muted)',
            editorActiveTabBorderColor: 'transparent',
            editorActiveTabIndicatorTopColor: 'transparent',
            editorActiveTabIndicatorBottomColor: 'transparent',
            terminalBackground: 'var(--code-background)',
            terminalTitlebarBackground: 'var(--code-background)',
            terminalTitlebarBorderBottomColor: 'transparent',
        },
    },
    plugins: [{
        name: 'preserve-blank-lines-in-markdown',
        hooks: {
            postprocessRenderedLine({line, renderData}) {
                if (line.text) return;
                const code = renderData.lineAst.children.find(node =>
                    node.type === 'element' && node.properties.className?.includes('code'));
                // Keep a blank line without adding a second newline during Markdown conversion.
                if (code?.children[0]?.type === 'text' && code.children[0].value === '\n') {
                    code.children[0].value = ' ';
                }
            },
        },
    }],
};
