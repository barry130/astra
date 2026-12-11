/**
 * 把「概览 / 统计」页签固定排到第一，其余页签保持原有相对顺序。
 *
 * 概览类页签通常按需加载（切到该页签才请求接口），排在第一位便于快速查看，
 * 但不改变页面默认选中的功能页签。
 */
export function overviewTabFirst<T extends { key: string }>(tabs: T[]): T[] {
  const index = tabs.findIndex((tab) => tab.key === 'overview' || tab.key === 'statistics');
  if (index <= 0) return tabs;
  return [tabs[index], ...tabs.slice(0, index), ...tabs.slice(index + 1)];
}
