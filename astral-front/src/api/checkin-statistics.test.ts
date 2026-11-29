/** 从 astral-front 运行：
 * node -e "require('./tests/helpers/load-typescript.cjs').createSourceLoader()('api/checkin-statistics.test.ts')"
 * 只替换 axios adapter，执行真实共享客户端、统计 API 与矩阵纯函数。
 */
import assert from 'node:assert/strict';
import { afterEach, beforeEach, test } from 'node:test';
import type { InternalAxiosRequestConfig } from 'axios';

import client from './client';
import { statisticsApi, type DailySiteDay } from './checkin-statistics';
import {
  buildDailyMatrix,
  dailyCellKind,
  formatRate,
  matrixCellLabel,
  statisticsRangeProblem,
} from '../components/checkin/statisticsMatrix';

const adapter = client.defaults.adapter;
let calls: InternalAxiosRequestConfig[] = [];
let payload: unknown;

beforeEach(() => {
  calls = [];
  payload = {};
  client.defaults.adapter = async (config) => {
    calls.push(config);
    return {
      config,
      status: 200,
      statusText: 'OK',
      headers: {},
      data: { code: 200, msg: '成功', data: payload, timestamp: 1 },
    };
  };
});

afterEach(() => {
  client.defaults.adapter = adapter;
});

test('daily 走 plugin 统计路径，日期成对透传且支持取消', async () => {
  const controller = new AbortController();
  await statisticsApi.daily('7', '2026-11-01', '2026-11-14', { signal: controller.signal });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/statistics/site/7/daily');
  assert.deepEqual(calls[0].params, { fromDate: '2026-11-01', toDate: '2026-11-14' });
  assert.equal(calls[0].signal, controller.signal);
});

test('区间校验与后端一致：成对、正向、最多 400 天', () => {
  assert.equal(statisticsRangeProblem('', '2026-11-01'), '请填写起止日期');
  assert.equal(statisticsRangeProblem('2026-11-14', '2026-11-01'), '起始日期不能晚于结束日期');
  assert.equal(statisticsRangeProblem('2026-01-01', '2027-02-04'), '');
  assert.equal(statisticsRangeProblem('2026-01-01', '2027-02-05'), '区间不能超过 400 天');
  assert.equal(statisticsRangeProblem('not-a-date', '2026-11-01'), '日期格式应为 YYYY-MM-DD');
});

test('矩阵按账号并集对齐，缺失单元不伪装成失败', () => {
  const day = (businessDate: string, accounts: DailySiteDay['accounts']): DailySiteDay => ({
    businessDate,
    executions: {} as DailySiteDay['executions'],
    dailyResults: {} as DailySiteDay['dailyResults'],
    coverage: {} as DailySiteDay['coverage'],
    accounts,
  });
  const matrix = buildDailyMatrix([
    day('2026-11-01', [
      { accountId: '1', planned: true, covered: true, status: 'VERIFIED' },
      { accountId: '2', planned: true, covered: false, status: null },
    ]),
    day('2026-11-02', [{ accountId: '3', planned: false, covered: true, status: null }]),
  ]);

  assert.deepEqual(matrix.accountIds, ['1', '2', '3']);
  assert.deepEqual(
    matrix.rows[0].cells.map((cell) => [cell.accountId, cell.kind]),
    [
      ['1', 'verified'],
      ['2', 'missed'],
      ['3', 'none'],
    ],
  );
  assert.deepEqual(
    matrix.rows[1].cells.map((cell) => [cell.accountId, cell.kind]),
    [
      ['1', 'none'],
      ['2', 'none'],
      ['3', 'verified'],
    ],
  );
  assert.equal(dailyCellKind({ planned: false, covered: false }), 'unplanned');
  assert.equal(dailyCellKind({ planned: true, covered: true }), 'verified');
});

test('计划外已验证与未完成分开显示，缺行不冒充失败', () => {
  const label = (planned: boolean, covered: boolean, status: string | null) =>
    matrixCellLabel(
      { accountId: '1', planned, covered, status, kind: dailyCellKind({ planned, covered }) },
      (value) => `dict:${value}`,
    );
  assert.equal(label(true, true, 'SUCCESS'), 'dict:SUCCESS');
  assert.equal(label(true, false, null), '未完成');
  assert.equal(label(false, true, 'SUCCESS'), '计划外已验证');
  assert.equal(label(false, false, null), '非计划日');
  assert.equal(
    matrixCellLabel(
      { accountId: '2', planned: false, covered: false, status: null, kind: 'none' },
      (value) => value,
    ),
    '—',
  );
});

test('null 比率显示未计算，绝不折算成 0', () => {
  assert.equal(formatRate(null), '未计算');
  assert.equal(formatRate(0), '0%');
  assert.equal(formatRate(0.9567), '95.7%');
});
