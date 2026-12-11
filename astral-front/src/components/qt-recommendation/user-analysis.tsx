'use client';

import { useEffect, useRef, useState } from 'react';
import { Pencil, RefreshCw, Trash2 } from 'lucide-react';
import {
  recommendationAdminApi,
  type HistoryEdit,
  type RecommendationHistory,
  type UserMusicAnalysis,
  type RecommendationPreview,
  type RecommendationTaste,
} from '@/api/qt-recommendation';
import { dictLabel, type DictOption } from '@/api/dict';
import { SectionCard } from '@/components/section-card';
import { TablePagination } from '@/components/data-table/TablePagination';
import { ActionIcon } from '@/components/action-icon';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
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
  editable = false,
}: {
  uid: string;
  platform: string;
  dictionaries: RecommendationDictionaries;
  revision: number;
  editable?: boolean;
}) {
  const [data, setData] = useState<UserMusicAnalysis | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const [pageNum, setPageNum] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [reload, setReload] = useState(0);
  const [editing, setEditing] = useState<RecommendationHistory | null>(null);
  const [deleting, setDeleting] = useState<RecommendationHistory | null>(null);
  const [notice, setNotice] = useState('');
  useEffect(() => {
    setPageNum(1);
    setData(null);
    setNotice('');
  }, [uid]);
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    recommendationAdminApi
      .analysis(uid, pageNum, pageSize, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        if (result.data.history.length === 0 && pageNum > 1) {
          const last = Math.max(1, Math.ceil((result.data.historyTotal || 0) / pageSize));
          if (last !== pageNum) {
            setPageNum(last);
            return;
          }
        }
        setData(result.data);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) {
          setError(err instanceof Error ? err.message : '分析加载失败');
          setLoading(false);
        }
      });
    return () => controller.abort();
  }, [uid, revision, pageNum, pageSize, reload]);
  const interests = Object.entries(data?.interests ?? {});
  const historyTotal = data?.historyTotal ?? data?.history.length ?? 0;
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
      {notice && <AnalysisMessage>{notice}</AnalysisMessage>}
      {data && (
        <SectionCard
          title="收听与曲风证据"
          description="次数来自去重后的合格播放；播放次数、收听时长与完成次数可人工修正。"
        >
          {!data.history.length ? (
            <AnalysisMessage>该用户尚无合格收听记录。</AnalysisMessage>
          ) : (
            <div className={`space-y-3 transition-opacity ${loading ? 'opacity-60' : ''}`}>
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead>歌曲</TableHead>
                    <TableHead>标签</TableHead>
                    <TableHead>听感</TableHead>
                    <TableHead className="text-right">次数</TableHead>
                    {editable && <TableHead className="w-24 text-right">操作</TableHead>}
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {data.history.map((history) => {
                    const { song, plays } = history;
                    return (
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
                          {dictLabel(
                            dictionaries.qt_rec_energy,
                            song.analysis?.energy ?? 'unknown',
                          )}
                          <div className="text-muted-foreground text-xs">
                            {song.analysis?.bpm?.value
                              ? `${Math.round(song.analysis.bpm.value)} BPM`
                              : '速度未知'}
                          </div>
                        </TableCell>
                        <TableCell className="text-right tabular-nums">{plays}</TableCell>
                        {editable && (
                          <TableCell className="text-right">
                            <div className="flex justify-end gap-1">
                              <ActionIcon
                                label="编辑收听记录"
                                icon={<Pencil className="size-4" />}
                                onClick={() => setEditing(history)}
                              />
                              <ActionIcon
                                label="删除收听记录"
                                icon={<Trash2 className="size-4" />}
                                destructive
                                onClick={() => setDeleting(history)}
                              />
                            </div>
                          </TableCell>
                        )}
                      </TableRow>
                    );
                  })}
                </TableBody>
              </Table>
              {historyTotal > 0 && (
                <TablePagination
                  className="mt-3"
                  pagination={{
                    current: pageNum,
                    pageSize,
                    showSizeChanger: true,
                    showQuickJumper: true,
                    onChange: (nextPage, nextSize) => {
                      setPageNum(nextPage);
                      if (nextSize !== pageSize) setPageSize(nextSize);
                    },
                  }}
                  total={historyTotal}
                />
              )}
            </div>
          )}
        </SectionCard>
      )}
      <HistoryEditDialog
        uid={uid}
        history={editing}
        onClose={() => setEditing(null)}
        onSaved={() => {
          setEditing(null);
          setNotice('收听记录已更新。');
          setReload((value) => value + 1);
        }}
      />
      <DeleteHistoryDialog
        uid={uid}
        history={deleting}
        onClose={() => setDeleting(null)}
        onDeleted={() => {
          setDeleting(null);
          setNotice('收听记录与对应用户证据已删除。');
          setReload((value) => value + 1);
        }}
      />
    </div>
  );
}

function HistoryEditDialog({
  uid,
  history,
  onClose,
  onSaved,
}: {
  uid: string;
  history: RecommendationHistory | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [playCount, setPlayCount] = useState('');
  const [listenedMs, setListenedMs] = useState('');
  const [completedCount, setCompletedCount] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    if (!history) return;
    setPlayCount(String(history.plays));
    setListenedMs(String(history.listenedMs));
    setCompletedCount(String(history.completedCount));
    setBusy(false);
    setError('');
  }, [history]);
  const submit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!history || busy) return;
    setBusy(true);
    setError('');
    try {
      const input: HistoryEdit = {
        playCount: Number(playCount),
        listenedMs: Number(listenedMs),
        completedCount: Number(completedCount),
      };
      await recommendationAdminApi.updateHistory(uid, history.song.songId, input);
      onSaved();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : '保存失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog
      open={Boolean(history)}
      onOpenChange={(open) => (!open && !busy ? onClose() : undefined)}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>编辑收听记录</DialogTitle>
          <DialogDescription>
            {history?.song.title ?? history?.song.trackId} ·
            次数是去重后的累计值，不会反向修改全站热度。
          </DialogDescription>
        </DialogHeader>
        <form className="space-y-4" onSubmit={submit}>
          <div className="grid gap-4 sm:grid-cols-3">
            <div className="space-y-2">
              <Label htmlFor="history-plays">播放次数</Label>
              <Input
                id="history-plays"
                type="number"
                min={1}
                max={1000000000}
                required
                value={playCount}
                onChange={(event) => setPlayCount(event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="history-listened">收听时长（毫秒）</Label>
              <Input
                id="history-listened"
                type="number"
                min={0}
                max={1000000000000}
                required
                value={listenedMs}
                onChange={(event) => setListenedMs(event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="history-completed">完成次数</Label>
              <Input
                id="history-completed"
                type="number"
                min={0}
                max={Number(playCount) || 1}
                required
                value={completedCount}
                onChange={(event) => setCompletedCount(event.target.value)}
              />
            </div>
          </div>
          {error && <AnalysisMessage error>{error}</AnalysisMessage>}
          <DialogFooter>
            <Button type="button" variant="outline" disabled={busy} onClick={onClose}>
              取消
            </Button>
            <Button type="submit" disabled={busy}>
              {busy ? '保存中…' : '保存修改'}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function DeleteHistoryDialog({
  uid,
  history,
  onClose,
  onDeleted,
}: {
  uid: string;
  history: RecommendationHistory | null;
  onClose: () => void;
  onDeleted: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    setBusy(false);
    setError('');
  }, [history]);
  const confirm = async () => {
    if (!history || busy) return;
    setBusy(true);
    setError('');
    try {
      await recommendationAdminApi.deleteHistory(uid, history.song.songId);
      onDeleted();
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : '删除失败');
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog
      open={Boolean(history)}
      onOpenChange={(open) => (!open && !busy ? onClose() : undefined)}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>删除这条收听证据？</DialogTitle>
          <DialogDescription>
            将移除 {history?.song.title ?? history?.song.trackId}{' '}
            的累计收听记录，并删除该用户对此曲的分析证据。
          </DialogDescription>
        </DialogHeader>
        {error && <AnalysisMessage error>{error}</AnalysisMessage>}
        <DialogFooter>
          <Button type="button" variant="outline" disabled={busy} onClick={onClose}>
            取消
          </Button>
          <Button
            type="button"
            variant="destructive"
            disabled={busy}
            onClick={() => void confirm()}
          >
            {busy ? '删除中…' : '确认删除'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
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
  const [loading, setLoading] = useState(false);
  const [requested, setRequested] = useState(false);
  const inFlight = useRef<AbortController | null>(null);
  useEffect(() => {
    inFlight.current?.abort();
    inFlight.current = null;
    setPreview(null);
    setError('');
    setLoading(false);
    setRequested(false);
  }, [uid, platform, taste, revision]);
  useEffect(
    () => () => {
      inFlight.current?.abort();
      inFlight.current = null;
    },
    [],
  );
  const generate = async () => {
    inFlight.current?.abort();
    const controller = new AbortController();
    inFlight.current = controller;
    setLoading(true);
    setRequested(true);
    setError('');
    try {
      const result = await recommendationAdminApi.preview(
        uid,
        platform ? [platform] : [],
        taste,
        previewNonce(),
        controller.signal,
      );
      if (!controller.signal.aborted) setPreview(result.data);
    } catch (err: unknown) {
      if (!controller.signal.aborted) setError(err instanceof Error ? err.message : '推荐加载失败');
    } finally {
      if (inFlight.current === controller) {
        inFlight.current = null;
        setLoading(false);
      }
    }
  };
  return (
    <SectionCard
      title="推荐预览"
      description="基于全站共享曲库；预览不会记入用户的 FM 已推送列表。"
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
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
        <Button size="sm" onClick={() => void generate()} disabled={loading}>
          <RefreshCw className={`mr-2 size-4 ${loading ? 'animate-spin' : ''}`} />
          {preview ? '换一批' : '生成推荐'}
        </Button>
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
      ) : loading ? (
        <AnalysisMessage>正在生成推荐候选…</AnalysisMessage>
      ) : !requested ? (
        <AnalysisMessage>
          点击「生成推荐」后才会请求候选；每次生成都会重新随机抽取，不会沿用上一次结果。
        </AnalysisMessage>
      ) : !preview ? (
        <AnalysisMessage>本次没有返回候选，可以点击「换一批」重试。</AnalysisMessage>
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

function previewNonce() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}
