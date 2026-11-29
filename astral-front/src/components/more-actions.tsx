import type { ReactNode } from 'react';
import { Button } from '@/components/ui/button';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';

export interface MoreActionsProps {
  label: string;
  children: ReactNode;
}

export function MoreActions({ label, children }: MoreActionsProps) {
  return (
    <Popover>
      <PopoverTrigger asChild>
        <Button variant="ghost" size="sm" aria-label={`${label}的更多操作`}>
          更多
        </Button>
      </PopoverTrigger>
      <PopoverContent
        align="end"
        className="w-48 space-y-1 p-2 [&>button]:w-full [&>button]:justify-start"
      >
        {children}
      </PopoverContent>
    </Popover>
  );
}
