'use client';

import type { ReactNode } from 'react';
import Image from 'next/image';
import Link from 'next/link';
import {
  ArrowDown,
  ArrowUpRight,
  ChartNoAxesCombined,
  Database,
  Images,
  LayoutDashboard,
  MessageSquare,
  Moon,
  PlugZap,
  ShieldCheck,
  Sun,
  Users,
} from 'lucide-react';

import { useAuth } from '@/context/AuthContext';
import { BrandLockup } from '@/components/brand';
import { Button } from '@/components/ui/button';
import { useTheme } from './providers';
import styles from './page.module.css';

/** 首页的所有轻听入口统一直达独立官网，不经过旧的 /lightlisten 介绍页。 */
const QUIET_MUSIC_URL = 'https://quietmusic.canace.cn/';

const FEATURES = [
  {
    icon: Users,
    title: '用户与权限',
    desc: '统一管理用户、角色与访问权限，让每个人各司其职。',
  },
  {
    icon: ShieldCheck,
    title: '日志与审计',
    desc: '记录登录与操作轨迹，支持会话管理和问题追踪。',
  },
  {
    icon: Database,
    title: '数据与配置',
    desc: '集中维护数据字典、系统配置与表结构，减少重复工作。',
  },
  {
    icon: MessageSquare,
    title: '消息与反馈',
    desc: '连接用户反馈、回复与通知，让沟通有回应。',
  },
  {
    icon: ChartNoAxesCombined,
    title: '监控与统计',
    desc: '汇集访问、设备和接口指标，了解服务的运行情况。',
  },
  {
    icon: PlugZap,
    title: '插件与扩展',
    desc: '按需启用业务模块，让平台随实际需求逐步生长。',
  },
];

const TECH_STACK = [
  { title: '后端服务', items: ['Java 25', 'Spring Boot 4.1', 'Sa-Token', 'MyBatis-Plus'] },
  { title: '前端体验', items: ['Next.js 16', 'React 19', 'TypeScript', 'shadcn/ui'] },
  { title: '数据支持', items: ['PostgreSQL', 'Redis'] },
];

const WORKFLOWS = [
  {
    icon: ShieldCheck,
    title: '身份与权限',
    description: '从登录、角色到会话，访问边界清晰可见。',
  },
  {
    icon: ChartNoAxesCombined,
    title: '监控与响应',
    description: '从资源、接口到操作日志，运行状态持续可追踪。',
  },
  {
    icon: PlugZap,
    title: '业务与扩展',
    description: '以统一数据与插件体系承载不同应用模块。',
  },
] as const;

/** 章节标题字阶：三个内容章节共用，保证首屏之后的节奏一致。 */
const SECTION_TITLE = 'text-[30px] leading-tight font-semibold tracking-[-0.01em] sm:text-[40px]';

/** 应用入口格：图标、名称、标签、说明与底部操作提示，三格共用一套排版。 */
function AppEntry({
  href,
  icon,
  name,
  tag,
  description,
  action,
  external = false,
}: {
  href: string;
  icon: ReactNode;
  name: string;
  tag: string;
  description: string;
  action: string;
  /** 站外链接：右上角显示外链标记 */
  external?: boolean;
}) {
  return (
    <Link
      href={href}
      prefetch={false}
      className={`${styles.appCard} bg-card flex min-w-0 flex-col p-6 sm:p-8 md:min-h-[320px]`}
    >
      <span className="flex items-start justify-between gap-4">
        <span className="text-foreground flex size-14 shrink-0 items-center justify-center overflow-hidden rounded-xl border border-[color:var(--color-border-light)] bg-[var(--color-bg-tint)]">
          {icon}
        </span>
        {external && (
          <ArrowUpRight
            className={`${styles.appArrow} text-muted-foreground size-5`}
            aria-hidden="true"
          />
        )}
      </span>
      <span className="mt-10 block md:mt-auto md:pt-14">
        <span className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
          <span className="text-xl font-semibold tracking-[-0.01em]">{name}</span>
          <span className="text-muted-foreground text-xs">{tag}</span>
        </span>
        <span className="text-muted-foreground mt-3 block text-[13.5px] leading-6 text-pretty">
          {description}
        </span>
      </span>
      <span
        className={`${styles.appAction} mt-7 block border-t border-[color:var(--color-border-light)] pt-5 text-[13px] font-medium`}
      >
        {action}
      </span>
    </Link>
  );
}

/** 面向访客的服务首页；登录后仍停留在首页，由用户自主进入控制台。 */
export default function HomePage() {
  const { isLogin } = useAuth();
  const { toggle } = useTheme();
  const consoleHref = isLogin ? '/dashboard' : '/login';
  const storageHref = isLogin ? '/files' : '/login';

  return (
    <div className="bg-background text-foreground min-h-dvh">
      <a
        href="#main-content"
        className={`${styles.skipLink} bg-primary text-primary-foreground rounded-lg px-4 py-3`}
      >
        跳至主要内容
      </a>

      <header
        className={`${styles.header} sticky top-0 z-20 border-b border-[color:var(--color-border-light)]`}
      >
        <div className="mx-auto flex h-16 max-w-7xl items-center justify-between gap-3 px-5 sm:px-8 lg:px-10">
          <div className="flex min-w-0 items-center gap-10">
            <Link
              href="/"
              aria-label="Astral 首页"
              className={`${styles.focusLink} flex min-h-[44px] shrink-0 items-center rounded-lg`}
            >
              <BrandLockup subtitle={null} size="sm" />
            </Link>

            <nav
              aria-label="首页导航"
              className="text-muted-foreground hidden items-center gap-7 text-[13px] md:flex"
            >
              <a
                href="#applications"
                className={`${styles.focusLink} hover:text-foreground rounded-sm transition-colors`}
              >
                应用入口
              </a>
              <a
                href="#platform"
                className={`${styles.focusLink} hover:text-foreground rounded-sm transition-colors`}
              >
                平台能力
              </a>
              <a
                href={QUIET_MUSIC_URL}
                className={`${styles.focusLink} hover:text-foreground inline-flex items-center gap-1 rounded-sm transition-colors`}
              >
                轻听音乐 <ArrowUpRight className="size-3.5" aria-hidden="true" />
              </a>
            </nav>
          </div>

          <div className="flex items-center gap-1.5">
            <Button
              variant="ghost"
              size="icon"
              onClick={toggle}
              title="切换明暗主题"
              aria-label="切换明暗主题"
              className="text-muted-foreground hover:text-foreground size-[44px] md:size-9"
            >
              <Moon className="size-4 dark:hidden" aria-hidden="true" />
              <Sun className="hidden size-4 dark:block" aria-hidden="true" />
            </Button>
            <Button asChild size="sm" className="h-[44px] px-4 md:h-9">
              <Link
                href={consoleHref}
                prefetch={false}
                className={`${styles.focusLink} rounded-lg`}
              >
                {isLogin ? '进入控制台' : '登录控制台'}
              </Link>
            </Button>
          </div>
        </div>
      </header>

      <main id="main-content" tabIndex={-1} className="focus:outline-none">
        {/* 首屏：浅色画布上内嵌一块墨色舞台，是整页唯一的重色块 */}
        <section aria-labelledby="hero-title" className="px-2 pt-2 sm:px-3 sm:pt-3">
          <div
            className={`${styles.stage} overflow-hidden rounded-2xl border border-[color:var(--color-nav-border)] bg-[var(--color-nav-bg)] text-[color:var(--color-nav-text)]`}
          >
            <div className="mx-auto flex max-w-7xl flex-col justify-between px-5 pt-16 sm:px-8 sm:pt-24 md:min-h-[min(760px,calc(100dvh-88px))] lg:px-10 lg:pt-28">
              <div>
                <h1
                  id="hero-title"
                  className="text-[clamp(34px,7.4vw,84px)] leading-[1.16] font-semibold tracking-[-0.01em]"
                >
                  <span className="block">把应用与服务，</span>
                  <span className="block">收进清晰的工作台。</span>
                </h1>
                <p className="mt-8 max-w-xl text-[15px] leading-8 text-pretty text-[color:var(--color-nav-muted)] sm:text-base">
                  Astral
                  连接轻听音乐、图床与管理后台，并将用户权限、服务监控和业务数据组织在同一套工作流中。
                </p>
                <div className="mt-10 flex flex-wrap items-center gap-x-8 gap-y-3">
                  <Button asChild size="lg" className="h-[48px] px-6 text-[15px]">
                    <Link
                      href={consoleHref}
                      prefetch={false}
                      className={`${styles.focusLink} rounded-lg`}
                    >
                      {isLogin ? '进入控制台' : '登录管理后台'}
                    </Link>
                  </Button>
                  <a
                    href="#applications"
                    className={`${styles.focusLink} inline-flex min-h-[44px] items-center gap-2 rounded-lg text-[15px] text-[color:var(--color-nav-text)]`}
                  >
                    浏览应用
                    <ArrowDown
                      className="size-4 text-[color:var(--color-nav-muted)]"
                      aria-hidden="true"
                    />
                  </a>
                </div>
              </div>

              {/* 舞台底部的三栏索引：原右侧工作流说明改为横跨整宽的细线分栏 */}
              <aside aria-label="平台工作流" className="mt-16 sm:mt-24">
                <ul className="grid border-t border-[color:var(--color-nav-border)] md:grid-cols-3">
                  {WORKFLOWS.map(({ icon: Icon, title, description }) => (
                    <li
                      key={title}
                      className="flex gap-4 border-b border-[color:var(--color-nav-border)] py-6 last:border-b-0 md:border-b-0 md:border-l md:px-8 md:py-9 md:first:border-l-0 md:first:pl-0"
                    >
                      <Icon
                        className="mt-0.5 size-5 shrink-0 text-[color:var(--color-nav-muted)]"
                        strokeWidth={1.7}
                        aria-hidden="true"
                      />
                      <div>
                        <h2 className="text-[15px] font-medium">{title}</h2>
                        <p className="mt-2 text-[13px] leading-6 text-[color:var(--color-nav-muted)]">
                          {description}
                        </p>
                      </div>
                    </li>
                  ))}
                </ul>
              </aside>
            </div>
          </div>
        </section>

        <section
          id="applications"
          aria-labelledby="applications-title"
          className="scroll-mt-16 py-20 sm:py-28"
        >
          <div className="mx-auto max-w-7xl px-5 sm:px-8 lg:px-10">
            <div className="flex flex-col gap-6 md:flex-row md:items-end md:justify-between">
              <div className="max-w-2xl">
                <h2 id="applications-title" className={SECTION_TITLE}>
                  从这里，进入具体工作。
                </h2>
                <p className="text-muted-foreground mt-4 text-[15px] leading-7">
                  内容产品与管理能力各有独立入口，身份状态由当前浏览器会话保持。
                </p>
              </div>
              <Link
                href={consoleHref}
                prefetch={false}
                className={`${styles.focusLink} inline-flex min-h-[44px] shrink-0 items-center rounded-lg text-sm font-medium text-[color:var(--color-brand-text)]`}
              >
                {isLogin ? '返回管理控制台' : '管理员登录'}
              </Link>
            </div>

            {/* 三列大格：gap-px 露出底色形成细线网格，不使用阴影卡片 */}
            <div className="mt-12 grid gap-px overflow-hidden rounded-xl border border-[color:var(--color-border)] bg-[var(--color-border)] md:grid-cols-3">
              <AppEntry
                href={QUIET_MUSIC_URL}
                external
                icon={
                  <Image
                    src="/lightlisten/icon.png"
                    alt="轻听音乐"
                    width={56}
                    height={56}
                    className="size-full object-cover dark:brightness-[0.88] dark:contrast-[1.06]"
                  />
                }
                name="轻听音乐"
                tag="独立官网"
                description="打开 Quiet Music，继续你的歌单、收藏与聆听体验。"
                action="访问官网"
              />
              <AppEntry
                href="/files"
                icon={<Images className="size-6" strokeWidth={1.7} aria-hidden="true" />}
                name="轻图"
                tag="图片工作区"
                description="集中上传、整理和取用图片，让素材管理保持简单。"
                action="打开图床"
              />
              <AppEntry
                href={consoleHref}
                icon={<LayoutDashboard className="size-6" strokeWidth={1.7} aria-hidden="true" />}
                name="管理控制台"
                tag={isLogin ? '当前已登录' : '账号入口'}
                description={
                  isLogin
                    ? '返回工作台，继续处理权限、监控、配置与业务管理。'
                    : '登录后进入工作台，使用权限、监控、配置与业务管理能力。'
                }
                action={isLogin ? '进入工作台' : '登录'}
              />
            </div>
          </div>
        </section>

        <section
          id="platform"
          aria-labelledby="platform-title"
          className="scroll-mt-16 border-t border-[color:var(--color-border-light)] py-20 sm:py-28"
        >
          <div className="mx-auto grid max-w-7xl gap-12 px-5 sm:px-8 lg:grid-cols-[minmax(0,5fr)_minmax(0,7fr)] lg:gap-20 lg:px-10">
            {/* 左侧标题区在桌面端吸顶，右侧能力列表滚动经过 */}
            <div className="lg:sticky lg:top-28 lg:self-start">
              <h2 id="platform-title" className={SECTION_TITLE}>
                <span className="block">复杂留在系统里，</span>
                <span className="block">清晰留给使用者。</span>
              </h2>
              <p className="text-muted-foreground mt-5 max-w-md text-[15px] leading-7">
                围绕日常管理的高频工作组织功能，减少在页面与工具之间反复切换。
              </p>
            </div>

            <div className="grid gap-x-10 sm:grid-cols-2">
              {FEATURES.map(({ icon: Icon, title, desc }) => (
                <article
                  key={title}
                  className="border-t border-[color:var(--color-border)] pt-6 pb-10"
                >
                  <Icon
                    className="size-5 text-[color:var(--color-text-secondary)]"
                    strokeWidth={1.7}
                    aria-hidden="true"
                  />
                  <h3 className="mt-5 text-base font-semibold">{title}</h3>
                  <p className="text-muted-foreground mt-2 text-[13.5px] leading-6 text-pretty">
                    {desc}
                  </p>
                </article>
              ))}
            </div>
          </div>
        </section>

        <section
          aria-labelledby="tech-title"
          className="border-t border-[color:var(--color-border-light)] py-20 sm:py-28"
        >
          <div className="mx-auto max-w-7xl px-5 sm:px-8 lg:px-10">
            <div className="max-w-2xl">
              <h2 id="tech-title" className={SECTION_TITLE}>
                为长期维护与扩展而构建。
              </h2>
              <p className="text-muted-foreground mt-4 text-[15px] leading-7">
                成熟的应用框架、明确的类型边界与可扩展的数据支持，让每次迭代都有稳定起点。
              </p>
            </div>

            <dl className="mt-12 grid border-t border-[color:var(--color-border)] md:grid-cols-3">
              {TECH_STACK.map((group) => (
                <div
                  key={group.title}
                  className="border-b border-[color:var(--color-border-light)] py-7 last:border-b-0 md:border-b-0 md:border-l md:px-8 md:py-9 md:first:border-l-0 md:first:pl-0"
                >
                  <dt className="text-sm font-semibold">{group.title}</dt>
                  <dd className="mt-5">
                    <ul className="space-y-3 text-[15px] text-[color:var(--color-text-secondary)]">
                      {group.items.map((item) => (
                        <li key={item}>{item}</li>
                      ))}
                    </ul>
                  </dd>
                </div>
              ))}
            </dl>
          </div>
        </section>
      </main>

      <footer className="border-t border-[color:var(--color-border-light)]">
        <div className="mx-auto flex max-w-7xl flex-col gap-6 px-5 py-10 sm:px-8 md:flex-row md:items-center md:justify-between lg:px-10">
          <div className="flex items-center gap-4">
            <BrandLockup subtitle={null} size="sm" />
            <span className="bg-border hidden h-6 w-px sm:block" aria-hidden />
            <p className="text-muted-foreground text-xs">连接应用与服务</p>
          </div>
          <nav
            aria-label="页脚导航"
            className="text-muted-foreground flex flex-wrap items-center gap-x-6 text-[13px]"
          >
            <a
              href={QUIET_MUSIC_URL}
              className={`${styles.focusLink} hover:text-foreground inline-flex min-h-[44px] items-center gap-1 rounded-sm`}
            >
              轻听音乐官网 <ArrowUpRight className="size-3.5" aria-hidden="true" />
            </a>
            <Link
              href={storageHref}
              prefetch={false}
              className={`${styles.focusLink} hover:text-foreground inline-flex min-h-[44px] items-center rounded-sm`}
            >
              文件管理
            </Link>
            <Link
              href={consoleHref}
              prefetch={false}
              className={`${styles.focusLink} hover:text-foreground inline-flex min-h-[44px] items-center rounded-sm`}
            >
              {isLogin ? '管理控制台' : '管理登录'}
            </Link>
          </nav>
        </div>
      </footer>
    </div>
  );
}
