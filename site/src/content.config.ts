import {defineCollection} from 'astro:content';
import {z} from 'astro/zod';
import {docsLoader, i18nLoader} from '@astrojs/starlight/loaders';
import {docsSchema, i18nSchema} from '@astrojs/starlight/schema';

export const collections = {
    docs: defineCollection({loader: docsLoader(), schema: docsSchema()}),
    i18n: defineCollection({
        loader: i18nLoader(),
        schema: i18nSchema({
            extend: z.object({
                'shoostr.reportTranslation': z.string(),
                'shoostr.routeExample': z.string(),
                'shoostr.scrollToTop': z.string(),
                'shoostr.newTab': z.string(),
            }),
        }),
    }),
};
