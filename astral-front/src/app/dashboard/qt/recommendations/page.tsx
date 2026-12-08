import { redirect } from 'next/navigation';

export default function RecommendationPage() {
  redirect('/dashboard/qt?tab=recommendations');
}
