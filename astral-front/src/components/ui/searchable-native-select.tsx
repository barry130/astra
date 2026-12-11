'use client';

import { useEffect, useId, useRef, useState, type ComponentProps } from 'react';
import { ChevronDown } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import {
  nativeSelectOptions,
  SELECT_POPUP_CLASS,
  SelectSearchMenu,
  selectPopupStyle,
  selectTriggerDisplayClass,
} from '@/components/ui/select-search';
import { cn } from '@/lib/utils';

/** Searchable presentation with a native select for form values and real change events. */
export function SearchableNativeSelect({
  children,
  value,
  defaultValue,
  onChange,
  className,
  style,
  id,
  disabled,
  multiple,
  form,
  searchable = true,
  ref: forwardedRef,
  onInvalid,
  ...props
}: ComponentProps<'select'> & { searchable?: boolean }) {
  const generatedId = useId();
  const native = useRef<HTMLSelectElement | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const options = nativeSelectOptions(children);
  const [inner, setInner] = useState(defaultValue ?? (multiple ? [] : (options[0]?.value ?? '')));
  const current = value ?? inner;
  const selected = Array.isArray(current) ? current.map(String) : [String(current)];
  useEffect(() => {
    const element = native.current;
    if (!element) return;
    let active = true;
    let resetTimer: ReturnType<typeof setTimeout> | undefined;
    const sync = () => {
      if (value === undefined) {
        setInner(
          multiple ? Array.from(element.selectedOptions, (option) => option.value) : element.value,
        );
      } else {
        const values = new Set(Array.isArray(value) ? value.map(String) : [String(value)]);
        for (const option of element.options) option.selected = values.has(option.value);
      }
    };
    // Native selects may choose a new first option when async options change.
    sync();
    const owner = element.form;
    const reset = (event: Event) => {
      // Browser-triggered reset can run microtasks before the default reset action.
      clearTimeout(resetTimer);
      resetTimer = setTimeout(() => {
        if (active && !event.defaultPrevented) sync();
      }, 0);
    };
    owner?.addEventListener('reset', reset);
    return () => {
      active = false;
      clearTimeout(resetTimer);
      owner?.removeEventListener('reset', reset);
    };
  }, [children, defaultValue, form, multiple, value]);
  return (
    <Popover
      open={!disabled && open}
      onOpenChange={(next) => {
        if (!disabled) setOpen(next);
      }}
    >
      <PopoverTrigger asChild>
        <button
          ref={trigger}
          type="button"
          id={id ?? generatedId}
          role="combobox"
          aria-label={props['aria-label']}
          aria-labelledby={props['aria-labelledby']}
          aria-describedby={props['aria-describedby']}
          aria-invalid={props['aria-invalid']}
          aria-required={props.required}
          disabled={disabled}
          aria-expanded={open}
          aria-haspopup="listbox"
          data-slot="searchable-select-trigger"
          style={style}
          className={cn(
            'bg-card text-foreground h-9 w-full min-w-0 cursor-pointer gap-2 rounded-lg border border-[color:var(--color-border)] px-3 text-left text-[13.5px] shadow-[var(--shadow-xs)] transition-[color,box-shadow,border-color,background-color] outline-none hover:border-[color:color-mix(in_srgb,var(--color-brand)_28%,var(--color-border))] focus-visible:border-[color:var(--color-brand)] focus-visible:ring-[3px] focus-visible:ring-[color:color-mix(in_srgb,var(--color-brand)_18%,transparent)] disabled:cursor-not-allowed disabled:opacity-50',
            open && 'border-[color:color-mix(in_srgb,var(--color-brand)_40%,var(--color-border))]',
            className,
            selectTriggerDisplayClass(className),
            'items-center justify-between whitespace-nowrap',
          )}
          onKeyDown={(event) => {
            if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
              event.preventDefault();
              setOpen(true);
            }
          }}
        >
          <span className="min-w-0 flex-1 truncate text-left">
            {options
              .filter((option) => selected.includes(option.value))
              .map((option) => option.label)
              .reduce<React.ReactNode[]>(
                (labels, label, index) => [...labels, ...(index ? ['、'] : []), label],
                [],
              )}
          </span>
          <ChevronDown
            className={cn(
              'text-muted-foreground size-4 shrink-0 transition-transform duration-150',
              open && 'rotate-180',
            )}
            aria-hidden
          />
        </button>
      </PopoverTrigger>
      <select
        {...props}
        form={form}
        ref={(element) => {
          native.current = element;
          if (typeof forwardedRef === 'function') return forwardedRef(element);
          if (forwardedRef) forwardedRef.current = element;
        }}
        aria-hidden
        tabIndex={-1}
        style={{ display: 'none' }}
        disabled={disabled}
        multiple={multiple}
        value={value}
        defaultValue={defaultValue}
        onInvalid={(event) => {
          onInvalid?.(event);
          event.preventDefault();
          trigger.current?.focus();
        }}
        onChange={(event) => {
          setInner(
            multiple
              ? Array.from(event.target.selectedOptions, (option) => option.value)
              : event.target.value,
          );
          onChange?.(event);
        }}
      >
        {children}
      </select>
      <PopoverContent
        align="start"
        className={SELECT_POPUP_CLASS}
        style={selectPopupStyle(searchable)}
      >
        <SelectSearchMenu
          options={options}
          multiple={multiple}
          searchable={searchable}
          isSelected={(next) => selected.includes(next)}
          onSelect={(option) => {
            const element = native.current;
            if (!element || element.matches(':disabled')) return;
            if (multiple) {
              for (const item of element.options)
                if (item.value === option.value) item.selected = !item.selected;
            } else element.value = option.value;
            element.dispatchEvent(new Event('change', { bubbles: true }));
            if (!multiple) setOpen(false);
          }}
        />
      </PopoverContent>
    </Popover>
  );
}
