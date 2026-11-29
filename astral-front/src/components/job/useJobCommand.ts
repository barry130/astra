/** 任务/签到写操作共用钩子：requestId 同意图复用、卸载中止、过期响应不回写。
 * 重复点击在提交中不再发起第二次请求（同一 requestId 已在途）；网络失败重试复用
 * 同一 requestId，服务端给出确定结论（成功或业务失败）后才允许新意图。 */
'use client';

import { useCallback, useEffect, useRef, useState } from 'react';
import { newRequestId } from '@/api/job';
import { JobCommandSession } from './JobCommandSession';

export interface JobCommandState {
  pending: boolean;
  error: string;
  done: boolean;
  /** An uncertain command still owns the original immutable input. */
  retained: boolean;
}

export interface JobCommandHandlers<A extends unknown[]> extends JobCommandState {
  submit: (...args: A) => Promise<boolean>;
  dismiss: () => void;
}

export function useJobCommand<R, A extends unknown[]>(options: {
  action: 'create' | 'update' | 'delete' | 'other';
  run: (requestId: string, signal: AbortSignal, ...args: A) => Promise<R>;
  onSuccess?: (result: R, ...args: A) => void;
  /** Enable after local validation; freezes the callback and arguments until a definite result. */
  freezeIntent?: boolean;
}): JobCommandHandlers<A> {
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [done, setDone] = useState(false);
  const [retained, setRetained] = useState(false);
  const sessionRef = useRef(new JobCommandSession<R, A>(newRequestId, options.freezeIntent));
  const generationRef = useRef(0);
  const runRef = useRef(options.run);
  const successRef = useRef(options.onSuccess);
  runRef.current = options.run;
  successRef.current = options.onSuccess;

  useEffect(() => {
    const session = sessionRef.current;
    return () => {
      generationRef.current += 1;
      session.abort();
    };
  }, []);

  const submit = useCallback(async (...args: A): Promise<boolean> => {
    const session = sessionRef.current;
    if (session.pending) return false;
    const generation = ++generationRef.current;
    const onSuccess = successRef.current;
    setPending(true);
    setRetained(false);
    setError('');
    setDone(false);
    const result = await session.submit(runRef.current, args);
    if (generationRef.current !== generation) return false;
    setPending(false);
    setRetained(session.retained);
    if (result.kind === 'ignored') return false;
    if (result.kind === 'success') {
      setDone(true);
      onSuccess?.(result.value, ...result.args);
      return true;
    }
    const failure = result.failure;
    setError(failure instanceof Error ? failure.message : '操作失败，请重试');
    return false;
  }, []);

  const dismiss = useCallback(() => setError(''), []);

  return { pending, error, done, retained, submit, dismiss };
}

/** 表单数字输入解析：空串视为未填（undefined），不把空串伪装成 0。 */
export function parseOptionalInt(value: string): number | undefined {
  if (!value.trim()) return undefined;
  const parsed = Number.parseInt(value, 10);
  return Number.isFinite(parsed) ? parsed : undefined;
}

/** 0 是有效值，空串才是未填；与“继承默认”选项配合使用。 */
export function parseOptionalNonNegativeInt(value: string): number | undefined {
  const parsed = parseOptionalInt(value);
  return parsed === undefined || parsed < 0 ? undefined : parsed;
}

/** Spring 六段 Cron 归一：五段输入补秒位 0；其他段数保持原样交服务端校验报路径。 */
export function normalizeCronInput(raw: string): { normalized: string; segments: number } {
  const trimmed = raw.trim().replace(/\s+/g, ' ');
  const segments = trimmed ? trimmed.split(' ').length : 0;
  if (segments === 5) return { normalized: `0 ${trimmed}`, segments: 6 };
  return { normalized: trimmed, segments };
}
