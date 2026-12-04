'use client';

import * as React from 'react';
import * as TabsPrimitive from '@radix-ui/react-tabs';

import { cn } from '@/lib/utils';

/**
 * 页签，两种形态：
 * - line（默认）：页面级分区。底部一条细线，当前项 2px 主色下划线；
 * - segmented：卡片 / 面板内的二级切换。浅灰轨道 + 白色当前块。
 *
 * 兼容层 antd-compat 的 Tabs（type="line" / type="card"）渲染同一套视觉，改样式时两边一起改。
 * 细线用 inset 阴影画在列表容器上：横向滚动时不随内容移动，当前项的下划线压在它上面。
 */
type TabsVariant = 'line' | 'segmented';

const TabsVariantContext = React.createContext<TabsVariant>('line');

function Tabs({ className, ...props }: React.ComponentProps<typeof TabsPrimitive.Root>) {
  return (
    <TabsPrimitive.Root
      data-slot="tabs"
      className={cn('flex min-w-0 flex-col gap-4', className)}
      {...props}
    />
  );
}

function TabsList({
  className,
  variant = 'line',
  ...props
}: React.ComponentProps<typeof TabsPrimitive.List> & { variant?: TabsVariant }) {
  return (
    <TabsVariantContext.Provider value={variant}>
      <TabsPrimitive.List
        data-slot="tabs-list"
        data-variant={variant}
        className={cn(
          'tabs-scroll flex min-w-0 items-center text-[color:var(--color-text-tertiary)]',
          variant === 'segmented'
            ? 'w-fit max-w-full gap-0.5 rounded-lg bg-[var(--color-bg-tint)] p-0.5'
            : 'w-full justify-start gap-1 shadow-[inset_0_-1px_0_var(--border)]',
          className,
        )}
        {...props}
      />
    </TabsVariantContext.Provider>
  );
}

function TabsTrigger({ className, ...props }: React.ComponentProps<typeof TabsPrimitive.Trigger>) {
  const variant = React.useContext(TabsVariantContext);
  return (
    <TabsPrimitive.Trigger
      data-slot="tabs-trigger"
      className={cn(
        'inline-flex shrink-0 cursor-pointer items-center justify-center gap-1.5 font-medium whitespace-nowrap transition-[color,background-color,border-color,box-shadow] outline-none',
        'focus-visible:ring-[3px] focus-visible:ring-ring/25 disabled:pointer-events-none disabled:opacity-50',
        'hover:text-[color:var(--color-text)] data-[state=active]:text-[color:var(--color-text)]',
        variant === 'segmented'
          ? 'h-8 rounded-md px-3 text-[13px] data-[state=active]:bg-card data-[state=active]:shadow-[var(--shadow-xs)]'
          : 'border-b-2 border-transparent px-3 py-2.5 text-[13.5px] data-[state=active]:border-primary',
        '[&_svg]:pointer-events-none [&_svg]:shrink-0 [&_svg:not([class*="size-"])]:size-4',
        className,
      )}
      {...props}
    />
  );
}

function TabsContent({ className, ...props }: React.ComponentProps<typeof TabsPrimitive.Content>) {
  return (
    <TabsPrimitive.Content
      data-slot="tabs-content"
      className={cn('min-w-0 flex-1 outline-none', className)}
      {...props}
    />
  );
}

export { Tabs, TabsList, TabsTrigger, TabsContent };
