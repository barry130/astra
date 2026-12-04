interface PageHeaderProps {
  eyebrow?: string;
  title: string;
  description?: string;
}

/** 内页标题与说明分栏，以留白和细线明确正文起点。 */
export function PageHeader({ eyebrow, title, description }: PageHeaderProps) {
  return (
    <header className="border-line mb-4 grid gap-6 border-b pb-10 sm:grid-cols-[minmax(0,1fr)_minmax(220px,360px)] sm:items-end sm:pb-14">
      <div>
        {eyebrow ? <p className="eyebrow">{eyebrow}</p> : null}
        <h1 className={`font-display text-ink ${eyebrow ? 'mt-4 ' : ''}text-[40px] leading-[1.2] font-semibold tracking-[-0.025em] sm:text-[64px]`}>
          {title}
        </h1>
      </div>
      {description ? (
        <p className="text-ink-soft max-w-xl text-[14px] leading-7 sm:justify-self-end">
          {description}
        </p>
      ) : null}
    </header>
  );
}
