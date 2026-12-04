import * as React from 'react';
import { Slot } from '@radix-ui/react-slot';
import { cva, type VariantProps } from 'class-variance-authority';

import { cn } from '@/lib/utils';

const buttonVariants = cva(
  "inline-flex items-center justify-center gap-2 whitespace-nowrap rounded-lg text-[13.5px] font-medium transition-[background-color,border-color,color,box-shadow] disabled:pointer-events-none disabled:opacity-45 [&_svg]:pointer-events-none [&_svg:not([class*='size-'])]:size-4 [&_svg]:shrink-0 outline-none focus-visible:border-ring focus-visible:ring-ring/25 focus-visible:ring-[3px] cursor-pointer",
  {
    variants: {
      variant: {
        default:
          'bg-primary text-primary-foreground shadow-[var(--shadow-xs)] hover:bg-[var(--color-brand-hover)] disabled:shadow-none',
        destructive:
          'bg-destructive text-destructive-foreground shadow-[var(--shadow-xs)] hover:bg-destructive/90',
        outline:
          'border border-[color:var(--color-border)] bg-card text-[color:var(--color-text-secondary)] shadow-[var(--shadow-xs)] hover:border-[color:color-mix(in_srgb,var(--color-brand)_35%,var(--color-border))] hover:bg-[var(--color-bg-tint)] hover:text-[color:var(--color-text)]',
        secondary:
          'bg-[var(--color-bg-tint)] text-[color:var(--color-text)] border border-transparent hover:bg-[var(--color-brand-soft)] hover:text-[color:var(--color-brand-text)]',
        ghost:
          'text-[color:var(--color-text-secondary)] hover:bg-[var(--color-bg-tint)] hover:text-[color:var(--color-text)]',
        link: 'text-[color:var(--color-brand-text)] underline-offset-4 hover:underline',
      },
      size: {
        default: 'h-9 px-4 has-[>svg]:px-3',
        sm: 'h-8 rounded-lg gap-1.5 px-3 text-[13px] has-[>svg]:px-2.5',
        lg: 'h-11 rounded-lg px-6 text-[14px] has-[>svg]:px-5',
        icon: 'size-9 rounded-lg',
      },
    },
    defaultVariants: {
      variant: 'default',
      size: 'default',
    },
  },
);

function Button({
  className,
  variant,
  size,
  asChild = false,
  ...props
}: React.ComponentProps<'button'> &
  VariantProps<typeof buttonVariants> & {
    asChild?: boolean;
  }) {
  const Comp = asChild ? Slot : 'button';

  return (
    <Comp
      data-slot="button"
      className={cn(buttonVariants({ variant, size, className }))}
      {...props}
    />
  );
}

export { Button, buttonVariants };
