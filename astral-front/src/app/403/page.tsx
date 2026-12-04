'use client';

import { useRouter } from 'next/navigation';
import { ArrowLeft, LayoutDashboard } from 'lucide-react';

import { Button } from '@/components/ui/button';

/** 无权限页：大号状态码 + 一句说明 + 两个去向，与控制台同一套令牌与按钮。 */
export default function ForbiddenPage() {
  const router = useRouter();

  return (
    <main className="bg-background flex min-h-dvh items-center justify-center px-6 py-16">
      <div className="w-full max-w-md text-center">
        <h1 className="text-foreground text-[96px] leading-none font-semibold tracking-[-0.02em] tabular-nums">
          403
        </h1>
        <p className="text-muted-foreground mt-6 text-[15px] leading-7">
          抱歉，您没有权限访问此页面
        </p>
        <div className="mt-9 flex flex-wrap justify-center gap-3">
          <Button className="h-11 px-5" onClick={() => router.push('/dashboard')}>
            <LayoutDashboard />
            返回首页
          </Button>
          <Button variant="outline" className="h-11 px-5" onClick={() => router.back()}>
            <ArrowLeft />
            返回上一页
          </Button>
        </div>
      </div>
    </main>
  );
}
