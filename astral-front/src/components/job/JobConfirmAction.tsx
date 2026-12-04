/** 确认操作弹层：替代 alert/confirm 的受控确认。reason 输入可选（用于审计依据）。 */
'use client';

import { useRef, useState, type ReactNode } from 'react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';

export interface JobConfirmActionProps {
  /** 触发按钮文案。 */
  label: string;
  /** 传入图标时，触发按钮只显示图标，文案改由悬浮提示承担。 */
  icon?: ReactNode;
  title: string;
  description: string;
  confirmLabel?: string;
  /** 需要填写原因（归档等审计要求）。 */
  requireReason?: boolean;
  reasonMaxLength?: number;
  danger?: boolean;
  disabled?: boolean;
  /** A transport retry is tied to the original reason and command payload. */
  retained?: boolean;
  errorMessage?: string;
  /** 返回 true 视为成功并关闭弹层；false 保留弹层展示错误。 */
  onConfirm: (reason: string) => Promise<boolean>;
}

export function JobConfirmAction({
  label,
  icon,
  title,
  description,
  confirmLabel = '确认',
  requireReason = false,
  reasonMaxLength = 1000,
  danger = false,
  disabled,
  retained = false,
  errorMessage,
  onConfirm,
}: JobConfirmActionProps) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState('');
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);
  const inFlight = useRef(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const triggerButton = (
    <Button
      ref={trigger}
      variant="ghost"
      size={icon ? 'icon' : 'sm'}
      className={
        danger
          ? icon
            ? 'text-destructive size-8'
            : 'text-destructive'
          : icon
            ? 'size-8'
            : undefined
      }
      disabled={disabled}
      aria-label={icon ? label : undefined}
      onClick={() => {
        if (!retained) setReason('');
        setError('');
        setOpen(true);
      }}
    >
      {icon ?? label}
      {icon ? <span className="sr-only">{label}</span> : null}
    </Button>
  );
  return (
    <>
      {icon ? (
        <Tooltip>
          <TooltipTrigger asChild>{triggerButton}</TooltipTrigger>
          <TooltipContent>{label}</TooltipContent>
        </Tooltip>
      ) : (
        triggerButton
      )}
      <Dialog
        open={open}
        onOpenChange={(next) => {
          if (!inFlight.current) setOpen(next);
        }}
      >
        <DialogContent
          className="sm:max-w-md"
          onCloseAutoFocus={(event) => {
            if (trigger.current?.isConnected) {
              event.preventDefault();
              trigger.current.focus();
            }
          }}
        >
          <DialogHeader>
            <DialogTitle>{title}</DialogTitle>
            <DialogDescription>{description}</DialogDescription>
          </DialogHeader>
          <label className="space-y-1 text-sm">
            {requireReason ? '原因（写进操作审计）' : '原因（可选）'}
            <Input
              value={reason}
              maxLength={reasonMaxLength}
              disabled={pending || retained}
              onChange={(e) => setReason(e.target.value)}
              placeholder={requireReason ? '必填' : undefined}
            />
          </label>
          {retained ? (
            <p className="text-muted-foreground text-sm" role="status">
              上次请求结果尚未确认，重试将保留原操作和原因。
            </p>
          ) : null}
          {errorMessage || error ? (
            <p className="text-destructive text-sm" role="alert">
              {errorMessage || error}
            </p>
          ) : null}
          <DialogFooter>
            <Button variant="outline" onClick={() => setOpen(false)} disabled={pending}>
              取消
            </Button>
            <Button
              variant={danger ? 'destructive' : 'default'}
              disabled={pending || (requireReason && !reason.trim())}
              onClick={async () => {
                if (inFlight.current) return;
                inFlight.current = true;
                setPending(true);
                setError('');
                try {
                  const ok = await onConfirm(reason.trim());
                  if (ok) setOpen(false);
                } catch (failure) {
                  // 后端错误原文展示，不吞成“成功”。
                  setError(failure instanceof Error ? failure.message : '操作失败，请重试');
                } finally {
                  inFlight.current = false;
                  setPending(false);
                }
              }}
            >
              {pending ? '处理中…' : retained ? '重试同一请求' : confirmLabel}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
