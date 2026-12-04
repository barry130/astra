'use client';

import { useCallback, useEffect, useState } from 'react';
import { Button, Card, Tag, Tabs, message } from '@/components/antd-compat';
import {
  DownloadOutlined,
  FileTextOutlined,
  SecurityScanOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
} from '@/components/antd-compat/icons';
import { logApi, OperateLog, LoginLog } from '@/api/log';
import { clientHeaders } from '@/lib/client-info';
import { readCsrfToken } from '@/api/client';
import { downloadResponse } from '@/lib/http-download';
import { PageHeader } from '@/components/page-header';
import { ResizableTable } from '@/components/ResizableTable';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { useAdminLoader } from '@/components/admin/use-admin-task';
import { requireAdminSuccess } from '@/components/admin/admin-task';
import { formatDateTime } from '@/lib/format';

/**
 * CSV 导出（fetch 直连）：
 * axios 响应拦截器面向 Result 包装体，二进制流不兼容（会走 result.code 分支被拒），
 * 与「对象存储预签名直传」一样属于约定的 fetch 例外，需手动带客户端系统头与 CSRF 头。
 *
 * 认证凭据不再手动携带：它是 HttpOnly Cookie，浏览器同源请求自动带上
 * （这也是为什么这里不能加 `credentials: 'omit'`）。但正因为凭据是自动携带的，
 * 写语义的请求必须回填 CSRF 头，否则会被后端的双提交校验拦下。
 *
 * 成功/失败判定交给 downloadResponse：新契约下业务失败是 HTTP 200 + Result JSON，
 * 只看 `resp.ok` 会把错误体当成 CSV 存下来。
 */
const exportCsv = async (url: string, filename: string) => {
  const headers: Record<string, string> = { ...clientHeaders() };
  const csrf = readCsrfToken();
  if (csrf) headers['X-CSRF-Token'] = csrf;
  const resp = await fetch(url, { headers, credentials: 'same-origin' });
  await downloadResponse(resp, filename);
};

/**
 * 日志管理页面组件
 * 提供操作日志和登录日志的分页查看功能
 */
export default function LogPage() {
  /** 加载状态 */
  const { loading, error, run: runLoad } = useAdminLoader('日志加载失败');
  /** 当前激活的标签页：operate（操作日志）或login（登录日志） */
  const [activeTab, setActiveTab] = useState('operate');
  /** 操作日志列表 */
  const [operateLogs, setOperateLogs] = useState<OperateLog[]>([]);
  /** 登录日志列表 */
  const [loginLogs, setLoginLogs] = useState<LoginLog[]>([]);
  /** 操作日志总数 */
  const [operateTotal, setOperateTotal] = useState(0);
  /** 登录日志总数 */
  const [loginTotal, setLoginTotal] = useState(0);
  /** 当前页码 */
  const [pageNum, setPageNum] = useState(1);
  /** 每页条数 */
  const [pageSize, setPageSize] = useState(20);

  const loadLogs = useCallback(() => {
    if (activeTab === 'operate') {
      return runLoad(
        async () =>
          requireAdminSuccess(
            await logApi.getOperateLogPage(pageNum, pageSize),
            '操作日志加载失败',
          ),
        (page) => {
          setOperateLogs(page.records);
          setOperateTotal(page.total);
        },
      );
    }
    return runLoad(
      async () =>
        requireAdminSuccess(await logApi.getLoginLogPage(pageNum, pageSize), '登录日志加载失败'),
      (page) => {
        setLoginLogs(page.records);
        setLoginTotal(page.total);
      },
    );
  }, [activeTab, pageNum, pageSize, runLoad]);

  /** 标签页切换：重置页码为1 */
  const handleTabChange = (key: string) => {
    setActiveTab(key);
    setPageNum(1);
  };

  /** 监听标签页、页码、页大小变化，自动加载对应数据 */
  useEffect(() => {
    void loadLogs();
  }, [loadLogs]);

  /** 操作日志表格列定义 */
  const operateColumns = [
    { title: 'ID', dataIndex: 'id', key: 'id', width: 76 },
    {
      title: '用户名',
      dataIndex: 'username',
      key: 'username',
      width: 92,
      render: (v: string) => v || '-',
    },
    {
      title: '模块',
      dataIndex: 'module',
      key: 'module',
      width: 120,
      render: (v: string) => <Tag color="blue">{v}</Tag>,
    },
    { title: '操作类型', dataIndex: 'operateType', key: 'operateType', width: 120 },
    {
      title: '请求方法',
      dataIndex: 'requestMethod',
      key: 'requestMethod',
      width: 100,
      render: (v: string) => <Tag>{v}</Tag>,
    },
    {
      title: '请求URL',
      dataIndex: 'requestUrl',
      key: 'requestUrl',
      ellipsis: true,
      width: 240,
      render: (v: string) => <code style={{ fontSize: 12 }}>{v}</code>,
    },
    {
      title: 'IP',
      dataIndex: 'ip',
      key: 'ip',
      width: 136,
      ellipsis: true,
      render: (v: string) => v || '-',
    },
    {
      title: '耗时',
      dataIndex: 'executeTime',
      key: 'executeTime',
      width: 100,
      render: (v: number) => (v == null ? '—' : <span className="tabular-nums">{v} ms</span>),
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 110,
      render: (v: number) =>
        v === 1 ? (
          <Tag icon={<CheckCircleOutlined />} color="success">
            成功
          </Tag>
        ) : (
          <Tag icon={<CloseCircleOutlined />} color="error">
            失败
          </Tag>
        ),
    },
    {
      title: '时间',
      dataIndex: 'createTime',
      key: 'createTime',
      width: 180,
      render: (value: string) => formatDateTime(value),
    },
  ];

  /** 登录日志表格列定义 */
  const loginColumns = [
    { title: 'ID', dataIndex: 'id', key: 'id', width: 100 },
    {
      title: '用户名',
      dataIndex: 'username',
      key: 'username',
      width: 110,
      render: (v: string) => v || '-',
    },
    {
      title: '登录类型',
      dataIndex: 'loginType',
      key: 'loginType',
      width: 140,
      render: (v: string) => <Tag>{v}</Tag>,
    },
    {
      title: 'IP',
      dataIndex: 'ip',
      key: 'ip',
      width: 160,
      ellipsis: true,
      render: (v: string) => v || '-',
    },
    {
      title: '位置',
      dataIndex: 'location',
      key: 'location',
      width: 140,
      render: (v: string) => v || '-',
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 110,
      render: (v: number) =>
        v === 1 ? (
          <Tag icon={<CheckCircleOutlined />} color="success">
            成功
          </Tag>
        ) : (
          <Tag icon={<CloseCircleOutlined />} color="error">
            失败
          </Tag>
        ),
    },
    {
      title: '消息',
      dataIndex: 'msg',
      key: 'msg',
      ellipsis: true,
      render: (v: string) => v || '-',
    },
    {
      title: '时间',
      dataIndex: 'loginTime',
      key: 'loginTime',
      width: 180,
      render: (value: string) => formatDateTime(value),
    },
  ];

  return (
    <div className="flex flex-col gap-4 md:min-h-0 md:flex-1">
      <PageHeader className="shrink-0" title="日志管理" description="查看系统操作日志与登录日志" />
      <AdminLoadNotice
        error={error}
        hasData={(activeTab === 'operate' ? operateLogs : loginLogs).length > 0}
        onRetry={() => void loadLogs()}
      />

      <Tabs
        fillHeight
        className="fade-in-up"
        activeKey={activeTab}
        onChange={handleTabChange}
        tabBarExtraContent={
          <Button
            icon={<DownloadOutlined />}
            onClick={() => {
              const kind = activeTab === 'operate' ? 'operate' : 'login';
              exportCsv(
                `/api/v1/admin/log/${kind}_log/export`,
                `${kind}-logs-${new Date().toISOString().slice(0, 10)}.csv`,
              )
                .then(() => message.success('已导出'))
                .catch((error: unknown) =>
                  message.error(error instanceof Error ? error.message : '导出失败'),
                );
            }}
          >
            导出 CSV
          </Button>
        }
        items={[
          {
            key: 'operate',
            label: (
              <span style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <FileTextOutlined />
                <span>操作日志</span>
              </span>
            ),
            children: (
              <Card
                className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
              >
                <ResizableTable
                  resizeKey="operate-logs"
                  locale={{ emptyText: error ? <></> : '暂无操作日志' }}
                  dataSource={operateLogs}
                  columns={operateColumns}
                  rowKey="id"
                  loading={loading}
                  pagination={{
                    current: pageNum,
                    pageSize,
                    total: operateTotal,
                    onChange: (page, size) => {
                      setPageNum(page);
                      setPageSize(size);
                    },
                    showSizeChanger: true,
                    showTotal: (total) => `共 ${total} 条`,
                  }}
                  scroll={{ x: 'max-content' }}
                />
              </Card>
            ),
          },
          {
            key: 'login',
            label: (
              <span style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                <SecurityScanOutlined />
                <span>登录日志</span>
              </span>
            ),
            children: (
              <Card
                className="md:flex md:min-h-0 md:flex-1 md:flex-col"
                bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
              >
                <ResizableTable
                  resizeKey="login-logs"
                  locale={{ emptyText: error ? <></> : '暂无登录日志' }}
                  dataSource={loginLogs}
                  columns={loginColumns}
                  rowKey="id"
                  loading={loading}
                  pagination={{
                    current: pageNum,
                    pageSize,
                    total: loginTotal,
                    onChange: (page, size) => {
                      setPageNum(page);
                      setPageSize(size);
                    },
                    showSizeChanger: true,
                    showTotal: (total) => `共 ${total} 条`,
                  }}
                  scroll={{ x: 'max-content' }}
                />
              </Card>
            ),
          },
        ]}
      />
    </div>
  );
}
