'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useState } from 'react';
import type { IndexPredicate, IndexSchema, TableSchema } from '@/api/table-schema';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SectionCard } from '@/components/section-card';
import { importSchemaDraft, parsePredicate } from './schema-metadata';

export function ManagedConstraintsNotice({ schema }: { schema: TableSchema | null }) {
  if (!schema?.managedConstraints?.length) return null;
  return (
    <SectionCard
      title="外部迁移约束（只读）"
      description="JSON 保留此声明；SQL 导出不包含完整约束实现，不能作为独立建库脚本。必须同时执行所属 Flyway 迁移，Catalog 可查看迁移归属及验证详情。"
    >
      <ul className="space-y-2 text-sm">
        {schema.managedConstraints.map((constraint) => (
          <li key={constraint.name}>
            <code>{constraint.name}</code> · {constraint.kind} · {constraint.columns.join(', ')} ·
            validatorId: {constraint.validatorId}
          </li>
        ))}
      </ul>
    </SectionCard>
  );
}

function PredicateEditor({
  value,
  columns,
  onChange,
  onValid,
}: {
  value: IndexPredicate | null | undefined;
  columns: string[];
  onChange: (value: IndexPredicate | undefined) => void;
  onValid: (valid: boolean) => void;
}) {
  const [text, setText] = useState(() => (value ? JSON.stringify(value, null, 2) : ''));
  const [error, setError] = useState('');
  return (
    <label className="block space-y-1 text-sm">
      类型化 predicate AST（留空为完整索引）
      <textarea
        className="border-input bg-background min-h-28 w-full rounded-md border p-2 font-mono text-xs"
        aria-label="类型化 predicate AST"
        value={text}
        onChange={(event) => {
          const next = event.target.value;
          setText(next);
          try {
            const predicate = next.trim() ? parsePredicate(JSON.parse(next), columns) : undefined;
            onChange(predicate);
            setError('');
            onValid(true);
          } catch (failure) {
            setError(failure instanceof Error ? failure.message : '无效 AST');
            onValid(false);
          }
        }}
      />
      {error ? (
        <span role="alert" className="text-destructive">
          {error}
        </span>
      ) : null}
    </label>
  );
}

export function SchemaMetadataEditor({
  schema,
  onChange,
  onValidityChange,
}: {
  schema: TableSchema;
  onChange: (schema: TableSchema) => void;
  onValidityChange: (valid: boolean) => void;
}) {
  const [invalid, setInvalid] = useState<Set<number>>(() => new Set());
  const [importText, setImportText] = useState('');
  const [importError, setImportError] = useState('');
  const [revision, setRevision] = useState(0);
  const update = (position: number, patch: Partial<IndexSchema>) =>
    onChange({
      ...schema,
      indexes: (schema.indexes ?? []).map((index, i) =>
        i === position ? { ...index, ...patch } : index,
      ),
    });
  return (
    <div className="mt-4 space-y-4">
      <SectionCard
        title="索引与时间策略"
        description="谓词仅允许 AND/EQ/IN/IS_NULL/IS_NOT_NULL，最多 4 层、32 项。literal/literals 使用 {type,value}；value 始终为字符串。类型：STRING/INTEGER/DECIMAL/BOOLEAN/DATE/TIME/TIMESTAMP。部分索引仅支持 PostgreSQL。"
      >
        <p className="mb-3 text-sm">
          clockPolicy: <code>{schema.clockPolicy ?? 'LEGACY'}</code>（保存与导出原样保留）
        </p>
        <p className="text-muted-foreground mb-3 text-xs">
          示例：{'{"op":"EQ","column":"state","literal":{"type":"STRING","value":"READY"}}'}
        </p>
        <div className="space-y-4">
          {(schema.indexes ?? []).map((index, position) => (
            <div key={`${revision}-${position}`} className="space-y-2 border-b pb-4">
              <div className="flex flex-wrap items-center gap-3">
                <label className="text-sm">
                  索引名
                  <Input
                    aria-label="索引名"
                    value={index.indexName}
                    onChange={(event) => update(position, { indexName: event.target.value })}
                  />
                </label>
                <label className="text-sm">
                  列（按顺序，逗号分隔）
                  <Input
                    aria-label="索引列"
                    value={index.columns.join(',')}
                    onChange={(event) => {
                      const columns = event.target.value.split(',').map((column) => column.trim());
                      update(position, {
                        columns,
                        columnOrders: Object.fromEntries(
                          Object.entries(index.columnOrders ?? {}).filter(([column]) =>
                            columns.includes(column),
                          ),
                        ),
                      });
                    }}
                  />
                </label>
                <label className="flex items-center gap-2 text-sm">
                  <input
                    type="checkbox"
                    checked={index.isUnique}
                    onChange={(event) => update(position, { isUnique: event.target.checked })}
                  />
                  UNIQUE
                </label>
                <Button
                  variant="outline"
                  onClick={() => {
                    onChange({
                      ...schema,
                      indexes: schema.indexes?.filter((_, i) => i !== position),
                    });
                    const next = new Set(
                      [...invalid]
                        .filter((i) => i !== position)
                        .map((i) => (i > position ? i - 1 : i)),
                    );
                    setInvalid(next);
                    onValidityChange(next.size === 0);
                    setRevision((value) => value + 1);
                  }}
                >
                  删除索引
                </Button>
              </div>
              <div className="flex flex-wrap gap-3">
                {index.columns.filter(Boolean).map((column, i) => (
                  <label key={`${column}-${i}`} className="text-sm">
                    {column} 排序{' '}
                    <SearchableNativeSelect
                      className="border-input bg-background rounded border p-1"
                      aria-label={`${column} 排序`}
                      value={index.columnOrders?.[column] ?? 'ASC'}
                      onChange={(event) =>
                        update(position, {
                          columnOrders: {
                            ...index.columnOrders,
                            [column]: event.target.value as 'ASC' | 'DESC',
                          },
                        })
                      }
                    >
                      <option>ASC</option>
                      <option>DESC</option>
                    </SearchableNativeSelect>
                  </label>
                ))}
              </div>
              <PredicateEditor
                value={index.predicate}
                columns={schema.fields.map((field) => field.columnName)}
                onChange={(predicate) => update(position, { predicate })}
                onValid={(valid) => {
                  const next = new Set(invalid);
                  if (valid) next.delete(position);
                  else next.add(position);
                  setInvalid(next);
                  onValidityChange(next.size === 0);
                }}
              />
            </div>
          ))}
        </div>
        <Button
          className="mt-3"
          variant="outline"
          onClick={() =>
            onChange({
              ...schema,
              indexes: [...(schema.indexes ?? []), { indexName: '', columns: [], isUnique: false }],
            })
          }
        >
          添加索引
        </Button>
      </SectionCard>
      <ManagedConstraintsNotice schema={schema} />
      <SectionCard
        title="导入当前表 JSON 草稿"
        description="导入仅替换编辑草稿；检查后使用保存按钮提交。managedConstraints 只读，不接受导入修改。"
      >
        <textarea
          aria-label="导入表结构 JSON"
          className="border-input bg-background min-h-24 w-full rounded-md border p-2 font-mono text-xs"
          value={importText}
          onChange={(event) => setImportText(event.target.value)}
        />
        <Button
          variant="outline"
          onClick={() => {
            try {
              onChange(importSchemaDraft(importText, schema));
              setImportError('');
              setInvalid(new Set());
              onValidityChange(true);
              setRevision((value) => value + 1);
            } catch (failure) {
              setImportError(failure instanceof Error ? failure.message : '导入失败');
            }
          }}
        >
          载入草稿
        </Button>
        {importError ? (
          <p role="alert" className="text-destructive mt-2 text-sm">
            {importError}
          </p>
        ) : null}
      </SectionCard>
    </div>
  );
}
