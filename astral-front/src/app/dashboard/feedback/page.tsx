'use client';

import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import { formatDateTime } from '@/lib/format';
import {
  Card,
  Row,
  Col,
  Tag,
  Button,
  Space,
  Select,
  Input,
  Switch,
  Popconfirm,
  Drawer,
  Timeline,
  message,
  Typography,
  Divider,
  Tooltip,
  Spin,
  Tabs,
} from '@/components/antd-compat';
import {
  ReloadOutlined,
  MessageOutlined,
  DeleteOutlined,
  SendOutlined,
  CheckCircleOutlined,
  ExclamationCircleOutlined,
} from '@/components/antd-compat/icons';
import dynamic from 'next/dynamic';
import { CHART_COLORS } from '@/lib/chart-colors';
import { ActionIcon } from '@/components/action-icon';
// echarts 体积大且非首屏（在 Tabs 内的反馈面板），改为客户端动态加载，避免打进主 bundle
const ReactECharts = dynamic(() => import('echarts-for-react'), {
  ssr: false,
  loading: () => <Spin />,
});
import {
  feedbackAdminApi,
  FEEDBACK_STATUS_COLOR,
  feedbackStatusLabel,
  feedbackTypeLabel,
  feedbackPlatformLabel,
  feedbackStatusOptions,
  feedbackTypeOptions,
  loadFeedbackDicts,
  Feedback,
  FeedbackReply,
  FeedbackStat,
} from '@/api/feedback';
import { ResizableTable } from '@/components/ResizableTable';
import { usePerm } from '@/lib/perm';
import { PageHeader } from '@/components/page-header';
import { StatCard } from '@/components/stat-card';
import { FilterBar } from '@/components/filter-bar';
import { overviewTabFirst } from '@/lib/tab-order';

const { Text, Paragraph } = Typography;

/** 合法状态流转（与后端一致） */
const TRANSITIONS: Record<string, string[]> = {
  pending: ['received', 'deprecated'],
  received: ['resolved', 'deprecated'],
  resolved: ['published', 'deprecated'],
  published: ['deprecated'],
  // 已废弃允许任意转回（防止误操作无法恢复）
  deprecated: ['pending', 'received', 'resolved', 'published'],
};

/** 反馈管理面板（Tabs 内嵌） */
function FeedbackPanel() {
  const hasPerm = usePerm();
  // 通知深链 ?feedbackId= 由这里消费（useSearchParams 需要外层 Suspense，见 FeedbackPage）
  const searchParams = useSearchParams();
  const router = useRouter();
  /** 是否具备反馈维护权限（须与后端 AdminFeedbackController 上的 @RequiresPermission("admin:feedback:edit") 一致） */
  const canEdit = hasPerm('admin:feedback:edit');
  const [loading, setLoading] = useState(false);
  const [data, setData] = useState<Feedback[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const [statusFilter, setStatusFilter] = useState<string | undefined>(undefined);
  const [typeFilter, setTypeFilter] = useState<string | undefined>(undefined);
  const [keyword, setKeyword] = useState('');
  const [activeTab, setActiveTab] = useState<'list' | 'statistics'>('list');
  const [stat, setStat] = useState<FeedbackStat | null>(null);
  const [statLoading, setStatLoading] = useState(false);
  const statLoadedRef = useRef(false);
  const statStaleRef = useRef(false);
  const dictLoadedRef = useRef(false);

  // 详情 Drawer
  const [detail, setDetail] = useState<Feedback | null>(null);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [replies, setReplies] = useState<FeedbackReply[]>([]);
  const [replyText, setReplyText] = useState('');
  const [replying, setReplying] = useState(false);

  // kw/st/ty 可由调用方显式传入：setState 异步，紧随其后的 load 读闭包会拿到旧筛选值
  // isAlive 由筛选 effect 注入：返回时若已被更新的请求取代则丢弃，避免慢响应覆盖新响应
  const load = useCallback(
    (
      p = page,
      s = pageSize,
      kw = keyword,
      st = statusFilter,
      ty = typeFilter,
      isAlive: () => boolean = () => true,
    ) => {
      setLoading(true);
      const params: Record<string, unknown> = { pageNum: p, pageSize: s };
      if (st) params.status = st;
      if (ty) params.type = ty;
      if (kw) params.keyword = kw;
      feedbackAdminApi
        .page(params)
        .then((res) => {
          if (!isAlive()) return;
          setData(res.data?.records || []);
          setTotal(res.data?.total || 0);
        })
        .catch(() => {
          if (isAlive()) message.error('反馈列表加载失败');
        })
        .finally(() => {
          if (isAlive()) setLoading(false);
        });
    },
    [page, pageSize, keyword, statusFilter, typeFilter],
  );

  const loadStat = useCallback(() => {
    setStatLoading(true);
    return feedbackAdminApi
      .stat()
      .then((res) => {
        if (res.code === 200) {
          setStat(res.data);
          statLoadedRef.current = true;
          statStaleRef.current = false;
        }
      })
      .catch(() => {
        message.error('反馈统计加载失败');
      })
      .finally(() => {
        setStatLoading(false);
      });
  }, []);

  useEffect(() => {
    let alive = true;
    load(1, pageSize, keyword, statusFilter, typeFilter, () => alive);
    if (!dictLoadedRef.current) {
      dictLoadedRef.current = true;
      loadFeedbackDicts().catch(() => {
        dictLoadedRef.current = false;
      });
    }
    return () => {
      alive = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [statusFilter, typeFilter]);

  useEffect(() => {
    if (activeTab !== 'statistics') return;
    if (!statLoadedRef.current || statStaleRef.current) {
      void loadStat();
    }
  }, [activeTab, loadStat]);

  const refresh = useCallback(() => {
    if (activeTab === 'statistics') {
      void loadStat();
      return;
    }
    load();
  }, [activeTab, load, loadStat]);

  const openDetail = useCallback(async (record: Feedback) => {
    setDetail(record);
    setDrawerOpen(true);
    try {
      const res = await feedbackAdminApi.replies(record.id!);
      if (res.code === 200) setReplies(res.data || []);
    } catch {
      setReplies([]);
    }
  }, []);

  // 通知详情里的 astral://feedback/<id> 会带 ?feedbackId= 跳进来：直接拉该条并打开详情抽屉。
  // 用 useSearchParams 而不是只在挂载时读 window.location——从「反馈管理」页内点通知跳转时
  // 路由不重新挂载，只有 searchParams 变化能被监听到（挂载时读一次会表现为「点了没反应」）。
  const deepLinkId = searchParams.get('feedbackId');
  useEffect(() => {
    if (!deepLinkId) return;
    const feedbackId = Number(deepLinkId);
    if (!Number.isInteger(feedbackId) || feedbackId <= 0) return;
    // 消费完立即把 ?feedbackId= 摘掉：否则刷新会重开抽屉，且再点同一条通知时 URL 没变化、不会重新触发
    router.replace('/dashboard/feedback');
    feedbackAdminApi
      .detail(feedbackId)
      .then((res) => {
        if (res.code === 200 && res.data) openDetail(res.data);
      })
      .catch(() => {
        // 深链失效（记录被删/无权限）时静默降级为普通列表，不打断使用
      });
  }, [deepLinkId, openDetail, router]);

  const handleStatusChange = useCallback(
    async (id: number, status: string) => {
      try {
        await feedbackAdminApi.changeStatus(id, status);
        message.success('状态已更新');
        statStaleRef.current = true;
        refresh();
        if (detail?.id === id) {
          setDetail((d) => (d ? { ...d, status } : d));
          openDetail(detail);
        }
      } catch (e: unknown) {
        message.error((e as Error).message);
      }
    },
    [refresh, openDetail, detail],
  );

  const handlePublicChange = useCallback(
    async (record: Feedback, checked: boolean) => {
      try {
        await feedbackAdminApi.changePublic(record.id!, checked);
        message.success(checked ? '已设为公开' : '已设为私有');
        statStaleRef.current = true;
        refresh();
      } catch (e: unknown) {
        message.error((e as Error).message);
      }
    },
    [refresh],
  );

  const handleDelete = useCallback(
    async (id: number) => {
      try {
        await feedbackAdminApi.delete(id);
        message.success('已删除');
        statStaleRef.current = true;
        refresh();
      } catch (e: unknown) {
        message.error((e as Error).message);
      }
    },
    [refresh],
  );

  const submitReply = async () => {
    if (!detail || !replyText.trim()) {
      message.warning('请输入回复内容');
      return;
    }
    setReplying(true);
    try {
      await feedbackAdminApi.reply(detail.id!, replyText.trim());
      message.success('回复成功');
      setReplyText('');
      statStaleRef.current = true;
      openDetail(detail);
    } catch (e: unknown) {
      message.error((e as Error).message);
    } finally {
      setReplying(false);
    }
  };

  /** 近7天柱状图 */
  const chartOption = useMemo(() => {
    const days = stat?.last7Days || [];
    return {
      tooltip: { trigger: 'axis' },
      grid: { left: 40, right: 20, top: 30, bottom: 30 },
      xAxis: { type: 'category', data: days.map((d) => d.date) },
      yAxis: { type: 'value', minInterval: 1 },
      series: [
        {
          name: '新增反馈',
          type: 'bar',
          data: days.map((d) => d.count),
          itemStyle: { color: CHART_COLORS.brand, borderRadius: [4, 4, 0, 0] },
          barMaxWidth: 36,
        },
      ],
    };
  }, [stat]);

  // 用 useMemo 固定列引用，否则每次渲染新建数组会让 ResizableTable 内的列 useMemo 全部失效
  const columns = useMemo(
    () => [
      { title: 'ID', dataIndex: 'id', width: 80 },
      {
        title: '类型',
        dataIndex: 'type',
        width: 90,
        render: (v: string) =>
          v === 'request' ? (
            <Tag color="orange">{feedbackTypeLabel(v)}</Tag>
          ) : (
            <Tag color="blue">{feedbackTypeLabel(v)}</Tag>
          ),
      },
      { title: '标题', dataIndex: 'title', ellipsis: true },
      {
        title: '状态',
        dataIndex: 'status',
        width: 130,
        render: (v: string, record: Feedback) => {
          const targets = TRANSITIONS[v] || [];
          return (
            <Select
              size="small"
              value={v}
              style={{ width: 110 }}
              onChange={(s) => handleStatusChange(record.id!, s)}
              disabled={targets.length === 0 || !canEdit}
            >
              {/* 当前状态（disabled 仅展示中文标签），下方为可流转的目标状态 */}
              <Select.Option value={v} disabled>
                {feedbackStatusLabel(v)}
              </Select.Option>
              {targets.map((s) => (
                <Select.Option key={s} value={s}>
                  {feedbackStatusLabel(s)}
                </Select.Option>
              ))}
            </Select>
          );
        },
      },
      {
        title: '公开',
        dataIndex: 'isPublic',
        width: 110,
        render: (v: boolean, record: Feedback) => {
          // 公开墙生效条件：is_public=true 且 status=published（与后端 publicPage 一致）
          const onWall = !!v && record.status === 'published';
          return (
            <Space size={4}>
              <Switch
                size="small"
                checked={!!v}
                disabled={!canEdit}
                onChange={(c) => handlePublicChange(record, c)}
              />
              {onWall && (
                <Tooltip title="已展示在公开墙">
                  <CheckCircleOutlined style={{ color: 'var(--color-success)', fontSize: 13 }} />
                </Tooltip>
              )}
              {!!v && !onWall && (
                <Tooltip title="已设公开，但状态需流转到「已发布」才会展示在公开墙">
                  <ExclamationCircleOutlined
                    style={{ color: 'var(--color-warning)', fontSize: 13 }}
                  />
                </Tooltip>
              )}
            </Space>
          );
        },
      },
      {
        title: '设备',
        dataIndex: 'device',
        width: 140,
        ellipsis: true,
        render: (v: string) => v || '-',
      },
      { title: '版本', dataIndex: 'appVersion', width: 90, render: (v: string) => v || '-' },
      {
        title: '提交人',
        dataIndex: 'username',
        width: 130,
        ellipsis: true,
        render: (v: string, record: Feedback) =>
          v || (record.userId ? `用户${record.userId}` : '-'),
      },
      {
        title: '用户邮箱',
        dataIndex: 'email',
        width: 170,
        ellipsis: true,
        render: (v: string) => v || '-',
      },
      {
        title: '联系方式',
        dataIndex: 'contact',
        width: 150,
        ellipsis: true,
        render: (v: string) => v || '-',
      },
      {
        title: '时间',
        dataIndex: 'createTime',
        width: 170,
        render: (v: string) => (v ? formatDateTime(v) : '-'),
      },
      {
        title: '操作',
        key: 'action',
        width: 96,
        fixed: 'right' as const,
        render: (_: unknown, record: Feedback) => (
          <div className="flex items-center justify-end gap-0.5 whitespace-nowrap">
            <ActionIcon
              label="详情"
              icon={<MessageOutlined />}
              onClick={() => openDetail(record)}
            />
            <Popconfirm
              title="确认删除该反馈?"
              disabled={!canEdit}
              onConfirm={() => handleDelete(record.id!)}
            >
              <ActionIcon label="删除" icon={<DeleteOutlined />} destructive disabled={!canEdit} />
            </Popconfirm>
          </div>
        ),
      },
    ],
    [handleStatusChange, handlePublicChange, openDetail, handleDelete, canEdit],
  );

  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeader
        className="shrink-0"
        title="反馈管理"
        description="收集并处理用户提交的问题、建议与需求，支持回复与状态流转"
        actions={
          <Button
            icon={<ReloadOutlined spin={activeTab === 'statistics' ? statLoading : loading} />}
            onClick={refresh}
          >
            刷新
          </Button>
        }
      />

      <Tabs
        fillHeight
        activeKey={activeTab}
        onChange={(key) => setActiveTab(key as 'list' | 'statistics')}
        items={overviewTabFirst([
          {
            key: 'list',
            label: '反馈列表',
            children: (
              <Card
                className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
              >
                <FilterBar className="shrink-0">
                  <Space wrap>
                    <Input.Search
                      placeholder="搜索标题/内容"
                      allowClear
                      style={{ width: 220 }}
                      onSearch={(v) => {
                        setKeyword(v);
                        load(1, pageSize, v);
                      }}
                    />
                    <Select
                      placeholder="状态"
                      allowClear
                      style={{ width: 130 }}
                      value={statusFilter}
                      onChange={(v) => setStatusFilter(v)}
                      options={feedbackStatusOptions()}
                    />
                    <Select
                      placeholder="类型"
                      allowClear
                      style={{ width: 120 }}
                      value={typeFilter}
                      onChange={(v) => setTypeFilter(v)}
                      options={feedbackTypeOptions()}
                    />
                  </Space>
                </FilterBar>

                <ResizableTable
                  rowKey="id"
                  columns={columns}
                  dataSource={data}
                  loading={loading}
                  scroll={{ x: 'max-content' }}
                  pagination={{
                    current: page,
                    total,
                    pageSize,
                    showSizeChanger: true,
                    showQuickJumper: true,
                    pageSizeOptions: ['5', '10', '20', '50', '100'],
                    showTotal: (t) => `共 ${t} 条`,
                    onChange: (p, ps) => {
                      setPage(p);
                      setPageSize(ps);
                      load(p, ps);
                    },
                  }}
                />
              </Card>
            ),
          },
          {
            key: 'statistics',
            label: '统计',
            children: (
              <div className="space-y-4 md:min-h-0 md:flex-1 md:overflow-y-auto">
                <Row gutter={[12, 12]}>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard size="compact" label="全部" value={stat?.total ?? '-'} />
                  </Col>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard
                      size="compact"
                      label="待处理"
                      value={stat?.pending ?? '-'}
                      tone="warn"
                    />
                  </Col>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard size="compact" label="已接收" value={stat?.received ?? '-'} />
                  </Col>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard
                      size="compact"
                      label="今日新增"
                      value={stat?.todayNew ?? '-'}
                      tone="success"
                    />
                  </Col>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard
                      size="compact"
                      label="未回复"
                      value={stat?.unreplied ?? '-'}
                      tone="danger"
                    />
                  </Col>
                  <Col xs={{ span: 12 }} sm={{ span: 8 }} lg={{ span: 4 }}>
                    <StatCard
                      size="compact"
                      label="已解决"
                      value={stat?.resolved ?? '-'}
                      tone="success"
                    />
                  </Col>
                </Row>

                <Card title="近 7 天新增反馈趋势">
                  {statLoading && !stat ? (
                    <div className="py-12 text-center">
                      <Spin />
                    </div>
                  ) : stat && !(stat.last7Days ?? []).some((day) => day.count > 0) ? (
                    <p className="text-muted-foreground py-6 text-center text-sm">
                      近 7 天暂无新增反馈
                    </p>
                  ) : (
                    <div className="chart-box" style={{ height: 280 }}>
                      <ReactECharts
                        option={chartOption}
                        notMerge
                        autoResize
                        style={{ height: '100%' }}
                      />
                    </div>
                  )}
                </Card>
              </div>
            ),
          },
        ])}
      />

      {/* 详情 Drawer */}
      <Drawer
        title={detail ? `${feedbackTypeLabel(detail.type)}：${detail.title}` : '反馈详情'}
        width={560}
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
      >
        {detail && (
          <div>
            <div style={{ marginBottom: 16 }}>
              <Space wrap>
                <Tag color={FEEDBACK_STATUS_COLOR[detail.status!]}>
                  {feedbackStatusLabel(detail.status!)}
                </Tag>
                <Tag color={detail.type === 'request' ? 'orange' : 'blue'}>
                  {feedbackTypeLabel(detail.type!)}
                </Tag>
                {detail.isPublic ? (
                  detail.status === 'published' ? (
                    <Tag color="green">公开 · 已上墙</Tag>
                  ) : (
                    <Tag color="gold">公开 · 待发布</Tag>
                  )
                ) : (
                  <Tag>私有</Tag>
                )}
              </Space>
            </div>
            <Paragraph>{detail.content}</Paragraph>
            <Divider style={{ margin: '12px 0' }} />
            <Space direction="vertical" size={2}>
              <Text type="secondary">
                提交人：{detail.username || `用户${detail.userId}`} 用户ID：{detail.userId}
              </Text>
              <Text type="secondary">
                用户邮箱：{detail.email || '-'} 联系方式：{detail.contact || '-'}
              </Text>
              <Text type="secondary">
                设备：{detail.device || '-'} 系统：{detail.os || '-'}
              </Text>
              <Text type="secondary">
                版本：{detail.appVersion || '-'} 平台：{feedbackPlatformLabel(detail.platform)}
                IP：{detail.ip || '-'}
              </Text>
              <Text type="secondary">提交时间：{detail.createTime || '-'}</Text>
            </Space>
            <Divider style={{ margin: '12px 0' }}>回复记录</Divider>
            <Timeline
              items={(replies || []).map((r) => ({
                children: (
                  <div>
                    <Space>
                      <Text strong>{r.nickname || `用户${r.userId}`}</Text>
                      {r.userType === 'ADMIN' && <Tag color="red">官方</Tag>}
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        {r.replyTime}
                      </Text>
                    </Space>
                    <div style={{ marginTop: 4 }}>{r.content}</div>
                  </div>
                ),
              }))}
            />
            {(!replies || replies.length === 0) && <Text type="secondary">暂无回复</Text>}
            <Divider style={{ margin: '16px 0 12px' }} />
            <Space.Compact style={{ width: '100%' }}>
              <Input.TextArea
                rows={2}
                placeholder="输入回复内容..."
                value={replyText}
                disabled={!canEdit}
                onChange={(e) => setReplyText(e.target.value)}
              />
              <Button
                type="primary"
                icon={<SendOutlined />}
                loading={replying}
                disabled={!canEdit}
                onClick={submitReply}
                style={{ height: 'auto' }}
              >
                回复
              </Button>
            </Space.Compact>
          </div>
        )}
      </Drawer>
    </div>
  );
}

/**
 * 反馈插件管理页（侧边栏唯一入口 /dashboard/feedback）
 * <p>通知管理（sys_notice）已上移到「消息中心」页的「通知管理」页签——
 * 消息中心同时具备查询与发布能力后，反馈页不再保留通知页签，避免两处维护同一张表。</p>
 */
export default function FeedbackPage() {
  // useSearchParams 在静态预渲染时要求 Suspense 边界（Next 16 App Router）
  return (
    <Suspense fallback={null}>
      <FeedbackPanel />
    </Suspense>
  );
}
