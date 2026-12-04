/**
 * AI 助手配置台。
 *
 * 页签按「先配通道、再配智能体、最后看运行」的顺序排列：
 * 提供方 → 模型 → 路由 → 智能体版本 → 提示词 → 知识库 → 工具 → MCP 服务器 → 额度 → 运行观测。
 *
 * 页签本身按权限裁剪：没有 `admin:ai:xxx:view` 就不显示对应页签，
 * 而不是显示后再报 403——那会让管理员以为功能坏了。
 */

'use client';

import React, { useMemo, useState } from 'react';

import { Alert, Card, Tabs } from '@/components/antd-compat';

import { usePerm } from '@/lib/perm';

import AgentPanel from '@/components/ai/admin/AgentPanel';
import AuditPanel from '@/components/ai/admin/AuditPanel';
import KnowledgePanel from '@/components/ai/admin/KnowledgePanel';
import McpServerPanel from '@/components/ai/admin/McpServerPanel';
import OverviewPanel from '@/components/ai/admin/OverviewPanel';
import PromptPanel from '@/components/ai/admin/PromptPanel';
import ProviderPanel from '@/components/ai/admin/ProviderPanel';
import QuotaPanel from '@/components/ai/admin/QuotaPanel';
import RequestPanel from '@/components/ai/admin/RequestPanel';
import RoutePanel from '@/components/ai/admin/RoutePanel';
import ToolPanel from '@/components/ai/admin/ToolPanel';
import UsagePanel from '@/components/ai/admin/UsagePanel';
import { PageHeader } from '@/components/page-header';

export default function AiConfigPage() {
  const hasPerm = usePerm();
  const [activeKey, setActiveKey] = useState('overview');

  const canViewPage = hasPerm('admin:ai:config:view');

  const tabs = useMemo(() => {
    const items: { key: string; label: string; children: React.ReactNode; visible: boolean }[] = [
      {
        key: 'overview',
        label: '总览',
        children: <OverviewPanel />,
        visible: true,
      },
      {
        key: 'provider',
        label: '提供方与模型',
        children: <ProviderPanel />,
        visible: hasPerm('admin:ai:provider:view') || hasPerm('admin:ai:model:view'),
      },
      {
        key: 'route',
        label: '模型路由',
        children: <RoutePanel />,
        visible: hasPerm('admin:ai:route:view'),
      },
      {
        key: 'agent',
        label: '智能体',
        children: <AgentPanel />,
        visible: hasPerm('admin:ai:agent:view'),
      },
      {
        key: 'prompt',
        label: '提示词',
        children: <PromptPanel />,
        visible: hasPerm('admin:ai:prompt:view'),
      },
      {
        key: 'knowledge',
        label: '知识库',
        children: <KnowledgePanel />,
        visible: hasPerm('admin:ai:knowledge:view'),
      },
      {
        key: 'tool',
        label: '工具',
        children: <ToolPanel />,
        visible: hasPerm('admin:ai:tool:view'),
      },
      {
        key: 'mcp',
        label: 'MCP 服务器',
        children: <McpServerPanel />,
        visible: hasPerm('admin:ai:mcp:view'),
      },
      {
        key: 'quota',
        label: '额度策略',
        children: <QuotaPanel />,
        visible: hasPerm('admin:ai:quota:view'),
      },
      {
        key: 'request',
        label: '请求记录',
        children: <RequestPanel />,
        visible: hasPerm('admin:ai:request:view') || hasPerm('admin:ai:conversation:view'),
      },
      {
        key: 'usage',
        label: '用量统计',
        children: <UsagePanel />,
        visible: hasPerm('admin:ai:usage:view'),
      },
      {
        key: 'audit',
        label: '操作审计',
        children: <AuditPanel />,
        visible: hasPerm('admin:ai:audit:view'),
      },
    ];

    return items.filter((item) => item.visible);
  }, [hasPerm]);

  if (!canViewPage) {
    return (
      <div>
        <PageHeading />
        <Card>
          <Alert
            type="warning"
            showIcon
            message="没有访问权限"
            description="AI 模块需要 admin:ai:config:view 权限。请联系超级管理员在「系统 → 角色权限」中授予。"
          />
        </Card>
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeading />
      <Tabs
        fillHeight
        activeKey={activeKey}
        onChange={setActiveKey}
        items={tabs.map((item) => ({
          key: item.key,
          label: item.label,
          children: (
            <div className="md:min-h-0 md:flex-1 md:overflow-y-auto md:pr-1">{item.children}</div>
          ),
        }))}
      />
    </div>
  );
}

function PageHeading() {
  return (
    <div className="shrink-0">
      <PageHeader
        title="AI 助手配置"
        description="连接模型、配置智能体并发布，统一管理 AI 服务与使用情况。"
      />
    </div>
  );
}
