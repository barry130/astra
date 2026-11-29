'use client';

import { Input } from '@/components/ui/input';

import { statisticsRangeProblem } from './statisticsMatrix';

export interface StatisticsDateRangeProps {
  fromDate: string;
  toDate: string;
  onFromDate: (value: string) => void;
  onToDate: (value: string) => void;
}

/** 统计区间输入：三处查询（区间/总览/逐日）共用，避免同一段 JSX 复制。 */
export function StatisticsDateRange({
  fromDate,
  toDate,
  onFromDate,
  onToDate,
}: StatisticsDateRangeProps) {
  return (
    <>
      <label className="text-muted-foreground flex min-w-0 flex-col gap-1.5 text-xs">
        起始日期
        <Input
          type="date"
          aria-label="起始日期"
          value={fromDate}
          onChange={(e) => onFromDate(e.target.value)}
          className="w-40 max-w-full"
        />
      </label>
      <label className="text-muted-foreground flex min-w-0 flex-col gap-1.5 text-xs">
        结束日期
        <Input
          type="date"
          aria-label="结束日期"
          value={toDate}
          onChange={(e) => onToDate(e.target.value)}
          className="w-40 max-w-full"
        />
      </label>
    </>
  );
}

export interface StatisticsRangeErrorProps {
  fromDate: string;
  toDate: string;
}

/** 区间校验提示；合法时不渲染，避免重复的“400 天”文案散落在页面里。 */
export function StatisticsRangeError({ fromDate, toDate }: StatisticsRangeErrorProps) {
  const problem = statisticsRangeProblem(fromDate, toDate);
  if (!problem) return null;
  return <span className="text-destructive text-sm">{problem}</span>;
}
