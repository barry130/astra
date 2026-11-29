import type { IndexLiteral, IndexPredicate, TableSchema } from '@/api/table-schema';

const literalTypes = ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN', 'DATE', 'TIME', 'TIMESTAMP'];
function object(value: unknown): asserts value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value))
    throw new Error('需要 JSON 对象');
}
function keys(value: Record<string, unknown>, allowed: string[]) {
  if (Object.keys(value).some((key) => !allowed.includes(key)))
    throw new Error('不允许未知属性或 raw SQL');
}
function literal(value: unknown): asserts value is IndexLiteral {
  object(value);
  keys(value, ['type', 'value']);
  if (!literalTypes.includes(String(value.type)) || typeof value.value !== 'string') {
    throw new Error('字面量必须包含 type 和字符串 value，数字也以字符串保真');
  }
}
export function parsePredicate(value: unknown, columns: string[]): IndexPredicate {
  let count = 0;
  function visit(node: unknown, depth: number): asserts node is IndexPredicate {
    object(node);
    if (++count > 32 || depth > 4) throw new Error('谓词最多 4 层、32 项');
    if (node.op === 'AND') {
      keys(node, ['op', 'items']);
      if (!Array.isArray(node.items) || node.items.length < 2)
        throw new Error('AND 至少需要两个条件');
      node.items.forEach((item) => visit(item, depth + 1));
      return;
    }
    if (typeof node.column !== 'string' || !columns.includes(node.column))
      throw new Error('谓词只能引用本表声明列');
    if (node.op === 'EQ') {
      keys(node, ['op', 'column', 'literal']);
      literal(node.literal);
    } else if (node.op === 'IN') {
      keys(node, ['op', 'column', 'literals']);
      if (!Array.isArray(node.literals) || !node.literals.length || node.literals.length > 32)
        throw new Error('IN 需要 1–32 个类型化字面量');
      node.literals.forEach(literal);
    } else if (node.op === 'IS_NULL' || node.op === 'IS_NOT_NULL') {
      keys(node, ['op', 'column']);
    } else throw new Error('仅支持 AND、EQ、IN、IS_NULL、IS_NOT_NULL');
  }
  visit(value, 1);
  return value;
}
export function validateSchemaMetadata(schema: TableSchema): void {
  if (!Array.isArray(schema.fields)) throw new Error('fields 必须为数组');
  const columns = schema.fields.map((field) => field.columnName);
  if (schema.clockPolicy != null && !['LEGACY', 'UTC_DATABASE'].includes(schema.clockPolicy))
    throw new Error('未知 clockPolicy');
  for (const field of schema.fields) {
    if (field.precision != null && (!Number.isInteger(field.precision) || field.precision < 1))
      throw new Error('precision 必须为正整数');
    if (
      field.scale != null &&
      (!Number.isInteger(field.scale) || field.scale < 0 || field.scale > (field.precision ?? 10))
    )
      throw new Error('scale 必须在 0 和 precision 之间');
  }
  for (const index of schema.indexes ?? []) {
    if (
      !index.indexName ||
      !Array.isArray(index.columns) ||
      !index.columns.length ||
      index.columns.some((column) => !columns.includes(column))
    )
      throw new Error('索引名称和本表列必填');
    if (
      Object.entries(index.columnOrders ?? {}).some(
        ([column, order]) => !index.columns.includes(column) || !['ASC', 'DESC'].includes(order),
      )
    )
      throw new Error('排序只能指定索引内的列及 ASC/DESC');
    if (index.predicate != null) parsePredicate(index.predicate, columns);
  }
}
export function importSchemaDraft(text: string, current: TableSchema): TableSchema {
  const value: unknown = JSON.parse(text);
  object(value);
  if (value.tableName !== current.tableName) throw new Error('只能导入当前表的 JSON');
  if (
    JSON.stringify(value.managedConstraints ?? []) !==
    JSON.stringify(current.managedConstraints ?? [])
  )
    throw new Error('managedConstraints 由外部迁移管理，导入不得更改');
  const schema = value as unknown as TableSchema;
  if (
    typeof schema.className !== 'string' ||
    typeof schema.moduleName !== 'string' ||
    typeof schema.tableComment !== 'string'
  )
    throw new Error('表元数据不完整');
  validateSchemaMetadata(schema);
  return schema;
}
