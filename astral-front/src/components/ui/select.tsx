'use client';

import * as React from 'react';
import { ChevronDownIcon } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { SelectSearchMenu, selectText, type SearchOption } from '@/components/ui/select-search';
import { cn } from '@/lib/utils';

interface SelectContextValue {
  value: string;
  disabled?: boolean;
  open: boolean;
  setOpen: (open: boolean) => void;
  choose: (value: string) => void;
  options: SearchOption[];
}
const SelectContext = React.createContext<SelectContextValue | null>(null);
function useSelect() {
  const context = React.useContext(SelectContext);
  if (!context) throw new Error('Select components must be used inside Select');
  return context;
}
function collectOptions(children: React.ReactNode, group?: string): SearchOption[] {
  return React.Children.toArray(children).flatMap((child) => {
    if (
      !React.isValidElement<{
        value: string;
        disabled?: boolean;
        textValue?: string;
        children?: React.ReactNode;
      }>(child)
    )
      return [];
    if (child.type === SelectItem)
      return [
        {
          value: child.props.value,
          label: child.props.children,
          disabled: child.props.disabled,
          searchText: child.props.textValue,
          group,
        },
      ];
    const label =
      child.type === SelectGroup
        ? React.Children.toArray(child.props.children).find(
            (item) => React.isValidElement(item) && item.type === SelectLabel,
          )
        : undefined;
    return collectOptions(
      child.props.children,
      React.isValidElement<{ children?: React.ReactNode }>(label)
        ? selectText(label.props.children)
        : group,
    );
  });
}
function Select({
  value,
  defaultValue = '',
  onValueChange,
  open,
  defaultOpen = false,
  onOpenChange,
  disabled,
  children,
  name,
  required,
  form,
  autoComplete,
  dir,
}: {
  value?: string;
  defaultValue?: string;
  onValueChange?: (value: string) => void;
  open?: boolean;
  defaultOpen?: boolean;
  onOpenChange?: (open: boolean) => void;
  disabled?: boolean;
  children?: React.ReactNode;
  name?: string;
  required?: boolean;
  form?: string;
  autoComplete?: string;
  dir?: 'ltr' | 'rtl';
}) {
  const [innerValue, setInnerValue] = React.useState(defaultValue);
  const [innerOpen, setInnerOpen] = React.useState(defaultOpen);
  const native = React.useRef<HTMLSelectElement>(null);
  const options = React.useMemo(() => collectOptions(children), [children]);
  const current = value ?? innerValue;
  const isOpen = !disabled && (open ?? innerOpen);
  React.useEffect(() => {
    const element = native.current;
    const owner = element?.form;
    if (!element || !owner) return;
    let active = true;
    let resetTimer: ReturnType<typeof setTimeout> | undefined;
    const reset = (event: Event) => {
      // Wait until the native default action has restored the form controls.
      clearTimeout(resetTimer);
      resetTimer = setTimeout(() => {
        if (!active || event.defaultPrevented) return;
        const next = value ?? defaultValue;
        element.value = next;
        if (value === undefined) setInnerValue(next);
      }, 0);
    };
    owner.addEventListener('reset', reset);
    return () => {
      active = false;
      clearTimeout(resetTimer);
      owner.removeEventListener('reset', reset);
    };
  }, [defaultValue, form, name, required, value]);
  const setOpen = (next: boolean) => {
    if (disabled) return;
    setInnerOpen(next);
    onOpenChange?.(next);
  };
  const commit = (next: string) => {
    if (disabled) return;
    setInnerValue(next);
    onValueChange?.(next);
    setOpen(false);
  };
  return (
    <SelectContext.Provider
      value={{
        value: current,
        disabled,
        open: isOpen,
        setOpen,
        options,
        choose: (next) => {
          if (native.current) {
            native.current.value = next;
            native.current.dispatchEvent(new Event('change', { bubbles: true }));
          } else commit(next);
        },
      }}
    >
      <Popover open={isOpen} onOpenChange={setOpen}>
        {name || required ? (
          <select
            ref={native}
            name={name}
            required={required}
            form={form}
            autoComplete={autoComplete}
            disabled={disabled}
            value={current}
            onChange={(event) => commit(event.target.value)}
            aria-hidden
            tabIndex={-1}
            style={{ display: 'none' }}
            onInvalid={(event) => {
              event.preventDefault();
              setOpen(true);
            }}
          >
            <option value="" />
            {options.map((option) => (
              <option key={option.value} value={option.value} disabled={option.disabled}>
                {selectText(option.label)}
              </option>
            ))}
          </select>
        ) : null}
        <span dir={dir} className="contents">
          {children}
        </span>
      </Popover>
    </SelectContext.Provider>
  );
}
function SelectTrigger({
  className,
  size = 'default',
  children,
  onKeyDown,
  disabled,
  ...props
}: React.ComponentProps<'button'> & { size?: 'sm' | 'default' }) {
  const context = useSelect();
  return (
    <PopoverTrigger asChild>
      <button
        type="button"
        data-slot="select-trigger"
        data-size={size}
        role="combobox"
        aria-expanded={context.open}
        aria-haspopup="listbox"
        disabled={disabled || context.disabled}
        data-placeholder={!context.value ? '' : undefined}
        className={cn(
          'border-input bg-card flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 py-2 text-[13.5px] whitespace-nowrap shadow-[var(--shadow-xs)] outline-none focus-visible:ring-2 disabled:cursor-not-allowed disabled:opacity-60',
          'data-[placeholder]:text-muted-foreground data-[size=default]:h-10 data-[size=sm]:h-9',
          className,
        )}
        onKeyDown={(event) => {
          onKeyDown?.(event);
          if (!event.defaultPrevented && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
            event.preventDefault();
            context.setOpen(true);
          }
        }}
        {...props}
      >
        {children}
        <ChevronDownIcon className="size-4 shrink-0 opacity-50" aria-hidden />
      </button>
    </PopoverTrigger>
  );
}
function SelectValue({
  placeholder,
  children,
  ...props
}: React.ComponentProps<'span'> & { placeholder?: React.ReactNode }) {
  const { value, options } = useSelect();
  return (
    <span data-slot="select-value" className="min-w-0 truncate" {...props}>
      {children ??
        (value ? (options.find((option) => option.value === value)?.label ?? value) : placeholder)}
    </span>
  );
}
function SelectContent({
  className,
  children: _children,
  position: _position,
  ...props
}: React.ComponentProps<typeof PopoverContent> & { position?: 'popper' | 'item-aligned' }) {
  const context = useSelect();
  return (
    <PopoverContent
      align="start"
      data-slot="select-content"
      className={cn(
        'w-auto max-w-[calc(100vw-2rem)] min-w-[max(var(--radix-popover-trigger-width),12rem)] p-1',
        className,
      )}
      {...props}
    >
      <SelectSearchMenu
        options={context.options}
        isSelected={(value) => value === context.value}
        onSelect={(option) => context.choose(option.value)}
      />
    </PopoverContent>
  );
}
// Collect descriptors before the popup mounts: filtering never loses the selected
// label, and asynchronous dictionary updates refresh it without reopening the list.
function SelectItem(
  _props: React.ComponentProps<'div'> & { value: string; disabled?: boolean; textValue?: string },
) {
  return null;
}
function SelectGroup(_props: React.ComponentProps<'div'>) {
  return null;
}
function SelectLabel(_props: React.ComponentProps<'div'>) {
  return null;
}
export { Select, SelectContent, SelectGroup, SelectItem, SelectLabel, SelectTrigger, SelectValue };
