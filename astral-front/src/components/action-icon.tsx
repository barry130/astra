'use client';

import Link from 'next/link';
import type { MouseEventHandler, ReactNode } from 'react';

import { Button } from '@/components/ui/button';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import { cn } from '@/lib/utils';

type ActionIconProps = {
  /** 悬停时在上方显示的文字 */
  label: string;
  icon: ReactNode;
  onClick?: MouseEventHandler<HTMLButtonElement>;
  href?: string;
  destructive?: boolean;
  disabled?: boolean;
  className?: string;
};

/**
 * 表格行操作统一为图标按钮，文案收进悬浮提示，避免文字按钮把操作列撑宽。
 * 颜色走主题令牌：浅色墨黑、深色近白，与整体黑白主题保持一致。
 */
export function ActionIcon({
  label,
  icon,
  onClick,
  href,
  destructive = false,
  disabled,
  className,
}: ActionIconProps) {
  const classes = cn(
    'text-muted-foreground size-8 shrink-0',
    destructive && 'hover:bg-destructive/10 hover:text-destructive',
    className,
  );

  return (
    <Tooltip>
      <TooltipTrigger asChild>
        {href ? (
          <Button asChild variant="ghost" size="icon" className={classes}>
            <Link href={href} aria-label={label}>
              {icon}
              <span className="sr-only">{label}</span>
            </Link>
          </Button>
        ) : (
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className={classes}
            aria-label={label}
            disabled={disabled}
            onClick={onClick}
          >
            {icon}
            <span className="sr-only">{label}</span>
          </Button>
        )}
      </TooltipTrigger>
      <TooltipContent>{label}</TooltipContent>
    </Tooltip>
  );
}
