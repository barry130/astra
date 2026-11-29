'use client';

import { useEffect, useState } from 'react';

import { statisticsApi, type DailySiteStatistics } from '@/api/checkin-statistics';
import { dictLabel, type DictOption } from '@/api/dict';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { SectionCard } from '@/components/section-card';
import { Button } from '@/components/ui/button';

import {
  buildDailyMatrix,
  formatRate,
  matrixCellLabel,
  statisticsRangeProblem,
  type MatrixCellKind,
} from './statisticsMatrix';

/** 逐日汇总与账号矩阵（docs/checkin-design.md §16.3）：
 * 行=业务日、列=该区间出现过的账号；单元以 daily_result 的 covered 判定「已验证」，
 * 计划未覆盖才显示「未完成」，账号不在当日 cohort 且无结果显示「—」，不把非计划日伪装成失败。
 * 比率一律经 formatRate：null=未计算，绝不折算成 0。 */

const CELL_CLASS: Record<MatrixCellKind, string> = {
  verified: 'text-[color:var(--color-success)]',
  missed: 'text-destructive',
  unplanned: 'text-muted-foreground',
  none: 'text-muted-foreground/60',
};

export interface CheckinStatisticsMatrixProps {
  siteId: string;
  fromDate: string;
  toDate: string;
  statusOptions?: DictOption[];
}

export function CheckinStatisticsMatrix({
  siteId,
  fromDate,
  toDate,
  statusOptions,
}: CheckinStatisticsMatrixProps) {
  const [data, setData] = useState<DailySiteStatistics | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [reload, setReload] = useState(0);
  const rangeProblem = statisticsRangeProblem(fromDate, toDate);

  useEffect(() => {
    if (!siteId || rangeProblem) {
      setData(null);
      setBusy(false);
      return;
    }
    const ac = new AbortController();
    let live = true;
    setBusy(true);
    setError('');
    // 站点/区间切换时先丢弃旧矩阵，避免把上一站点的数据挂在新站点标题下。
    setData(null);
    statisticsApi
      .daily(siteId, fromDate, toDate, { signal: ac.signal })
      .then((res) => {
        if (live) setData(res.data);
      })
      .catch((err: unknown) => {
        if (live && !ac.signal.aborted) {
          setError(err instanceof Error ? err.message : '逐日统计加载失败');
        }
      })
      .finally(() => {
        if (live) setBusy(false);
      });
    return () => {
      live = false;
      ac.abort();
    };
  }, [siteId, fromDate, toDate, rangeProblem, reload]);

  const matrix = data ? buildDailyMatrix(data.days) : null;

  return (
    <SectionCard
      title="每日完成情况"
      description="按日期查看各账号已验证的成果。"
      className="shadow-none"
      actions={
        <Button
          variant="outline"
          size="sm"
          onClick={() => setReload((n) => n + 1)}
          disabled={busy || !siteId || Boolean(rangeProblem)}
        >
          {busy ? '加载中…' : '刷新'}
        </Button>
      }
    >
      {!siteId ? (
        <p className="text-muted-foreground text-sm">请先选择站点。</p>
      ) : rangeProblem ? (
        <p className="text-muted-foreground text-sm">{rangeProblem}</p>
      ) : error ? (
        <AdminLoadNotice
          error={error}
          hasData={Boolean(data)}
          onRetry={() => setReload((n) => n + 1)}
        />
      ) : !data ? (
        <AdminLoadingNotice />
      ) : data.days.length === 0 ? (
        <p className="text-muted-foreground text-sm">该区间内没有逐日数据。</p>
      ) : (
        <div className="space-y-4">
          <p className="text-muted-foreground text-sm">
            业务日 {data.fromDate} ~ {data.toDate} · 站点时区 {data.businessTimezone} · 日重置
            {data.dayResetAt} · 计划机会为计划推演，已覆盖为已验证日成果；覆盖不完整时覆盖率未计算。
          </p>

          <div className="overflow-auto rounded-md border">
            <table className="w-full border-collapse text-sm">
              <caption className="sr-only">
                签到账号矩阵：行是业务日，列是账号；单元格显示该日成果状态或未覆盖
              </caption>
              <thead>
                <tr className="bg-muted/40">
                  <th
                    scope="col"
                    className="bg-muted/40 sticky left-0 z-10 px-3 py-2 text-left font-medium whitespace-nowrap"
                  >
                    业务日
                  </th>
                  {matrix?.accountIds.map((accountId) => (
                    <th
                      key={accountId}
                      scope="col"
                      className="px-3 py-2 text-left font-medium whitespace-nowrap"
                    >
                      账号 {accountId}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {matrix?.rows.map((row) => (
                  <tr key={row.businessDate} className="border-t">
                    <th
                      scope="row"
                      className="bg-card sticky left-0 z-10 px-3 py-2 text-left font-normal whitespace-nowrap"
                    >
                      {row.businessDate}
                    </th>
                    {row.cells.map((cell) => (
                      <td key={cell.accountId} className="px-3 py-2 whitespace-nowrap">
                        <span
                          className={CELL_CLASS[cell.kind]}
                          title={`${row.businessDate} · 账号 ${cell.accountId}`}
                        >
                          {matrixCellLabel(cell, (status) =>
                            dictLabel(statusOptions, status, status),
                          )}
                        </span>
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          <div className="overflow-auto rounded-md border">
            <table className="w-full border-collapse text-sm">
              <caption className="sr-only">逐日汇总：计划机会、覆盖、成果与执行状态</caption>
              <thead>
                <tr className="bg-muted/40">
                  <th scope="col" className="px-3 py-2 text-left font-medium whitespace-nowrap">
                    业务日
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    计划机会（推演）
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    已覆盖
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    覆盖率
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    已验证成功
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    当日已完成
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    执行 成功/失败
                  </th>
                  <th scope="col" className="px-3 py-2 text-right font-medium whitespace-nowrap">
                    未知
                  </th>
                </tr>
              </thead>
              <tbody>
                {matrix?.rows.map((row) => (
                  <tr key={row.businessDate} className="border-t">
                    <th scope="row" className="px-3 py-2 text-left font-normal whitespace-nowrap">
                      {row.businessDate}
                    </th>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.coverage.expectedAccountDays}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.coverage.coveredAccountDays}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {formatRate(
                        row.day.coverage.coverageComplete ? row.day.coverage.coverageRate : null,
                      )}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.dailyResults.verifiedSuccess}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.dailyResults.verifiedAlreadyDone}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.executions.succeeded} / {row.day.executions.failed}
                    </td>
                    <td className="px-3 py-2 text-right tabular-nums">
                      {row.day.executions.unknown}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </SectionCard>
  );
}
