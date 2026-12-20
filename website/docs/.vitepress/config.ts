import { defineConfig } from 'vitepress'
import llmstxt from 'vitepress-plugin-llms'
import locales from './locales'
import { SITE_URL, transformPageData } from './seo'

// Translated docs are left out of llms.txt / llms-full.txt to avoid duplicated content.
// The plugin renames "<locale>/index.md" to "<locale>.md", so match both forms.
const translatedDocs = Object.keys(locales.locales)
    .filter(locale => locale !== 'root')
    .flatMap(locale => [`${locale}/**`, `${locale}.md`])

// The plugin already prefixes {description} with "> ".
const llmsTxtTemplate = `# {title}

{description}

{details}

## Official links

- Website: ${SITE_URL}
- Source code: https://github.com/45072yy980/KernelSU
- Downloads: https://github.com/45072yy980/KernelSU/releases
- Security: https://github.com/45072yy980/KernelSU/security/advisories/new

## Table of Contents

{toc}
`

export default defineConfig( {
    title: 'Diksu Ultra',
    lang: 'zh-CN',
    lastUpdated: true,
    description: '基于 KernelSU 的 Android 内核 root 项目，仅支持运行时加载。',
    // 部署在 GitHub Pages 的子路径上，资源与站内链接都按这个前缀生成
    base: '/KernelSU/',
    locales: locales.locales,
    transformPageData,
    vite: {
        plugins: [
            llmstxt({
                domain: SITE_URL,
                // The hint is hidden text on the home page; leave the page content untouched.
                injectLLMHint: false,
                sidebar: locales.locales.root.themeConfig.sidebar,
                ignoreFilesPerOutput: {
                    llmsTxt: translatedDocs,
                    llmsFullTxt: translatedDocs,
                },
                customLLMsTxtTemplate: llmsTxtTemplate,
                customTemplateVariables: {
                    title: 'Diksu Ultra',
                    description: '基于 KernelSU 的 Android 内核 root 项目，仅支持运行时加载。',
                    details: 'Diksu Ultra 基于 KernelSU 的内核模块、ksud 与管理器，仅支持运行时加载；' +
                        '完整重启后需要重新激活。设备适用性和模块兼容性取决于具体环境。',
                },
            }),
        ],
    },
    head: [
        ['link', { rel: 'icon', type: 'image/svg+xml', href: '/KernelSU/logo.svg' }],
        ['meta', { name: 'theme-color', content: '#10251f' }],
        ['meta', { property: 'og:site_name', content: 'Diksu Ultra 文档' }],
        ['meta', { property: 'og:type', content: 'website' }],
    ],
    sitemap: {
        hostname: 'https://45072yy980.github.io'
    },
})
