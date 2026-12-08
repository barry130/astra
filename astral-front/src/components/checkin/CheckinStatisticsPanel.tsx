'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';

import { checkinApi, requireCheckinPage, type CheckinSite } from '@/api/checkin';
import {
  statisticsApi,
  type CoverageStats,
  type DailyResultStats,
  type ExecutionStats,
  type OverviewStatistics,
  type StreakStats,
  type SummaryStatistics,
  type TodayStatistics,
} from '@/api/checkin-statistics';
import { fetchDictOptions, type DictOption } from '@/api/dict';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { InfoList, InfoRow } from '@/components/info-list';
import { SectionCard } from '@/components/section-card';
import { StatCard, type StatTone } from '@/components/stat-card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { EmptyState } from '@/components/EmptyState';
import { ChartNoAxesCombined } from 'lucide-react';

import { CheckinStatisticsMatrix } from './CheckinStatisticsMatrix';
import { StatisticsDateRange, StatisticsRangeError } from './CheckinStatisticsRange';
import { formatRate, statisticsRangeProblem } from './statisticsMatrix';

/** 签到统计面板（docs/checkin-design.md §16.3/§17.1）：只读展示当日/区间/跨站点三层。
 * 展示纪律：null 比率显示「未计算」而不是 0；不可精确重建的触发器组（FIXED_DELAY/DEPENDENCY）
 * 只给实证下限并标注覆盖不完整；奖励只显示提供摘要的行数，不汇总数值或单位。 */

const rateTone = (value: number | null): StatTone =>
  value === null ? 'normal' : value >= 0.95 ? 'success' : value >= 0.8 ? 'warn' : 'danger';

const isoToday = () => new Date().toISOString().slice(0, 10);

const errorMessage = (err: unknown, fallback: string) =>
  err instanceof Error ? err.message : fallback;

function ExecStatsGrid({ executions }: { executions: ExecutionStats }) {
  return (
    <>
      <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <StatCard
          label="执行总数"
          value={executions.total}
          sub={`终态 ${executions.succeeded + executions.failed + executions.timedOut + executions.cancelled + executions.skipped}`}
        />
        <StatCard label="成功" value={executions.succeeded} tone="success" />
        <StatCard
          label="失败 / 超时"
          value={`${executions.failed} / ${executions.timedOut}`}
          tone="danger"
        />
        <StatCard
          label="成功率"
          value={formatRate(executions.successRate)}
          tone={rateTone(executions.successRate)}
          sub={
            executions.successRate === null ? '尚无终态执行' : '成功 /（成功+失败+超时+取消+跳过）'
          }
        />
      </div>
      <InfoList gap="sm" className="mt-3">
        <InfoRow label="等待授权">{executions.waitingAuth}</InfoRow>
        <InfoRow label="运行中 / 计划中">
          {executions.running} / {executions.scheduled}
        </InfoRow>
        <InfoRow label="重试等待 / 阻塞 / 未知">
          {executions.retryWait} / {executions.blocked} / {executions.unknown}
        </InfoRow>
        <InfoRow label="取消 / 跳过">
          {executions.cancelled} / {executions.skipped}
        </InfoRow>
      </InfoList>
    </>
  );
}

function CoverageCard({ coverage }: { coverage: CoverageStats }) {
  return (
    <SectionCard
      title="计划覆盖"
      description="计划机会为触发器与日历的计划推演；已覆盖为已验证日成果，计划外覆盖为计划外的已验证成果"
    >
      <InfoList>
        <InfoRow label="计划推演（账号·日）">{coverage.expectedAccountDays}</InfoRow>
        <InfoRow label="已覆盖">{coverage.coveredAccountDays}</InfoRow>
        <InfoRow label="计划外覆盖">{coverage.extraCoveredAccountDays}</InfoRow>
        <InfoRow label="覆盖率">
          {formatRate(coverage.coverageComplete ? coverage.coverageRate : null)}
        </InfoRow>
        <InfoRow label="覆盖完整度">
          {coverage.coverageComplete ? '完整' : '不完整（覆盖率未计算）'}
        </InfoRow>
      </InfoList>
    </SectionCard>
  );
}

function DailyResultsCard({ daily }: { daily: DailyResultStats }) {
  return (
    <SectionCard
      title="日结果（已验证）"
      description="奖励只计数提供了摘要的行数，不汇总数值或单位"
    >
      <InfoList>
        <InfoRow label="已验证成功">{daily.verifiedSuccess}</InfoRow>
        <InfoRow label="已验证·当日已完成">{daily.verifiedAlreadyDone}</InfoRow>
        <InfoRow label="覆盖账号">{daily.verifiedAccounts}</InfoRow>
        <InfoRow label="覆盖（账号·日）">{daily.coveredAccountDays}</InfoRow>
        <InfoRow label="提供奖励摘要的行">{daily.rewardProvidedRows}</InfoRow>
      </InfoList>
    </SectionCard>
  );
}

function StreaksCard({ streaks }: { streaks: StreakStats }) {
  return (
    <SectionCard title="连续完成记录" description="按账号统计连续完成天数与计划次数。">
      <InfoList>
        {streaks.accounts.length === 0 ? <InfoRow label="账号">无绑定账号</InfoRow> : null}
        {streaks.accounts.map((account) => (
          <InfoRow key={account.accountId} label={`账号 ${account.accountId}`}>
            日连击 {account.calendarStreak} · 计划连击 {account.plannedStreak}
            {account.truncated ? '（已截断）' : ''}
          </InfoRow>
        ))}
        <InfoRow label="统计截至">{new Date(streaks.asOf).toLocaleString()}</InfoRow>
        <InfoRow label="回看窗口">{streaks.lookbackDays} 天</InfoRow>
      </InfoList>
    </SectionCard>
  );
}

export function CheckinStatisticsPanel({ onConfigure }: { onConfigure?: () => void } = {}) {
  const [sites, setSites] = useState<CheckinSite[] | null>(null);
  const [sitesError, setSitesError] = useState('');
  const [siteId, setSiteId] = useState('');
  const [today, setToday] = useState<TodayStatistics | null>(null);
  const [todayError, setTodayError] = useState('');
  const [todayReload, setTodayReload] = useState(0);
  const [fromDate, setFromDate] = useState(isoToday);
  const [toDate, setToDate] = useState(isoToday);
  const [summary, setSummary] = useState<SummaryStatistics | null>(null);
  const [summaryError, setSummaryError] = useState('');
  const [summaryBusy, setSummaryBusy] = useState(false);
  const [viewTimezone, setViewTimezone] = useState(
    () => Intl.DateTimeFormat().resolvedOptions().timeZone,
  );
  const [overview, setOverview] = useState<OverviewStatistics | null>(null);
  const [overviewError, setOverviewError] = useState('');
  const [overviewBusy, setOverviewBusy] = useState(false);
  const [statusOptions, setStatusOptions] = useState<DictOption[] | undefined>(undefined);
  const [dictError, setDictError] = useState('');
  const summaryRequest = useRef<AbortController | null>(null);
  const overviewRequest = useRef<AbortController | null>(null);
  useEffect(() => {
    setSummary(null);
    setSummaryError('');
    setSummaryBusy(false);
    return () => {
      summaryRequest.current?.abort();
    };
  }, [siteId, fromDate, toDate]);
  useEffect(() => {
    setOverview(null);
    setOverviewError('');
    setOverviewBusy(false);
    return () => {
      overviewRequest.current?.abort();
    };
  }, [viewTimezone, fromDate, toDate]);

  const loadStatusDict = useCallback(() => {
    setDictError('');
    fetchDictOptions(['checkin_daily_result_status'])
      .then((map) => setStatusOptions(map.checkin_daily_result_status ?? []))
      .catch((err: unknown) => setDictError(errorMessage(err, '状态字典加载失败')));
  }, []);

  useEffect(() => loadStatusDict(), [loadStatusDict]);

  const loadSites = useCallback(() => {
    const ac = new AbortController();
    setSitesError('');
    checkinApi
      .sites({ pageNum: 1, pageSize: 100 }, { signal: ac.signal })
      .then((res) => setSites(requireCheckinPage(res.data).records))
      .catch((err: unknown) => setSitesError(errorMessage(err, '站点列表加载失败')));
    return () => ac.abort();
  }, []);

  useEffect(() => loadSites(), [loadSites]);

  useEffect(() => {
    if (sites && sites.length > 0 && !siteId) setSiteId(String(sites[0].id));
  }, [sites, siteId]);

  useEffect(() => {
    if (!siteId) {
      setToday(null);
      return;
    }
    const ac = new AbortController();
    let live = true;
    setTodayError('');
    setToday(null);
    statisticsApi
      .today(siteId, { signal: ac.signal })
      .then((res) => {
        if (live) setToday(res.data);
      })
      .catch((err: unknown) => {
        if (live) setTodayError(errorMessage(err, '当日统计加载失败'));
      });
    return () => {
      live = false;
      ac.abort();
    };
  }, [siteId, todayReload]);

  const rangeProblem = useMemo(() => statisticsRangeProblem(fromDate, toDate), [fromDate, toDate]);

  const loadSummary = useCallback(async () => {
    if (!siteId || rangeProblem) return;
    summaryRequest.current?.abort();
    const controller = new AbortController();
    summaryRequest.current = controller;
    setSummaryBusy(true);
    setSummaryError('');
    try {
      const res = await statisticsApi.summary(siteId, fromDate, toDate, {
        signal: controller.signal,
      });
      if (!controller.signal.aborted) setSummary(res.data);
    } catch (err) {
      if (!controller.signal.aborted) setSummaryError(errorMessage(err, '区间统计加载失败'));
    } finally {
      if (!controller.signal.aborted) setSummaryBusy(false);
    }
  }, [siteId, fromDate, toDate, rangeProblem]);

  const loadOverview = useCallback(async () => {
    if (!viewTimezone.trim()) {
      setOverviewError('请填写 IANA 视图时区');
      return;
    }
    if (rangeProblem) {
      setOverviewError(rangeProblem);
      return;
    }
    overviewRequest.current?.abort();
    const controller = new AbortController();
    overviewRequest.current = controller;
    setOverviewBusy(true);
    setOverviewError('');
    try {
      const res = await statisticsApi.overview(viewTimezone.trim(), fromDate, toDate, {
        signal: controller.signal,
      });
      if (!controller.signal.aborted) setOverview(res.data);
    } catch (err) {
      if (!controller.signal.aborted) setOverviewError(errorMessage(err, '跨站点总览加载失败'));
    } finally {
      if (!controller.signal.aborted) setOverviewBusy(false);
    }
  }, [viewTimezone, fromDate, toDate, rangeProblem]);

  if (sites === null || sites.length === 0) {
    return (
      <div>
        <AdminLoadNotice error={sitesError} hasData={Boolean(sites)} onRetry={loadSites} />
        {!sitesError ? (
          sites === null ? (
            <AdminLoadingNotice label="正在加载站点…" />
          ) : (
            <SectionCard className="py-0 shadow-none">
              <EmptyState
                padding={48}
                icon={<ChartNoAxesCombined className="size-9" strokeWidth={1.25} />}
                description="配置站点后查看成果"
                hint="任务执行后，这里会显示完成情况与每日记录。"
                action={onConfigure ? <Button onClick={onConfigure}>前往站点配置</Button> : null}
              />
            </SectionCard>
          )
        ) : null}
      </div>
    );
  }

  return (
    <div className="space-y-4">
      <SectionCard
        title="站点统计"
        description="查看站点的执行结果与完成情况，日期按站点时区统计。"
        className="shadow-none"
      >
        {sitesError ? (
          <AdminLoadNotice error={sitesError} hasData={Boolean(sites)} onRetry={loadSites} />
        ) : sites === null ? (
          <AdminLoadingNotice />
        ) : (
          <div className="space-y-4">
            <div className="flex flex-wrap items-center gap-3">
              <label htmlFor="stats-site" className="text-muted-foreground text-sm">
                站点
              </label>
              <SearchableNativeSelect
                id="stats-site"
                value={siteId}
                onChange={(e) => setSiteId(e.target.value)}
                className="border-input bg-background h-9 min-w-52 rounded-md border px-3 text-sm"
              >
                {sites.map((site) => (
                  <option key={String(site.id)} value={String(site.id)}>
                    {site.siteCode}
                    {site.name ? ` · ${site.name}` : ''}
                  </option>
                ))}
              </SearchableNativeSelect>
            </div>
            {todayError ? (
              <AdminLoadNotice
                error={todayError}
                hasData={Boolean(today)}
                onRetry={() => setTodayReload((n) => n + 1)}
              />
            ) : today === null ? (
              <AdminLoadingNotice />
            ) : (
              <div className="space-y-4">
                <p className="text-muted-foreground text-sm">
                  业务日 {today.businessDate} · 站点时区 {today.businessTimezone} · 日重置
                  {today.dayResetAt}
                </p>
                <ExecStatsGrid executions={today.executions} />
                <div className="grid gap-4 md:grid-cols-2">
                  <DailyResultsCard daily={today.dailyResults} />
                  <CoverageCard coverage={today.coverage} />
                </div>
                <StreaksCard streaks={today.streaks} />
              </div>
            )}
            <div className="border-t pt-4">
              <div className="flex flex-wrap items-end gap-3">
                <StatisticsDateRange
                  fromDate={fromDate}
                  toDate={toDate}
                  onFromDate={setFromDate}
                  onToDate={setToDate}
                />
                <Button onClick={loadSummary} disabled={summaryBusy || Boolean(rangeProblem)}>
                  {summaryBusy ? '查询中…' : '查询区间统计'}
                </Button>
                <StatisticsRangeError fromDate={fromDate} toDate={toDate} />
              </div>
              {summaryError ? (
                <p className="text-destructive pt-3 text-sm">{summaryError}</p>
              ) : summary ? (
                <div className="space-y-4 pt-4">
                  <ExecStatsGrid executions={summary.executions} />
                  <div className="grid gap-4 md:grid-cols-2">
                    <DailyResultsCard daily={summary.dailyResults} />
                    <CoverageCard coverage={summary.coverage} />
                  </div>
                </div>
              ) : null}
            </div>
          </div>
        )}
      </SectionCard>

      {dictError ? (
        <p className="text-destructive text-sm">
          状态字典加载失败，矩阵暂显示原始编码。
          <Button variant="link" size="sm" onClick={loadStatusDict}>
            重试
          </Button>
        </p>
      ) : null}
      <CheckinStatisticsMatrix
        siteId={siteId}
        fromDate={fromDate}
        toDate={toDate}
        statusOptions={statusOptions}
      />

      <SectionCard
        title="跨站点总览"
        description="选择日期与报告时区，汇总各站点完成情况。"
        className="shadow-none"
      >
        <div className="flex flex-wrap items-end gap-3">
          <label className="text-muted-foreground flex min-w-0 flex-col gap-1.5 text-xs">
            报告时区
            <Input
              aria-label="视图时区"
              value={viewTimezone}
              onChange={(e) => setViewTimezone(e.target.value)}
              placeholder="Asia/Shanghai"
              className="w-48"
            />
          </label>
          <StatisticsDateRange
            fromDate={fromDate}
            toDate={toDate}
            onFromDate={setFromDate}
            onToDate={setToDate}
          />
          <Button onClick={loadOverview} disabled={overviewBusy || Boolean(rangeProblem)}>
            {overviewBusy ? '查询中…' : '查询总览'}
          </Button>
        </div>
        {overviewError ? (
          <p className="text-destructive pt-3 text-sm">{overviewError}</p>
        ) : overview ? (
          <div className="space-y-4 pt-4">
            <ExecStatsGrid executions={overview.executions} />
            <div className="grid gap-4 md:grid-cols-2">
              <DailyResultsCard daily={overview.dailyResults} />
              <CoverageCard coverage={overview.coverage} />
            </div>
            <div className="grid gap-4 md:grid-cols-2">
              {overview.sites.map((site) => (
                <SectionCard
                  key={site.siteId}
                  title={`${site.siteCode}${site.name ? ` · ${site.name}` : ''}`}
                >
                  <InfoList gap="sm">
                    <InfoRow label="执行">
                      {site.executions.total}（成功 {site.executions.succeeded} / 失败
                      {site.executions.failed}）
                    </InfoRow>
                    <InfoRow label="覆盖率">
                      {formatRate(
                        site.coverage.coverageComplete ? site.coverage.coverageRate : null,
                      )}
                    </InfoRow>
                    <InfoRow label="已覆盖 / 计划">
                      {site.coverage.coveredAccountDays} / {site.coverage.expectedAccountDays}
                    </InfoRow>
                    <InfoRow label="完整度">
                      {site.coverage.coverageComplete ? '完整' : '不完整'}
                    </InfoRow>
                  </InfoList>
                </SectionCard>
              ))}
            </div>
          </div>
        ) : null}
      </SectionCard>
    </div>
  );
}
