import { Suspense } from 'react';
import JobCenter from '@/components/job/JobCenter';
import { AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';

export default function JobPage() {
  return (
    <Suspense fallback={<AdminLoadingNotice label="正在加载定时任务…" />}>
      <JobCenter />
    </Suspense>
  );
}
