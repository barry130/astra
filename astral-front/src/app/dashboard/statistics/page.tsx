'use client';

import { useState, useEffect, useCallback, useMemo } from 'react';
import { toast } from 'sonner';
import {
  Card,
  Row,
  Col,
  Select,
  Spin,
  Tabs,
  Tag,
  Drawer,
  Space,
  Typography,
} from '@/components/antd-compat';
import dynamic from 'next/dynamic';
import { CHART_COLORS } from '@/lib/chart-colors';
// echarts 体积大且本页非首屏，改为客户端动态加载（ssr: false 只允许在客户端组件中使用，本文件有 'use client'）
const ReactECharts = dynamic(() => import('echarts-for-react'), {
  ssr: false,
  loading: () => <Spin />,
});
import dayjs, { Dayjs } from 'dayjs';
import {
  statApi,
  loadUtOptions,
  utLabel,
  METRIC_OPTIONS,
  ApiTopItem,
  ApiTopSummary,
  DayOverview,
  ErrorSummaryItem,
  StatErrorLogItem,
} from '@/api/statistics';
import { ResizableTable } from '@/components/ResizableTable';
import { fetchDictOptions, dictLabel, dictColor, DictOption } from '@/api/dict';
import { StatFilterBar, useVersionOptions, UT_ALL, type Option } from './StatFilterBar';
import { PageHeader } from '@/components/page-header';
import { StatCard, ratioTone } from '@/components/stat-card';
import { ActionIcon } from '@/components/action-icon';
import { ListTree } from 'lucide-react';

const { Text } = Typography;

/** 千分位 */
const fmt = (n?: number | null) => (n ?? 0).toLocaleString('zh-CN');
/** 毫秒时长 → 人读格式（超过 1 小时后继续进位到小时/天，避免出现「4548552m18s」这种读不出来的值） */
const fmtDuration = (ms?: number | null) => {
  const v = Math.max(0, Math.round(ms ?? 0));
  if (v < 1000) return `${v}ms`;
  const totalSec = v / 1000;
  if (totalSec < 60) return `${totalSec.toFixed(1)}s`;
  const totalMin = Math.floor(totalSec / 60);
  if (totalMin < 60) return `${totalMin}m${Math.round(totalSec % 60)}s`;
  const totalHour = Math.floor(totalMin / 60);
  if (totalHour < 24) return `${totalHour}h${totalMin % 60}m`;
  return `${Math.floor(totalHour / 24)}d${totalHour % 24}h`;
};
/** 数值对比（今日 vs 昨日） */
const diffText = (today?: number | null, yesterday?: number | null) => {
  const t = today ?? 0;
  const y = yesterday ?? 0;
  if (y === 0) return t === 0 ? '持平' : '—';
  const pct = (((t - y) / y) * 100).toFixed(1);
  const up = t >= y;
  return (
    <Text type={up ? 'success' : 'danger'} style={{ fontSize: 12 }}>
      {up ? '↑' : '↓'} {Math.abs(Number(pct))}%
    </Text>
  );
};

export default function StatisticsPage() {
  /** 平台选项是全局字典，在页面级加载一次，三个 Tab 共用（避免每个 Tab 各请求一次） */
  const [utOptions, setUtOptions] = useState<Option[]>([{ value: UT_ALL, label: '全部平台' }]);
  /** 错误来源枚举（stat_error_source）同样在页面级加载一次，错误 Tab 与明细分页共用 */
  const [sourceOptions, setSourceOptions] = useState<DictOption[]>([]);

  useEffect(() => {
    let alive = true;
    loadUtOptions().then((opts) => {
      if (alive) setUtOptions(opts);
    });
    fetchDictOptions(['stat_error_source'])
      .then((d) => {
        if (alive) setSourceOptions(d.stat_error_source || []);
      })
      .catch(() => {
        /* 字典失败时回退显示原始值 */
      });
    return () => {
      alive = false;
    };
  }, []);

  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeader
        className="shrink-0"
        title="数据统计"
        description="设备、接口与错误维度的访问趋势与明细统计"
      />
      <Tabs
        fillHeight
        defaultActiveKey="device"
        items={[
          { key: 'device', label: '设备统计', children: <DeviceTab utOptions={utOptions} /> },
          { key: 'api', label: '接口统计', children: <ApiTab utOptions={utOptions} /> },
          {
            key: 'error',
            label: '错误统计',
            children: <ErrorTab utOptions={utOptions} sourceOptions={sourceOptions} />,
          },
        ]}
      />
    </div>
  );
}

/**
 * 平台 + 版本的受控状态（三个 Tab 完全一致的联动规则）
 * <p>切换平台必定清空版本：全部平台下版本只能为空。</p>
 */
function usePlatformVersion() {
  const [ut, setUt] = useState<string>(UT_ALL);
  const [version, setVersion] = useState('');
  const { options: versionOptions, loading: versionLoading } = useVersionOptions(ut);

  const handleUtChange = useCallback((next: string) => {
    setUt(next);
    setVersion('');
  }, []);

  return { ut, version, setVersion, handleUtChange, versionOptions, versionLoading };
}

/* ============================== 设备统计 ============================== */

function DeviceTab({ utOptions }: { utOptions: Option[] }) {
  const [loading, setLoading] = useState(false);
  const [date, setDate] = useState<Dayjs>(dayjs());
  const [metric, setMetric] = useState('pv');
  const { ut, version, setVersion, handleUtChange, versionOptions, versionLoading } =
    usePlatformVersion();
  const [today, setToday] = useState<DayOverview>();
  const [yesterday, setYesterday] = useState<DayOverview>();
  const [trend, setTrend] = useState<{ hours: string[]; today: number[]; yesterday: number[] }>();

  /**
   * 拉取设备统计概览 + 趋势
   * <p>isAlive 由 effect 注入：返回时若已被更新的请求取代（或组件已卸载）则直接丢弃，
   * 避免慢响应覆盖新响应；刷新按钮调用时不传，等价于恒为 true。</p>
   */
  const fetchData = useCallback(
    async (isAlive: () => boolean = () => true) => {
      setLoading(true);
      try {
        const d = date.format('YYYY-MM-DD');
        const v = version || undefined;
        const [ov, tr] = await Promise.all([
          statApi.getOverview(d, ut, v),
          statApi.getTrend(metric, d, ut, v),
        ]);
        if (!isAlive()) return;
        setToday(ov.data?.today);
        setYesterday(ov.data?.yesterday);
        setTrend(tr.data);
      } catch {
        if (isAlive()) toast.error('设备统计数据加载失败');
      } finally {
        if (isAlive()) setLoading(false);
      }
    },
    [date, ut, version, metric],
  );

  useEffect(() => {
    let alive = true;
    void fetchData(() => alive);
    return () => {
      alive = false;
    };
  }, [fetchData]);

  const rows: Array<{
    key: string;
    label: string;
    field: keyof DayOverview;
    fmtFn?: (v?: number | null) => string;
  }> = [
    { key: 'newDevices', label: '新增设备', field: 'newDevices' },
    { key: 'activeDevices', label: '活跃设备', field: 'activeDevices' },
    { key: 'totalDevices', label: '总设备数', field: 'totalDevices' },
    { key: 'pv', label: '页面访问(PV)', field: 'pv' },
    { key: 'visits', label: '访问次数', field: 'visits' },
    { key: 'launches', label: '启动次数', field: 'launches' },
    { key: 'avgDurationMs', label: '平均停留', field: 'avgDurationMs', fmtFn: fmtDuration },
    { key: 'errorCount', label: '错误次数', field: 'errorCount' },
  ];

  const trendOption = {
    tooltip: { trigger: 'axis' },
    legend: { data: ['今日', '昨日'], top: 0 },
    grid: { left: 48, right: 24, top: 40, bottom: 32 },
    xAxis: { type: 'category', data: trend?.hours ?? [] },
    yAxis: { type: 'value', name: METRIC_OPTIONS.find((m) => m.value === metric)?.label },
    series: [
      {
        name: '今日',
        type: 'line',
        smooth: true,
        data: trend?.today ?? [],
        itemStyle: { color: CHART_COLORS.brand },
        areaStyle: { opacity: 0.08 },
      },
      {
        name: '昨日',
        type: 'line',
        smooth: true,
        data: trend?.yesterday ?? [],
        itemStyle: { color: CHART_COLORS.neutral },
      },
    ],
  };

  return (
    <Spin spinning={loading}>
      <div className="shrink-0">
        <StatFilterBar
          date={date}
          onDateChange={setDate}
          ut={ut}
          onUtChange={handleUtChange}
          version={version}
          onVersionChange={setVersion}
          utOptions={utOptions}
          versionOptions={versionOptions}
          versionLoading={versionLoading}
          onRefresh={() => {
            void fetchData();
          }}
        />
      </div>

      <div className="md:min-h-0 md:flex-1 md:overflow-y-auto md:pr-1">
        <Row gutter={[12, 12]}>
          {rows.map((r) => (
            <Col key={r.key} xs={12} sm={12} md={8} xl={6}>
              <StatCard
                size="compact"
                label={r.label}
                value={
                  r.fmtFn ? r.fmtFn(today?.[r.field] as number) : fmt(today?.[r.field] as number)
                }
                sub={
                  <>
                    昨日{' '}
                    {r.fmtFn
                      ? r.fmtFn(yesterday?.[r.field] as number)
                      : fmt(yesterday?.[r.field] as number)}{' '}
                    {diffText(today?.[r.field] as number, yesterday?.[r.field] as number)}
                  </>
                }
              />
            </Col>
          ))}
        </Row>

        <Card size="small" style={{ marginTop: 16 }} title={null}>
          <Space style={{ marginBottom: 8 }}>
            <Text>趋势指标</Text>
            <Select
              value={metric}
              onChange={setMetric}
              style={{ width: 150 }}
              options={METRIC_OPTIONS}
            />
          </Space>
          <div className="chart-box" style={{ height: 340 }}>
            <ReactECharts option={trendOption} notMerge autoResize style={{ height: '100%' }} />
          </div>
        </Card>
      </div>
    </Spin>
  );
}

/* ============================== 接口统计 ============================== */

function ApiTab({ utOptions }: { utOptions: Option[] }) {
  const [loading, setLoading] = useState(false);
  const [date, setDate] = useState<Dayjs>(dayjs());
  const [limit, setLimit] = useState(10);
  const { ut, version, setVersion, handleUtChange, versionOptions, versionLoading } =
    usePlatformVersion();
  const [topData, setTopData] = useState<ApiTopItem[]>([]);
  const [summary, setSummary] = useState<ApiTopSummary>({
    callCount: 0,
    successCount: 0,
    failureCount: 0,
    successRate: '0.00',
  });

  /** isAlive 同 DeviceTab：被更新的请求取代后丢弃慢响应，避免旧数据覆盖新数据 */
  const fetchData = useCallback(
    async (isAlive: () => boolean = () => true) => {
      setLoading(true);
      try {
        const res = await statApi.getApiTop(
          limit,
          date.format('YYYY-MM-DD'),
          ut,
          version || undefined,
        );
        if (!isAlive()) return;
        setTopData(res.data?.list || []);
        setSummary(
          res.data?.summary || {
            callCount: 0,
            successCount: 0,
            failureCount: 0,
            successRate: '0.00',
          },
        );
      } catch {
        if (isAlive()) toast.error('接口统计数据加载失败');
      } finally {
        if (isAlive()) setLoading(false);
      }
    },
    [date, limit, ut, version],
  );

  useEffect(() => {
    let alive = true;
    void fetchData(() => alive);
    return () => {
      alive = false;
    };
  }, [fetchData]);

  const totalCalls = summary.callCount || 0;
  const totalSuccess = summary.successCount || 0;
  const totalFailure = summary.failureCount || 0;
  const successRate = summary.successRate;

  // 列定义只依赖模块级常量，用 useMemo 固定引用，避免 ResizableTable 每次渲染重建表头
  const columns = useMemo(
    () => [
      { title: 'API路径', dataIndex: 'apiPath', ellipsis: true },
      { title: '方法', dataIndex: 'apiMethod', width: 80 },
      {
        title: '调用次数',
        dataIndex: 'callCount',
        width: 110,
        sorter: (a: ApiTopItem, b: ApiTopItem) => a.callCount - b.callCount,
        render: (v: number) => fmt(v),
      },
      { title: '成功次数', dataIndex: 'successCount', width: 100, render: (v: number) => fmt(v) },
      {
        title: '失败次数',
        dataIndex: 'failureCount',
        width: 100,
        render: (v: number) => (v > 0 ? <Text type="danger">{fmt(v)}</Text> : fmt(v)),
      },
      {
        title: '平均耗时(ms)',
        dataIndex: 'avgTime',
        width: 120,
        sorter: (a: ApiTopItem, b: ApiTopItem) => a.avgTime - b.avgTime,
      },
      { title: '最大耗时(ms)', dataIndex: 'maxTime', width: 120 },
    ],
    [],
  );

  const barOption = {
    title: { text: 'Top 接口调用量', left: 'center', textStyle: { fontSize: 14 } },
    tooltip: { trigger: 'axis' },
    grid: { left: 60, right: 24, top: 40, bottom: 60 },
    xAxis: {
      type: 'category',
      data: topData.slice(0, 10).map((i) => i.apiPath),
      axisLabel: { rotate: 30, fontSize: 10 },
    },
    yAxis: { type: 'value' },
    series: [
      {
        data: topData.slice(0, 10).map((i) => i.callCount || 0),
        type: 'bar',
        itemStyle: { color: CHART_COLORS.brand, borderRadius: [4, 4, 0, 0] },
      },
    ],
  };

  const pieOption = {
    title: { text: '成功率分布', left: 'center', textStyle: { fontSize: 14 } },
    tooltip: { trigger: 'item', formatter: '{b}: {c} ({d}%)' },
    series: [
      {
        type: 'pie',
        radius: ['40%', '70%'],
        data: [
          { value: totalSuccess, name: '成功', itemStyle: { color: CHART_COLORS.success } },
          { value: totalFailure, name: '失败', itemStyle: { color: CHART_COLORS.danger } },
        ],
      },
    ],
  };

  return (
    <Spin spinning={loading}>
      <div className="shrink-0">
        <StatFilterBar
          date={date}
          onDateChange={setDate}
          ut={ut}
          onUtChange={handleUtChange}
          version={version}
          onVersionChange={setVersion}
          utOptions={utOptions}
          versionOptions={versionOptions}
          versionLoading={versionLoading}
          onRefresh={() => {
            void fetchData();
          }}
          extra={
            <Select
              value={limit}
              onChange={setLimit}
              style={{ width: 120 }}
              options={[10, 20, 50].map((n) => ({ value: n, label: `Top ${n}` }))}
            />
          }
        />
      </div>

      <div className="md:min-h-0 md:flex-1 md:overflow-y-auto md:pr-1">
        <Row gutter={12} style={{ marginBottom: 16 }}>
          <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
            <StatCard size="compact" label="总调用次数" value={fmt(totalCalls)} />
          </Col>
          <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
            <StatCard size="compact" label="成功次数" value={fmt(totalSuccess)} tone="success" />
          </Col>
          <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
            <StatCard
              size="compact"
              label="成功率"
              value={`${successRate}%`}
              tone={ratioTone(Number(successRate) || 0, 99, 95)}
            />
          </Col>
        </Row>

        <Card className="mb-4">
          <ResizableTable<ApiTopItem>
            rowKey={(r) => `${r.apiMethod}-${r.apiPath}`}
            columns={columns}
            dataSource={topData}
            pagination={false}
            size="small"
            scroll={{ x: 'max-content' }}
          />
          <Text type="secondary" style={{ fontSize: 12 }}>
            Top {limit} 接口（数据量由「条数」下拉控制），当日全部接口共 {fmt(totalCalls)} 次调用
          </Text>
        </Card>

        <Row gutter={[12, 12]}>
          <Col xs={{ span: 24 }} lg={{ span: 14 }}>
            <Card>
              <div className="chart-box" style={{ height: 320 }}>
                <ReactECharts option={barOption} notMerge autoResize style={{ height: '100%' }} />
              </div>
            </Card>
          </Col>
          <Col xs={{ span: 24 }} lg={{ span: 10 }}>
            <Card>
              <div className="chart-box" style={{ height: 320 }}>
                <ReactECharts option={pieOption} notMerge autoResize style={{ height: '100%' }} />
              </div>
            </Card>
          </Col>
        </Row>
      </div>
    </Spin>
  );
}

/* ============================== 错误统计 ============================== */

const ERROR_TYPE_COLORS: Record<string, string> = {
  js: 'blue',
  network: 'orange',
  biz: 'purple',
  crash: 'red',
};

function ErrorTab({
  utOptions,
  sourceOptions,
}: {
  utOptions: Option[];
  sourceOptions: DictOption[];
}) {
  const [loading, setLoading] = useState(false);
  const [date, setDate] = useState<Dayjs>(dayjs());
  const { ut, version, setVersion, handleUtChange, versionOptions, versionLoading } =
    usePlatformVersion();
  /** 错误来源筛选：''=全部 / client=客户端上报 / server=服务端自身异常 */
  const [source, setSource] = useState<string>('');
  const [summary, setSummary] = useState<ErrorSummaryItem[]>([]);
  const [summaryTotal, setSummaryTotal] = useState(0);
  const [summaryPage, setSummaryPage] = useState(1);
  const [summaryPageSize, setSummaryPageSize] = useState(10);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [currentFingerprint, setCurrentFingerprint] = useState<string>();

  /** isAlive 同 DeviceTab：被更新的请求取代后丢弃慢响应，避免旧数据覆盖新数据 */
  const fetchSummary = useCallback(
    async (page = summaryPage, pageSize = summaryPageSize, isAlive: () => boolean = () => true) => {
      setLoading(true);
      try {
        const res = await statApi.getErrorSummaryPage({
          pageNum: page,
          pageSize,
          date: date.format('YYYY-MM-DD'),
          source: source || undefined,
          ut,
          version: version || undefined,
        });
        if (!isAlive()) return;
        setSummary(res.data?.records || []);
        setSummaryTotal(res.data?.total || 0);
      } catch {
        if (isAlive()) toast.error('错误统计数据加载失败');
      } finally {
        if (isAlive()) setLoading(false);
      }
    },
    [date, source, ut, version, summaryPage, summaryPageSize],
  );

  useEffect(() => {
    void fetchSummary();
  }, [fetchSummary]);

  /** 筛选变化时回第一页：date/source/ut/version 任一变化都重置分页（fetchSummary 依赖含分页，无需重复请求） */
  useEffect(() => {
    setSummaryPage(1);
  }, [date, source, ut, version]);

  const openDetail = (fingerprint: string) => {
    setCurrentFingerprint(fingerprint);
    setDrawerOpen(true);
  };

  // 列定义只依赖 openDetail 与模块级常量，用 useMemo 固定引用，避免每次渲染新建数组击穿 ResizableTable 的列 useMemo
  const columns = useMemo(
    () => [
      { title: '次数', dataIndex: 'count', width: 80, render: (v: number) => fmt(v) },
      { title: '影响设备', dataIndex: 'affectedDevices', width: 90, render: (v: number) => fmt(v) },
      {
        title: '类型',
        dataIndex: 'errorType',
        width: 90,
        render: (v: string) => <Tag color={ERROR_TYPE_COLORS[v] || 'default'}>{v}</Tag>,
      },
      { title: '样例信息', dataIndex: 'sampleMessage', ellipsis: true },
      { title: '版本', dataIndex: 'topAppVersion', width: 90 },
      {
        title: '首次',
        dataIndex: 'firstSeen',
        width: 160,
        render: (v: string) => (v ? dayjs(v).format('HH:mm:ss') : '-'),
      },
      {
        title: '最近',
        dataIndex: 'lastSeen',
        width: 160,
        render: (v: string) => (v ? dayjs(v).format('HH:mm:ss') : '-'),
      },
      {
        title: '操作',
        width: 64,
        render: (_: unknown, r: ErrorSummaryItem) => (
          <ActionIcon
            label="查看明细"
            icon={<ListTree className="size-4" />}
            onClick={() => openDetail(r.fingerprint)}
          />
        ),
      },
    ],
    [],
  );

  return (
    <Spin spinning={loading}>
      <div className="shrink-0">
        <StatFilterBar
          date={date}
          onDateChange={setDate}
          ut={ut}
          onUtChange={handleUtChange}
          version={version}
          onVersionChange={setVersion}
          utOptions={utOptions}
          versionOptions={versionOptions}
          versionLoading={versionLoading}
          onRefresh={() => {
            void fetchSummary(summaryPage, summaryPageSize);
          }}
          extra={
            <Select
              value={source}
              onChange={(v) => setSource(v ? String(v) : '')}
              style={{ width: 140 }}
              allowClear
              placeholder="全部来源"
              options={sourceOptions.map((o) => ({ value: o.value, label: o.label }))}
            />
          }
        />
      </div>

      <Card
        className="md:flex md:min-h-0 md:flex-1 md:flex-col"
        bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
      >
        <ResizableTable<ErrorSummaryItem>
          rowKey="fingerprint"
          columns={columns}
          dataSource={summary}
          pagination={{
            current: summaryPage,
            pageSize: summaryPageSize,
            total: summaryTotal,
            showSizeChanger: true,
            showQuickJumper: true,
            pageSizeOptions: ['5', '10', '20', '50', '100'],
            showTotal: (t) => `共 ${t} 组`,
            onChange: (p, ps) => {
              setSummaryPage(p);
              setSummaryPageSize(ps);
              void fetchSummary(p, ps);
            },
          }}
          size="small"
          scroll={{ x: 'max-content' }}
        />
      </Card>

      <ErrorDetailDrawer
        open={drawerOpen}
        fingerprint={currentFingerprint}
        ut={ut}
        version={version}
        source={source}
        utOptions={utOptions}
        sourceOptions={sourceOptions}
        onClose={() => setDrawerOpen(false)}
      />
    </Spin>
  );
}

/** 错误明细分页抽屉（同一 fingerprint，继承列表页的来源/平台/版本筛选） */
function ErrorDetailDrawer({
  open,
  fingerprint,
  ut,
  version,
  source,
  utOptions,
  sourceOptions,
  onClose,
}: {
  open: boolean;
  fingerprint?: string;
  ut: string;
  version: string;
  source: string;
  utOptions: Option[];
  sourceOptions: DictOption[];
  onClose: () => void;
}) {
  const [loading, setLoading] = useState(false);
  const [records, setRecords] = useState<StatErrorLogItem[]>([]);
  const [total, setTotal] = useState(0);
  const [pageNum, setPageNum] = useState(1);
  const [pageSize, setPageSize] = useState(10);

  /** isAlive：翻页/换组时丢弃被取代的慢响应，避免明细停在上一次请求的结果上 */
  const fetchDetail = useCallback(
    async (isAlive: () => boolean = () => true) => {
      if (!fingerprint || !open) return;
      setLoading(true);
      try {
        const res = await statApi.getErrorPage({
          pageNum,
          pageSize,
          fingerprint,
          // 继承列表页的来源/平台/版本筛选，否则明细会展示其它维度的同类错误
          source: source || undefined,
          ut,
          appVersion: version || undefined,
        });
        if (!isAlive()) return;
        setRecords(res.data?.records || []);
        setTotal(res.data?.total || 0);
      } catch {
        if (isAlive()) toast.error('错误明细加载失败');
      } finally {
        if (isAlive()) setLoading(false);
      }
    },
    [fingerprint, open, pageNum, pageSize, source, ut, version],
  );

  useEffect(() => {
    let alive = true;
    void fetchDetail(() => alive);
    return () => {
      alive = false;
    };
  }, [fetchDetail]);

  // 切换 fingerprint 或每页条数时回到第一页，否则会停在上一组的页码上
  useEffect(() => {
    setPageNum(1);
  }, [fingerprint, pageSize]);

  const columns = [
    {
      title: '时间',
      dataIndex: 'occurTime',
      width: 110,
      render: (v: string) => (v ? dayjs(v).format('MM-DD HH:mm:ss') : '-'),
    },
    {
      title: '类型',
      dataIndex: 'errorType',
      width: 80,
      render: (v: string) => <Tag color={ERROR_TYPE_COLORS[v] || 'default'}>{v}</Tag>,
    },
    { title: '信息', dataIndex: 'message', ellipsis: true },
    { title: '页面', dataIndex: 'page', width: 150, ellipsis: true },
    {
      title: '来源',
      dataIndex: 'source',
      width: 110,
      render: (v?: string) => (
        <Tag color={dictColor(sourceOptions, v) || 'default'}>
          {dictLabel(sourceOptions, v, v || '-')}
        </Tag>
      ),
    },
    { title: '平台', dataIndex: 'ut', width: 100, render: (v?: string) => utLabel(utOptions, v) },
    { title: '版本', dataIndex: 'appVersion', width: 80 },
    {
      title: 'IP 地址',
      dataIndex: 'ip',
      width: 130,
      render: (v?: string) => (v ? <Text code>{v}</Text> : '-'),
    },
  ];

  return (
    <Drawer
      title={
        <Space>
          <Text code style={{ fontSize: 12 }}>
            {fingerprint?.slice(0, 16)}…
          </Text>
          <Text type="secondary">错误明细</Text>
        </Space>
      }
      width={860}
      open={open}
      onClose={onClose}
      destroyOnClose
    >
      <ResizableTable<StatErrorLogItem>
        rowKey="id"
        columns={columns}
        dataSource={records}
        loading={loading}
        size="small"
        scroll={{ x: 'max-content' }}
        expandable={{
          expandedRowRender: (r) => (
            <div>
              <p>
                <b>机型：</b>
                {r.model || '-'} / {r.os || '-'}
              </p>
              {r.stack ? (
                <pre
                  style={{
                    maxHeight: 240,
                    overflow: 'auto',
                    background: 'var(--color-bg-base)',
                    padding: 8,
                    fontSize: 12,
                  }}
                >
                  {r.stack}
                </pre>
              ) : null}
            </div>
          ),
          rowExpandable: (r) => Boolean(r.stack) || Boolean(r.model),
        }}
        pagination={{
          current: pageNum,
          pageSize,
          total,
          showSizeChanger: true,
          showQuickJumper: true,
          pageSizeOptions: ['5', '10', '20', '50', '100'],
          onChange: (p, ps) => {
            setPageNum(p);
            setPageSize(ps);
          },
          showTotal: (t) => `共 ${t} 条`,
        }}
      />
    </Drawer>
  );
}
