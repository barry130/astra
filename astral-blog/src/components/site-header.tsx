import Link from 'next/link';
import { getWikiTree } from '@/lib/cms';
import { SessionMenu } from '@/components/session-menu';
import { SiteNav } from '@/components/site-nav';

/** 站点刊头：字标、栏目导航与账号入口，Wiki 数据失败不影响正文。 */
export async function SiteHeader({ siteTitle }: { siteTitle: string }) {
  const pagesRes = await getWikiTree();
  const pages = pagesRes.ok ? pagesRes.data : [];

  return (
    <header className="safe-top border-line bg-canvas sticky top-0 z-40 border-b">
      <div className="page-shell flex h-[4.25rem] items-center justify-between gap-3 sm:h-20 sm:gap-6">
        <Link href="/" className="group flex min-h-11 min-w-0 items-center gap-3">
          <span className="font-display text-ink group-hover:text-brand truncate text-[24px] font-semibold tracking-[-0.03em] transition-colors sm:text-[32px]">
            {siteTitle}
          </span>
        </Link>
        <div className="flex shrink-0 items-center gap-1 sm:gap-3">
          <SiteNav pages={pages} failed={!pagesRes.ok} />
          <span aria-hidden className="bg-line-strong hidden h-5 w-px sm:block" />
          <SessionMenu />
        </div>
      </div>
    </header>
  );
}
