'use client';

import { useState } from 'react';
import { isCatalogMatch, schemaCatalogApi, type CatalogReport } from '@/api/table-schema';
import { Button } from '@/components/ui/button';
import { SectionCard } from '@/components/section-card';
import { useAdminLoader } from '@/components/admin/use-admin-task';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';

export function SchemaCatalogPanel({ tableName }: { tableName: string }) {
  const [report, setReport] = useState<CatalogReport | null>(null);
  const [started, setStarted] = useState(false);
  const loader = useAdminLoader('Catalog 校验失败');
  const inspect = () => {
    setStarted(true);
    setReport(null);
    void loader.run(async () => {
      const result = await schemaCatalogApi.inspect(tableName);
      if (result.code !== 200 || !result.data) throw new Error(result.msg || 'Catalog 未返回报告');
      if (result.data.tableName !== tableName) throw new Error('Catalog 返回了其他表的报告');
      return result.data;
    }, setReport);
  };
  return (
    <SectionCard
      title="实际 PostgreSQL Catalog 校验"
      description="只读对照已保存的 schema 与实际数据库；编辑中的草稿不参与校验。需要 admin:system:schema:view 权限。索引变更须由新 Flyway 迁移执行。"
      actions={
        <Button variant="outline" disabled={started && loader.loading} onClick={inspect}>
          {started && loader.loading ? '校验中…' : '校验实际数据库'}
        </Button>
      }
    >
      <AdminLoadNotice error={loader.error} hasData={false} onRetry={inspect} />
      {!started ? <p className="text-muted-foreground text-sm">尚未校验</p> : null}
      {report ? (
        <div className="space-y-3 text-sm">
          <p role="status">
            {report.namespace}.{report.tableName} ·{' '}
            {isCatalogMatch(report)
              ? 'MATCH'
              : report.tableExists === false
                ? 'MISSING'
                : '未完全匹配（详见报告）'}
          </p>
          {(report.indexes ?? []).map((finding, i) => (
            <details
              key={`${finding.indexName}-${i}`}
              open={finding.status !== 'MATCH'}
              className="rounded border p-3"
            >
              <summary>
                {finding.indexName} · {finding.status || 'UNSUPPORTED'}
              </summary>
              <dl className="mt-2 space-y-2 break-all">
                <dt>原始谓词</dt>
                <dd className="font-mono whitespace-pre-wrap">
                  {finding.originalPredicate ?? '（无）'}
                </dd>
                <dt>预期签名</dt>
                <dd>{finding.expectedSignature ?? '（无）'}</dd>
                <dt>实际签名</dt>
                <dd>{finding.actualSignature ?? '（无）'}</dd>
                <dt>详情</dt>
                <dd>{finding.detail ?? '（无）'}</dd>
              </dl>
            </details>
          ))}
          {(report.constraints ?? []).map((finding, i) => (
            <details
              key={`${finding.name}-${i}`}
              open={finding.status !== 'MATCH'}
              className="rounded border p-3"
            >
              <summary>
                {finding.name} · {finding.status || 'UNSUPPORTED'}
              </summary>
              <p className="mt-2">
                validatorId: {finding.validatorId ?? '（无）'} · migration:{' '}
                {finding.migration ?? '（无）'}
              </p>
              <pre className="mt-2 break-all whitespace-pre-wrap">
                {finding.definition ?? '（无定义）'}
              </pre>
              <pre className="mt-2 break-all whitespace-pre-wrap">
                {JSON.stringify(finding.functionHashes, null, 2)}
              </pre>
              <p>{finding.detail ?? '（无详情）'}</p>
            </details>
          ))}
        </div>
      ) : null}
    </SectionCard>
  );
}
