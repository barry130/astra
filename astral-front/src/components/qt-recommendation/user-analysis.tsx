'use client';

import { useEffect, useState } from 'react';
import {
  recommendationAdminApi,
  type UserMusicAnalysis,
  type RecommendationPreview,
  type RecommendationTaste,
} from '@/api/qt-recommendation';
import { dictLabel, type DictOption } from '@/api/dict';
import { SectionCard } from '@/components/section-card';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';

export type RecommendationDictionaries = Record<string, DictOption[]>;
export function AnalysisMessage({
  children,
  error = false,
}: {
  children: React.ReactNode;
  error?: boolean;
}) {
  return (
    <p
      role={error ? 'alert' : 'status'}
      className={`py-6 text-sm ${error ? 'text-destructive' : 'text-muted-foreground'}`}
    >
      {children}
    </p>
  );
}

export function UserMusicPanel({
  uid,
  platform,
  dictionaries,
  revision,
}: {
  uid: string;
  platform: string;
  dictionaries: RecommendationDictionaries;
  revision: number;
}) {
  const [data, setData] = useState<UserMusicAnalysis | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setData(null);
    setError('');
    recommendationAdminApi
      .analysis(uid, controller.signal)
      .then((result) => {
        if (!controller.signal.aborted) setData(result.data);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted)
          setError(err instanceof Error ? err.message : '分析加载失败');
      });
    return () => controller.abort();
  }, [uid, revision]);
  const interests = Object.entries(data?.interests ?? {});
  return (
    <div className="space-y-5">
      {error ? (
        <AnalysisMessage error>{error}</AnalysisMessage>
      ) : !data ? (
        <AnalysisMessage>正在分析用户兴趣…</AnalysisMessage>
      ) : (
        <SectionCard
          title="兴趣分布"
          description={`画像覆盖 ${data.sampledSongs} 首近期、高频及主动喜欢的歌曲，保留多个兴趣方向。`}
        >
          {interests.length === 0 ? (
            <AnalysisMessage>
              暂时没有足够的曲风证据，推荐将使用全站热门与探索候选。
            </AnalysisMessage>
          ) : (
            <div className="grid gap-x-8 gap-y-3 sm:grid-cols-2">
              {interests.map(([label, score]) => (
                <div key={label}>
                  <div className="mb-1 flex justify-between text-xs">
                    <span>{dictLabel(dictionaries.qt_rec_label, label)}</span>
                    <span className="tabular-nums">{(score * 100).toFixed(1)}%</span>
                  </div>
                  <div
                    role="meter"
                    aria-label={dictLabel(dictionaries.qt_rec_label, label)}
                    aria-valuemin={0}
                    aria-valuemax={100}
                    aria-valuenow={score * 100}
                    className="bg-muted h-1.5 overflow-hidden rounded"
                  >
                    <div className="bg-foreground h-full" style={{ width: `${score * 100}%` }} />
                  </div>
                </div>
              ))}
            </div>
          )}
        </SectionCard>
      )}
      <UserRecommendationPreview
        uid={uid}
        platform={platform}
        dictionaries={dictionaries}
        revision={revision}
      />
      {data && (
        <SectionCard
          title="收听与曲风证据"
          description="展示最近 100 首；次数来自去重后的合格播放，缺失特征保留未知。"
        >
          {!data.history.length ? (
            <AnalysisMessage>该用户尚无合格收听记录。</AnalysisMessage>
          ) : (
            <Table>
              <TableHeader>
                <TableRow>
                  <TableHead>歌曲</TableHead>
                  <TableHead>标签</TableHead>
                  <TableHead>听感</TableHead>
                  <TableHead className="text-right">次数</TableHead>
                </TableRow>
              </TableHeader>
              <TableBody>
                {data.history.map(({ song, plays }) => (
                  <TableRow key={song.songId}>
                    <TableCell>
                      <div className="font-medium">{song.title ?? song.trackId}</div>
                      <div className="text-muted-foreground text-xs">
                        {song.artists.join(' / ')} ·{' '}
                        {dictLabel(dictionaries.qt_rec_platform, song.platform)}
                      </div>
                    </TableCell>
                    <TableCell>
                      <div className="flex flex-wrap gap-1">
                        {Object.keys(song.analysis?.labels ?? {}).map((tag) => (
                          <Badge key={tag} variant="outline">
                            {dictLabel(dictionaries.qt_rec_label, tag)}
                          </Badge>
                        ))}
                        {!Object.keys(song.analysis?.labels ?? {}).length && '未知'}
                      </div>
                    </TableCell>
                    <TableCell>
                      {dictLabel(dictionaries.qt_rec_energy, song.analysis?.energy ?? 'unknown')}
                      <div className="text-muted-foreground text-xs">
                        {song.analysis?.bpm?.value
                          ? `${Math.round(song.analysis.bpm.value)} BPM`
                          : '速度未知'}
                      </div>
                    </TableCell>
                    <TableCell className="text-right tabular-nums">{plays}</TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          )}
        </SectionCard>
      )}
    </div>
  );
}

const tastes: { value: RecommendationTaste; label: string; hint: string }[] = [
  { value: 'heart', label: '心动模式', hint: '从已同步的收藏与最近在听出发，寻找相近口味。' },
  {
    value: 'familiar',
    label: '常听模式',
    hint: '常听歌手优先，结合熟悉曲风；候选不足时用相近口味补充。',
  },
  {
    value: 'explore',
    label: '探索模式',
    hint: '发现合格播放记录中从未听过的歌手，兼顾曲风与听感。',
  },
];

function UserRecommendationPreview({
  uid,
  platform,
  dictionaries,
  revision,
}: {
  uid: string;
  platform: string;
  dictionaries: RecommendationDictionaries;
  revision: number;
}) {
  const [taste, setTaste] = useState<RecommendationTaste>('heart');
  const [preview, setPreview] = useState<RecommendationPreview | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setPreview(null);
    setError('');
    recommendationAdminApi
      .preview(uid, platform ? [platform] : [], taste, controller.signal)
      .then((result) => {
        if (!controller.signal.aborted) setPreview(result.data);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted)
          setError(err instanceof Error ? err.message : '推荐加载失败');
      });
    return () => controller.abort();
  }, [uid, platform, taste, revision]);
  return (
    <SectionCard
      title="推荐预览"
      description="基于全站共享曲库；预览不会记入用户的 FM 已推送列表。"
    >
      <div role="group" aria-label="推荐口味" className="flex flex-wrap gap-2">
        {tastes.map((option) => (
          <Button
            key={option.value}
            size="sm"
            variant={taste === option.value ? 'default' : 'outline'}
            aria-pressed={taste === option.value}
            onClick={() => setTaste(option.value)}
          >
            {option.label}
          </Button>
        ))}
      </div>
      <p className="text-muted-foreground mt-3 text-sm">
        {tastes.find((option) => option.value === taste)?.hint}
      </p>
      {preview?.coldStart && (
        <p className="text-muted-foreground mt-2 text-xs">
          个人信号不足，当前使用全站候选作为起点。
        </p>
      )}
      {error ? (
        <AnalysisMessage error>{error}</AnalysisMessage>
      ) : !preview ? (
        <AnalysisMessage>正在加载推荐候选…</AnalysisMessage>
      ) : preview.items.length === 0 ? (
        <AnalysisMessage>
          候选不足。可以更换平台或口味；探索模式不会用熟悉歌手补齐，歌手信息缺失的歌曲也不参与探索。
        </AnalysisMessage>
      ) : (
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>歌曲 / 歌手</TableHead>
              <TableHead>平台</TableHead>
              <TableHead>推荐依据</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {preview.items.map((song) => (
              <TableRow key={song.songId}>
                <TableCell>
                  <div className="font-medium">{song.title ?? song.trackId}</div>
                  <div className="text-muted-foreground text-xs">
                    {song.artists.join(' / ') || '歌手未知'}
                  </div>
                </TableCell>
                <TableCell>{dictLabel(dictionaries.qt_rec_platform, song.platform)}</TableCell>
                <TableCell>
                  <Badge variant="secondary">
                    {dictLabel(dictionaries.qt_rec_reason, song.reason)}
                  </Badge>
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
    </SectionCard>
  );
}
