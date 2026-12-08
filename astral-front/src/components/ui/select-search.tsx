'use client';

import { Children, isValidElement, useId, useRef, useState, type ReactNode } from 'react';
import { Check, Search } from 'lucide-react';
import { cn } from '@/lib/utils';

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
    <div className="border-border mb-1 flex items-center gap-2 border-b px-2 pb-1">
      <Search className="text-muted-foreground size-3.5 shrink-0" aria-hidden />
      <input
        type="text"
        autoComplete="off"
        aria-label="搜索选项"
        placeholder="搜索名称或编码…"
        className="placeholder:text-muted-foreground h-8 min-w-0 flex-1 bg-transparent text-sm outline-none"
        value={value}
        onChange={(event) => onChange(event.target.value)}
        {...props}
      />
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
        className="max-h-64 overflow-y-auto overscroll-contain"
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
          <p role="status" className="text-muted-foreground px-2 py-4 text-center text-sm">
            {emptyText}
          </p>
        ) : (
          visible.map((option, index) => (
            <div key={`${String(option.value)}-${index}`}>
              {option.group && option.group !== visible[index - 1]?.group && (
                <div className="text-muted-foreground px-2 py-1 text-xs">{option.group}</div>
              )}
              <button
                type="button"
                role="option"
                aria-selected={isSelected(option.value)}
                disabled={option.disabled}
                onClick={() => choose(option)}
                className={cn(
                  'hover:bg-accent focus:bg-accent flex w-full cursor-pointer items-center justify-between gap-3 rounded-sm px-2 py-1.5 text-left text-sm outline-none disabled:cursor-not-allowed disabled:opacity-50',
                  isSelected(option.value) && 'bg-accent',
                )}
              >
                <span className="min-w-0 break-words">
                  {option.label ?? String(option.value ?? '')}
                </span>
                {isSelected(option.value) && <Check className="size-3.5 shrink-0" aria-hidden />}
              </button>
            </div>
          ))
        )}
      </div>
      {onCreate && keyword.trim() && (
        <button
          type="button"
          className="border-border mt-1 w-full border-t px-2 py-2 text-left text-sm"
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
