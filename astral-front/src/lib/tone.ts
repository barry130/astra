/**
 * 语义色调：标签（Tag / Badge）、状态点等「小色块」共用的一套色板。
 *
 * 全部取自 globals.css 的令牌，明暗主题自动切换；业务代码不要再写 Tailwind 调色板色
 * （blue-500 / emerald-600 …）或十六进制色值。色调只有六种，语义如下：
 * - neutral：默认 / 未知 / 停用
 * - brand：进行中、信息、主分类（唯一强调色）
 * - success / warning / danger：成功、需注意、失败或危险
 * - violet：与上面都不冲突的第二分类色（只用于区分类别，不表达状态）
 */
export type Tone = 'neutral' | 'brand' | 'success' | 'warning' | 'danger' | 'violet';

export const TONE_CLASS: Record<Tone, string> = {
  neutral:
    'border-[color:var(--color-border)] bg-[var(--color-bg-tint)] text-[color:var(--color-text-secondary)]',
  brand:
    'border-[color:color-mix(in_srgb,var(--color-brand)_22%,transparent)] bg-[var(--color-brand-soft)] text-[color:var(--color-brand-text)]',
  success:
    'border-[color:color-mix(in_srgb,var(--color-success)_24%,transparent)] bg-[color:color-mix(in_srgb,var(--color-success)_8%,transparent)] text-[color:var(--color-success)]',
  warning:
    'border-[color:color-mix(in_srgb,var(--color-warning)_28%,transparent)] bg-[color:color-mix(in_srgb,var(--color-warning)_9%,transparent)] text-[color:var(--color-warning-text)]',
  danger:
    'border-[color:color-mix(in_srgb,var(--color-error)_24%,transparent)] bg-[color:color-mix(in_srgb,var(--color-error)_7%,transparent)] text-[color:var(--color-error)]',
  violet:
    'border-[color:color-mix(in_srgb,var(--color-violet)_24%,transparent)] bg-[color:color-mix(in_srgb,var(--color-violet)_8%,transparent)] text-[color:var(--color-violet)]',
};

/** antd 预设色名 → 语义色调。兼容层 Tag 按它渲染，未登记的色名回退 neutral。 */
export const PRESET_TONE: Record<string, Tone> = {
  default: 'neutral',
  blue: 'brand',
  geekblue: 'brand',
  cyan: 'brand',
  processing: 'brand',
  green: 'success',
  success: 'success',
  lime: 'success',
  gold: 'warning',
  orange: 'warning',
  warning: 'warning',
  volcano: 'danger',
  red: 'danger',
  error: 'danger',
  purple: 'violet',
  magenta: 'violet',
  pink: 'violet',
};
