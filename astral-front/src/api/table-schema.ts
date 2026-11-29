import { request } from './client';

export interface FieldSchema {
  columnName: string;
  fieldName: string;
  fieldType: string;
  jdbcType: string;
  comment: string;
  length?: number;
  precision?: number;
  scale?: number;
  defaultValue?: string;
  isPrimaryKey?: boolean;
  isAutoIncrement?: boolean;
  isRequired?: boolean;
  isUnique?: boolean;
  isLogicDelete?: boolean;
  isVersion?: boolean;
  isJsonIgnore?: boolean;
  isAutoFill?: string;
  mybatisPlusIdType?: string;
  jsonFormat?: string;
}
export type LiteralType =
  'STRING' | 'INTEGER' | 'DECIMAL' | 'BOOLEAN' | 'DATE' | 'TIME' | 'TIMESTAMP';
export interface IndexLiteral {
  type: LiteralType;
  value: string;
}
export type IndexPredicate =
  | { op: 'AND'; items: IndexPredicate[] }
  | { op: 'EQ'; column: string; literal: IndexLiteral }
  | { op: 'IN'; column: string; literals: IndexLiteral[] }
  | { op: 'IS_NULL' | 'IS_NOT_NULL'; column: string };
export interface IndexSchema {
  indexName: string;
  columns: string[];
  isUnique: boolean;
  columnOrders?: Record<string, 'ASC' | 'DESC'>;
  predicate?: IndexPredicate | null;
}
export interface ManagedConstraint {
  name: string;
  kind:
    'CHECK' | 'FOREIGN_KEY' | 'DEFERRABLE_UNIQUE' | 'DEFERRED_TRIGGER' | 'EXCLUSION' | 'TRIGGER';
  columns: string[];
  validatorId: string;
}
export interface TableSchema {
  tableName: string;
  tableComment: string;
  moduleName: string;
  className: string;
  fields: FieldSchema[];
  nonDbFields?: FieldSchema[];
  indexes?: IndexSchema[];
  clockPolicy?: 'LEGACY' | 'UTC_DATABASE';
  managedConstraints?: ManagedConstraint[];
}
export type CatalogStatus = 'MATCH' | 'MISMATCH' | 'MISSING' | 'UNSUPPORTED';
export interface CatalogIndexFinding {
  indexName: string;
  status: CatalogStatus;
  expectedSignature: string | null;
  actualSignature: string | null;
  originalPredicate: string | null;
  detail: string | null;
}
export interface CatalogConstraintFinding {
  name: string;
  status: CatalogStatus;
  validatorId: string | null;
  migration: string | null;
  definition: string | null;
  functionHashes: Record<string, string> | null;
  detail: string | null;
}
export interface CatalogReport {
  namespace: string;
  tableName: string;
  tableExists: boolean;
  indexes: CatalogIndexFinding[];
  constraints: CatalogConstraintFinding[];
  conformant: boolean;
}
export const schemaCatalogApi = {
  inspect: (tableName: string) =>
    request.get<CatalogReport>(
      `/api/v1/admin/system/table-schema/${encodeURIComponent(tableName)}/catalog`,
    ),
};

// Never infer MATCH from a truthy flag, an unknown status, or an absent result list.
export function isCatalogMatch(report: CatalogReport): boolean {
  return (
    report.tableExists === true &&
    report.conformant === true &&
    Array.isArray(report.indexes) &&
    Array.isArray(report.constraints) &&
    [...report.indexes, ...report.constraints].every((finding) => finding.status === 'MATCH')
  );
}
