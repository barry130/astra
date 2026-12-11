'use client';

import {
  Children,
  isValidElement,
  useId,
  useRef,
  useState,
  type CSSProperties,
  type ReactNode,
} from 'react';
import { Check, Search, X } from 'lucide-react';
import { cn } from '@/lib/utils';

export const SELECT_POPUP_CLASS =
  'w-auto overflow-hidden rounded-xl border border-[color:var(--color-border)] bg-popover p-1.5 text-popover-foreground shadow-[var(--shadow-md)]';

export function selectPopupStyle(searchable = true): CSSProperties {
  const minBase = searchable ? '11rem' : '5.5rem';
  return {
    minWidth: `min(max(var(--radix-popover-trigger-width, ${minBase}), ${minBase}), calc(100vw - 2rem))`,
    maxWidth: 'min(26rem, calc(100vw - 2rem))',
  };
}

export function selectTriggerDisplayClass(className?: string): string | undefined {
  if (className && /\bhidden\b/.test(className)) return undefined;
  if (className && /\binline-flex\b/.test(className)) return 'inline-flex';
  return 'flex';
}

/** Read visible JSX text, rather than searching for "[object Object]" in rich labels. */
export function selectText(node: ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  if (Array.isArray(node)) return node.map(selectText).join('');
  if (isValidElement<{ children?: ReactNode }>(node)) return selectText(node.props.children);
  return '';
}

export function matchesSelectSearch(query: string, ...parts: ReactNode[]): boolean {
  const keyword = query.trim().toLocaleLowerCase();
  return !keyword || parts.some((part) => selectText(part).toLocaleLowerCase().includes(keyword));
}

export interface SearchOption<V = string> {
  value: V;
  label?: ReactNode;
  disabled?: boolean;
  searchText?: string;
  group?: string;
}

export function SelectSearchInput({
  value,
  onChange,
  ...props
}: Omit<React.ComponentProps<'input'>, 'onChange' | 'value'> & {
  value: string;
  onChange: (value: string) => void;
}) {
  return (
    <div className="bg-muted/65 focus-within:bg-card mb-1.5 flex items-center gap-1.5 rounded-lg border border-transparent px-2.5 transition-colors focus-within:border-[color:color-mix(in_srgb,var(--color-brand)_26%,var(--color-border))]">
      <Search className="text-muted-foreground/80 size-3.5 shrink-0" aria-hidden />
      <input
        type="text"
        autoComplete="off"
        aria-label="搜索选项"
        placeholder="搜索选项…"
        className="text-foreground placeholder:text-muted-foreground/75 h-8 min-w-0 flex-1 bg-transparent text-[13px] outline-none focus-visible:shadow-none!"
        value={value}
        onChange={(event) => onChange(event.target.value)}
        {...props}
      />
      {value ? (
        <button
          type="button"
          tabIndex={-1}
          aria-label="清空搜索"
          onClick={() => onChange('')}
          className="text-muted-foreground hover:bg-accent hover:text-foreground inline-flex size-5 shrink-0 cursor-pointer items-center justify-center rounded-md transition-colors focus-visible:shadow-none!"
        >
          <X className="size-3" aria-hidden />
        </button>
      ) : null}
    </div>
  );
}

/** Shared popup for single, multiple, remote and native-select adapters. */
export function SelectSearchMenu<V>({
  options,
  isSelected,
  onSelect,
  multiple = false,
  searchable = true,
  query,
  onQueryChange,
  filter,
  emptyText = '无匹配选项',
  onCreate,
}: {
  options: SearchOption<V>[];
  isSelected: (value: V) => boolean;
  onSelect: (option: SearchOption<V>) => void;
  multiple?: boolean;
  searchable?: boolean;
  query?: string;
  onQueryChange?: (query: string) => void;
  filter?: false | ((query: string, option: SearchOption<V>) => boolean);
  emptyText?: ReactNode;
  onCreate?: (value: string) => void;
}) {
  const [innerQuery, setInnerQuery] = useState('');
  const keyword = query ?? innerQuery;
  const listId = useId();
  const input = useRef<HTMLInputElement>(null);
  const list = useRef<HTMLDivElement>(null);
  const updateQuery = (next: string) => {
    setInnerQuery(next);
    onQueryChange?.(next);
  };
  const visible = options.filter((option) =>
    !keyword || filter === false
      ? true
      : filter
        ? filter(keyword, option)
        : matchesSelectSearch(keyword, option.label, String(option.value ?? ''), option.searchText),
  );
  const enabledButtons = () =>
    Array.from(
      list.current?.querySelectorAll<HTMLButtonElement>('[role="option"]:not(:disabled)') ?? [],
    );
  const choose = (option: SearchOption<V>) => {
    if (option.disabled) return;
    onSelect(option);
    if (multiple) {
      updateQuery('');
      input.current?.focus();
    }
  };
  return (
    <>
      {searchable && (
        <SelectSearchInput
          ref={input}
          value={keyword}
          onChange={updateQuery}
          aria-controls={listId}
          onKeyDown={(event) => {
            if (event.nativeEvent.isComposing || event.keyCode === 229) return;
            if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
              event.preventDefault();
              const buttons = enabledButtons();
              (event.key === 'ArrowDown' ? buttons[0] : buttons.at(-1))?.focus();
            } else if (event.key === 'Enter') {
              event.preventDefault();
              if (onCreate && keyword.trim()) {
                onCreate(keyword.trim());
                updateQuery('');
              } else {
                const first = visible.find((option) => !option.disabled);
                if (first) choose(first);
              }
            }
          }}
        />
      )}
      <div
        ref={list}
        id={listId}
        role="listbox"
        aria-label="可选项"
        aria-multiselectable={multiple || undefined}
        className="[&::-webkit-scrollbar-thumb]:bg-border max-h-64 space-y-0.5 overflow-y-auto overscroll-contain pr-0.5 [scrollbar-width:thin] [&::-webkit-scrollbar]:w-1.5 [&::-webkit-scrollbar-thumb]:rounded-full"
        onKeyDown={(event) => {
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          const buttons = enabledButtons();
          const index = buttons.indexOf(document.activeElement as HTMLButtonElement);
          if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
            event.preventDefault();
            if (event.key === 'ArrowUp' && index <= 0 && searchable) input.current?.focus();
            else {
              const next =
                event.key === 'Home'
                  ? 0
                  : event.key === 'End'
                    ? buttons.length - 1
                    : (index + (event.key === 'ArrowDown' ? 1 : -1) + buttons.length) %
                      buttons.length;
              buttons[next]?.focus();
            }
          }
        }}
      >
        {visible.length === 0 ? (
          <p role="status" className="text-muted-foreground px-3 py-6 text-center text-[13px]">
            {emptyText}
          </p>
        ) : (
          visible.map((option, index) => (
            <div key={`${String(option.value)}-${index}`}>
              {option.group && option.group !== visible[index - 1]?.group && (
                <div
                  className={cn(
                    'text-muted-foreground px-2.5 pt-2 pb-1 text-[11px] font-medium tracking-wide',
                    index > 0 && 'border-border/60 mt-1 border-t',
                  )}
                >
                  {option.group}
                </div>
              )}
              <button
                type="button"
                role="option"
                aria-selected={isSelected(option.value)}
                disabled={option.disabled}
                onClick={() => choose(option)}
                className={cn(
                  'flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg px-2.5 py-1.5 text-left text-[13.5px] leading-5 transition-colors outline-none focus-visible:shadow-none! disabled:cursor-not-allowed disabled:opacity-45',
                  isSelected(option.value)
                    ? 'bg-accent text-foreground font-medium'
                    : 'text-foreground/85 hover:bg-accent/70 hover:text-foreground focus-visible:bg-accent/80 focus-visible:text-foreground',
                )}
              >
                <span className="min-w-0 break-words">
                  {option.label ?? String(option.value ?? '')}
                </span>
                {isSelected(option.value) && (
                  <Check
                    className="text-foreground size-3.5 shrink-0"
                    strokeWidth={2.25}
                    aria-hidden
                  />
                )}
              </button>
            </div>
          ))
        )}
      </div>
      {onCreate && keyword.trim() && (
        <button
          type="button"
          className="border-border text-foreground hover:bg-accent mt-1.5 flex w-full cursor-pointer items-center gap-1.5 rounded-lg border border-dashed px-2.5 py-1.5 text-left text-[13px] transition-colors focus-visible:shadow-none!"
          onClick={() => {
            onCreate(keyword.trim());
            updateQuery('');
            input.current?.focus();
          }}
        >
          添加「{keyword.trim()}」
        </button>
      )}
    </>
  );
}

/** Native option/optgroup children retain their original value, label and disabled state. */
export function nativeSelectOptions(
  children: ReactNode,
  group?: string,
  disabled = false,
): SearchOption<string>[] {
  return Children.toArray(children).flatMap((child) => {
    if (
      !isValidElement<{
        value?: string | number;
        label?: string;
        disabled?: boolean;
        children?: ReactNode;
      }>(child)
    )
      return [];
    if (child.type === 'option')
      return [
        {
          value: String(child.props.value ?? selectText(child.props.children)),
          label: child.props.label ?? child.props.children,
          disabled: disabled || child.props.disabled,
          group,
        },
      ];
    return nativeSelectOptions(
      child.props.children,
      child.type === 'optgroup' ? child.props.label : group,
      disabled || child.props.disabled,
    );
  });
}
