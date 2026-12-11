'use client';

/**
 * antd 兼容层：输入类控件
 *
 * Input（含 Password / TextArea / Search）、InputNumber、Select（含 Option / OptGroup）、
 * Switch、Radio（含 Group / Button）、Checkbox、AutoComplete、
 * DatePicker（含 RangePicker）、TreeSelect、Upload（含 Dragger）
 *
 * 全部保持 antd 的 props 形状，业务页只换 import 来源。
 */

import {
  Children,
  isValidElement,
  useCallback,
  useMemo,
  useRef,
  useState,
  type AriaAttributes,
  type ChangeEvent,
  type CSSProperties,
  type DragEvent,
  type KeyboardEvent,
  type MouseEvent as ReactMouseEvent,
  type ReactNode,
} from 'react';
import dayjs, { type Dayjs } from 'dayjs';
import { Check, ChevronDown, Eye, EyeOff, Loader2, Search, X } from 'lucide-react';

import { Dialog, DialogContent, DialogTitle } from '@/components/ui/dialog';
import { Popover, PopoverAnchor, PopoverContent, PopoverTrigger } from '@/components/ui/popover';
import { cn } from '@/lib/utils';
import {
  matchesSelectSearch,
  SELECT_POPUP_CLASS,
  selectPopupStyle,
  SelectSearchInput,
  SelectSearchMenu,
  selectText,
  selectTriggerDisplayClass,
} from '@/components/ui/select-search';

/* ================================================================ 通用样式 */

const SIZE_H: Record<string, string> = {
  small: 'h-8 text-[13px]',
  middle: 'h-9 text-[13.5px]',
  default: 'h-9 text-[13.5px]',
  large: 'h-11 text-[14px]',
};

const FIELD_BASE =
  'w-full min-w-0 rounded-lg border border-[color:var(--color-border)] bg-card px-3 py-1 text-[color:var(--color-text)] shadow-[var(--shadow-xs)] outline-none transition-[color,box-shadow,border-color] placeholder:text-[color:var(--color-text-tertiary)] hover:border-[color:color-mix(in_srgb,var(--color-brand)_28%,var(--color-border))] focus-visible:border-[color:var(--color-brand)] focus-visible:ring-[3px] focus-visible:ring-[color:color-mix(in_srgb,var(--color-brand)_18%,transparent)] disabled:cursor-not-allowed disabled:bg-[var(--color-bg-tint)] disabled:opacity-60';

function inputClasses(className?: string) {
  const layout: string[] = [];
  const field: string[] = [];
  for (const token of className?.split(/\s+/) ?? []) {
    const target = /(?:^|:)-?(?:w-|min-w-|max-w-|basis-|flex-|grow|shrink|m[trblxyse]?-)/.test(
      token,
    )
      ? layout
      : field;
    target.push(token);
  }
  return { layout: layout.join(' '), field: field.join(' ') };
}

/* ================================================================ Input */

export interface InputProps extends AriaAttributes {
  value?: string | number;
  defaultValue?: string | number;
  onChange?: (e: ChangeEvent<HTMLInputElement>) => void;
  onPressEnter?: (e: KeyboardEvent<HTMLInputElement>) => void;
  onKeyDown?: (e: KeyboardEvent<HTMLInputElement>) => void;
  placeholder?: string;
  type?: string;
  size?: 'small' | 'middle' | 'large';
  disabled?: boolean;
  readOnly?: boolean;
  allowClear?: boolean;
  prefix?: ReactNode;
  suffix?: ReactNode;
  addonBefore?: ReactNode;
  addonAfter?: ReactNode;
  maxLength?: number;
  autoFocus?: boolean;
  autoComplete?: string;
  status?: 'error' | 'warning';
  className?: string;
  style?: CSSProperties;
  id?: string;
  name?: string;
  title?: string;
  onBlur?: () => void;
  onFocus?: () => void;
  /** 点击 allowClear 的清除按钮时触发 */
  onClear?: () => void;
  /** 无障碍：与外部 label 关联 */
  'aria-label'?: string;
}

function InputBase({
  value,
  defaultValue,
  onChange,
  onPressEnter,
  onKeyDown,
  placeholder,
  type = 'text',
  size = 'middle',
  disabled,
  readOnly,
  allowClear,
  prefix,
  suffix,
  addonBefore,
  addonAfter,
  maxLength,
  autoFocus,
  autoComplete,
  status,
  className,
  style,
  id,
  name,
  title,
  onBlur,
  onFocus,
  onClear,
  ...aria
}: InputProps) {
  const fieldRef = useRef<HTMLInputElement>(null);
  const [inner, setInner] = useState<string>(
    defaultValue === undefined ? '' : String(defaultValue),
  );
  const controlled = value !== undefined;
  const current = controlled ? (value === null || value === undefined ? '' : String(value)) : inner;
  const classes = inputClasses(className);

  const handleChange = (e: ChangeEvent<HTMLInputElement>) => {
    if (!controlled) setInner(e.target.value);
    onChange?.(e);
  };

  // 宽度类样式要落到**外层包装**上，而不是内层 <input>。
  // 原因：外层包装是 w-full、内层 input 也是 w-full，调用方的 `style={{ width: 220 }}`
  // 如果只作用在内层，外层依旧占满整行 —— 在 `.filter-bar`（flex + space-between）里
  // 就会把右侧按钮挤到第二行，表现为「搜索 + 新建」莫名变成两行。
  // 内联 style 优先级高于 w-full 类，所以：无 style → 保持 w-full（表单里照常填满），
  // 有 style.width → 按调用方给的宽度。其余样式（如 textAlign）仍留给 input。
  const { width, minWidth, maxWidth, ...restStyle } = style ?? {};
  const widthStyle: CSSProperties = {};
  if (width !== undefined) widthStyle.width = width;
  if (minWidth !== undefined) widthStyle.minWidth = minWidth;
  if (maxWidth !== undefined) widthStyle.maxWidth = maxWidth;

  const inputEl = (
    <input
      ref={fieldRef}
      id={id}
      name={name}
      title={title}
      type={type}
      value={current}
      onChange={handleChange}
      onKeyDown={(e) => {
        onKeyDown?.(e);
        if (e.key === 'Enter' && !e.nativeEvent.isComposing) onPressEnter?.(e);
      }}
      onBlur={onBlur}
      onFocus={onFocus}
      placeholder={placeholder}
      disabled={disabled}
      readOnly={readOnly}
      maxLength={maxLength}
      autoFocus={autoFocus}
      autoComplete={autoComplete}
      {...Object.fromEntries(Object.entries(aria).filter(([key]) => key.startsWith('aria-')))}
      className={cn(FIELD_BASE, SIZE_H[size] ?? SIZE_H.middle, classes.field)}
      style={restStyle}
    />
  );

  const clearable = allowClear && !disabled && !readOnly && current !== '';
  const hasAffix = prefix || suffix || allowClear || addonBefore || addonAfter;

  if (!hasAffix) {
    return (
      <span
        className={cn(
          'relative inline-flex w-full min-w-0',
          status === 'error' && 'text-destructive',
          classes.layout,
        )}
        style={widthStyle}
      >
        {inputEl}
      </span>
    );
  }

  const box = (
    <span className="relative flex w-full items-center">
      {prefix ? (
        <span className="text-muted-foreground pointer-events-none absolute left-2.5 flex">
          {prefix}
        </span>
      ) : null}
      <span
        className={cn(
          'w-full',
          prefix && '[&>input]:pl-8',
          (suffix || clearable) && '[&>input]:pr-8',
          suffix && clearable && '[&>input]:pr-16',
        )}
      >
        {inputEl}
      </span>
      {suffix ? (
        <span className="text-muted-foreground absolute right-2.5 flex">{suffix}</span>
      ) : null}
      {clearable ? (
        <button
          type="button"
          aria-label="清空"
          className={cn(
            'text-muted-foreground/60 hover:text-foreground absolute cursor-pointer rounded-sm',
            suffix ? 'right-9' : 'right-2',
          )}
          onMouseDown={(event) => event.preventDefault()}
          onClick={() => {
            if (!controlled) setInner('');
            onChange?.({ target: { value: '' } } as unknown as ChangeEvent<HTMLInputElement>);
            onClear?.();
            fieldRef.current?.focus();
          }}
        >
          <X className="size-3.5" />
        </button>
      ) : null}
    </span>
  );

  if (!addonBefore && !addonAfter) {
    // 同上：宽度由这个包装层决定（无 style 时 w-full 填满，有 style.width 时按调用方）
    return (
      <span
        className={cn('relative inline-flex w-full min-w-0', classes.layout)}
        style={widthStyle}
      >
        {box}
      </span>
    );
  }

  return (
    <span className={cn('flex w-full min-w-0 items-stretch', classes.layout)} style={widthStyle}>
      {addonBefore ? (
        <span className="border-input bg-muted text-muted-foreground inline-flex items-center rounded-l-md border border-r-0 px-3 text-sm">
          {addonBefore}
        </span>
      ) : null}
      <span
        className={cn(
          'min-w-0 flex-1',
          addonBefore && '[&>span>input]:rounded-l-none',
          addonAfter && '[&>span>input]:rounded-r-none',
        )}
      >
        {box}
      </span>
      {addonAfter ? (
        <span className="border-input bg-muted text-muted-foreground inline-flex items-center rounded-r-md border border-l-0 px-3 text-sm">
          {addonAfter}
        </span>
      ) : null}
    </span>
  );
}

/* ---------------- Input.Password ---------------- */

export function InputPassword(props: InputProps) {
  const [visible, setVisible] = useState(false);
  return (
    <InputBase
      {...props}
      type={visible ? 'text' : 'password'}
      suffix={
        <button
          type="button"
          aria-label={visible ? '隐藏密码' : '显示密码'}
          className="focus-visible:ring-ring cursor-pointer rounded-sm focus-visible:ring-2 focus-visible:outline-none disabled:cursor-not-allowed"
          onClick={() => setVisible((v) => !v)}
          disabled={props.disabled}
        >
          {visible ? <EyeOff className="size-4" /> : <Eye className="size-4" />}
        </button>
      }
    />
  );
}

/* ---------------- Input.TextArea ---------------- */

export interface TextAreaProps {
  value?: string;
  defaultValue?: string;
  onChange?: (e: ChangeEvent<HTMLTextAreaElement>) => void;
  placeholder?: string;
  rows?: number;
  maxLength?: number;
  disabled?: boolean;
  readOnly?: boolean;
  showCount?: boolean;
  autoSize?: boolean | { minRows?: number; maxRows?: number };
  className?: string;
  style?: CSSProperties;
  id?: string;
  status?: 'error' | 'warning';
  /** 回车发送/换行等快捷键需要拿到原生 keydown；缺少它时对话输入框无法拦截 Enter */
  onKeyDown?: (e: KeyboardEvent<HTMLTextAreaElement>) => void;
}

export function InputTextArea({
  value,
  defaultValue,
  onChange,
  placeholder,
  rows = 3,
  maxLength,
  disabled,
  readOnly,
  showCount,
  autoSize,
  className,
  style,
  id,
  onKeyDown,
}: TextAreaProps) {
  const [inner, setInner] = useState(defaultValue ?? '');
  const controlled = value !== undefined;
  const current = controlled ? (value ?? '') : inner;

  /**
   * autoSize 用 rows 近似实现：按换行数估算行高再夹到 [minRows, maxRows]。
   * 真正的像素级自适应要读 scrollHeight，那会引入布局抖动（每次输入都强制回流），
   * 对聊天输入框这种高频输入场景反而更差。
   */
  const computedRows = (() => {
    if (!autoSize) return rows;
    const conf = typeof autoSize === 'object' ? autoSize : {};
    const minRows = conf.minRows ?? 2;
    const maxRows = conf.maxRows ?? 6;
    const lineCount = current
      .split('\n')
      .reduce((sum, line) => sum + Math.max(1, Math.ceil(line.length / 80)), 0);
    return Math.min(maxRows, Math.max(minRows, lineCount));
  })();

  return (
    <span className="relative block w-full">
      <textarea
        id={id}
        value={current}
        onChange={(e) => {
          if (!controlled) setInner(e.target.value);
          onChange?.(e);
        }}
        onKeyDown={onKeyDown}
        placeholder={placeholder}
        rows={computedRows}
        maxLength={maxLength}
        disabled={disabled}
        readOnly={readOnly}
        className={cn(
          FIELD_BASE,
          'h-auto py-2 leading-relaxed',
          autoSize ? 'resize-none' : 'resize-y',
          className,
        )}
        style={style}
      />
      {showCount && maxLength ? (
        <span className="text-muted-foreground absolute right-2 bottom-1 text-xs">
          {current.length}/{maxLength}
        </span>
      ) : null}
    </span>
  );
}

/* ---------------- Input.Search ---------------- */

export interface InputSearchProps extends InputProps {
  onSearch?: (value: string, event?: unknown) => void;
  enterButton?: boolean | ReactNode;
  loading?: boolean;
}

export function InputSearch({
  onSearch,
  enterButton,
  loading,
  allowClear,
  ...rest
}: InputSearchProps) {
  const [inner, setInner] = useState<string>(
    rest.defaultValue === undefined ? '' : String(rest.defaultValue),
  );
  const controlled = rest.value !== undefined;
  const current = controlled ? String(rest.value ?? '') : inner;
  const classes = inputClasses(rest.className);

  const trigger = (v: string) => onSearch?.(v);

  // 宽度必须由**最外层**这个 span 承担。它下面还有「输入框 + 搜索按钮」两个子元素，
  // 若外层是 w-full，调用方的 style={{ width: 300 }} 只会缩到内层，
  // 外层仍占满整行 —— 在 `.filter-bar`（flex + space-between）里就会把右侧
  // 「新建」按钮挤到第二行，表现为工具栏莫名变成两行。
  // 无 width 时才用 w-full，保证放在窄容器里仍能填满。
  const { width, minWidth, maxWidth, ...innerStyle } = rest.style ?? {};
  const outerStyle: CSSProperties = {};
  if (width !== undefined) outerStyle.width = width;
  if (minWidth !== undefined) outerStyle.minWidth = minWidth;
  if (maxWidth !== undefined) outerStyle.maxWidth = maxWidth;

  return (
    <span
      className={cn(
        'inline-flex min-w-0 items-stretch',
        width === undefined && 'w-full',
        classes.layout,
      )}
      style={outerStyle}
    >
      <span className="min-w-0 flex-1">
        <InputBase
          {...rest}
          // 与右侧搜索按钮拼成一体：左边圆角保留，右边直角（否则两个圆角之间露缝）
          className={cn('rounded-r-none', classes.field)}
          style={innerStyle}
          allowClear={allowClear}
          prefix={rest.prefix ?? <Search className="size-3.5" />}
          value={current}
          onChange={(e) => {
            if (!controlled) setInner(e.target.value);
            rest.onChange?.(e);
          }}
          onPressEnter={(event) => {
            rest.onPressEnter?.(event);
            if (!event.defaultPrevented && !loading) trigger(current);
          }}
        />
      </span>
      <button
        type="button"
        aria-label="搜索"
        disabled={rest.disabled || loading}
        onClick={() => trigger(current)}
        className={cn(
          'border-input bg-secondary text-muted-foreground hover:bg-accent hover:text-foreground ml-[-1px] inline-flex shrink-0 cursor-pointer items-center gap-1 rounded-r-lg border px-3 text-sm transition-colors disabled:opacity-50',
          SIZE_H[rest.size ?? 'middle'],
        )}
      >
        {loading ? <Loader2 className="size-4 animate-spin" /> : null}
        {/* enterButton 未传时不能留空按钮：渲染放大镜，否则筛选条上出现一块空白灰块 */}
        {enterButton && enterButton !== true ? enterButton : <Search className="size-4" />}
      </button>
    </span>
  );
}

/* ---------------- Input.Group ---------------- */

export function InputGroup({
  children,
  className,
  style,
  compact,
}: {
  children?: ReactNode;
  className?: string;
  style?: CSSProperties;
  compact?: boolean;
}) {
  return (
    <span
      className={cn(
        'inline-flex w-full items-stretch',
        compact &&
          '[&>*]:rounded-none [&>*:first-child]:rounded-l-md [&>*:last-child]:rounded-r-md',
        className,
      )}
      style={style}
    >
      {children}
    </span>
  );
}

/* ================================================================ InputNumber */

export interface InputNumberProps {
  value?: number | null;
  defaultValue?: number | null;
  onChange?: (value: number | null) => void;
  min?: number;
  max?: number;
  step?: number;
  precision?: number;
  disabled?: boolean;
  placeholder?: string;
  size?: 'small' | 'middle' | 'large';
  style?: CSSProperties;
  className?: string;
  id?: string;
  status?: 'error' | 'warning';
  addonAfter?: ReactNode;
}

export function InputNumber({
  value,
  defaultValue,
  onChange,
  min,
  max,
  step,
  precision,
  disabled,
  placeholder,
  size = 'middle',
  style,
  className,
  id,
  addonAfter,
}: InputNumberProps) {
  const [inner, setInner] = useState<number | null>(defaultValue ?? null);
  const controlled = value !== undefined;
  const current = controlled ? value : inner;

  const resolvedStep = step ?? (precision !== undefined ? 1 / 10 ** precision : undefined);

  const emit = (raw: string) => {
    if (raw === '') {
      if (!controlled) setInner(null);
      onChange?.(null);
      return;
    }
    const n = Number(raw);
    if (Number.isNaN(n)) return;
    if (!controlled) setInner(n);
    onChange?.(n);
  };

  const numInput = (
    <input
      id={id}
      inputMode="decimal"
      type="number"
      value={current === null || current === undefined ? '' : String(current)}
      min={min}
      max={max}
      step={resolvedStep}
      onChange={(e) => emit(e.target.value)}
      placeholder={placeholder}
      disabled={disabled}
      className={cn(FIELD_BASE, SIZE_H[size] ?? SIZE_H.middle, 'tabular-nums', className)}
      style={addonAfter ? undefined : style}
    />
  );

  if (!addonAfter) return numInput;

  return (
    <span className="flex w-full items-stretch" style={style}>
      <span className="min-w-0 flex-1 [&>input]:rounded-r-none">{numInput}</span>
      <span className="border-input bg-muted text-muted-foreground inline-flex items-center rounded-r-md border border-l-0 px-3 text-sm">
        {addonAfter}
      </span>
    </span>
  );
}

/* ================================================================ Select */

export interface SelectOption {
  label?: ReactNode;
  /** Additional dictionary code or alias to match without changing the visible label. */
  searchText?: string;
  value?: string | number | boolean | null;
  disabled?: boolean;
}

export interface SelectProps extends AriaAttributes {
  value?: unknown;
  defaultValue?: unknown;
  onChange?: (value: any, option?: SelectOption | SelectOption[]) => void;
  options?: SelectOption[];
  children?: ReactNode;
  mode?: 'multiple' | 'tags';
  placeholder?: ReactNode;
  allowClear?: boolean;
  showSearch?: boolean;
  filterOption?: boolean | ((input: string, option: SelectOption) => boolean);
  optionFilterProp?: string;
  onSearch?: (value: string) => void;
  onSelect?: (value: any, option: SelectOption) => void;
  onDeselect?: (value: any, option: SelectOption) => void;
  disabled?: boolean;
  loading?: boolean;
  size?: 'small' | 'middle' | 'large';
  status?: 'error' | 'warning';
  tokenSeparators?: string[];
  maxTagCount?: number | 'responsive';
  notFoundContent?: ReactNode;
  className?: string;
  style?: CSSProperties;
  id?: string;
  /** 允许任意值（tags 模式自动开启） */
  dropdownStyle?: CSSProperties;
}

/** 从 `<Select.Option>` 子元素提取选项 */
function optionsFromChildren(children: ReactNode): SelectOption[] {
  const out: SelectOption[] = [];
  Children.forEach(children, (child) => {
    if (!isValidElement(child)) return;
    const props = child.props as {
      value?: any;
      disabled?: boolean;
      children?: ReactNode;
      searchText?: string;
    };
    if (props.children !== undefined && props.value === undefined) {
      out.push(...optionsFromChildren(props.children));
      return;
    }
    out.push({
      value: props.value,
      label: props.children,
      disabled: props.disabled,
      searchText: props.searchText,
    });
  });
  return out;
}

function SelectBase({
  value,
  defaultValue,
  onChange,
  options,
  children,
  mode,
  placeholder,
  allowClear,
  showSearch = true,
  filterOption,
  optionFilterProp,
  onSearch,
  onSelect,
  onDeselect,
  disabled,
  loading,
  size = 'middle',
  status,
  tokenSeparators: _tokenSeparators,
  maxTagCount,
  notFoundContent,
  className,
  style,
  id,
  'aria-label': ariaLabel,
  'aria-labelledby': ariaLabelledBy,
  'aria-describedby': ariaDescribedBy,
}: SelectProps) {
  const multiple = mode === 'multiple' || mode === 'tags';
  const [open, setOpen] = useState(false);
  const [keyword, setKeyword] = useState('');
  const [inner, setInner] = useState<any>(defaultValue);
  const controlled = value !== undefined;
  const current = controlled ? value : inner;

  const optionList = useMemo<SelectOption[]>(() => {
    if (options && options.length) return options;
    return optionsFromChildren(children);
  }, [options, children]);

  // 空串在单选下等价于「无值」：显示 placeholder 而不是一个看不见的空标签。
  // 与 antd 行为一致，也让父组件用 value='' 清空时能真正清掉（否则会退化成
  // 非受控模式、回落到内部旧状态，清空失效）。
  const isEmptyValue = (v: any) => v === undefined || v === null || v === '';
  const selected: any[] = multiple
    ? Array.isArray(current)
      ? current
      : isEmptyValue(current)
        ? []
        : [current]
    : isEmptyValue(current)
      ? []
      : [current];

  const labelOf = useCallback(
    (v: any): ReactNode => {
      const hit = optionList.find((o) => o.value === v);
      if (hit) return hit.label ?? String(v);
      return String(v);
    },
    [optionList],
  );

  const commit = (next: any, option?: SelectOption) => {
    if (!controlled) setInner(next);
    onChange?.(next, option);
  };

  const pick = (option: SelectOption) => {
    if (option.disabled) return;
    if (multiple) {
      const has = selected.some((v) => v === option.value);
      if (has) {
        commit(
          selected.filter((v) => v !== option.value),
          option,
        );
        onDeselect?.(option.value, option);
      } else {
        commit([...selected, option.value], option);
        onSelect?.(option.value, option);
      }
      setKeyword('');
      return;
    }
    commit(option.value, option);
    onSelect?.(option.value, option);
    setOpen(false);
    setKeyword('');
  };

  /** tags 模式：允许把输入的任意文本加为标签 */
  const commitKeywordAsTag = () => {
    if (mode !== 'tags' || !keyword.trim()) return;
    const v = keyword.trim();
    if (!selected.some((s) => s === v)) commit([...selected, v]);
    setKeyword('');
  };

  const clearAll = (e: ReactMouseEvent) => {
    e.stopPropagation();
    e.preventDefault();
    commit(multiple ? [] : undefined);
  };

  const shownTags =
    maxTagCount && typeof maxTagCount === 'number' ? selected.slice(0, maxTagCount) : selected;

  return (
    <Popover
      open={disabled ? false : open}
      onOpenChange={(next) => {
        if (disabled) return;
        setOpen(next);
        if (!next) {
          commitKeywordAsTag();
          setKeyword('');
        }
      }}
    >
      <PopoverTrigger asChild>
        <div
          id={id}
          aria-label={ariaLabel}
          aria-labelledby={ariaLabelledBy}
          aria-describedby={ariaDescribedBy}
          aria-haspopup="listbox"
          onKeyDown={(event) => {
            if (
              event.target !== event.currentTarget ||
              disabled ||
              event.nativeEvent.isComposing ||
              event.keyCode === 229
            )
              return;
            if (['Enter', ' ', 'ArrowDown', 'ArrowUp'].includes(event.key)) {
              event.preventDefault();
              setOpen(true);
            }
          }}
          role="combobox"
          aria-expanded={open}
          aria-disabled={disabled}
          tabIndex={disabled ? -1 : 0}
          className={cn(
            'bg-card w-full cursor-pointer gap-1.5 rounded-lg border border-[color:var(--color-border)] px-3 py-1 shadow-[var(--shadow-xs)] transition-[color,box-shadow,border-color,background-color] outline-none hover:border-[color:color-mix(in_srgb,var(--color-brand)_28%,var(--color-border))] focus-visible:border-[color:var(--color-brand)] focus-visible:ring-[3px] focus-visible:ring-[color:color-mix(in_srgb,var(--color-brand)_18%,transparent)]',
            open && 'border-[color:color-mix(in_srgb,var(--color-brand)_40%,var(--color-border))]',
            SIZE_H[size] ?? SIZE_H.middle,
            disabled && 'cursor-not-allowed opacity-50',
            status === 'error' && 'border-destructive',
            className,
            selectTriggerDisplayClass(className),
            'items-center',
          )}
          style={style}
        >
          <span className="flex min-w-0 flex-1 flex-wrap items-center gap-1 overflow-hidden">
            {selected.length === 0 ? (
              <span className="text-muted-foreground truncate">{placeholder}</span>
            ) : multiple ? (
              <>
                {shownTags.map((v) => (
                  <span
                    key={String(v)}
                    className="bg-secondary inline-flex max-w-[10rem] items-center gap-1 rounded px-1.5 py-0.5 text-xs"
                  >
                    <span className="truncate">{labelOf(v)}</span>
                    {/* disabled 时只读：antd 语义下禁用的 Select 标签不可移除，
                        否则只读态（如已发布的智能体版本）仍能改本地选中值 */}
                    {!disabled && (
                      <button
                        type="button"
                        aria-label="移除"
                        className="text-muted-foreground hover:text-foreground cursor-pointer"
                        onClick={(e) => {
                          e.stopPropagation();
                          commit(selected.filter((s) => s !== v));
                        }}
                      >
                        <X className="size-3" />
                      </button>
                    )}
                  </span>
                ))}
                {selected.length > shownTags.length ? (
                  <span className="text-muted-foreground text-xs">
                    +{selected.length - shownTags.length}
                  </span>
                ) : null}
              </>
            ) : (
              <span className="truncate">{labelOf(selected[0])}</span>
            )}
          </span>
          {loading ? <Loader2 className="text-muted-foreground size-3.5 animate-spin" /> : null}
          {allowClear && selected.length > 0 && !disabled ? (
            <button
              type="button"
              aria-label="清空"
              className="text-muted-foreground/60 hover:text-foreground cursor-pointer"
              onClick={clearAll}
            >
              <X className="size-3.5" />
            </button>
          ) : null}
          <ChevronDown
            className={cn(
              'text-muted-foreground size-3.5 shrink-0 transition-transform',
              open && 'rotate-180',
            )}
          />
        </div>
      </PopoverTrigger>

      {/* 下拉宽度随最长选项生长（antd popupMatchSelectWidth=false 的默认近似）：
          下限取触发器宽（窄选择器不缩）、上限钳在视口内，选项放不下时换行——
          固定等于触发器宽 + truncate 会把「PAYLOAD_FIELD（事件字段）」这类长标签截断。
          宽度钳制走内联 style：Tailwind 任意值类对 max(var(...)) 的编译不可靠 */}
      <PopoverContent
        align="start"
        className={SELECT_POPUP_CLASS}
        style={selectPopupStyle(showSearch || mode === 'tags')}
      >
        <SelectSearchMenu
          options={optionList.map((option) => ({ ...option, value: option.value }))}
          isSelected={(value) => selected.includes(value)}
          onSelect={pick}
          multiple={multiple}
          searchable={showSearch || mode === 'tags'}
          query={keyword}
          onQueryChange={(next) => {
            setKeyword(next);
            onSearch?.(next);
          }}
          filter={
            filterOption === false
              ? false
              : typeof filterOption === 'function'
                ? filterOption
                : optionFilterProp
                  ? (input, option) =>
                      matchesSelectSearch(
                        input,
                        (Reflect.get(option, optionFilterProp) as ReactNode) ?? option.label,
                      )
                  : undefined
          }
          emptyText={notFoundContent ?? '无匹配选项'}
          onCreate={
            mode === 'tags'
              ? (value) => {
                  if (!selected.includes(value)) commit([...selected, value]);
                }
              : undefined
          }
        />
      </PopoverContent>
    </Popover>
  );
}

/** `<Select.Option>` 占位组件：仅用于让 JSX 结构合法，值由 Select 解析 children 得到 */
function SelectOption(_props: {
  value?: any;
  searchText?: string;
  disabled?: boolean;
  children?: ReactNode;
  key?: unknown;
}) {
  return null;
}

function SelectOptGroup(_props: { label?: ReactNode; children?: ReactNode }) {
  return null;
}

export const Select = Object.assign(SelectBase, { Option: SelectOption, OptGroup: SelectOptGroup });

/* ================================================================ Switch */

export interface SwitchProps {
  checked?: boolean;
  defaultChecked?: boolean;
  onChange?: (checked: boolean, event?: unknown) => void;
  checkedChildren?: ReactNode;
  unCheckedChildren?: ReactNode;
  disabled?: boolean;
  loading?: boolean;
  size?: 'default' | 'small';
  className?: string;
  style?: CSSProperties;
  id?: string;
  autoFocus?: boolean;
}

/**
 * 带文字标签的 Switch 轨道尺寸阶梯（默认尺寸）。
 * 文字容器可用宽 = 轨道宽 - 34；位移 = 轨道宽 - 24。
 * 类名必须是字面量（Tailwind 靠扫源码收集），所以用常量表而非模板拼接。
 */
const TRACK_LADDER = [
  { cls: 'w-16', travel: 'translate-x-10' }, // 可用 30px：≤2 个汉字（启用/禁用/强制）
  { cls: 'w-20', travel: 'translate-x-14' }, // 可用 46px：3 个汉字（非强制/未发布/已发布）
  { cls: 'w-24', travel: 'translate-x-18' }, // 可用 62px：4 个汉字或 GitHub直链
  { cls: 'w-28', travel: 'translate-x-22' }, // 可用 78px：更长标签
] as const;

export function Switch({
  checked,
  defaultChecked,
  onChange,
  checkedChildren,
  unCheckedChildren,
  disabled,
  loading,
  size = 'default',
  className,
  style,
  id,
}: SwitchProps) {
  const [inner, setInner] = useState(!!defaultChecked);
  const controlled = checked !== undefined;
  const on = controlled ? !!checked : inner;

  const toggle = () => {
    if (disabled || loading) return;
    const next = !on;
    if (!controlled) setInner(next);
    onChange?.(next);
  };

  const hasText = checkedChildren !== undefined || unCheckedChildren !== undefined;
  const small = size === 'small';

  // 文字标签的轨道宽度必须按标签长度算，不能固定 w-16：
  // 文字容器可用宽 = 轨道宽 - 左缩进 24 - 右缩进 8 - 边框 2 = 轨道宽 - 34，
  // w-16(64) 只剩 30px，而 11px 字号下「非强制」「未发布」约 33px、「普通直链」约 44px ⇒ 折成两行。
  // Tailwind 只认源码里出现过的字面量类名，所以轨道宽度写成常量表，不能模板拼接。
  // 滑块位移沿用原有换算关系：位移 = 轨道宽 - 24（原本 w-16 ↔ translate-x-10 即 40 = 64 - 24）。
  const labelWidthPx = (v: ReactNode) => {
    if (typeof v !== 'string') return 0;
    let px = 0;
    for (const ch of v) px += (ch.codePointAt(0) ?? 0x110000) <= 0xff ? 6.2 : 11; // ASCII ≈ 6.2px，中文/全角 ≈ 11px
    return Math.ceil(px);
  };
  const textNeed = Math.max(labelWidthPx(checkedChildren), labelWidthPx(unCheckedChildren));
  const track = TRACK_LADDER[textNeed <= 30 ? 0 : textNeed <= 46 ? 1 : textNeed <= 62 ? 2 : 3];

  return (
    <button
      id={id}
      type="button"
      role="switch"
      aria-checked={on}
      disabled={disabled || loading}
      onClick={toggle}
      style={style}
      className={cn(
        'relative inline-flex shrink-0 cursor-pointer items-center rounded-full border border-transparent transition-colors',
        on ? 'bg-primary' : 'bg-input',
        small ? 'h-4 w-8' : 'h-5 w-10',
        hasText && (small ? 'h-5 w-14 px-1.5' : cn('h-6 px-2', track.cls)),
        (disabled || loading) && 'cursor-not-allowed opacity-50',
        className,
      )}
    >
      <span
        className={cn(
          'bg-background pointer-events-none inline-block rounded-full shadow-sm transition-transform',
          small ? 'size-3' : 'size-4',
          on
            ? hasText
              ? small
                ? 'translate-x-9'
                : track.travel
              : small
                ? 'translate-x-4'
                : 'translate-x-5'
            : 'translate-x-0',
        )}
      />
      {hasText ? (
        <span
          className={cn(
            // whitespace-nowrap：标签永不折行；overflow-hidden 兜底，估算偏差时在轨道内裁掉而不是溢出按钮外
            'text-primary-foreground pointer-events-none absolute inset-y-0 flex items-center overflow-hidden text-[11px] font-medium whitespace-nowrap',
            on ? 'right-6 left-2 justify-start' : 'right-2 left-6 justify-end',
          )}
        >
          {loading ? (
            <Loader2 className="size-3 animate-spin" />
          ) : on ? (
            checkedChildren
          ) : (
            unCheckedChildren
          )}
        </span>
      ) : null}
    </button>
  );
}

/* ================================================================ Checkbox */

export interface CheckboxProps {
  checked?: boolean;
  defaultChecked?: boolean;
  onChange?: (e: { target: { checked: boolean } }) => void;
  disabled?: boolean;
  indeterminate?: boolean;
  children?: ReactNode;
  className?: string;
  style?: CSSProperties;
}

export function Checkbox({
  checked,
  defaultChecked,
  onChange,
  disabled,
  indeterminate,
  children,
  className,
  style,
}: CheckboxProps) {
  const [inner, setInner] = useState(!!defaultChecked);
  const controlled = checked !== undefined;
  const on = controlled ? !!checked : inner;

  return (
    <label
      className={cn(
        'inline-flex cursor-pointer items-center gap-2 text-sm',
        disabled && 'cursor-not-allowed opacity-50',
        className,
      )}
      style={style}
    >
      <button
        type="button"
        role="checkbox"
        aria-checked={on}
        disabled={disabled}
        onClick={() => {
          const next = !on;
          if (!controlled) setInner(next);
          onChange?.({ target: { checked: next } });
        }}
        className={cn(
          'border-input flex size-4 shrink-0 items-center justify-center rounded-[4px] border transition-colors',
          (on || indeterminate) && 'border-primary bg-primary text-primary-foreground',
        )}
      >
        {indeterminate && !on ? (
          <span className="bg-primary-foreground h-0.5 w-2 rounded" />
        ) : on ? (
          <Check className="size-3" strokeWidth={3} />
        ) : null}
      </button>
      {children ? <span>{children}</span> : null}
    </label>
  );
}

/* ================================================================ Radio */

export interface RadioProps {
  value?: any;
  checked?: boolean;
  disabled?: boolean;
  children?: ReactNode;
  className?: string;
  style?: CSSProperties;
}

function RadioBase({ children, className, style }: RadioProps) {
  return (
    <span className={cn('inline-flex items-center gap-2 text-sm', className)} style={style}>
      {children}
    </span>
  );
}
export function RadioButton({ children, className, style }: RadioProps) {
  return <RadioBase {...{ className, style }}>{children}</RadioBase>;
}

export interface RadioGroupProps {
  value?: any;
  defaultValue?: any;
  onChange?: (e: { target: { value: any } }) => void;
  options?: Array<{ label: ReactNode; value: any; disabled?: boolean }>;
  optionType?: 'default' | 'button';
  buttonStyle?: 'outline' | 'solid';
  size?: 'small' | 'middle' | 'large';
  disabled?: boolean;
  className?: string;
  style?: CSSProperties;
  children?: ReactNode;
}

export function RadioGroup({
  value,
  defaultValue,
  onChange,
  options,
  optionType = 'default',
  buttonStyle = 'outline',
  size = 'middle',
  disabled,
  className,
  style,
  children,
}: RadioGroupProps) {
  const [inner, setInner] = useState(defaultValue);
  const controlled = value !== undefined;
  const current = controlled ? value : inner;

  const items =
    options ??
    optionsFromChildren(children).map((o) => ({
      label: o.label,
      value: o.value,
      disabled: o.disabled,
    }));

  const select = (v: any) => {
    if (!controlled) setInner(v);
    onChange?.({ target: { value: v } });
  };

  if (optionType === 'button') {
    return (
      <span
        role="radiogroup"
        className={cn(
          'border-input inline-flex items-center overflow-hidden rounded-md border',
          disabled && 'opacity-50',
          className,
        )}
        style={style}
      >
        {items.map((item, i) => {
          const active = current === item.value;
          return (
            <button
              key={`${String(item.value)}-${i}`}
              type="button"
              role="radio"
              aria-checked={active}
              disabled={disabled || item.disabled}
              onClick={() => select(item.value)}
              className={cn(
                'border-input cursor-pointer px-3 transition-colors',
                SIZE_H[size] ?? SIZE_H.middle,
                i > 0 && 'border-l',
                active
                  ? buttonStyle === 'solid'
                    ? 'bg-primary text-primary-foreground'
                    : 'bg-accent font-medium'
                  : 'hover:bg-accent/60',
                (disabled || item.disabled) && 'cursor-not-allowed',
              )}
            >
              {item.label}
            </button>
          );
        })}
      </span>
    );
  }

  return (
    <span
      role="radiogroup"
      className={cn('inline-flex flex-wrap items-center gap-4', className)}
      style={style}
    >
      {items.map((item, i) => {
        const active = current === item.value;
        return (
          <button
            key={`${String(item.value)}-${i}`}
            type="button"
            role="radio"
            aria-checked={active}
            disabled={disabled || item.disabled}
            onClick={() => select(item.value)}
            className={cn(
              'inline-flex cursor-pointer items-center gap-2 text-sm',
              (disabled || item.disabled) && 'cursor-not-allowed opacity-50',
            )}
          >
            <span
              className={cn(
                'flex size-4 items-center justify-center rounded-full border transition-colors',
                active ? 'border-primary' : 'border-input',
              )}
            >
              {active ? <span className="bg-primary size-2 rounded-full" /> : null}
            </span>
            {item.label}
          </button>
        );
      })}
    </span>
  );
}

/** antd 的 `Radio` 命名空间：`Radio.Group` / `Radio.Button` */
export const Radio = Object.assign(RadioBase, { Group: RadioGroup, Button: RadioButton });

/* ================================================================ AutoComplete */

export interface AutoCompleteProps {
  id?: string;
  value?: string;
  defaultValue?: string;
  onChange?: (value: string) => void;
  onSelect?: (value: string, option: SelectOption) => void;
  onSearch?: (value: string) => void;
  /** 点击清除按钮时触发（antd 同形） */
  onClear?: () => void;
  options?: SelectOption[];
  placeholder?: string;
  disabled?: boolean;
  allowClear?: boolean;
  filterOption?: boolean | ((input: string, option: SelectOption) => boolean);
  style?: CSSProperties;
  className?: string;
}

export function AutoComplete({
  value,
  defaultValue,
  onChange,
  onSelect,
  onSearch,
  onClear,
  options = [],
  placeholder,
  disabled,
  allowClear,
  filterOption,
  style,
  className,
  id,
}: AutoCompleteProps) {
  const [inner, setInner] = useState(defaultValue ?? '');
  const [open, setOpen] = useState(false);
  const anchorRef = useRef<HTMLSpanElement>(null);
  const controlled = value !== undefined;
  const current = controlled ? (value ?? '') : inner;

  const visible = useMemo(() => {
    if (!current) return options;
    if (filterOption === false) return options;
    if (typeof filterOption === 'function') return options.filter((o) => filterOption(current, o));
    const kw = current.toLowerCase();
    return options.filter((o) =>
      String(o.label ?? o.value ?? '')
        .toLowerCase()
        .includes(kw),
    );
  }, [options, current, filterOption]);

  const setValue = (v: string) => {
    if (!controlled) setInner(v);
    onChange?.(v);
  };

  return (
    <Popover open={disabled ? false : open && visible.length > 0} onOpenChange={setOpen}>
      <PopoverAnchor asChild>
        <span ref={anchorRef} className="w-full" style={style}>
          <InputBase
            id={id}
            value={current}
            onChange={(e) => {
              setValue(e.target.value);
              onSearch?.(e.target.value);
              setOpen(true);
            }}
            onFocus={() => setOpen(true)}
            placeholder={placeholder}
            disabled={disabled}
            allowClear={allowClear}
            onClear={onClear}
            className={className}
          />
        </span>
      </PopoverAnchor>
      <PopoverContent
        align="start"
        className="w-auto p-1"
        onOpenAutoFocus={(event) => event.preventDefault()}
        onCloseAutoFocus={(event) => event.preventDefault()}
        onInteractOutside={(event) => {
          if (event.target instanceof Node && anchorRef.current?.contains(event.target)) {
            event.preventDefault();
          }
        }}
        style={{
          minWidth: 'max(var(--radix-popover-trigger-width, 10rem), 10rem)',
          maxWidth: 'min(420px, calc(100vw - 2rem))',
        }}
      >
        <div className="max-h-56 overflow-y-auto">
          {visible.map((o, i) => (
            <button
              key={`${String(o.value)}-${i}`}
              type="button"
              onMouseDown={(event) => event.preventDefault()}
              onClick={() => {
                const v = String(o.value ?? '');
                setValue(v);
                onSelect?.(v, o);
                anchorRef.current?.querySelector('input')?.focus();
                setOpen(false);
              }}
              className="hover:bg-accent w-full cursor-pointer rounded-sm px-2 py-1.5 text-left text-sm break-words whitespace-normal"
            >
              {o.label ?? String(o.value)}
            </button>
          ))}
        </div>
      </PopoverContent>
    </Popover>
  );
}

/* ================================================================ DatePicker */

const DATE_FMT = 'YYYY-MM-DD';
const DATETIME_FMT = 'YYYY-MM-DD HH:mm:ss';

export interface DatePickerProps {
  value?: Dayjs | null;
  defaultValue?: Dayjs | null;
  /** antd 签名：(date, dateString) */
  onChange?: (date: Dayjs | null, dateString: string) => void;
  showTime?: boolean;
  format?: string;
  placeholder?: string;
  disabled?: boolean;
  allowClear?: boolean;
  size?: 'small' | 'middle' | 'large';
  status?: 'error' | 'warning';
  style?: CSSProperties;
  className?: string;
  id?: string;
}

export function DatePickerBase({
  value,
  defaultValue,
  onChange,
  showTime,
  placeholder,
  disabled,
  allowClear: _allowClear,
  size = 'middle',
  status,
  style,
  className,
  id,
}: DatePickerProps) {
  const [inner, setInner] = useState<Dayjs | null>(defaultValue ?? null);
  const controlled = value !== undefined;
  const current = controlled ? (value ?? null) : inner;

  const inputType = showTime ? 'datetime-local' : 'date';
  const displayFmt = showTime ? DATETIME_FMT : DATE_FMT;
  const nativeFmt = showTime ? 'YYYY-MM-DDTHH:mm' : DATE_FMT;

  const handle = (raw: string) => {
    if (!raw) {
      if (!controlled) setInner(null);
      onChange?.(null, '');
      return;
    }
    const next = dayjs(raw);
    if (!controlled) setInner(next);
    onChange?.(next, next.format(displayFmt));
  };

  return (
    <input
      id={id}
      type={inputType}
      value={current ? current.format(nativeFmt) : ''}
      onChange={(e) => handle(e.target.value)}
      placeholder={placeholder ?? displayFmt}
      disabled={disabled}
      className={cn(
        FIELD_BASE,
        SIZE_H[size] ?? SIZE_H.middle,
        'cursor-pointer',
        !current && 'text-muted-foreground',
        status === 'error' && 'border-destructive',
        className,
      )}
      style={style}
      aria-label={placeholder ?? '选择日期'}
    />
  );
}

export interface RangePickerProps {
  value?: [Dayjs | null, Dayjs | null] | null;
  defaultValue?: [Dayjs | null, Dayjs | null] | null;
  onChange?: (dates: [Dayjs, Dayjs] | null, dateStrings: [string, string]) => void;
  showTime?: boolean;
  format?: string;
  disabled?: boolean;
  allowClear?: boolean;
  size?: 'small' | 'middle' | 'large';
  style?: CSSProperties;
  className?: string;
}

export function RangePicker({
  value,
  defaultValue,
  onChange,
  showTime,
  disabled,
  size = 'middle',
  style,
  className,
}: RangePickerProps) {
  const [inner, setInner] = useState<[Dayjs | null, Dayjs | null] | null>(defaultValue ?? null);
  const controlled = value !== undefined;
  const current = (controlled ? value : inner) ?? [null, null];

  const inputType = showTime ? 'datetime-local' : 'date';
  const displayFmt = showTime ? DATETIME_FMT : DATE_FMT;
  const nativeFmt = showTime ? 'YYYY-MM-DDTHH:mm' : DATE_FMT;

  const emit = (next: [Dayjs | null, Dayjs | null]) => {
    if (!controlled) setInner(next);
    if (!next[0] || !next[1]) {
      onChange?.(null, ['', '']);
      return;
    }
    onChange?.([next[0], next[1]], [next[0].format(displayFmt), next[1].format(displayFmt)]);
  };

  return (
    <span className={cn('inline-flex items-center gap-2', className)} style={style}>
      <input
        type={inputType}
        value={current[0] ? current[0].format(nativeFmt) : ''}
        onChange={(e) => emit([e.target.value ? dayjs(e.target.value) : null, current[1]])}
        disabled={disabled}
        aria-label="开始时间"
        className={cn(FIELD_BASE, SIZE_H[size] ?? SIZE_H.middle, 'cursor-pointer')}
      />
      <span className="text-muted-foreground">~</span>
      <input
        type={inputType}
        value={current[1] ? current[1].format(nativeFmt) : ''}
        onChange={(e) => emit([current[0], e.target.value ? dayjs(e.target.value) : null])}
        disabled={disabled}
        aria-label="结束时间"
        className={cn(FIELD_BASE, SIZE_H[size] ?? SIZE_H.middle, 'cursor-pointer')}
      />
    </span>
  );
}

export const DatePicker = Object.assign(DatePickerBase, { RangePicker });

/* ================================================================ TreeSelect */

export interface TreeSelectNode {
  title?: ReactNode;
  value?: any;
  key?: string | number;
  disabled?: boolean;
  children?: TreeSelectNode[];
}

export interface TreeSelectProps {
  treeData?: TreeSelectNode[];
  value?: any;
  onChange?: (value: any) => void;
  treeCheckable?: boolean;
  showCheckedStrategy?: 'SHOW_ALL' | 'SHOW_PARENT' | 'SHOW_CHILD';
  placeholder?: ReactNode;
  disabled?: boolean;
  allowClear?: boolean;
  style?: CSSProperties;
  className?: string;
  size?: 'small' | 'middle' | 'large';
}

/** 自身 + 全部后代的值（用于展示与勾选状态计算） */
const subtreeValues = (node: TreeSelectNode): any[] => [
  ...(node.value !== undefined ? [node.value] : []),
  ...(node.children?.length ? node.children.flatMap(subtreeValues) : []),
];

function TreeCheckList({
  nodes,
  visible,
  selected,
  onToggle,
  depth = 0,
}: {
  nodes: TreeSelectNode[];
  visible: Set<TreeSelectNode>;
  selected: any[];
  onToggle: (node: TreeSelectNode) => void;
  depth?: number;
}) {
  return (
    <ul className="space-y-0.5">
      {nodes.map((node, i) => {
        if (!visible.has(node)) return null;
        const hasChildren = !!node.children?.length;
        const values = subtreeValues(node);
        const checked = !hasChildren
          ? node.value !== undefined && selected.includes(node.value)
          : values.length > 0 && values.every((v) => selected.includes(v));
        return (
          <li key={node.key ?? `${String(node.value)}-${i}`}>
            <label
              className={cn(
                'hover:bg-accent flex cursor-pointer items-center gap-2 rounded-sm px-1.5 py-1 text-sm',
                node.disabled && 'cursor-not-allowed opacity-50',
              )}
              style={{ paddingLeft: depth * 16 + 6 }}
            >
              <button
                type="button"
                role="checkbox"
                aria-checked={checked}
                disabled={node.disabled}
                onClick={() => onToggle(node)}
                className={cn(
                  'border-input flex size-4 shrink-0 items-center justify-center rounded-[4px] border transition-colors',
                  checked && 'border-primary bg-primary text-primary-foreground',
                )}
              >
                {checked ? <Check className="size-3" strokeWidth={3} /> : null}
              </button>
              <span className="truncate">{node.title}</span>
            </label>
            {hasChildren ? (
              <TreeCheckList
                nodes={node.children!}
                visible={visible}
                selected={selected}
                onToggle={onToggle}
                depth={depth + 1}
              />
            ) : null}
          </li>
        );
      })}
    </ul>
  );
}

/** 勾选一个节点时要一并增删的值集合 */

export function TreeSelect({
  treeData = [],
  value,
  onChange,
  treeCheckable,
  showCheckedStrategy,
  placeholder,
  disabled,
  allowClear,
  style,
  className,
  size = 'middle',
}: TreeSelectProps) {
  const [open, setOpen] = useState(false);
  const [keyword, setKeyword] = useState('');
  const visible = useMemo(() => {
    const found = new Set<TreeSelectNode>();
    const walk = (node: TreeSelectNode, parentMatch: boolean): boolean => {
      const ownMatch =
        parentMatch || matchesSelectSearch(keyword, node.title, String(node.value ?? ''));
      let childMatch = false;
      for (const child of node.children ?? []) if (walk(child, ownMatch)) childMatch = true;
      if (ownMatch || childMatch) found.add(node);
      return ownMatch || childMatch;
    };
    for (const node of treeData) walk(node, false);
    return found;
  }, [treeData, keyword]);
  const selected: any[] = Array.isArray(value)
    ? value
    : value === undefined || value === null
      ? []
      : [value];
  void showCheckedStrategy;
  const checkable = treeCheckable !== false && treeCheckable !== undefined;

  /** value → 标题的反查表 */
  const titleMap = useMemo(() => {
    const map = new Map<any, ReactNode>();
    const walk = (nodes: TreeSelectNode[]) => {
      nodes.forEach((n) => {
        if (n.value !== undefined) map.set(n.value, n.title);
        if (n.children) walk(n.children);
      });
    };
    walk(treeData);
    return map;
  }, [treeData]);

  const toggle = (node: TreeSelectNode) => {
    if (treeCheckable === false || treeCheckable === undefined) {
      onChange?.(node.value);
      setOpen(false);
      setKeyword('');
      return;
    }
    // 勾选/取消：连同整棵子树一起增删（父节点值同样计入，对应 SHOW_ALL 语义）
    const values = subtreeValues(node);
    if (values.length === 0) return;
    const allIn = values.every((v) => selected.includes(v));
    const next = allIn
      ? selected.filter((v) => !values.includes(v))
      : [...new Set([...selected, ...values])];
    onChange?.(next);
  };

  return (
    <Popover
      open={disabled ? false : open}
      onOpenChange={(next) => {
        if (disabled) return;
        setOpen(next);
        if (!next) setKeyword('');
      }}
    >
      <PopoverTrigger asChild>
        <div
          role="combobox"
          aria-label={selectText(placeholder) || '选择项目'}
          onKeyDown={(event) => {
            if (
              event.target === event.currentTarget &&
              !disabled &&
              !event.nativeEvent.isComposing &&
              ['Enter', ' ', 'ArrowDown', 'ArrowUp'].includes(event.key)
            ) {
              event.preventDefault();
              setOpen(true);
            }
          }}
          aria-expanded={open}
          tabIndex={disabled ? -1 : 0}
          className={cn(
            'bg-card flex w-full cursor-pointer items-center gap-1 rounded-lg border border-[color:var(--color-border)] px-3 py-1 shadow-[var(--shadow-xs)] transition-[color,box-shadow,border-color] outline-none hover:border-[color:color-mix(in_srgb,var(--color-brand)_28%,var(--color-border))] focus-visible:border-[color:var(--color-brand)] focus-visible:ring-[3px] focus-visible:ring-[color:color-mix(in_srgb,var(--color-brand)_18%,transparent)]',
            // 多选：不能沿用固定高度——已选项一多会换行，固定 h-9 会溢出；
            // 改用「最小高度」+ 标签区自身上限/内部滚动（见下方 max-h-20）。
            // 单选保持原固定高度，不影响其它调用方。
            checkable ? 'min-h-9 py-1' : (SIZE_H[size] ?? SIZE_H.middle),
            disabled && 'cursor-not-allowed opacity-50',
            className,
          )}
          style={style}
        >
          {/* max-h-20 + overflow-y-auto 放在标签区自身：触发器是 items-center，
              子项高度不受容器 max-height 约束，上限必须挂在这里才生效。
              overflow-y-auto 会让 overflow-x 一并计算为 auto，标签绝不会横向漏出。 */}
          <span className="flex max-h-20 min-w-0 flex-1 flex-wrap items-center gap-1 overflow-y-auto">
            {selected.length === 0 ? (
              <span className="text-muted-foreground truncate">{placeholder}</span>
            ) : (
              selected
                .map((v) => titleMap.get(v) ?? String(v))
                .filter(Boolean)
                .map((t, i) =>
                  checkable ? (
                    // max-w-full + truncate：单个标签再长也不会把容器撑宽；
                    // 换行（flex-wrap）让「标签总宽」不再等于 max-content，弹窗宽度因此不再被撑爆
                    <span
                      key={i}
                      className="bg-muted inline-flex max-w-full items-center truncate rounded-sm px-1.5 py-0.5 text-xs leading-5"
                    >
                      {t}
                    </span>
                  ) : (
                    <span key={i} className="mr-1 truncate">
                      {t}
                    </span>
                  ),
                )
            )}
          </span>
          {allowClear && selected.length > 0 && !disabled ? (
            <button
              type="button"
              aria-label="清空"
              className="text-muted-foreground/60 hover:text-foreground cursor-pointer"
              onClick={(e) => {
                e.stopPropagation();
                onChange?.(treeCheckable ? [] : undefined);
              }}
            >
              <X className="size-3.5" />
            </button>
          ) : null}
          <ChevronDown
            className={cn(
              'text-muted-foreground size-3.5 shrink-0 transition-transform',
              open && 'rotate-180',
            )}
          />
        </div>
      </PopoverTrigger>
      <PopoverContent
        align="start"
        collisionPadding={12}
        className="w-[var(--radix-popover-trigger-width)] max-w-[min(560px,calc(100vw-2rem))] min-w-56 p-1.5 shadow-[var(--shadow-md)]"
      >
        <SelectSearchInput
          value={keyword}
          onChange={setKeyword}
          onKeyDown={(event) => {
            if (event.nativeEvent.isComposing || event.keyCode === 229) return;
            if (event.key === 'Enter') event.preventDefault();
            if (event.key === 'ArrowDown') {
              event.preventDefault();
              event.currentTarget.parentElement?.parentElement
                ?.querySelector<HTMLButtonElement>('[role="checkbox"]:not(:disabled)')
                ?.focus();
            }
          }}
        />
        <div className="max-h-72 overflow-y-auto overscroll-contain">
          {visible.size === 0 ? (
            <p role="status" className="text-muted-foreground px-2 py-4 text-center text-sm">
              无匹配选项
            </p>
          ) : (
            <TreeCheckList
              nodes={treeData}
              visible={visible}
              selected={selected}
              onToggle={toggle}
            />
          )}
        </div>
      </PopoverContent>
    </Popover>
  );
}

/* ================================================================ Upload */

export interface UploadRequestOption {
  file: File;
  filename?: string;
  onSuccess?: (body?: unknown, xhr?: unknown) => void;
  onError?: (err: Error) => void;
  onProgress?: (e: { percent: number }) => void;
}

export interface UploadProps {
  customRequest?: (options: UploadRequestOption) => void | Promise<void>;
  action?: string;
  showUploadList?: boolean;
  multiple?: boolean;
  accept?: string;
  disabled?: boolean;
  beforeUpload?: (file: File, fileList: File[]) => boolean | Promise<boolean>;
  onChange?: (info: { file: File; fileList: File[] }) => void;
  onClick?: () => void;
  className?: string;
  style?: CSSProperties;
  children?: ReactNode;
  directory?: boolean;
}

function useUploader({
  customRequest,
  multiple,
  accept,
  disabled,
  beforeUpload,
  onChange,
}: UploadProps) {
  const inputRef = useRef<HTMLInputElement>(null);

  const submit = useCallback(
    async (files: File[]) => {
      let list = files;
      if (beforeUpload) {
        const checks = await Promise.all(files.map((f) => beforeUpload(f, files)));
        list = files.filter((_, i) => checks[i] !== false);
      }
      for (const file of list) {
        onChange?.({ file, fileList: list });
        if (customRequest) {
          await customRequest({ file, filename: file.name });
        }
      }
    },
    [customRequest, beforeUpload, onChange],
  );

  const open = () => {
    if (disabled) return;
    inputRef.current?.click();
  };

  const input = (
    <input
      ref={inputRef}
      type="file"
      hidden
      multiple={multiple}
      accept={accept}
      disabled={disabled}
      onChange={(e) => {
        const files = Array.from(e.target.files ?? []);
        if (files.length) void submit(files);
        e.target.value = '';
      }}
    />
  );

  return { open, input, submit };
}

function UploadBase(props: UploadProps) {
  const { open, input } = useUploader(props);
  return (
    <>
      <span
        role="button"
        tabIndex={props.disabled ? -1 : 0}
        className={cn(
          'inline-flex',
          props.disabled && 'cursor-not-allowed opacity-50',
          props.className,
        )}
        style={props.style}
        onClick={() => {
          props.onClick?.();
          open();
        }}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') open();
        }}
      >
        {props.children}
      </span>
      {input}
    </>
  );
}

export type DraggerProps = UploadProps;

export function UploadDragger({
  disabled,
  className,
  style,
  children,
  multiple,
  accept,
  ...rest
}: DraggerProps) {
  const [hovering, setHovering] = useState(false);
  const { open, input, submit } = useUploader({ multiple, accept, disabled, ...rest });

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setHovering(false);
    if (disabled) return;
    const files = Array.from(e.dataTransfer.files ?? []);
    if (files.length) void submit(files);
  };

  return (
    <>
      <div
        role="button"
        tabIndex={disabled ? -1 : 0}
        aria-disabled={disabled}
        onClick={open}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ') open();
        }}
        onDragOver={(e) => {
          e.preventDefault();
          if (!disabled) setHovering(true);
        }}
        onDragLeave={() => setHovering(false)}
        onDrop={handleDrop}
        className={cn(
          'border-input w-full cursor-pointer rounded-lg border border-dashed p-6 text-center transition-colors',
          hovering && 'border-primary bg-accent/50',
          disabled && 'cursor-not-allowed opacity-50',
          className,
        )}
        style={style}
      >
        {children}
      </div>
      {input}
    </>
  );
}

export const Upload = Object.assign(UploadBase, { Dragger: UploadDragger });

/* ================================================================ Input.Image */

export interface ImageProps {
  src?: string;
  alt?: string;
  width?: number | string;
  height?: number | string;
  style?: CSSProperties;
  className?: string;
  preview?: boolean;
  fallback?: string;
}

export function Image({
  src,
  alt,
  width,
  height,
  style,
  className,
  preview = true,
  fallback,
}: ImageProps) {
  const [open, setOpen] = useState(false);
  const [broken, setBroken] = useState(false);

  const url = broken && fallback ? fallback : src;

  return (
    <>
      <img
        src={url}
        alt={alt ?? ''}
        width={width}
        height={height}
        style={style}
        onError={() => setBroken(true)}
        onClick={() => preview && setOpen(true)}
        className={cn(preview && 'cursor-zoom-in', className)}
      />
      {preview ? (
        <Dialog open={open} onOpenChange={setOpen}>
          <DialogContent className="max-w-[min(90vw,60rem)] p-2" showCloseButton>
            <DialogTitle className="sr-only">{alt ?? '图片预览'}</DialogTitle>
            <img src={url} alt={alt ?? ''} className="mx-auto max-h-[80vh] w-auto object-contain" />
          </DialogContent>
        </Dialog>
      ) : null}
    </>
  );
}

/* ================================================================ 导出聚合 */

/** antd 的 `Input` 命名空间：`Input.Password` / `Input.TextArea` / `Input.Search` / `Input.Group` */
export const Input = Object.assign(InputBase, {
  Password: InputPassword,
  TextArea: InputTextArea,
  Search: InputSearch,
  Group: InputGroup,
});

export type { Dayjs, KeyboardEvent };
