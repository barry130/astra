'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { checkinApi, type DailySummaryConfig } from '@/api/checkin';
import { fetchDictOptions } from '@/api/dict';
import { useAuth } from '@/context/AuthContext';
import { hasPermissionIn } from '@/lib/perm';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { InfoList, InfoRow } from '@/components/info-list';
import { SectionCard } from '@/components/section-card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { JobEnum, useJobRead } from '@/components/job/JobReadTable';

function requireSummary(value: DailySummaryConfig | null | undefined, siteId: string | number) {
  if (
    !value ||
    String(value.siteId) !== String(siteId) ||
    !Number.isSafeInteger(value.siteVersion) ||
    value.siteVersion < 1 ||
    typeof value.timezone !== 'string' ||
    !value.timezone ||
    (value.definitionId !== null &&
      (!Number.isSafeInteger(value.definitionVersion) || (value.definitionVersion ?? 0) < 1)) ||
    (value.triggerId !== null &&
      (!Number.isSafeInteger(value.triggerVersion) || (value.triggerVersion ?? 0) < 1))
  ) {
    throw new Error('每日汇总配置响应缺失或站点不匹配，请重新读取');
  }
  return value;
}

/** Transitional UTC database timestamps are explicit UTC; ISO timestamps with offsets stay unchanged. */
export function summaryNextTime(
  value: string | null,
  timezone: string,
): { utc: string; local: string } | null {
  if (!value) return null;
  const encoded = value.trim().replace(' ', 'T');
  const explicit = /(?:Z|[+-]\d{2}:\d{2})$/i.test(encoded) ? encoded : encoded + 'Z';
  const date = new Date(explicit);
  if (!Number.isFinite(date.getTime())) return { utc: value, local: '时间格式暂不可解析' };
  try {
    return {
      utc: date.toISOString(),
      local: new Intl.DateTimeFormat('zh-CN', {
        timeZone: timezone,
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        second: '2-digit',
        hourCycle: 'h23',
      }).format(date),
    };
  } catch {
    return { utc: date.toISOString(), local: '站点时区暂不可解析' };
  }
}

export function CheckinDailySummaryPanel({ siteId }: { siteId: string | number }) {
  const { user } = useAuth();
  const canView = hasPermissionIn(user?.permissions, 'admin:checkin:site:view');
  const canEdit = hasPermissionIn(user?.permissions, 'admin:checkin:site:edit');
  if (!canView)
    return (
      <SectionCard title="每日汇总">
        <p className="text-muted-foreground text-sm">无权查看该站点的每日汇总配置。</p>
      </SectionCard>
    );
  return (
    <DailySummaryEditor
      key={String(siteId) + ':' + String(user?.id ?? user?.username ?? '') + ':' + String(canEdit)}
      siteId={siteId}
      canEdit={canEdit}
    />
  );
}

function DailySummaryEditor({ siteId, canEdit }: { siteId: string | number; canEdit: boolean }) {
  const [snapshot, setSnapshot] = useState<DailySummaryConfig | null>(null);
  const [enabled, setEnabled] = useState(false);
  const [localTime, setLocalTime] = useState('');
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [saveError, setSaveError] = useState('');
  const [notice, setNotice] = useState('');
  const generation = useRef(0);
  const active = useRef<AbortController | null>(null);
  const saveInFlight = useRef(false);
  const mounted = useRef(false);
  const dicts = useJobRead(
    useCallback(() => fetchDictOptions(['job_definition_status', 'job_trigger_status']), []),
  );
  const accept = useCallback((value: DailySummaryConfig) => {
    setSnapshot(value);
    setEnabled(value.definitionStatus === 'ACTIVE' && value.triggerStatus === 'ACTIVE');
    setLocalTime(value.localTime ?? '');
  }, []);

  const load = useCallback(async () => {
    if (saveInFlight.current) return;
    const requestGeneration = ++generation.current;
    active.current?.abort();
    const controller = new AbortController();
    active.current = controller;
    setLoading(true);
    setLoadError('');
    setSaveError('');
    setNotice('');
    try {
      const result = await checkinApi.dailySummary(siteId, { signal: controller.signal });
      if (mounted.current && !controller.signal.aborted && requestGeneration === generation.current)
        accept(requireSummary(result.data, siteId));
    } catch (failure) {
      if (mounted.current && !controller.signal.aborted && requestGeneration === generation.current)
        setLoadError(failure instanceof Error ? failure.message : '每日汇总读取失败');
    } finally {
      if (mounted.current && requestGeneration === generation.current) setLoading(false);
    }
  }, [accept, siteId]);

  useEffect(() => {
    mounted.current = true;
    void load();
    return () => {
      mounted.current = false;
      generation.current += 1;
      active.current?.abort();
    };
  }, [load]);

  const save = async () => {
    if (!canEdit || !snapshot || loading || saveInFlight.current || loadError) return;
    const time = localTime.trim();
    if (time && !/^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?$/.test(time)) {
      setSaveError('汇总时刻须为 HH:mm 或 HH:mm:ss，不含小数秒');
      return;
    }
    const requestGeneration = ++generation.current;
    const controller = new AbortController();
    active.current?.abort();
    active.current = controller;
    saveInFlight.current = true;
    setSaving(true);
    setSaveError('');
    setNotice('');
    try {
      const result = await checkinApi.saveDailySummary(
        siteId,
        {
          expectedSiteVersion: snapshot.siteVersion,
          ...(snapshot.definitionId !== null
            ? { expectedDefinitionVersion: snapshot.definitionVersion }
            : {}),
          ...(snapshot.triggerId !== null
            ? { expectedTriggerVersion: snapshot.triggerVersion }
            : {}),
          enabled,
          localTime: time || null,
        },
        { signal: controller.signal },
      );
      if (
        mounted.current &&
        !controller.signal.aborted &&
        requestGeneration === generation.current
      ) {
        accept(requireSummary(result.data, siteId));
        setNotice('每日汇总配置已保存。');
      }
    } catch (failure) {
      if (mounted.current && !controller.signal.aborted && requestGeneration === generation.current)
        setSaveError(failure instanceof Error ? failure.message : '每日汇总保存失败');
    } finally {
      saveInFlight.current = false;
      if (mounted.current && requestGeneration === generation.current) setSaving(false);
    }
  };
  const next = snapshot ? summaryNextTime(snapshot.nextFireAt, snapshot.timezone) : null;
  const busy = loading || saving;
  const archived = snapshot?.definitionStatus === 'ARCHIVED';
  return (
    <SectionCard
      title="每日汇总"
      description="按站点业务时区，每天汇总前一完整业务日；暂停保留现有汇总任务和触发器。"
    >
      <AdminLoadNotice error={loadError} hasData={Boolean(snapshot)} onRetry={load} />
      {loading && !snapshot ? <AdminLoadingNotice label="正在读取每日汇总配置…" /> : null}
      {snapshot ? (
        <div className="space-y-4">
          <InfoList gap="sm">
            <InfoRow label="汇总任务">{snapshot.definitionId ?? '尚未建立'}</InfoRow>
            <InfoRow label="已保存任务状态">
              <JobEnum
                value={snapshot.definitionStatus}
                options={dicts.data?.job_definition_status}
              />
            </InfoRow>
            <InfoRow label="已保存触发状态">
              <JobEnum value={snapshot.triggerStatus} options={dicts.data?.job_trigger_status} />
            </InfoRow>
            <InfoRow label="汇总时区">{snapshot.timezone}</InfoRow>
            <InfoRow label="已保存本地时刻">
              {snapshot.localTime ?? '使用业务日切换后 30 分钟'}
            </InfoRow>
            <InfoRow label="下次计划（站点时区）">
              {next ? next.local + ' · ' + snapshot.timezone : '尚无计划时刻'}
            </InfoRow>
            {next ? <InfoRow label="下次计划 UTC">{next.utc}</InfoRow> : null}
          </InfoList>
          {dicts.error ? (
            <p className="text-muted-foreground text-xs">状态字典暂不可用，显示服务端编码。</p>
          ) : null}
          {!canEdit ? (
            <p role="status" className="text-muted-foreground text-sm">
              当前为只读配置，需要站点编辑权限才能保存。
            </p>
          ) : null}
          {archived ? (
            <p role="status" className="text-muted-foreground text-sm">
              汇总任务已归档，不可编辑。
            </p>
          ) : null}
          <fieldset
            disabled={!canEdit || busy || archived || Boolean(loadError)}
            className="space-y-3"
          >
            <label className="flex items-center gap-2 text-sm">
              <input
                type="checkbox"
                checked={enabled}
                onChange={(event) => setEnabled(event.target.checked)}
              />
              启用每日汇总
            </label>
            <label className="block space-y-1 text-sm">
              每日汇总本地时刻
              <Input
                type="time"
                step={1}
                value={localTime}
                onChange={(event) => setLocalTime(event.target.value)}
                className="max-w-48"
              />
            </label>
            <p className="text-muted-foreground text-xs">
              时刻使用 {snapshot.timezone}，不跟随浏览器时区；留空恢复为站点业务日切换后 30 分钟。
            </p>
          </fieldset>
          {saveError ? (
            <p role="alert" className="text-destructive text-sm">
              {saveError}
              。已保存配置未在页面中提前更改，编辑草稿保留；版本冲突时先重新读取再核对保存。
            </p>
          ) : null}
          {notice ? (
            <p role="status" className="text-sm">
              {notice}
            </p>
          ) : null}
          <div className="flex flex-wrap gap-2">
            {canEdit ? (
              <Button onClick={save} disabled={busy || archived || Boolean(loadError)}>
                {saving ? '保存中…' : '保存每日汇总'}
              </Button>
            ) : null}
            <Button variant="outline" onClick={load} disabled={busy}>
              重新读取汇总配置
            </Button>
          </div>
        </div>
      ) : null}
    </SectionCard>
  );
}
