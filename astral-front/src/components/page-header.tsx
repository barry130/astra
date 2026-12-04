import * as React from 'react';

import { cn } from '@/lib/utils';

/**
 * 页面头部：标题 + 说明 + 右侧操作，全站统一。
 *
 * 之所以抽出来：早先各页面各写各的（有的 22px、有的 20px，有的一句话说明都没有），
 * 同一个后台里换页就换排版；统一到一处后，字阶、间距、操作区对齐都只改这里。
 *
 * @example
 * <PageHeader
 *   title="用户管理"
 *   description="维护后台账号、启用状态与角色归属"
 *   actions={<Button type="primary">新建用户</Button>}
 * />
 */
export function PageHeader({
  title,
  description,
  actions,
  eyebrow,
  className,
  children,
}: {
  title: React.ReactNode;
  description?: React.ReactNode;
  actions?: React.ReactNode;
  /** 标题上方的极小字标签（分组名 / 分类），可不传 */
  eyebrow?: React.ReactNode;
  className?: string;
  /** 标题区下方的附加内容（如筛选条、分段页签） */
  children?: React.ReactNode;
}) {
  return (
    <div className={cn('flex flex-wrap items-center justify-between gap-x-4 gap-y-2', className)}>
      <div className="min-w-0 space-y-1">
        {eyebrow ? (
          <div className="text-xs font-medium text-[color:var(--color-text-tertiary)]">
            {eyebrow}
          </div>
        ) : null}
        <div className="flex flex-wrap items-baseline gap-x-2.5 gap-y-0.5">
          <h1 className="text-[18px] leading-snug font-semibold tracking-[0.005em] text-[color:var(--color-text)] sm:text-[20px]">
            {title}
          </h1>
          {description ? (
            <p className="hidden max-w-3xl text-[12.5px] leading-snug text-[color:var(--color-text-tertiary)] sm:block">
              {description}
            </p>
          ) : null}
        </div>
        {children}
      </div>
      {actions ? <div className="flex shrink-0 flex-wrap items-center gap-2">{actions}</div> : null}
    </div>
  );
}
