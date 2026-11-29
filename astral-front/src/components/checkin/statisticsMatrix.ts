import type { DailyAccountCell, DailySiteDay } from '@/api/checkin-statistics';

/** 与后端 summary/daily 相同的区间约束：日期成对必填、跨度 ≤ 400 天。 */
export const STATISTICS_MAX_SPAN_DAYS = 400;

export function statisticsRangeProblem(fromDate: string, toDate: string): string {
  if (!fromDate || !toDate) return '请填写起止日期';
  const from = Date.parse(`${fromDate}T00:00:00Z`);
  const to = Date.parse(`${toDate}T00:00:00Z`);
  if (Number.isNaN(from) || Number.isNaN(to)) return '日期格式应为 YYYY-MM-DD';
  if (from > to) return '起始日期不能晚于结束日期';
  const days = Math.round((to - from) / 86_400_000) + 1;
  if (days > STATISTICS_MAX_SPAN_DAYS) return `区间不能超过 ${STATISTICS_MAX_SPAN_DAYS} 天`;
  return '';
}

/** 矩阵单元语义：verified 只看 daily_result（covered）；planned 未覆盖才是 missed；
 * 账号不在该日 cohort 且无结果时为 none，不把“非计划日”伪装成失败。 */
export type MatrixCellKind = 'verified' | 'missed' | 'unplanned' | 'none';

export interface MatrixCell {
  accountId: string;
  planned: boolean;
  covered: boolean;
  status: string | null;
  kind: MatrixCellKind;
}

export function dailyCellKind(cell: Pick<DailyAccountCell, 'covered' | 'planned'>): MatrixCellKind {
  if (cell.covered) return 'verified';
  if (cell.planned) return 'missed';
  return 'unplanned';
}

export interface DailyMatrixRow {
  businessDate: string;
  day: DailySiteDay;
  cells: MatrixCell[];
}

export interface DailyMatrix {
  accountIds: string[];
  rows: DailyMatrixRow[];
}

/** 行=业务日（保持后端顺序），列=账号并集（首次出现顺序）。缺失账号补 none 单元。 */
export function buildDailyMatrix(days: readonly DailySiteDay[]): DailyMatrix {
  const accountIds: string[] = [];
  const seen = new Set<string>();
  for (const day of days) {
    for (const cell of day.accounts) {
      if (!seen.has(cell.accountId)) {
        seen.add(cell.accountId);
        accountIds.push(cell.accountId);
      }
    }
  }
  const rows = days.map((day) => {
    const byAccount = new Map(day.accounts.map((cell) => [cell.accountId, cell]));
    return {
      businessDate: day.businessDate,
      day,
      cells: accountIds.map((accountId) => {
        const cell = byAccount.get(accountId);
        if (!cell) {
          return {
            accountId,
            planned: false,
            covered: false,
            status: null,
            kind: 'none' as const,
          };
        }
        return {
          accountId,
          planned: cell.planned,
          covered: cell.covered,
          status: cell.status,
          kind: dailyCellKind(cell),
        };
      }),
    };
  });
  return { accountIds, rows };
}

/** 单元文案：计划外已验证必须显式区分（手工验证落在计划外，不冒充计划内完成）；
 * 无行且不在计划内显示「—」，不把非计划日算作失败。 */
export function matrixCellLabel(
  cell: MatrixCell,
  resolveStatus: (status: string) => string,
): string {
  if (cell.kind === 'none') return '—';
  if (cell.covered && !cell.planned) return '计划外已验证';
  if (cell.status) return resolveStatus(cell.status);
  if (cell.kind === 'verified') return '已验证';
  if (cell.kind === 'missed') return '未完成';
  return '非计划日';
}

/** 比率展示：null=未计算（分母为零或覆盖不完整），不得折算成 0。 */
export function formatRate(rate: number | null): string {
  return rate === null ? '未计算' : `${Math.round(rate * 1000) / 10}%`;
}
