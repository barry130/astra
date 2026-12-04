'use client';

import { useCallback, useEffect, useMemo, useState, useRef } from 'react';
import { formatDateTime } from '@/lib/format';
import {
  Card,
  Form,
  Input,
  Select,
  Button,
  message,
  Spin,
  InputNumber,
  Row,
  Col,
  Tag,
  Empty,
  Tabs,
  Popconfirm,
  Switch,
  Space,
  Modal,
  AutoComplete,
} from '@/components/antd-compat';
import {
  ApiOutlined,
  SendOutlined,
  BulbOutlined,
  PlusOutlined,
  EditOutlined,
  DeleteOutlined,
  ToolOutlined,
} from '@/components/antd-compat/icons';
import { sequenceApi, SequenceType, SequenceResponse, SequenceHistory } from '@/api/sequence';
import { sequenceConfigApi, SequenceConfig } from '@/api/sequenceConfig';
import { usePerm } from '@/lib/perm';
import { ResizableTable } from '@/components/ResizableTable';
import { PageHeader } from '@/components/page-header';
import { FilterBar } from '@/components/filter-bar';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { ActionIcon } from '@/components/action-icon';
import { useAdminLoader } from '@/components/admin/use-admin-task';
import { requireAdminSuccess } from '@/components/admin/admin-task';

/**
 * 序列管理页面组件
 * 提供序列号生成（单个/批量）、历史记录查看、序列配置管理功能
 */
export default function SequencePage() {
  /** 当前激活的标签页：generate（序列生成）或config（序列配置） */
  const [activeTab, setActiveTab] = useState('generate');
  /** 生成操作加载状态 */
  const [loading, setLoading] = useState(false);
  /** 可用的序列类型列表 */
  const [types, setTypes] = useState<SequenceType[]>([]);
  /** 最近一次生成结果 */
  const [result, setResult] = useState<SequenceResponse | null>(null);
  /** 序列生成历史记录 */
  const [history, setHistory] = useState<SequenceHistory[]>([]);
  /** 历史记录分页状态（本地会话数据，UI 对齐全站分页规范） */
  const [historyPage, setHistoryPage] = useState(1);
  const [historyPageSize, setHistoryPageSize] = useState(5);
  /** 业务键下拉选项（从配置中提取） */
  const [bizKeys, setBizKeys] = useState<string[]>([]);
  /** 序列配置列表 */
  const [configs, setConfigs] = useState<SequenceConfig[]>([]);
  /** 配置列表加载状态 */
  const {
    loading: configLoading,
    error: configError,
    run: runConfigLoad,
  } = useAdminLoader('序列配置加载失败');
  /** 配置新增/编辑弹窗显示状态 */
  const [modalVisible, setModalVisible] = useState(false);
  /** 当前编辑的配置 */
  const [editingConfig, setEditingConfig] = useState<SequenceConfig | null>(null);
  /** 单个生成表单实例 */
  const [form] = Form.useForm<{ bizKey: string; type: string }>();
  /** 批量生成表单实例 */
  const [batchForm] = Form.useForm<{ bizKey: string; type: string; count: number }>();
  /** 配置表单实例 */
  const [configForm] = Form.useForm<SequenceConfig>();

  /** 配置分页状态 */
  const [configPagination, setConfigPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  /** 配置搜索关键词 */
  const [configSearch, setConfigSearch] = useState('');

  /** 单个生成类型锁定状态（业务键已配置类型时锁定） */
  const [singleTypeLocked, setSingleTypeLocked] = useState(false);
  /** 批量生成类型锁定状态 */
  const [batchTypeLocked, setBatchTypeLocked] = useState(false);

  const hasPerm = usePerm();
  /**
   * 序列生成 / 批量生成权限：admin:sequence:generate、admin:sequence:batch 目前只在权限表中登记，
   * 后端未用 @RequiresPermission 强制校验，因此这里只是前端拦截（不构成服务端防护）。
   */
  /** 是否具备序列生成权限 */
  const canGenerate = hasPerm('admin:sequence:generate');
  /** 是否具备批量生成权限 */
  const canBatch = hasPerm('admin:sequence:batch');
  /** 是否具备序列配置维护权限（须与后端 SequenceConfigController 上的 @RequiresPermission("admin:sequence:edit") 一致） */
  const canEditConfig = hasPerm('admin:sequence:edit');

  /** 加载配置列表（分页+搜索） */
  const loadConfigs = useCallback(
    (page = 1, size = 10, search?: string) =>
      runConfigLoad(
        async () =>
          requireAdminSuccess(
            await sequenceConfigApi.getPage(page, size, search ? { bizKey: search } : undefined),
            '序列配置加载失败',
          ),
        (data) => {
          setConfigs(data.records || []);
          setConfigPagination({
            current: data.current || 1,
            pageSize: data.size || 10,
            total: data.total || 0,
          });
        },
      ),
    [runConfigLoad],
  );

  const { run: runBizKeyLoad } = useAdminLoader('业务键加载失败');
  useEffect(() => {
    void runBizKeyLoad(
      async () => requireAdminSuccess(await sequenceConfigApi.getAll(), '业务键加载失败'),
      (data) => setBizKeys(data.map((config) => config.bizKey)),
    );
  }, [runBizKeyLoad, configs]);

  /** 组件挂载时加载序列类型、配置列表和历史记录 */
  useEffect(() => {
    sequenceApi
      .getTypes()
      .then((res) => {
        if (res.code === 200) {
          setTypes(res.data);
        }
      })
      .catch(() => message.error('序列类型加载失败'));
    loadConfigs();
    sequenceApi
      .getHistoryRecent(undefined, 100)
      .then((res) => {
        if (res.code === 200) {
          setHistory(res.data || []);
          setHistoryPage(1);
        }
      })
      .catch(() => message.error('历史记录加载失败'));
  }, [loadConfigs]);

  /** 配置搜索处理 */
  const handleConfigSearch = (value: string) => {
    setConfigSearch(value);
    loadConfigs(1, configPagination.pageSize, value);
  };

  /** 配置分页变化处理 */
  const handleConfigPageChange = (page: number, pageSize: number) => {
    loadConfigs(page, pageSize, configSearch);
  };

  /** 打开新增配置弹窗 */
  const handleConfigAdd = () => {
    setEditingConfig(null);
    configForm.resetFields();
    setModalVisible(true);
  };

  /** 打开编辑配置弹窗 */
  const handleConfigEdit = useCallback(
    (record: SequenceConfig) => {
      setEditingConfig(record);
      configForm.setFieldsValue(record);
      setModalVisible(true);
    },
    [configForm],
  );

  /** 删除配置 */
  const handleConfigDelete = useCallback(
    async (id: number) => {
      try {
        await sequenceConfigApi.delete(id);
        message.success('删除成功');
        loadConfigs();
      } catch (error: unknown) {
        message.error((error as Error).message);
      }
    },
    [loadConfigs],
  );

  /** 切换配置启用状态 */
  const handleConfigToggle = useCallback(
    async (id: number, enabled: boolean) => {
      try {
        await sequenceConfigApi.toggle(id, enabled);
        message.success(enabled ? '已启用' : '已禁用');
        loadConfigs();
      } catch (error: unknown) {
        message.error((error as Error).message);
      }
    },
    [loadConfigs],
  );

  /** 提交配置表单 */
  const handleConfigSubmit = async () => {
    try {
      const values = await configForm.validateFields();
      if (editingConfig?.id) {
        await sequenceConfigApi.update(editingConfig.id, values);
        message.success('更新成功');
      } else {
        await sequenceConfigApi.create(values);
        message.success('创建成功');
      }
      setModalVisible(false);
      loadConfigs();
      loadHistory();
    } catch (error: unknown) {
      message.error((error as Error).message);
    }
  };

  /** 业务键解析：调用后端实时查询该业务键是否已存在配置，存在则自动填充并锁定序列类型 */
  const resolveTypeRef = useRef({
    single: { timer: null as ReturnType<typeof setTimeout> | null, generation: 0 },
    batch: { timer: null as ReturnType<typeof setTimeout> | null, generation: 0 },
  });
  const resolveType = (value: string | null | undefined, isBatch = false) => {
    const bizKey = (value || '').trim();
    const targetForm = isBatch ? batchForm : form;
    const setLock = isBatch ? setBatchTypeLocked : setSingleTypeLocked;
    const lookup = isBatch ? resolveTypeRef.current.batch : resolveTypeRef.current.single;
    const generation = ++lookup.generation;
    if (lookup.timer) clearTimeout(lookup.timer);
    setLock(false);
    targetForm.setFieldValue('type', undefined);
    if (!bizKey) return;
    lookup.timer = setTimeout(() => {
      sequenceConfigApi
        .getByBizKey(bizKey)
        .then((res) => {
          if (generation !== lookup.generation) return;
          if (res.code === 200 && res.data?.sequenceType) {
            targetForm.setFieldValue('type', res.data.sequenceType);
            setLock(true);
          } else {
            setLock(false);
            targetForm.setFieldValue('type', undefined);
          }
        })
        .catch(() => {
          if (generation !== lookup.generation) return;
          setLock(false);
        });
    }, 300);
  };

  /** 卸载时清理业务键解析的防抖定时器，避免组件卸载后定时器仍触发状态更新 */
  useEffect(() => {
    const lookups = resolveTypeRef.current;
    return () => {
      for (const lookup of Object.values(lookups)) {
        lookup.generation += 1;
        if (lookup.timer) clearTimeout(lookup.timer);
      }
    };
  }, []);

  /** 单个生成业务键输入变化：实时查询后端配置类型 */
  const handleBizKeyInputChange = (value: string) => resolveType(value, false);
  /** 批量生成业务键输入变化：实时查询后端配置类型 */
  const handleBatchBizKeyInputChange = (value: string) => resolveType(value, true);
  /** 业务键选择（下拉选中）变化 */
  const handleBizKeyChange = (value: string | null, isBatch = false) => resolveType(value, isBatch);

  /** 刷新历史记录 */
  const loadHistory = () => {
    sequenceApi
      .getHistoryRecent(undefined, 100)
      .then((res) => {
        if (res.code === 200) {
          setHistory(res.data || []);
          setHistoryPage(1);
        }
      })
      .catch(() => message.error('历史记录加载失败'));
  };

  /** 生成单个序列号 */
  const handleNext = async (values: { bizKey: string; type: string }) => {
    setLoading(true);
    try {
      // 优先使用配置中的类型，其次使用表单选择的类型，最后使用默认SNOWFLAKE
      const config = configs.find((c) => c.bizKey === values.bizKey);
      const type = config?.sequenceType || values.type || 'SNOWFLAKE';
      const res = await sequenceApi.next({ ...values, type });
      if (res.code === 200) {
        setResult(res.data);
        loadHistory();
        loadConfigs();
        message.success('生成成功');
      } else {
        message.error(res.msg);
      }
    } finally {
      setLoading(false);
    }
  };

  /** 批量生成序列号 */
  const handleBatch = async (values: { bizKey: string; type: string; count: number }) => {
    setLoading(true);
    try {
      const config = configs.find((c) => c.bizKey === values.bizKey);
      const type = config?.sequenceType || values.type || 'SNOWFLAKE';
      const res = await sequenceApi.batch({ ...values, type });
      if (res.code === 200) {
        setResult(res.data);
        loadHistory();
        loadConfigs();
        message.success(`批量生成 ${values.count} 个序列号成功`);
      } else {
        message.error(res.msg);
      }
    } finally {
      setLoading(false);
    }
  };

  /** 历史记录表格列定义 */
  const historyColumns = [
    {
      title: '业务键',
      dataIndex: 'bizKey',
      key: 'bizKey',
      render: (v: string) => <Tag color="blue">{v}</Tag>,
    },
    {
      title: '类型',
      dataIndex: 'sequenceType',
      key: 'sequenceType',
      render: (v: string) => <Tag>{v}</Tag>,
    },
    {
      title: '序列号',
      dataIndex: 'sequenceValue',
      key: 'sequenceValue',
      render: (v: string) => <code className="bg-muted rounded px-1.5 py-0.5 text-xs">{v}</code>,
    },
    {
      title: '时间',
      dataIndex: 'createTime',
      key: 'createTime',
      render: (v: string) => formatDateTime(v),
    },
  ];

  // 配置表格列定义用 useMemo 固定引用，
  // 避免每次渲染新建数组击穿 ResizableTable 内部按 columns 引用做的列 useMemo（键入时会整表重渲）。
  // 依赖显式列出 canEditConfig：不依赖「dashboard/layout 的 loading 阻塞保证 user 就绪」这一隐式时序
  const configColumns = useMemo(
    () => [
      {
        title: '业务键',
        dataIndex: 'bizKey',
        key: 'bizKey',
        width: 260,
        render: (value: string) => <span className="font-mono text-xs">{value}</span>,
      },
      {
        title: '序列类型',
        dataIndex: 'sequenceType',
        key: 'sequenceType',
        width: 170,
        render: (value: string) => types.find((type) => type.code === value)?.description || value,
      },
      {
        title: '当前值',
        dataIndex: 'currentValue',
        key: 'currentValue',
        width: 140,
        render: (v: number, r: SequenceConfig) => (r.sequenceType === 'SEGMENT' ? (v ?? '-') : '—'),
      },
      {
        title: '步长',
        dataIndex: 'step',
        key: 'step',
        width: 100,
        render: (value: number) => value ?? '-',
      },
      {
        title: '状态',
        dataIndex: 'enabled',
        key: 'enabled',
        width: 100,
        render: (v: boolean, r: SequenceConfig) =>
          r.bizKey.endsWith('_id') ? (
            <span className="text-muted-foreground text-sm">{v ? '启用' : '禁用'}</span>
          ) : (
            <Switch
              checked={v}
              onChange={(checked) => handleConfigToggle(r.id!, checked)}
              disabled={!canEditConfig}
              checkedChildren="启用"
              unCheckedChildren="禁用"
            />
          ),
      },
      {
        title: '操作',
        key: 'action',
        width: 128,
        render: (_: unknown, r: SequenceConfig) =>
          r.bizKey.endsWith('_id') ? (
            <span className="text-muted-foreground text-xs">系统内置 · 只读</span>
          ) : (
            <Space size={2}>
              <ActionIcon
                label="编辑"
                icon={<EditOutlined />}
                disabled={!canEditConfig}
                onClick={() => handleConfigEdit(r)}
              />
              <Popconfirm
                title="确认删除?"
                disabled={!canEditConfig}
                onConfirm={() => handleConfigDelete(r.id!)}
              >
                <ActionIcon
                  label="删除"
                  icon={<DeleteOutlined />}
                  destructive
                  disabled={!canEditConfig}
                />
              </Popconfirm>
            </Space>
          ),
      },
    ],
    [canEditConfig, handleConfigDelete, handleConfigEdit, handleConfigToggle, types],
  );

  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeader className="shrink-0" title="序列管理" description="序列号规则配置与号段生成" />
      <div className="shrink-0">
        <Tabs
          activeKey={activeTab}
          onChange={setActiveTab}
          items={[
            {
              key: 'generate',
              label: (
                <span>
                  <ApiOutlined /> 序列生成
                </span>
              ),
            },
            {
              key: 'config',
              label: (
                <span>
                  <ToolOutlined /> 序列配置
                </span>
              ),
            },
          ]}
        />
      </div>

      <div className="flex flex-col md:min-h-0 md:flex-1">
        <Spin spinning={loading} className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {activeTab === 'generate' ? (
            <Row gutter={[16, 16]} className="md:min-h-0 md:flex-1 md:overflow-y-auto">
              <Col xs={24} lg={12}>
                <Card title="生成序列号">
                  <Form form={form} layout="vertical" onFinish={handleNext}>
                    <Form.Item name="bizKey" label="业务键" rules={[{ required: true }]}>
                      <AutoComplete
                        placeholder="选择或输入业务键"
                        options={bizKeys.map((k) => ({ value: k }))}
                        allowClear
                        onSelect={(value) => handleBizKeyChange(value, false)}
                        onChange={handleBizKeyInputChange}
                        onClear={() => resolveType(undefined, false)}
                      />
                    </Form.Item>
                    <Form.Item
                      name="type"
                      label="序列类型"
                      rules={[{ required: true, message: '请选择序列类型' }]}
                      extra={
                        singleTypeLocked ? (
                          <span className="text-muted-foreground">
                            使用该业务键已绑定的序列类型
                          </span>
                        ) : null
                      }
                    >
                      <Select placeholder="选择类型" disabled={singleTypeLocked}>
                        {types.map((t) => (
                          <Select.Option key={t.code} value={t.code}>
                            {t.description}
                          </Select.Option>
                        ))}
                      </Select>
                    </Form.Item>
                    <Form.Item style={{ marginBottom: 0 }}>
                      <Button
                        type="primary"
                        htmlType="submit"
                        block
                        icon={<SendOutlined />}
                        disabled={!canGenerate}
                      >
                        生成下一个
                      </Button>
                    </Form.Item>
                  </Form>

                  <div
                    style={{
                      margin: '20px 0',
                      textAlign: 'center',
                      color: 'var(--color-text-tertiary)',
                    }}
                  >
                    批量生成
                  </div>

                  <Form form={batchForm} layout="vertical" onFinish={handleBatch}>
                    <Form.Item name="bizKey" label="业务键" rules={[{ required: true }]}>
                      <AutoComplete
                        placeholder="选择或输入业务键"
                        options={bizKeys.map((k) => ({ value: k }))}
                        allowClear
                        onSelect={(value) => handleBizKeyChange(value, true)}
                        onChange={handleBatchBizKeyInputChange}
                        onClear={() => resolveType(undefined, true)}
                      />
                    </Form.Item>
                    <Row gutter={8}>
                      <Col xs={{ span: 24 }} sm={{ span: 12 }}>
                        <Form.Item
                          name="type"
                          label="类型"
                          rules={[{ required: true, message: '请选择序列类型' }]}
                          extra={
                            batchTypeLocked ? (
                              <span className="text-muted-foreground">
                                使用该业务键已绑定的序列类型
                              </span>
                            ) : null
                          }
                        >
                          <Select placeholder="类型" disabled={batchTypeLocked}>
                            {types.map((t) => (
                              <Select.Option key={t.code} value={t.code}>
                                {t.description}
                              </Select.Option>
                            ))}
                          </Select>
                        </Form.Item>
                      </Col>
                      <Col xs={{ span: 24 }} sm={{ span: 12 }}>
                        <Form.Item name="count" label="数量" initialValue={10}>
                          <InputNumber min={1} max={1000} style={{ width: '100%' }} />
                        </Form.Item>
                      </Col>
                    </Row>
                    <Form.Item style={{ marginBottom: 0 }}>
                      <Button htmlType="submit" block icon={<BulbOutlined />} disabled={!canBatch}>
                        批量生成
                      </Button>
                    </Form.Item>
                  </Form>
                </Card>
              </Col>

              <Col xs={24} lg={12}>
                <Card title="生成结果" className="mb-4">
                  {result ? (
                    <div>
                      <Row gutter={16} style={{ marginBottom: 16 }}>
                        <Col xs={{ span: 24 }} sm={{ span: 12 }}>
                          <div className="text-muted-foreground text-xs">业务键</div>
                          <div style={{ fontWeight: 500 }}>{result.bizKey}</div>
                        </Col>
                        <Col xs={{ span: 24 }} sm={{ span: 12 }}>
                          <div className="text-muted-foreground text-xs">类型</div>
                          <div style={{ fontWeight: 500 }}>{result.type}</div>
                        </Col>
                      </Row>
                      <div
                        style={{
                          background: 'var(--color-bg-base)',
                          padding: 16,
                          borderRadius: 8,
                          fontSize: result.values ? 14 : 24,
                          fontWeight: 600,
                          fontFamily: 'monospace',
                          textAlign: result.values ? 'left' : 'center',
                          maxHeight: 240,
                          overflow: 'auto',
                          whiteSpace: 'pre-wrap',
                          wordBreak: 'break-all',
                        }}
                      >
                        {result.values ? result.values.split(',').join('\n') : result.sequence}
                      </div>
                    </div>
                  ) : (
                    <Empty description="暂无生成结果" />
                  )}
                </Card>

                <Card title="历史记录">
                  <ResizableTable
                    dataSource={history.slice(
                      (historyPage - 1) * historyPageSize,
                      historyPage * historyPageSize,
                    )}
                    columns={historyColumns}
                    rowKey="id"
                    size="small"
                    pagination={{
                      current: historyPage,
                      pageSize: historyPageSize,
                      total: history.length,
                      showSizeChanger: true,
                      showQuickJumper: true,
                      pageSizeOptions: ['5', '10', '20', '50'],
                      showTotal: (t) => `共 ${t} 条`,
                      onChange: (p, ps) => {
                        setHistoryPage(p);
                        setHistoryPageSize(ps);
                      },
                    }}
                    locale={{ emptyText: '暂无历史记录' }}
                    scroll={{ x: 'max-content' }}
                  />
                </Card>
              </Col>
            </Row>
          ) : (
            <Card
              className="md:flex md:min-h-0 md:flex-1 md:flex-col"
              bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
            >
              <FilterBar
                className="shrink-0"
                actions={
                  canEditConfig ? (
                    <Button type="primary" icon={<PlusOutlined />} onClick={handleConfigAdd}>
                      新建配置
                    </Button>
                  ) : null
                }
              >
                <Input.Search
                  placeholder="搜索业务键"
                  allowClear
                  enterButton="搜索"
                  style={{ width: 300 }}
                  onSearch={handleConfigSearch}
                />
              </FilterBar>
              <AdminLoadNotice
                error={configError}
                hasData={configs.length > 0}
                onRetry={() =>
                  loadConfigs(configPagination.current, configPagination.pageSize, configSearch)
                }
              />
              <ResizableTable
                dataSource={configs}
                loading={configLoading}
                rowKey="id"
                columns={configColumns}
                pagination={{
                  current: configPagination.current,
                  pageSize: configPagination.pageSize,
                  total: configPagination.total,
                  onChange: handleConfigPageChange,
                  showSizeChanger: true,
                  showTotal: (total: number) => `共 ${total} 条`,
                }}
                scroll={{ x: 'max-content' }}
              />
            </Card>
          )}
        </Spin>
      </div>

      <Modal
        title={editingConfig ? '编辑配置' : '新建配置'}
        open={modalVisible}
        onOk={handleConfigSubmit}
        onCancel={() => setModalVisible(false)}
        okText="保存"
        okButtonProps={{ disabled: !canEditConfig }}
      >
        <Form form={configForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="bizKey" label="业务键" rules={[{ required: true }]}>
            <Input placeholder="如: order_id" />
          </Form.Item>
          <Form.Item name="sequenceType" label="序列类型" rules={[{ required: true }]}>
            <Select>
              {types.map((t) => (
                <Select.Option key={t.code} value={t.code}>
                  {t.description}
                </Select.Option>
              ))}
            </Select>
          </Form.Item>
          <Form.Item
            name="step"
            label="步长"
            tooltip="号段模式每批预分配的 ID 数量；修改后从下一个号段生效"
            rules={[{ required: true, message: '请输入步长' }]}
            initialValue={1000}
          >
            <InputNumber min={1} max={1000000} className="w-full" />
          </Form.Item>
          <Form.Item name="enabled" label="启用" valuePropName="checked" initialValue>
            <Switch checkedChildren="启用" unCheckedChildren="禁用" />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}
