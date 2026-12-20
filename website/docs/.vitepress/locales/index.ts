import { defineConfig } from 'vitepress'

export default defineConfig({
  locales: {
    root: {
      label: '简体中文',
      lang: 'zh-CN',
      description: '基于 KernelSU 的 Android 内核 root 项目，仅支持运行时加载。',
      themeConfig: {
        logo: '/logo.svg',
        siteTitle: 'Diksu Ultra',

        nav: [
          { text: '开始使用', link: '/guide/install', activeMatch: '/guide/' },
          { text: '版本说明', link: 'https://github.com/45072yy980/KernelSU/releases' },
          { text: 'GitHub', link: 'https://github.com/45072yy980/KernelSU' },
        ],

        lastUpdatedText: '最后更新',

        outline: { level: [2, 3], label: '本页目录' },

        sidebar: {
          '/guide/': [
            {
              text: '入门',
              items: [
                { text: 'Diksu Ultra 是什么', link: '/guide/what-is-diksu' },
                { text: '安装与首次启动', link: '/guide/install' },
                { text: '运行时激活', link: '/guide/jailbreak' },
                { text: '管理器导览', link: '/guide/manager' },
                { text: '风险与安全边界', link: '/guide/safety' },
              ],
            },
            {
              text: '日常管理',
              items: [
                { text: '超级用户与应用配置', link: '/guide/superuser' },
                { text: '模块', link: '/guide/modules' },
                { text: '备份与维护', link: '/guide/backup' },
                { text: '应用内语言与语言包', link: '/guide/language' },
                { text: '环境检测', link: '/guide/envcheck' },
              ],
            },
            {
              text: '内核功能',
              items: [
                { text: '分区保护', link: '/guide/partition-guard' },
                { text: 'UTS 视图', link: '/guide/uts' },
                { text: '网络隔离', link: '/guide/netisolate' },
                { text: 'SUSFS', link: '/guide/susfs' },
              ],
            },
            {
              text: '参考',
              items: [
                { text: 'ksud 命令行', link: '/guide/cli' },
                { text: '常见问题', link: '/guide/faq' },
                { text: '诊断与求助', link: '/guide/troubleshooting' },
              ],
            },
          ],
        },

        socialLinks: [{ icon: 'github', link: 'https://github.com/45072yy980/KernelSU' }],

        footer: {
          message: '基于 KernelSU · 仅支持运行时加载 · 使用前请阅读风险说明',
          copyright: 'Copyright © Diksu Ultra',
        },

        editLink: {
          pattern: 'https://github.com/45072yy980/KernelSU/edit/main/website/docs/:path',
          text: '在 GitHub 上编辑此页',
        },

        docFooter: { prev: '上一篇', next: '下一篇' },
        returnToTopLabel: '回到顶部',
        sidebarMenuLabel: '目录',
        darkModeSwitchLabel: '主题',
        lightModeSwitchTitle: '切换到亮色',
        darkModeSwitchTitle: '切换到暗色',
      },
    },
  },
})
