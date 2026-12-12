'use client';

import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import dynamic from 'next/dynamic';
import { useRouter, useSearchParams } from 'next/navigation';
import {
  Card,
  Row,
  Col,
  Tabs,
  Tag,
  Button,
  Input,
  Form,
  Modal,
  Space,
  message,
  Switch,
  Popconfirm,
  Typography,
  Select,
  Divider,
  Alert,
} from '@/components/antd-compat';
import {
  UserOutlined,
  CalendarOutlined,
  CloudDownloadOutlined,
  ReloadOutlined,
  PlusOutlined,
  ExperimentOutlined,
  ClearOutlined,
  DeleteOutlined,
  EditOutlined,
} from '@/components/antd-compat/icons';
import { ActionIcon } from '@/components/action-icon';
import {
  qtAdminApi,
  githubAccelApi,
  QtOverview,
  QtUpdate,
  QtUpdateArtifact,
  QtGithubAccel,
  QtGithubAccelProbe,
  enumLabel,
} from '@/api/qt';
import { fetchDictOptions } from '@/api/dict';
import { usePerm, QT_PERMISSIONS } from '@/lib/perm';
import { ResizableTable } from '@/components/ResizableTable';
import SourceReleasesTab from './SourceReleasesTab';
import { PageHeader } from '@/components/page-header';
import { StatCard } from '@/components/stat-card';
import { AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { overviewTabFirst } from '@/lib/tab-order';

const RecommendationPanel = dynamic(
  () => import('@/components/qt-recommendation/recommendation-panel'),
  { loading: () => <AdminLoadingNotice label="正在加载曲风与推荐…" /> },
);

const { Paragraph } = Typography;

/**
 * 版本「平台」是逗号分隔的多值列（platforms，与公告 channel 同款方案）：
 * 表单里用多选数组，提交时拼成 CSV，回填时拆回数组。
 */
function parsePlatforms(csv?: string | null): number[] {
  return (csv || '')
    .split(',')
    .map((s) => Number(s.trim()))
    .filter((n) => Number.isFinite(n) && n > 0);
}

function joinPlatforms(list?: Array<number | string> | null): string {
  const nums = (list || []).map((v) => Number(v)).filter((n) => Number.isFinite(n) && n > 0);
  return Array.from(new Set(nums)).join(',');
}

export default function QtAdminPage() {
  return (
    <Suspense fallback={<AdminLoadingNotice label="正在加载轻听 API…" />}>
      <QtAdminContent />
    </Suspense>
  );
}

function QtAdminContent() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const [overview, setOverview] = useState<QtOverview | null>(null);
  const [loading, setLoading] = useState(false);
  const loadedTabsRef = useRef<Set<string>>(new Set());
  const dictLoadedRef = useRef(false);
  const overviewStaleRef = useRef(false);

  // 版本更新
  const [updates, setUpdates] = useState<QtUpdate[]>([]);
  const [updateTotal, setUpdateTotal] = useState(0);
  const [updatePage, setUpdatePage] = useState(1);
  const [updatesLoading, setUpdatesLoading] = useState(false);
  const [updateModal, setUpdateModal] = useState(false);
  const [updateIsEdit, setUpdateIsEdit] = useState(false);
  const [updateForm] = Form.useForm<Omit<QtUpdate, 'platforms'> & { platforms: number[] }>();
  /** 监听「平台」多选：勾选多个平台时提示这一条版本会同时投放给几个平台 */
  const watchedUpdatePlatforms: number[] = Form.useWatch('platforms', updateForm) || [];

  // GitHub 加速节点（UPDATE_DESIGN.md）
  const [accels, setAccels] = useState<QtGithubAccel[]>([]);
  const [accelTotal, setAccelTotal] = useState(0);
  const [accelPage, setAccelPage] = useState(1);
  const [accelsLoading, setAccelsLoading] = useState(false);
  const [accelModal, setAccelModal] = useState(false);
  const [accelForm] = Form.useForm<QtGithubAccel>();
  const [probing, setProbing] = useState(false);
  /** 探活结果按节点 id 归并到列表行内展示（仅展示，不写库） */
  const [probeMap, setProbeMap] = useState<Record<number, QtGithubAccelProbe>>({});

  // 数据字典选项（按 dict_code 动态拉取，避免写死枚举值）
  const [dict, setDict] = useState<Record<string, { value: string; label: string }[]>>({});

  const hasPerm = usePerm();
  // 轻听后台管理权限：必须与后端 QtAdminController 类级 @RequiresPermission("admin:qt:admin") 保持一致
  const canEdit = hasPerm(QT_PERMISSIONS.admin);
  const canRecommend = hasPerm(QT_PERMISSIONS.recommendationView);
  const availableTabs = [
    ...(canEdit ? ['updates', 'source-releases', 'github-accels'] : []),
    ...(canRecommend ? ['recommendations'] : []),
    ...(canEdit ? ['overview'] : []),
  ];
  const requestedTab = searchParams.get('tab');
  const qtTab = availableTabs.find((key) => key === requestedTab) ?? availableTabs[0];
  const selectTab = (key: string) => {
    const params = new URLSearchParams(searchParams.toString());
    params.set('tab', key);
    router.replace(`/dashboard/qt?${params.toString()}`, { scroll: false });
  };

  // 由数据字典派生出的下拉选项（数值类将 value 转为 number 以便比较）
  // 用 useMemo 固定引用：这些数组会被下面 columns 的 useMemo 作为依赖
  const updatePlatformOpts = useMemo(
    () => (dict.qt_update_platform || []).map((o) => ({ value: Number(o.value), label: o.label })),
    [dict],
  );
  const updateTypeOpts = useMemo(() => dict.qt_update_type || [], [dict]);
  const updateChannelOpts = useMemo(() => dict.qt_update_channel || [], [dict]);
  const updatePublishOpts = useMemo(
    () => (dict.qt_update_publish || []).map((o) => ({ value: Number(o.value), label: o.label })),
    [dict],
  );
  /** 产物架构（qt_update_arch）：x64 / x86 / arm64，字典缺失时的兜底 */
  const updateArchOpts: { value: string; label: string }[] = useMemo(() => {
    const fromDict = dict.qt_update_arch || [];
    return fromDict.length
      ? fromDict
      : [
          { value: 'x64', label: 'x64' },
          { value: 'x86', label: 'x86' },
          { value: 'arm64', label: 'arm64' },
        ];
  }, [dict]);
  // 发布状态：优先字典「qt_update_publish」，字典缺失时用固定映射兜底，绝不展示原始码值 0/1
  const publishStateLabel = useCallback(
    (v: number | undefined | null): string => {
      const fromDict = enumLabel(updatePublishOpts, v);
      // enumLabel 在字典缺失时回退为原值字符串，这里把 0/1 明确映射为文案
      if (fromDict !== String(v)) return fromDict;
      const map: Record<number, string> = { 1: '已发布', 0: '未发布' };
      return map[v ?? -1] ?? '-';
    },
    [updatePublishOpts],
  );

  const loadOverview = useCallback(() => {
    setLoading(true);
    return qtAdminApi
      .overview()
      .then((res) => {
        if (res.code === 200) setOverview(res.data);
      })
      .catch(() => {})
      .finally(() => setLoading(false));
  }, []);

  const loadUpdates = useCallback(
    (page = updatePage) => {
      setUpdatesLoading(true);
      return qtAdminApi
        .updates(page, 10)
        .then((res) => {
          if (res.code === 200) {
            setUpdates(res.data.records || []);
            setUpdateTotal(res.data.total || 0);
          }
        })
        .finally(() => setUpdatesLoading(false));
    },
    [updatePage],
  );

  const loadAccels = useCallback(
    (page = accelPage) => {
      setAccelsLoading(true);
      return githubAccelApi
        .list(page, 20)
        .then((res) => {
          if (res.code === 200) {
            setAccels(res.data.records || []);
            setAccelTotal(res.data.total || 0);
          }
        })
        .finally(() => setAccelsLoading(false));
    },
    [accelPage],
  );

  const refresh = () => {
    if (qtTab === 'overview') {
      overviewStaleRef.current = false;
      void loadOverview();
      return;
    }
    if (qtTab === 'updates') {
      setLoading(true);
      void loadUpdates().finally(() => setLoading(false));
      return;
    }
    if (qtTab === 'github-accels') {
      setLoading(true);
      void loadAccels().finally(() => setLoading(false));
    }
  };

  useEffect(() => {
    if (!canEdit || !qtTab) return;
    if (qtTab === 'updates') {
      if (!dictLoadedRef.current) {
        dictLoadedRef.current = true;
        fetchDictOptions([
          'qt_update_platform',
          'qt_update_type',
          'qt_update_channel',
          'qt_update_publish',
          'qt_update_arch',
        ])
          .then(setDict)
          .catch(() => {
            dictLoadedRef.current = false;
          });
      }
      if (!loadedTabsRef.current.has('updates')) {
        loadedTabsRef.current.add('updates');
        void loadUpdates(1);
      }
      return;
    }
    if (qtTab === 'github-accels') {
      if (!loadedTabsRef.current.has('github-accels')) {
        loadedTabsRef.current.add('github-accels');
        void loadAccels(1);
      }
      return;
    }
    if (qtTab === 'overview') {
      if (!loadedTabsRef.current.has('overview') || overviewStaleRef.current) {
        loadedTabsRef.current.add('overview');
        overviewStaleRef.current = false;
        void loadOverview();
      }
    }
    // 仅在切入对应页签时按需拉取；分页回调不作为依赖，避免翻页时重置列表。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [canEdit, qtTab]);

  // ==================== 版本更新 ====================
  /**
   * 打开版本弹窗。编辑时要单独拉取产物清单：
   * 分页接口返回的 QtUpdate 里只有「按当前请求挑好的那一条」，产物全集要走
   * GET /updates/{id}/artifacts，否则编辑 Windows 三架构版本时会只看到一份产物、
   * 保存即把另外两份删掉（版本保存时产物是全量覆盖语义）。
   */
  const openUpdateModal = useCallback(
    async (record?: QtUpdate) => {
      if (record?.id != null) {
        try {
          // 产物加载成功后才允许编辑，避免加载失败或尚未加载时误把清单清空。
          const res = await qtAdminApi.artifacts(record.id);
          if (res.code !== 200) throw new Error(res.msg || '产物清单加载失败');
          updateForm.resetFields();
          updateForm.setFieldsValue({
            ...record,
            platforms: parsePlatforms(record.platforms),
            artifacts: res.data || [],
          });
          setUpdateIsEdit(true);
        } catch (error: unknown) {
          message.error((error as Error)?.message || '产物清单加载失败');
          return;
        }
      } else {
        updateForm.resetFields();
        updateForm.setFieldValue('artifacts', []);
        setUpdateIsEdit(false);
      }
      setUpdateModal(true);
    },
    [updateForm],
  );

  const submitUpdate = async () => {
    const values = await updateForm.validateFields();
    const editing = values.id != null;
    const artifacts: QtUpdateArtifact[] = values.artifacts || [];
    const missing = (values.platforms as number[]).filter(
      (platform) => !artifacts.some((artifact) => Number(artifact.platform) === Number(platform)),
    );
    if (missing.length > 0) {
      message.error(
        `缺少所选平台的产物：${missing
          .map(
            (platform) =>
              updatePlatformOpts.find((option) => Number(option.value) === Number(platform))
                ?.label || platform,
          )
          .join('、')}`,
      );
      return;
    }
    // 平台和本次产物清单一次提交，由服务端在同一事务中校验并保存。
    const platforms = joinPlatforms(values.platforms);
    try {
      const { id: _id, platforms: _platforms, ...rest } = values;
      const payload = { ...rest, platforms, artifacts };
      const res = editing
        ? await qtAdminApi.updateUpdate(values.id!, payload)
        : await qtAdminApi.createUpdate(payload);
      if (res.code !== 200) throw new Error(res.msg || '操作失败');
      message.success(editing ? '版本信息已更新' : '版本信息已创建');
      setUpdateModal(false);
      overviewStaleRef.current = true;
      loadUpdates();
    } catch (error: unknown) {
      // validateFields 失败时抛出的是 { values, errorFields } 普通对象，没有 message 字段
      message.error((error as Error)?.message || '操作失败');
    }
  };

  // ==================== GitHub 加速节点 ====================
  const openAccelModal = useCallback(
    (record?: QtGithubAccel) => {
      if (record) {
        accelForm.setFieldsValue(record);
      } else {
        accelForm.resetFields();
        accelForm.setFieldsValue({ isShow: 1, sort: 0 });
      }
      setAccelModal(true);
    },
    [accelForm],
  );

  const submitAccel = async () => {
    const values = await accelForm.validateFields();
    const editing = values.id != null;
    try {
      const res = editing
        ? await githubAccelApi.update(values.id!, values)
        : await githubAccelApi.create(values);
      if (res.code === 200) {
        message.success(editing ? '节点已更新，缓存已刷新' : '节点已创建，缓存已刷新');
        setAccelModal(false);
        loadAccels();
      }
    } catch (error: unknown) {
      message.error((error as Error).message || '操作失败');
    }
  };

  const runProbe = () => {
    setProbing(true);
    setProbeMap({});
    githubAccelApi
      .probe()
      .then((res) => {
        if (res.code === 200) {
          const map: Record<number, QtGithubAccelProbe> = {};
          (res.data || []).forEach((p) => {
            if (p.id != null) map[p.id] = p;
          });
          setProbeMap(map);
          message.success('探活完成，结果已展示在列表中');
        }
      })
      .catch(() => message.error('探活请求失败'))
      .finally(() => setProbing(false));
  };

  const evictAccelCache = async () => {
    try {
      const res = await githubAccelApi.evictCache();
      if (res.code === 200) message.success('加速缓存已清空并重新加载');
    } catch (error: unknown) {
      message.error((error as Error).message || '操作失败');
    }
  };

  // 用 useMemo 固定列引用，否则每次渲染新建数组会让 ResizableTable 内的列 useMemo 全部失效
  const accelColumns = useMemo(
    () => [
      { title: 'ID', dataIndex: 'id', width: 104 },
      { title: '节点名称', dataIndex: 'name', width: 132 },
      { title: '加速前缀', dataIndex: 'prefixUrl', ellipsis: true },
      {
        title: '启用',
        dataIndex: 'isShow',
        width: 80,
        render: (v: number) => (v === 1 ? <Tag color="success">启用</Tag> : <Tag>停用</Tag>),
      },
      { title: '排序', dataIndex: 'sort', width: 70 },
      { title: '备注', dataIndex: 'remark', ellipsis: true },
      {
        title: '状态',
        width: 90,
        render: (_: unknown, record: QtGithubAccel) => {
          const p = probeMap[record.id!];
          if (!p)
            return (
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                未探测
              </Typography.Text>
            );
          return p.alive ? <Tag color="success">可用</Tag> : <Tag color="error">不可用</Tag>;
        },
      },
      {
        title: '结果',
        width: 150,
        render: (_: unknown, record: QtGithubAccel) => {
          const p = probeMap[record.id!];
          if (!p) return '-';
          return (
            <span style={{ fontSize: 12 }}>
              {p.message ?? ''}
              {p.latencyMs != null ? ` · ${p.latencyMs} ms` : ''}
            </span>
          );
        },
      },
      {
        title: '操作',
        key: 'action',
        width: 96,
        render: (_: unknown, record: QtGithubAccel) => (
          <Space size={2}>
            <ActionIcon
              label="编辑"
              icon={<EditOutlined />}
              disabled={!canEdit}
              onClick={() => openAccelModal(record)}
            />
            <Popconfirm
              title="确认删除该节点？"
              disabled={!canEdit}
              onConfirm={async () => {
                await githubAccelApi.remove(record.id!);
                message.success('已删除，缓存已刷新');
                loadAccels();
              }}
            >
              <ActionIcon label="删除" icon={<DeleteOutlined />} destructive disabled={!canEdit} />
            </Popconfirm>
          </Space>
        ),
      },
    ],
    [probeMap, openAccelModal, loadAccels, canEdit],
  );

  // 列宽是「期望最小宽度」：合计放得下容器就等比铺满，放不下横向滚动，不再压扁内容
  const updateColumns = useMemo(
    () => [
      { title: 'ID', dataIndex: 'id', width: 104 },
      { title: '版本号', dataIndex: 'versionCode', width: 104 },
      {
        title: '平台',
        dataIndex: 'platforms',
        width: 96,
        // platforms 是逗号分隔多值列：逐值渲染标签，一行可同时挂多个平台
        render: (v: string) => {
          const list = parsePlatforms(v);
          if (list.length === 0) return <Tag>不限</Tag>;
          return (
            <Space size={4} wrap>
              {list.map((p) => (
                <Tag key={p} color={p === 1101 ? 'blue' : 'green'}>
                  {enumLabel(updatePlatformOpts, p)}
                </Tag>
              ))}
            </Space>
          );
        },
      },
      { title: '版本名', dataIndex: 'versionName', width: 116 },
      { title: '更新说明', dataIndex: 'versionInfo', width: 176, ellipsis: true },
      {
        title: '提示方式',
        dataIndex: 'updateType',
        width: 96,
        render: (v: string) => <Tag>{enumLabel(updateTypeOpts, v)}</Tag>,
      },
      {
        title: '渠道',
        dataIndex: 'channel',
        width: 88,
        render: (v: string) => <Tag color="purple">{enumLabel(updateChannelOpts, v)}</Tag>,
      },
      {
        title: '下载链接',
        width: 178,
        ellipsis: true,
        render: (_: unknown, r: QtUpdate) => (
          <Space size={4} wrap>
            {(r.artifacts?.length ?? 0) > 0 && (
              <Tag color="geekblue">产物 {r.artifacts?.length}</Tag>
            )}
            {r.downloadUrl && <Tag color="blue">直链</Tag>}
            {r.browserUrl && <Tag color="cyan">浏览器</Tag>}
            {r.isGithub === 1 && <Tag color="purple">GitHub加速</Tag>}
            {!r.downloadUrl && !r.browserUrl && <Tag>未配置</Tag>}
          </Space>
        ),
      },
      {
        title: '发布',
        dataIndex: 'isPublished',
        width: 88,
        render: (v: number) =>
          v === 1 ? (
            <Tag color="success">{publishStateLabel(v)}</Tag>
          ) : (
            <Tag color="default">{publishStateLabel(v)}</Tag>
          ),
      },
      {
        title: '强制',
        dataIndex: 'isForce',
        width: 88,
        render: (v: number) => (v === 1 ? <Tag color="red">强制</Tag> : <Tag>非强制</Tag>),
      },
      {
        title: '包大小',
        dataIndex: 'fileSize',
        width: 96,
        render: (v: number) => (v ? `${(v / 1048576).toFixed(2)} MB` : '-'),
      },
      { title: 'MD5', dataIndex: 'md5', width: 132, ellipsis: true },
      { title: '直链地址', dataIndex: 'downloadUrl', width: 180, ellipsis: true },
      { title: '浏览器地址', dataIndex: 'browserUrl', width: 180, ellipsis: true },
      {
        title: '操作',
        key: 'action',
        width: 160,
        render: (_: unknown, record: QtUpdate) => (
          <Space size={2}>
            <ActionIcon
              label="编辑"
              icon={<EditOutlined />}
              disabled={!canEdit}
              onClick={() => openUpdateModal(record)}
            />
            <Popconfirm
              title="确认删除？"
              disabled={!canEdit}
              onConfirm={async () => {
                await qtAdminApi.deleteUpdate(record.id!);
                message.success('已删除');
                overviewStaleRef.current = true;
                loadUpdates();
              }}
            >
              <ActionIcon label="删除" icon={<DeleteOutlined />} destructive disabled={!canEdit} />
            </Popconfirm>
          </Space>
        ),
      },
    ],
    [
      updatePlatformOpts,
      updateTypeOpts,
      updateChannelOpts,
      publishStateLabel,
      openUpdateModal,
      loadUpdates,
      canEdit,
    ],
  );

  if (!qtTab) return <Alert type="info" showIcon message="暂无轻听管理或推荐分析权限。" />;

  return (
    <div
      className={`flex flex-col gap-4 md:min-h-0 md:flex-1 ${qtTab === 'recommendations' ? 'qt-recommend-workspace min-h-0 flex-1 overflow-hidden' : ''}`}
    >
      <PageHeader
        className="shrink-0"
        title="轻听 API 管理"
        description="管理轻听的版本更新、音源包、下载加速与曲风推荐。"
        actions={
          (qtTab === 'updates' || qtTab === 'github-accels' || qtTab === 'overview') && (
            <Button icon={<ReloadOutlined spin={loading} />} onClick={refresh}>
              刷新
            </Button>
          )
        }
      />

      <Tabs
        fillHeight
        activeKey={qtTab}
        onChange={selectTab}
        tabBarExtraContent={
          qtTab === 'updates' || qtTab === 'github-accels' ? (
            <Space>
              {qtTab === 'updates' && canEdit && (
                <Button type="primary" icon={<PlusOutlined />} onClick={() => openUpdateModal()}>
                  新增版本
                </Button>
              )}
              {qtTab === 'github-accels' && (
                <>
                  {canEdit && (
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => openAccelModal()}>
                      新增节点
                    </Button>
                  )}
                  <Button
                    icon={<ExperimentOutlined />}
                    loading={probing}
                    disabled={!canEdit}
                    onClick={runProbe}
                  >
                    手动探活
                  </Button>
                  <Button icon={<ClearOutlined />} disabled={!canEdit} onClick={evictAccelCache}>
                    刷新缓存
                  </Button>
                </>
              )}
            </Space>
          ) : null
        }
        items={overviewTabFirst(
          [
            {
              key: 'updates',
              label: '版本更新',
              children: (
                <Card
                  className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                  bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
                >
                  <ResizableTable
                    rowKey="id"
                    columns={updateColumns}
                    dataSource={updates}
                    loading={updatesLoading}
                    scroll={{ x: 'max-content' }}
                    pagination={{
                      current: updatePage,
                      total: updateTotal,
                      pageSize: 10,
                      onChange: (p) => {
                        setUpdatePage(p);
                        loadUpdates(p);
                      },
                    }}
                  />
                </Card>
              ),
            },
            {
              key: 'source-releases',
              label: '音源包',
              children: (
                <Card
                  className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                  bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
                >
                  <SourceReleasesTab />
                </Card>
              ),
            },
            {
              key: 'github-accels',
              label: 'GitHub 加速节点',
              children: (
                <Card
                  className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                  bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
                >
                  <ResizableTable
                    rowKey="id"
                    columns={accelColumns}
                    dataSource={accels}
                    loading={accelsLoading}
                    scroll={{ x: 'max-content' }}
                    pagination={{
                      current: accelPage,
                      total: accelTotal,
                      pageSize: 20,
                      onChange: (p) => {
                        setAccelPage(p);
                        loadAccels(p);
                      },
                    }}
                  />
                </Card>
              ),
            },
            {
              key: 'recommendations',
              label: '曲风与推荐',
              children: <RecommendationPanel />,
            },
            {
              key: 'overview',
              label: '概览',
              children: (
                <div className="md:min-h-0 md:flex-1 md:overflow-y-auto">
                  <Row gutter={[16, 16]}>
                    <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
                      <StatCard
                        size="compact"
                        label="用户数"
                        value={overview?.userCount ?? '-'}
                        icon={<UserOutlined />}
                      />
                    </Col>
                    <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
                      <StatCard
                        size="compact"
                        label="签到记录"
                        value={overview?.dakaCount ?? '-'}
                        icon={<CalendarOutlined />}
                      />
                    </Col>
                    <Col xs={{ span: 24 }} sm={{ span: 12 }} md={{ span: 8 }}>
                      <StatCard
                        size="compact"
                        label="版本更新"
                        value={overview?.updateCount ?? '-'}
                        icon={<CloudDownloadOutlined />}
                      />
                    </Col>
                  </Row>
                </div>
              ),
            },
          ].filter((item) => availableTabs.includes(item.key)),
        )}
      />

      {/* 版本更新弹窗 */}
      <Modal
        title={updateIsEdit ? '编辑版本信息' : '新增版本'}
        open={updateModal}
        onCancel={() => setUpdateModal(false)}
        onOk={submitUpdate}
        okButtonProps={{ disabled: !canEdit }}
        destroyOnClose
        /* 默认宽度是 512px（DialogContent 的 sm:max-w-lg），两列表单 + 更新说明 HTML + 产物清单表格都伸不开，
           放宽到 860px（与「数据统计」弹窗一致）。 */
        width={860}
      >
        <Form
          form={updateForm}
          layout="vertical"
          initialValues={{
            platforms: [1101],
            channel: 'stable',
            isGithub: 0,
            isForce: 0,
            isPublished: 0,
            updateType: '1',
          }}
        >
          <Form.Item name="id" hidden>
            <Input />
          </Form.Item>
          {watchedUpdatePlatforms.length > 1 && (
            <Alert
              type="info"
              showIcon
              message={`该版本将同时投放给 ${watchedUpdatePlatforms.length} 个平台`}
              description="版本号、更新说明、是否强更等对所有勾选平台共用（同一行记录）；下载地址按产物清单里的「平台 + 架构」分别下发。"
              style={{ marginBottom: 12 }}
            />
          )}
          {/* 两列排布：原先 13 个字段纵向堆叠达 995px，超出屏幕高度，
              现在压到约 8 行（超高时弹窗内部滚动，见antd-compat Modal 的 max-h 处理） */}
          <Row gutter={[16, 0]}>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item
                name="versionCode"
                label="版本号"
                rules={[{ required: true, message: '请输入版本号' }]}
              >
                <Input type="number" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item name="versionName" label="版本名称">
                <Input placeholder="如 2.3.0" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              {/* 新增和编辑均可多选平台，保存时逐一检查产物覆盖。 */}
              <Form.Item
                name="platforms"
                label="平台"
                rules={[
                  { required: true, message: '请选择平台' },
                  { type: 'array', message: '请选择平台' },
                ]}
                extra="可多选；每个所选平台都必须添加对应产物"
              >
                <Select
                  mode="multiple"
                  options={updatePlatformOpts}
                  placeholder="可多选，如安卓 + 鸿蒙"
                  allowClear
                  disabled={!canEdit}
                />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item
                name="updateType"
                label="提示方式"
                rules={[{ required: true, message: '请选择提示方式' }]}
              >
                <Select options={updateTypeOpts} placeholder="请选择提示方式" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item
                name="channel"
                label="发布渠道"
                rules={[{ required: true, message: '请选择渠道' }]}
              >
                <Select options={updateChannelOpts} placeholder="请选择渠道" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item name="fileSize" label="安装包大小(字节)">
                <Input type="number" placeholder="可选，如 48234457" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 12 }}>
              <Form.Item name="md5" label="安装包 MD5">
                <Input placeholder="可选" />
              </Form.Item>
            </Col>
          </Row>
          <Row gutter={[16, 0]}>
            <Col xs={{ span: 24 }} md={{ span: 8 }}>
              <Form.Item
                name="isForce"
                label="是否强制更新"
                valuePropName="checked"
                getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
                getValueProps={(v: number) => ({ checked: v === 1 })}
              >
                <Switch checkedChildren="强制" unCheckedChildren="非强制" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 8 }}>
              <Form.Item
                name="isPublished"
                label="是否发布"
                valuePropName="checked"
                getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
                getValueProps={(v: number) => ({ checked: v === 1 })}
                tooltip="未发布：仅本地版本测试，用户收不到更新通知，也不校验非官方 APP；已发布：用户才能收到更新通知"
              >
                <Switch checkedChildren="已发布" unCheckedChildren="未发布" />
              </Form.Item>
            </Col>
            <Col xs={{ span: 24 }} md={{ span: 8 }}>
              <Form.Item
                name="isGithub"
                label="GitHub 下载"
                valuePropName="checked"
                getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
                getValueProps={(v: number) => ({ checked: v === 1 })}
                tooltip="开启后：App 端「直接下载」前会并发探测所有启用的加速前缀（前缀+直链），命中可用节点即走加速地址，全部不可用回退原始链接"
              >
                <Switch checkedChildren="GitHub直链" unCheckedChildren="普通直链" />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="versionInfo" label="更新说明" extra="支持 HTML 公告，最长 5000 字">
            {/* HTML 源码一行就是几十个字符，rows=3 时全靠滚动；放宽到 8 行，配合 860px 弹窗基本一屏可见。 */}
            <Input.TextArea rows={8} maxLength={5000} showCount placeholder="更新内容说明" />
          </Form.Item>

          {/* ============ 产物清单（一版本多包：Windows x64/x86/arm64…） ============
               服务端按请求方的 platform + arch 挑产物，挑中后把地址写回主表同名字段；
               主表「直链 / 浏览器」两个字段同时保留，作为不上送 arch 的旧客户端兜底。 */}
          <Form.List name="artifacts">
            {(fields, { add, remove }) => (
              <div>
                <Divider orientation="left">
                  产物清单（{fields.length}）
                  {fields.length > 0 && <Tag>App 按「平台+架构」自动挑选</Tag>}
                </Divider>
                <Paragraph type="secondary">
                  每个所选平台至少添加一条对应产物，并填写直链或浏览器下载地址。Windows / macOS
                  可按架构添加多条产物。
                </Paragraph>
                {fields.length === 0 && (
                  <Alert
                    type="warning"
                    showIcon
                    message="尚未添加产物，请为所选平台添加对应产物后保存"
                    style={{ marginBottom: 12 }}
                  />
                )}
                {fields.map((field) => (
                  <div key={field.key} className="border-border mb-3 rounded-md border p-3">
                    <Row gutter={[12, 0]}>
                      <Col xs={{ span: 24 }} md={{ span: 8 }}>
                        <Form.Item
                          name={[field.name, 'platform']}
                          label="平台"
                          style={{ marginBottom: 8 }}
                        >
                          <Select
                            options={updatePlatformOpts}
                            placeholder="不限平台（不计入所选平台覆盖）"
                            allowClear
                          />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 8 }}>
                        <Form.Item
                          name={[field.name, 'arch']}
                          label="架构"
                          style={{ marginBottom: 8 }}
                        >
                          <Select options={updateArchOpts} placeholder="不限架构" allowClear />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 8 }}>
                        <Form.Item
                          name={[field.name, 'isGithub']}
                          label="GitHub 直链"
                          valuePropName="checked"
                          getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
                          getValueProps={(v: number) => ({ checked: v === 1 })}
                          style={{ marginBottom: 8 }}
                        >
                          <Switch checkedChildren="GitHub" unCheckedChildren="普通" />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 12 }}>
                        <Form.Item
                          name={[field.name, 'downloadUrl']}
                          label="直链下载链接"
                          style={{ marginBottom: 8 }}
                          rules={[
                            ({ getFieldValue }) => ({
                              validator(_: unknown, value: string) {
                                if (
                                  value ||
                                  getFieldValue(['artifacts', field.name, 'browserUrl'])
                                ) {
                                  return Promise.resolve();
                                }
                                return Promise.reject(new Error('直链与浏览器至少填一个'));
                              },
                            }),
                          ]}
                        >
                          <Input placeholder="必填其一" />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 12 }}>
                        <Form.Item
                          name={[field.name, 'browserUrl']}
                          label="浏览器下载链接"
                          style={{ marginBottom: 8 }}
                        >
                          <Input placeholder="可选" />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 12 }}>
                        <Form.Item
                          name={[field.name, 'fileSize']}
                          label="包大小(字节)"
                          style={{ marginBottom: 0 }}
                        >
                          <Input type="number" placeholder="可选" />
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} md={{ span: 12 }}>
                        <Form.Item
                          name={[field.name, 'md5']}
                          label="MD5"
                          style={{ marginBottom: 0 }}
                        >
                          <Input placeholder="可选" />
                        </Form.Item>
                      </Col>
                    </Row>
                    <Button
                      size="small"
                      danger
                      icon={<DeleteOutlined />}
                      disabled={!canEdit}
                      onClick={() => remove(field.name)}
                    >
                      删除该产物
                    </Button>
                  </div>
                ))}
                <Button
                  block
                  icon={<PlusOutlined />}
                  disabled={!canEdit}
                  onClick={() => {
                    // 优先填尚未配置产物的平台，便于连续补齐多平台清单。
                    const picked: number[] = updateForm.getFieldValue('platforms') || [];
                    const current: QtUpdateArtifact[] = updateForm.getFieldValue('artifacts') || [];
                    const platform =
                      picked.find(
                        (item) =>
                          !current.some((artifact) => Number(artifact.platform) === Number(item)),
                      ) ?? picked[0];
                    add({ platform, isGithub: 0 });
                  }}
                >
                  添加产物
                </Button>
              </div>
            )}
          </Form.List>
          <Paragraph type="secondary" style={{ marginBottom: 0 }}>
            「下载方式」字段已废弃：App 端按双链接并存展示按钮，不再按模式二选一。 平台 / 架构留空 =
            不限，兜底给所有客户端（旧客户端不上送架构，只会命中不限架构的产物）。
          </Paragraph>
        </Form>
      </Modal>

      {/* GitHub 加速节点弹窗 */}
      <Modal
        title="编辑 GitHub 加速节点"
        open={accelModal}
        onCancel={() => setAccelModal(false)}
        onOk={submitAccel}
        okButtonProps={{ disabled: !canEdit }}
        destroyOnClose
      >
        <Form form={accelForm} layout="vertical" initialValues={{ isShow: 1, sort: 0 }}>
          <Form.Item name="id" hidden>
            <Input />
          </Form.Item>
          <Form.Item name="name" label="节点名称">
            <Input placeholder="如 ghfast" />
          </Form.Item>
          <Form.Item
            name="prefixUrl"
            label="加速前缀"
            rules={[{ required: true, message: '请输入加速前缀' }]}
          >
            <Input placeholder="如 https://ghfast.top/（最终地址 = 前缀 + 原始链接直接拼接）" />
          </Form.Item>
          <Form.Item
            name="isShow"
            label="是否启用"
            valuePropName="checked"
            getValueFromEvent={(checked: boolean) => (checked ? 1 : 0)}
            getValueProps={(v: number) => ({ checked: v === 1 })}
          >
            <Switch checkedChildren="启用" unCheckedChildren="停用" />
          </Form.Item>
          <Form.Item name="sort" label="排序">
            <Input type="number" placeholder="探测顺序，小的在前" />
          </Form.Item>
          <Form.Item name="remark" label="备注">
            <Input placeholder="可选" />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}
