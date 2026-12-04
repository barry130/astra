/**
 * 图表配色。
 *
 * ECharts 画在 canvas 上，读不到 CSS 变量，只能给字面色值；这里集中维护一份，
 * 与 globals.css 的令牌一一对应，页面里不要再写别的色值：
 * - brand：--primary（主数据系列）
 * - neutral：--muted-foreground（对比/次要系列）
 * - success / warning / danger：状态色（成功、告警、失败）
 * - violet：第二分类色（只区分类别，不表达状态）
 * - muted：未知 / 空类目
 */
export const CHART_COLORS = {
  brand: '#101828',
  neutral: '#667085',
  success: '#101828',
  warning: '#b4690e',
  danger: '#c4372f',
  violet: '#475467',
  muted: '#98a2b3',
} as const;
