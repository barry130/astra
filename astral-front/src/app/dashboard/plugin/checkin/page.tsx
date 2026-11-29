import { redirect } from 'next/navigation';

export default function CheckinPage() {
  redirect('/dashboard/job?tab=sites');
}
