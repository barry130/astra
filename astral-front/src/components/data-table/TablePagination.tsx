'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { ChevronLeft, ChevronRight, ChevronsLeft, ChevronsRight } from 'lucide-react';
import { useEffect, useState } from 'react';

import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import type { DataTablePagination } from './types';

/**
 * 自研分页器（替代 antd Pagination）。
 *
 * 覆盖项目实际用到的能力：页码、每页条数切换、快速跳页、单页隐藏。
 * 分页是受控组件——页码不动本地 state，全部通过 onChange 回调上抛，
 * 保持与迁移前「服务端分页」的既有语义一致。
 */

const DEFAULT_PAGE_SIZES = ['10', '20', '50', '100'];

interface TablePaginationProps {
  pagination: DataTablePagination;
  /** 数据总条数（缺省时取 pagination.total） */
  total: number;
  className?: string;
}

/** 生成页码序列：首页、末页、当前及邻页，其余折叠为省略号（'...'） */
function buildPageList(current: number, pageCount: number): Array<number | '...'> {
  if (pageCount <= 7) return Array.from({ length: pageCount }, (_, i) => i + 1);
  const pages = new Set<number>([1, pageCount, current, current - 1, current + 1]);
  const sorted = Array.from(pages)
    .filter((p) => p >= 1 && p <= pageCount)
    .sort((a, b) => a - b);
  const result: Array<number | '...'> = [];
  sorted.forEach((p, i) => {
    if (i > 0 && p - (sorted[i - 1] as number) > 1) result.push('...');
    result.push(p);
  });
  return result;
}

export function TablePagination({ pagination, total, className }: TablePaginationProps) {
  const pageSize = pagination.pageSize ?? 10;
  const current = pagination.current ?? 1;
  const pageCount = Math.max(1, Math.ceil((total || 0) / Math.max(1, pageSize)));
  const pageSizes = pagination.pageSizeOptions ?? DEFAULT_PAGE_SIZES;

  /** 快速跳页输入框的本地值（未提交前不触发请求） */
  const [jumpValue, setJumpValue] = useState('');

  useEffect(() => {
    setJumpValue('');
  }, [current, pageSize]);

  if (pagination.hideOnSinglePage && pageCount <= 1 && current <= 1) return null;

  const goto = (page: number) => {
    const next = Math.min(Math.max(1, page), pageCount);
    if (next === current) return;
    pagination.onChange?.(next, pageSize);
  };

  const changePageSize = (nextSize: number) => {
    // 换页长后回到第 1 页，避免越界到空页
    pagination.onShowSizeChange?.(1, nextSize);
    pagination.onChange?.(1, nextSize);
  };

  return (
    /* 与表格之间用一条分隔线连接，让分页器成为表格的一部分而不是漂浮在下方；
       分隔线颜色与表体行间线同源（border-border/60），
       DataTable 已把「最后一行」的底线去掉，这里不会出现双线 */
    <div
      data-slot="table-pagination"
      className={cn(
        'flex flex-wrap items-center justify-start gap-x-4 gap-y-2 border-t border-[color:var(--color-border-light)] py-3 text-[13px] text-[color:var(--color-text-tertiary)] sm:justify-end',
        className,
      )}
    >
      <span className="text-muted-foreground tabular-nums">
        {pagination.showTotal
          ? pagination.showTotal(total, [
              total === 0 ? 0 : Math.min((current - 1) * pageSize + 1, total),
              Math.min(current * pageSize, total),
            ])
          : `共 ${total} 条`}
        {pageCount > 1 || current > 1 ? ` · 第 ${current}/${pageCount} 页` : null}
      </span>

      {pagination.showSizeChanger && (
        <label className="text-muted-foreground flex items-center gap-1.5">
          每页
          <SearchableNativeSelect
            value={String(pageSize)}
            onChange={(e) => changePageSize(Number(e.target.value))}
            className="bg-card h-8 cursor-pointer rounded-md border border-[color:var(--color-border)] px-2 text-[13px] text-[color:var(--color-text)] transition-colors outline-none hover:border-[color:color-mix(in_srgb,var(--color-brand)_30%,var(--color-border))] focus-visible:border-[color:var(--color-brand)] focus-visible:ring-[3px] focus-visible:ring-[color:color-mix(in_srgb,var(--color-brand)_18%,transparent)]"
            aria-label="每页条数"
          >
            {pageSizes.map((s) => (
              <option key={s} value={s}>
                {s}
              </option>
            ))}
          </SearchableNativeSelect>
          条
        </label>
      )}

      {pageCount > 1 || current > 1 ? (
        <div className="flex flex-wrap items-center gap-1">
          <Button
            variant="ghost"
            size="icon"
            className="size-8 rounded-md text-[color:var(--color-text-tertiary)]"
            disabled={current <= 1}
            onClick={() => goto(1)}
            aria-label="首页"
          >
            <ChevronsLeft className="size-4" />
          </Button>
          <Button
            variant="ghost"
            size="icon"
            className="size-8 rounded-md text-[color:var(--color-text-tertiary)]"
            disabled={current <= 1}
            onClick={() => goto(current - 1)}
            aria-label="上一页"
          >
            <ChevronLeft className="size-4" />
          </Button>

          <div className="hidden items-center gap-1 sm:flex">
            {buildPageList(current, pageCount).map((p, i) =>
              p === '...' ? (
                <span key={`gap-${i}`} className="text-muted-foreground px-1">
                  …
                </span>
              ) : (
                <Button
                  key={p}
                  variant="ghost"
                  size="icon"
                  className={cn(
                    'size-8 rounded-md text-[13px] font-medium tabular-nums',
                    p === current
                      ? 'bg-[var(--color-brand-soft)] text-[color:var(--color-brand-text)] hover:bg-[var(--color-brand-soft-hover)] hover:text-[color:var(--color-brand-text)]'
                      : 'text-[color:var(--color-text-secondary)]',
                  )}
                  onClick={() => goto(p)}
                  aria-current={p === current ? 'page' : undefined}
                  // 页码按钮只有数字，读屏会念成「3 按钮」；补一个完整名称
                  aria-label={`第 ${p} 页`}
                >
                  {p}
                </Button>
              ),
            )}
          </div>

          <Button
            variant="ghost"
            size="icon"
            className="size-8 rounded-md text-[color:var(--color-text-tertiary)]"
            disabled={current >= pageCount}
            onClick={() => goto(current + 1)}
            aria-label="下一页"
          >
            <ChevronRight className="size-4" />
          </Button>
          <Button
            variant="ghost"
            size="icon"
            className="size-8 rounded-md text-[color:var(--color-text-tertiary)]"
            disabled={current >= pageCount}
            onClick={() => goto(pageCount)}
            aria-label="末页"
          >
            <ChevronsRight className="size-4" />
          </Button>

          {pagination.showQuickJumper && (
            <label className="text-muted-foreground ml-1 flex items-center gap-1.5">
              跳至
              <Input
                className="h-8 w-14 rounded-md text-center text-[13px] tabular-nums"
                value={jumpValue}
                onChange={(e) => setJumpValue(e.target.value.replace(/[^\d]/g, ''))}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && jumpValue) goto(Number(jumpValue));
                }}
                onBlur={() => {
                  if (jumpValue) goto(Number(jumpValue));
                }}
                aria-label="跳至页码"
              />
              页
            </label>
          )}
        </div>
      ) : null}
    </div>
  );
}
