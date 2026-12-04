import type { ReactNode } from 'react';
import { MoreHorizontal } from 'lucide-react';

import { Button } from '@/components/ui/button';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';

export interface MoreActionsProps {
  label: string;
  children: ReactNode;
}

export function MoreActions({ label, children }: MoreActionsProps) {
  return (
    <Popover>
      <Tooltip>
        <TooltipTrigger asChild>
          <PopoverTrigger asChild>
            <Button
              variant="ghost"
              size="icon"
              className="text-muted-foreground size-8"
              aria-label={`${label}的更多操作`}
            >
              <MoreHorizontal className="size-4" />
            </Button>
          </PopoverTrigger>
        </TooltipTrigger>
        <TooltipContent>更多操作</TooltipContent>
      </Tooltip>
      <PopoverContent
        align="end"
        className="w-48 space-y-1 p-2 [&>button]:w-full [&>button]:justify-start"
      >
        {children}
      </PopoverContent>
    </Popover>
  );
}
