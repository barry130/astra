/**
 * 独立答疑。
 *
 * 与管理助手是两个智能体（`admin_qa` vs `admin_assistant`），
 * 独立页面、独立 Prompt、独立模型与额度，也独立于管理助手的工具集——
 * 答疑只需要「查文档」，不该拿到管理助手那套写操作工具。
 *
 * 这页的重点是「答案可核验」：每条结论都要能点回文档出处，
 * 没有引用时明确提示，而不是给一段看起来很像但不保证正确的解释。
 */

'use client';

import React from 'react';

import { Alert, Space, Tag } from '@/components/antd-compat';
import { DownloadOutlined } from '@/components/antd-compat/icons';

import ChatPanel from '@/components/ai/ChatPanel';
import { usePerm } from '@/lib/perm';
import { PageHeader } from '@/components/page-header';

/** 与后端 `AiPlugin.SeedAgents.QA` 一致 */
const AGENT_CODE = 'admin_qa';

const SUGGESTIONS = [
  'AI 模块的 App 端接口都有哪些？',
  '新建一个插件需要实现哪些接口？',
  '存储插件的密钥是怎么加密保存的？',
  '权限码的命名规则是什么？',
  '请求状态 WAITING_APPROVAL 是什么意思？',
  '部署时 Flyway 迁移失败的常见原因？',
];

export default function AdminQaPage() {
  const hasPerm = usePerm();
  const allowed = hasPerm('admin:ai:qa:use');
  const canExport = hasPerm('admin:ai:qa:export');

  return (
    <div className="space-y-4">
      <PageHeader
        title="答疑"
        description="查阅项目文档、接口与部署说明，点击回答中的引用核对原文。"
        actions={
          canExport ? (
            <Tag color="default">
              <Space size={4}>
                <DownloadOutlined style={{ fontSize: 11 }} />
                可导出
              </Space>
            </Tag>
          ) : undefined
        }
      />

      {allowed ? (
        <ChatPanel
          agentCode={AGENT_CODE}
          emptyTitle="想了解什么？"
          suggestions={SUGGESTIONS}
          requireCitation
          deniedText="当前账号没有使用答疑的权限（admin:ai:qa:use），请联系超级管理员授权。"
          context={() => ({ pageContext: 'dashboard/plugin/ai/qa' })}
          banner={<Alert type="info" showIcon message="回答以项目文档为依据，请结合引用核对。" />}
        />
      ) : (
        <Alert
          type="warning"
          showIcon
          message="没有使用权限"
          description="需要 admin:ai:qa:use 权限。请让超级管理员在「系统 → 角色权限」中授予。"
        />
      )}
    </div>
  );
}
