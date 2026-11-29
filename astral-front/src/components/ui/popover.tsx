'use client';

import * as React from 'react';
import * as PopoverPrimitive from '@radix-ui/react-popover';

import { DialogPortalContainerContext } from '@/components/ui/dialog';
import { cn } from '@/lib/utils';

function Popover({ ...props }: React.ComponentProps<typeof PopoverPrimitive.Root>) {
  return <PopoverPrimitive.Root data-slot="popover" {...props} />;
}

function PopoverTrigger({ ...props }: React.ComponentProps<typeof PopoverPrimitive.Trigger>) {
  return <PopoverPrimitive.Trigger data-slot="popover-trigger" {...props} />;
}

function PopoverContent({
  className,
  align = 'center',
  sideOffset = 4,
  ...props
}: React.ComponentProps<typeof PopoverPrimitive.Content>) {
  const dialogContainer = React.useContext(DialogPortalContainerContext);
  // 弹窗内：portal 到 Dialog 内容节点（进入锁滚动子树，滚动才生效）
  // 弹窗外：维持原来的 body portal
  const container = dialogContainer ?? undefined;

  return (
    <PopoverPrimitive.Portal container={container}>
      <PopoverPrimitive.Content
        data-slot="popover-content"
        align={align}
        sideOffset={sideOffset}
        className={cn(
          'bg-popover text-popover-foreground z-50 w-72 rounded-2xl border border-[color:var(--color-border-light)] p-4 shadow-[0_18px_44px_-16px_rgba(16,32,26,0.28)] outline-hidden',
          // pointer-events-auto 仍然需要，但解决的是**另一个**问题（"点不动"）：
          // Radix Dialog 打开时通过 DismissableLayer 给 body 设 inline `pointer-events: none`，
          // 且只给「注册了的图层」恢复 auto（DialogOverlay / DialogContent / SelectContent /
          // DropdownMenuContent 都因此显式恢复）。Popover 默认 `modal={false}`，走
          // PopoverContentNonModal（disableOutsidePointerEvents: false）**不注册图层**，
          // 于是内容节点继承 none → 弹层按钮点不动。注意 Select/DropdownMenu 无此问题。
          'pointer-events-auto',
          'data-[state=open]:animate-in data-[state=closed]:animate-out data-[state=closed]:fade-out-0 data-[state=open]:fade-in-0 data-[state=closed]:zoom-out-95 data-[state=open]:zoom-in-95',
          className,
        )}
        {...props}
      />
    </PopoverPrimitive.Portal>
  );
}

function PopoverAnchor({ ...props }: React.ComponentProps<typeof PopoverPrimitive.Anchor>) {
  return <PopoverPrimitive.Anchor data-slot="popover-anchor" {...props} />;
}

export { Popover, PopoverTrigger, PopoverContent, PopoverAnchor };
