import { defineConfig } from 'vitepress'

export default defineConfig({
  title: "NoxMedia",
  description: "Designed for Your Media.",
  base: '/NoxMedia/',
  cleanUrls: true,
  lastUpdated: true,

  head: [
    ['link', { rel: 'icon', href: '/NoxMedia/logo.png' }],
    ['meta', { name: 'theme-color', content: '#000000' }],
    ['meta', { name: 'apple-mobile-web-app-capable', content: 'yes' }],
    ['meta', { name: 'apple-mobile-web-app-status-bar-style', content: 'black-translucent' }]
  ],

  themeConfig: {
    logo: '/logo.png',
    siteTitle: 'NoxMedia',

    nav: [
      { text: 'Documentation', link: '/guide/getting-started' },
      { text: 'Updates', link: '/updates/' },
      { text: 'Roadmap', link: '/roadmap' },
      { text: 'FAQ', link: '/faq' },
      {
        text: 'Download App',
        link: 'https://github.com/TheAceOfficials/NoxMedia/releases/latest'
      }
    ],

    sidebar: {
      '/guide/': [
        {
          text: 'Getting Started',
          collapsed: false,
          items: [
            { text: 'Introduction', link: '/guide/getting-started#introduction' },
            { text: 'Architecture & Roots', link: '/guide/getting-started#architecture' },
            { text: 'Installation & Login', link: '/guide/getting-started#installation' },
            { text: 'Channels & Indexing', link: '/guide/getting-started#channels-setup' },
            { text: 'AI & Custom Shelves', link: '/guide/getting-started#ai-catalogs' },
            { text: 'Cloud Sync & Standby', link: '/guide/getting-started#cloud-sync' }
          ]
        },
        {
          text: 'Client Platforms & Setup',
          collapsed: true,
          items: [
            { text: 'NoxMedia - Nuvio', link: '/guide/getting-started#nuvio' },
            { text: 'NoxMedia - Jellyfin (Apple)', link: '/guide/getting-started#jellyfin-bridge' },
            { text: 'Native Apps (Coming Soon)', link: '/guide/getting-started#native-apps' },
            { text: 'Desktop App (Windows/macOS/Linux)', link: '/guide/desktop' }
          ]
        },
        {
          text: 'Project Resources',
          collapsed: true,
          items: [
            { text: 'Roadmap & Priorities', link: '/roadmap' },
            { text: 'Releases & Changelog', link: '/updates/' },
            { text: 'Frequently Asked Questions', link: '/faq' }
          ]
        }
      ],
      '/updates/': [
        {
          text: 'Releases & Changelog',
          collapsed: false,
          items: [
            { text: 'All Updates Overview', link: '/updates/' },
            { text: 'v1.5 - Streaming & Infuse', link: '/updates/v1-5' },
            { text: 'v1.4.325 - Infuse Shelves', link: '/updates/v1-4-325' },
            { text: 'v1.4.320 - AI Catalogs', link: '/updates/v1-4-320' },
            { text: 'v1.4.318 - Runtime Precision', link: '/updates/v1-4-318' }
          ]
        },
        {
          text: 'Project Resources',
          collapsed: true,
          items: [
            { text: 'Documentation Guide', link: '/guide/getting-started' },
            { text: 'Project Roadmap', link: '/roadmap' },
            { text: 'Frequently Asked Questions', link: '/faq' }
          ]
        }
      ],
      '/roadmap': [
        {
          text: 'Project Roadmap',
          collapsed: false,
          items: [
            { text: 'Platform Overview', link: '/roadmap#platform-availability' },
            { text: 'Active Priorities', link: '/roadmap#active-priorities' },
            { text: 'Completed Milestones', link: '/roadmap#completed-milestones' }
          ]
        },
        {
          text: 'Project Resources',
          collapsed: true,
          items: [
            { text: 'Documentation Guide', link: '/guide/getting-started' },
            { text: 'Releases & Changelog', link: '/updates/' },
            { text: 'Frequently Asked Questions', link: '/faq' }
          ]
        }
      ]
    },

    outline: {
      level: [2, 3],
      label: 'On this page'
    },

    search: {
      provider: 'local',
      options: {
        detailedView: true
      }
    },

    socialLinks: [
      {
        icon: {
          svg: '<svg role="img" viewBox="0 0 24 24" fill="currentColor"><path d="M12 0A12 12 0 0 0 0 12a12 12 0 0 0 12 12 12 12 0 0 0 12-12A12 12 0 0 0 12 0zm5.01 4.744c.688 0 1.25.56 1.25 1.249a1.25 1.25 0 0 1-2.498.056l-2.597-.547-.8 3.747c1.824.07 3.48.632 4.674 1.488.308-.309.73-.491 1.207-.491.968 0 1.754.786 1.754 1.754 0 .716-.435 1.333-1.01 1.614a3.111 3.111 0 0 1 .042.52c0 2.694-3.13 4.87-7.004 4.87-3.874 0-7.004-2.176-7.004-4.87 0-.183.015-.366.043-.534A1.748 1.748 0 0 1 4.028 12c0-.968.786-1.754 1.754-1.754.463 0 .898.196 1.207.49 1.207-.883 2.878-1.43 4.744-1.487l.885-4.182a.342.342 0 0 1 .14-.197.35.35 0 0 1 .238-.042l2.906.617a1.214 1.214 0 0 1 1.108-.701zM9.25 12C8.56 12 8 12.56 8 13.25c0 .687.56 1.248 1.25 1.248.687 0 1.248-.561 1.248-1.249 0-.688-.561-1.249-1.249-1.249zm5.5 0c-.687 0-1.248.561-1.248 1.25 0 .687.561 1.248 1.249 1.248.688 0 1.249-.561 1.249-1.249 0-.687-.562-1.249-1.25-1.249zm-5.466 3.99a.327.327 0 0 0-.231.094.33.33 0 0 0 0 .463c.842.842 2.484.913 2.961.913.477 0 2.105-.056 2.961-.913a.361.361 0 0 0 .029-.463.33.33 0 0 0-.464 0c-.547.533-1.684.73-2.512.73-.828 0-1.979-.196-2.512-.73a.326.326 0 0 0-.232-.095z"/></svg>'
        },
        link: 'https://www.reddit.com/r/NoxMedia/s/z2jwRxwK7v',
        ariaLabel: 'Reddit'
      },
      { icon: 'github', link: 'https://github.com/TheAceOfficials/NoxMedia' }
    ]
  }
})
