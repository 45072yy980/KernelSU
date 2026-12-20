import type { PageData } from 'vitepress'

export const SITE_URL = 'https://45072yy980.github.io/KernelSU'

// Describes the project for search engines and AI agents. SoftwareSourceCode is used
// instead of SoftwareApplication, which Google flags as invalid without ratings.
const projectJsonLd = JSON.stringify({
    '@context': 'https://schema.org',
    '@type': 'SoftwareSourceCode',
    name: 'Diksu Ultra',
    description: '基于 KernelSU 的 Android 内核 root 项目，仅支持运行时加载。',
    url: `${SITE_URL}/`,
    image: `${SITE_URL}/logo.svg`,
    codeRepository: 'https://github.com/45072yy980/KernelSU',
    license: ['https://www.gnu.org/licenses/gpl-2.0.html', 'https://www.gnu.org/licenses/gpl-3.0.html'],
    programmingLanguage: ['C', 'Rust', 'Kotlin'],
    runtimePlatform: 'Android',
    sameAs: ['https://github.com/45072yy980/KernelSU'],
})

export function transformPageData(pageData: PageData) {
    const description = String(
        pageData.frontmatter.description ?? `${pageData.title} - Diksu Ultra 文档`,
    )
    pageData.frontmatter.head = [
        ...(pageData.frontmatter.head ?? []),
        ['meta', { property: 'og:title', content: pageData.title }],
        ['meta', { property: 'og:description', content: description }],
    ]
    if (pageData.relativePath === 'index.md') {
        pageData.frontmatter.head = [
            ...(pageData.frontmatter.head ?? []),
            ['script', { type: 'application/ld+json' }, projectJsonLd],
        ]
    }
    return { description }
}
