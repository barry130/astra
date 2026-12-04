'use client';

import { useEffect, useState } from 'react';
import { Card, Tag, Button, message, Empty } from '@/components/antd-compat';
import { ActionIcon } from '@/components/action-icon';
import {
  ReloadOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  LockOutlined,
} from '@/components/antd-compat/icons';
import { pluginApi, PluginInfo } from '@/api/plugin';
import { usePerm } from '@/lib/perm';
import { ResizableTable } from '@/components/ResizableTable';
import { PageHeader } from '@/components/page-header';
import { Power } from 'lucide-react';

export default function PluginPage() {
  const [loading, setLoading] = useState(false);
  const [plugins, setPlugins] = useState<PluginInfo[]>([]);
  const hasPerm = usePerm();
  /** 是否具备插件启停权限（须与后端 PluginController 上的 @RequiresPermission("admin:plugin:edit") 一致） */
  const canEdit = hasPerm('admin:plugin:edit');

  const loadData = () => {
    setLoading(true);
    pluginApi
      .getPluginList()
      .then((res) => {
        if (res.code === 200) setPlugins(res.data);
      })
      .finally(() => setLoading(false));
  };

  useEffect(() => {
    loadData();
  }, []);

  const togglePlugin = async (plugin: PluginInfo, enabled: boolean) => {
    if (plugin.required && !enabled) {
      message.warning(`${plugin.pluginName} 是系统内置插件，不允许禁用`);
      return;
    }
    try {
      if (enabled) {
        await pluginApi.enablePlugin(plugin.pluginId);
      } else {
        await pluginApi.disablePlugin(plugin.pluginId);
      }
      message.success(`${plugin.pluginName} 已${enabled ? '启用' : '禁用'}`);
      loadData();
    } catch (error: unknown) {
      message.error((error as Error).message || '操作失败');
    }
  };

  const columns = [
    { title: '插件名称', dataIndex: 'pluginName', width: 180 },
    { title: '插件ID', dataIndex: 'pluginId', width: 150 },
    {
      title: '类型',
      dataIndex: 'required',
      width: 100,
      render: (required: boolean) =>
        required ? (
          <Tag color="red" icon={<LockOutlined />}>
            系统内置
          </Tag>
        ) : (
          <Tag color="blue">普通插件</Tag>
        ),
    },
    { title: '版本', dataIndex: 'version', width: 80 },
    { title: '描述', dataIndex: 'description', ellipsis: true },
    {
      title: '状态',
      dataIndex: 'enabled',
      width: 100,
      render: (enabled: boolean) => (
        <Tag
          color={enabled ? 'success' : 'default'}
          icon={enabled ? <CheckCircleOutlined /> : <CloseCircleOutlined />}
        >
          {enabled ? '已启用' : '已禁用'}
        </Tag>
      ),
    },
    {
      title: '操作',
      key: 'action',
      width: 96,
      render: (_: unknown, record: PluginInfo) =>
        record.required ? (
          <ActionIcon label="系统内置插件，不允许禁用" icon={<Power />} disabled />
        ) : (
          <ActionIcon
            label={record.enabled ? '禁用' : '启用'}
            icon={<Power />}
            onClick={() => togglePlugin(record, !record.enabled)}
            disabled={!canEdit}
          />
        ),
    },
  ];

  return (
    <div className="flex flex-col gap-4 md:min-h-0 md:flex-1">
      <PageHeader
        className="shrink-0"
        title="插件管理"
        description="管理系统插件，支持启用/禁用及后续扩展"
        actions={
          <Button icon={<ReloadOutlined />} onClick={loadData} loading={loading}>
            刷新
          </Button>
        }
      />
      <Card
        className="md:flex md:min-h-0 md:flex-1 md:flex-col"
        bodyClassName="md:flex md:min-h-0 md:flex-1 md:flex-col"
      >
        {plugins.length === 0 ? (
          <Empty description="暂无插件，可在 astral-plugin 中新增业务插件" />
        ) : (
          <ResizableTable
            rowKey="pluginId"
            columns={columns}
            dataSource={plugins}
            loading={loading}
            pagination={false}
          />
        )}
      </Card>
    </div>
  );
}
