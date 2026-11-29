import type { ReactNode } from 'react';
import { cn } from '@/lib/utils';

export interface SetupStepsProps {
  steps: Array<{
    title: string;
    description?: ReactNode;
    onClick?: () => void;
  }>;
  current?: number;
}

export function SetupSteps({ steps, current }: SetupStepsProps) {
  return (
    <ol className="flex flex-col gap-4 sm:flex-row sm:gap-6" aria-label="配置步骤">
      {steps.map((step, index) => (
        <li
          key={step.title}
          aria-current={current === index ? 'step' : undefined}
          className="flex min-w-0 flex-1 items-start gap-3"
        >
          <span
            className={cn(
              'flex size-7 shrink-0 items-center justify-center rounded-full border text-xs font-semibold',
              current === index
                ? 'border-primary bg-primary text-primary-foreground'
                : 'border-border bg-muted text-muted-foreground',
            )}
          >
            {index + 1}
          </span>
          <div className="min-w-0 pt-0.5">
            {step.onClick ? (
              <button
                type="button"
                onClick={step.onClick}
                className="focus-visible:outline-ring text-left text-sm font-medium underline-offset-4 hover:underline focus-visible:outline-2"
              >
                {step.title}
              </button>
            ) : (
              <p className="text-sm font-medium">{step.title}</p>
            )}
            {step.description ? (
              <p className="text-muted-foreground mt-1 text-xs leading-relaxed">
                {step.description}
              </p>
            ) : null}
          </div>
        </li>
      ))}
    </ol>
  );
}
