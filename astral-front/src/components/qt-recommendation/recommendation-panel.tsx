'use client';

import { useEffect, useRef, useState } from 'react';
import { Music2, Pencil, RefreshCw, Trash2 } from 'lucide-react';
import { dictLabel, fetchDictOptions } from '@/api/dict';
import {
  recommendationAdminApi as api,
  type CatalogEdit,
  type RecommendationOverview,
  type RecommendationListener,
  type RecommendationPage,
  type RecommendationSong,
  type RecommendationRuleState,
  type RecommendationRules,
} from '@/api/qt-recommendation';
import { SectionCard } from '@/components/section-card';
import { StatCard } from '@/components/stat-card';
import {
  AnalysisMessage,
  SongSound,
  UserMusicPanel,
  type RecommendationDictionaries,
} from '@/components/qt-recommendation/user-analysis';
import { Button } from '@/components/ui/button';
import { Avatar, AvatarFallback, AvatarImage } from '@/components/ui/avatar';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { TablePagination } from '@/components/data-table/TablePagination';
import { ActionIcon } from '@/components/action-icon';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import { QT_PERMISSIONS, usePerm } from '@/lib/perm';

const message = (err: unknown) => (err instanceof Error ? err.message : '请求失败，请重试');
const codes = ['qt_rec_label', 'qt_rec_platform', 'qt_rec_energy', 'qt_rec_tempo', 'qt_rec_reason'];

export default function RecommendationPanel() {
  const can = usePerm();
  const allowed = can(QT_PERMISSIONS.recommendationView);
  const [activeTab, setActiveTab] = useState('statistics');
  const [revision, setRevision] = useState(0);
  const [overview, setOverview] = useState<RecommendationOverview | null>(null);
  const [dictionaries, setDictionaries] = useState<RecommendationDictionaries>({});
  const [error, setError] = useState('');
  const overviewRevisionRef = useRef(-1);
  useEffect(() => {
    if (!allowed) return;
    let cancelled = false;
    fetchDictOptions(codes)
      .then((dicts) => {
        if (!cancelled) setDictionaries(dicts);
      })
      .catch((err: unknown) => {
        if (!cancelled) setError(message(err));
      });
    return () => {
      cancelled = true;
    };
  }, [allowed]);
  useEffect(() => {
    if (!allowed || activeTab !== 'statistics') return;
    if (overviewRevisionRef.current === revision) return;
    const controller = new AbortController();
    setError('');
    api
      .overview(controller.signal)
      .then((data) => {
        if (!controller.signal.aborted) {
          setOverview(data.data);
          overviewRevisionRef.current = revision;
        }
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(message(err));
      });
    return () => controller.abort();
  }, [allowed, activeTab, revision]);
  if (!allowed) return <AnalysisMessage error>无用户曲风推荐分析权限。</AnalysisMessage>;
  return (
    <div className="flex min-h-0 min-w-0 flex-1 flex-col gap-2 overflow-hidden">
      {error && <AnalysisMessage error>{error}</AnalysisMessage>}
      <Tabs value={activeTab} onValueChange={setActiveTab} className="min-h-0 flex-1 gap-3">
        <div className="flex shrink-0 items-center justify-between gap-3 shadow-[inset_0_-1px_0_var(--border)]">
          <TabsList className="w-auto flex-1 shadow-none">
            <TabsTrigger value="statistics">统计</TabsTrigger>
            <TabsTrigger value="users">用户兴趣</TabsTrigger>
            <TabsTrigger value="catalog">共享曲库</TabsTrigger>
            <TabsTrigger value="rules">分析规则</TabsTrigger>
          </TabsList>
          <Button
            variant="outline"
            size="sm"
            className="mb-1 shrink-0"
            onClick={() => setRevision((v) => v + 1)}
          >
            <RefreshCw className="mr-1.5 size-3.5" />
            刷新分析
          </Button>
        </div>
        <TabsContent value="statistics" className="min-h-0 flex-1 overflow-y-auto">
          <div className="grid gap-3 pt-3 sm:grid-cols-2 xl:grid-cols-4">
            <StatCard size="compact" label="参与画像的用户" value={overview?.listeners ?? '—'} />
            <StatCard size="compact" label="共享曲库" value={overview?.songs ?? '—'} />
            <StatCard
              size="compact"
              label="已有分析的歌曲"
              value={overview?.analyzedSongs ?? '—'}
              sub={overview ? `待分析 / 重算 ${overview.pendingAnalysis} 首` : undefined}
            />
            <StatCard
              size="compact"
              label="合格收听"
              value={overview?.qualifiedPlays ?? '—'}
              sub="实际播放至少 30 秒，重试不重复累计"
            />
          </div>
        </TabsContent>
        <TabsContent value="users" className="flex min-h-0 flex-col overflow-hidden">
          <Users
            dictionaries={dictionaries}
            revision={revision}
            editable={can(QT_PERMISSIONS.recommendationEdit)}
          />
        </TabsContent>
        <TabsContent value="catalog" className="flex min-h-0 flex-col overflow-hidden">
          <Catalog
            dictionaries={dictionaries}
            revision={revision}
            editable={can(QT_PERMISSIONS.recommendationEdit)}
            onChanged={() => setRevision((v) => v + 1)}
          />
        </TabsContent>
        <TabsContent value="rules" className="min-h-0 flex-1 overflow-y-auto">
          <RulesEditor
            editable={can(QT_PERMISSIONS.recommendationEdit)}
            revision={revision}
            onSaved={() => setRevision((v) => v + 1)}
          />
        </TabsContent>
      </Tabs>
    </div>
  );
}

function PlatformSelect({
  value,
  onChange,
  dictionaries,
}: {
  value: string;
  onChange: (v: string) => void;
  dictionaries: RecommendationDictionaries;
}) {
  return (
    <Select value={value || 'all'} onValueChange={(v) => onChange(v === 'all' ? '' : v)}>
      <SelectTrigger aria-label="音源平台" className="w-32 sm:w-36">
        <SelectValue placeholder="全部平台" />
      </SelectTrigger>
      <SelectContent>
        <SelectItem value="all">全部平台</SelectItem>
        {dictionaries.qt_rec_platform?.map((option) => (
          <SelectItem key={option.value} value={option.value}>
            {option.label}
          </SelectItem>
        ))}
      </SelectContent>
    </Select>
  );
}
function Users({
  dictionaries,
  revision,
  editable,
}: {
  dictionaries: RecommendationDictionaries;
  revision: number;
  editable: boolean;
}) {
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [pageNum, setPageNum] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [page, setPage] = useState<RecommendationPage<RecommendationListener> | null>(null);
  const [loading, setLoading] = useState(true);
  const [uid, setUid] = useState('');
  const [platform, setPlatform] = useState('');
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    api
      .users(query, pageNum, pageSize, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        if (result.data.items.length === 0 && pageNum > 1) {
          setPageNum(Math.max(1, Math.ceil(result.data.total / pageSize)));
          return;
        }
        setPage(result.data);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) {
          setError(message(err));
          setLoading(false);
        }
      });
    return () => controller.abort();
  }, [query, pageNum, pageSize, revision]);
  return (
    <div className="flex min-h-0 flex-1 flex-col gap-4 xl:grid xl:grid-cols-[clamp(340px,26vw,440px)_minmax(0,1fr)] xl:grid-rows-1">
      <SectionCard
        className={`min-h-0 flex-1 flex-col gap-3 overflow-hidden py-3 ${uid ? 'hidden xl:flex' : 'flex'}`}
        headerClassName="shrink-0"
        contentClassName="flex min-h-0 flex-1 flex-col px-3 sm:px-4"
        title="选择用户"
      >
        <form
          className="mb-2 flex shrink-0 gap-2"
          onSubmit={(e) => {
            e.preventDefault();
            setPageNum(1);
            setQuery(search.trim());
            setUid('');
          }}
        >
          <Input
            aria-label="用户名或用户ID"
            placeholder="用户名或用户 ID"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            maxLength={64}
          />
          <Button variant="outline" type="submit">
            搜索
          </Button>
        </form>
        <div
          key={`${query}:${page?.pageNum}:${page?.pageSize}`}
          className="min-h-0 flex-1 overflow-y-auto overscroll-contain pr-1"
        >
          {error ? (
            <AnalysisMessage error>{error}</AnalysisMessage>
          ) : !page && loading ? (
            <AnalysisMessage>正在加载用户…</AnalysisMessage>
          ) : !page?.items.length ? (
            <AnalysisMessage>没有匹配的收听用户。</AnalysisMessage>
          ) : (
            <div className={`space-y-1 transition-opacity ${loading ? 'opacity-60' : ''}`}>
              {page.items.map((user) => (
                <button
                  key={user.uid}
                  type="button"
                  aria-pressed={uid === user.uid}
                  onClick={() => setUid(user.uid)}
                  className={`hover:bg-muted w-full rounded-md px-3 py-3 text-left transition-colors focus-visible:outline-2 ${uid === user.uid ? 'bg-muted ring-border ring-1' : ''}`}
                >
                  <div className="truncate text-sm font-medium">{user.username}</div>
                  <div className="text-muted-foreground mt-1 text-xs">
                    {user.songs} 首歌曲 · {user.plays} 次收听
                  </div>
                </button>
              ))}
            </div>
          )}
        </div>
        {page && page.total > 0 && (
          <TablePagination
            className="mt-2 shrink-0 gap-x-2 pb-0"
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
            total={page.total}
          />
        )}
      </SectionCard>
      <div className={`min-h-0 min-w-0 flex-1 flex-col gap-3 ${uid ? 'flex' : 'hidden xl:flex'}`}>
        <div className="flex shrink-0 flex-wrap items-center justify-between gap-2">
          <Button className="xl:hidden" size="sm" variant="outline" onClick={() => setUid('')}>
            切换用户
          </Button>
          <span className="text-muted-foreground hidden text-sm sm:inline">
            {uid ? `用户 ID ${uid}` : '选择用户查看兴趣与推荐依据'}
          </span>
        </div>
        <div className="flex min-h-0 flex-1 flex-col overflow-hidden">
          {uid ? (
            <UserMusicPanel
              key={uid}
              uid={uid}
              platform={platform}
              platformFilter={
                <PlatformSelect
                  value={platform}
                  onChange={setPlatform}
                  dictionaries={dictionaries}
                />
              }
              dictionaries={dictionaries}
              revision={revision}
              editable={editable}
            />
          ) : (
            <SectionCard>
              <AnalysisMessage>
                从左侧选择用户，查看兴趣分布、收听记录和共享曲库的推荐结果。
              </AnalysisMessage>
            </SectionCard>
          )}
        </div>
      </div>
    </div>
  );
}
function Catalog({
  dictionaries,
  revision,
  editable,
  onChanged,
}: {
  dictionaries: RecommendationDictionaries;
  revision: number;
  editable: boolean;
  onChanged: () => void;
}) {
  const [platform, setPlatform] = useState('');
  const [label, setLabel] = useState('');
  const [pageNum, setPageNum] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [page, setPage] = useState<RecommendationPage<RecommendationSong> | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [editing, setEditing] = useState<RecommendationSong | null>(null);
  const [deleting, setDeleting] = useState<RecommendationSong | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    api
      .catalog(platform, label, pageNum, pageSize, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        if (result.data.total > 0 && result.data.items.length === 0 && pageNum > 1) {
          setPageNum(Math.max(1, Math.ceil(result.data.total / pageSize)));
          return;
        }
        setPage(result.data);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) {
          setError(message(err));
          setLoading(false);
        }
      });
    return () => controller.abort();
  }, [platform, label, pageNum, pageSize, revision]);
  return (
    <>
      <SectionCard
        className="min-h-0 flex-1 gap-3 overflow-hidden py-3"
        headerClassName="shrink-0 gap-2 px-3 sm:px-4"
        contentClassName="flex min-h-0 flex-1 flex-col px-3 sm:px-4"
        title="全站共享曲库"
        description={
          <span className="hidden md:inline">日推、私人 FM 和推荐预览都从这里选歌。</span>
        }
        actions={
          <>
            <PlatformSelect
              value={platform}
              onChange={(v) => {
                setPlatform(v);
                setPageNum(1);
              }}
              dictionaries={dictionaries}
            />
            <Select
              value={label || 'all'}
              onValueChange={(v) => {
                setLabel(v === 'all' ? '' : v);
                setPageNum(1);
              }}
            >
              <SelectTrigger className="w-32 sm:w-36" aria-label="曲风标签">
                <SelectValue placeholder="全部标签" />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="all">全部标签</SelectItem>
                {dictionaries.qt_rec_label?.map((o) => (
                  <SelectItem key={o.value} value={o.value}>
                    {o.label}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </>
        }
      >
        <div
          key={`${platform}:${label}:${page?.pageNum}:${page?.pageSize}`}
          className="min-h-0 flex-1 overflow-auto overscroll-contain"
        >
          {error ? (
            <AnalysisMessage error>{error}</AnalysisMessage>
          ) : !page && loading ? (
            <AnalysisMessage>正在加载曲库…</AnalysisMessage>
          ) : !page?.items.length ? (
            <AnalysisMessage>当前筛选下没有歌曲，等待客户端上报。</AnalysisMessage>
          ) : (
            <Table className={`min-w-[700px] transition-opacity ${loading ? 'opacity-60' : ''}`}>
              <TableHeader className="bg-card sticky top-0 z-10">
                <TableRow>
                  <TableHead className="w-14">封面</TableHead>
                  <TableHead>歌曲 / 平台 ID</TableHead>
                  <TableHead>推荐标签</TableHead>
                  <TableHead>听感</TableHead>
                  <TableHead>证据 / 规则</TableHead>
                  {editable && <TableHead className="w-24 text-right">操作</TableHead>}
                </TableRow>
              </TableHeader>
              <TableBody>
                {page.items.map((song) => (
                  <TableRow key={song.songId}>
                    <TableCell>
                      <Avatar className="border-border/60 size-10 rounded-md border">
                        {song.picUrl ? (
                          <AvatarImage
                            src={song.picUrl}
                            alt=""
                            referrerPolicy="no-referrer"
                            loading="lazy"
                          />
                        ) : null}
                        <AvatarFallback className="rounded-md">
                          <Music2 className="size-4" aria-hidden="true" />
                        </AvatarFallback>
                      </Avatar>
                    </TableCell>
                    <TableCell>
                      <div
                        className="max-w-80 truncate font-medium"
                        title={song.title ?? undefined}
                      >
                        {song.title ?? '元数据待补充'}
                      </div>
                      <div
                        className="text-muted-foreground max-w-80 truncate text-xs"
                        title={song.trackId}
                      >
                        {song.artists.join(' / ')} ·{' '}
                        {dictLabel(dictionaries.qt_rec_platform, song.platform)} / {song.trackId}
                      </div>
                    </TableCell>
                    <TableCell>
                      <div className="flex flex-wrap gap-1">
                        {Object.keys(song.analysis?.labels ?? {}).map((tag) => (
                          <Badge variant="outline" key={tag}>
                            {dictLabel(dictionaries.qt_rec_label, tag)}
                          </Badge>
                        ))}
                        {!Object.keys(song.analysis?.labels ?? {}).length &&
                          (song.analysis ? '暂无标签' : '待分析')}
                      </div>
                    </TableCell>
                    <TableCell>
                      <SongSound song={song} dictionaries={dictionaries} />
                    </TableCell>
                    <TableCell>
                      <div>
                        {song.analysis
                          ? `${song.analysis.evidenceCount} 份证据 · v${song.analysis.ruleVersion}`
                          : '等待特征上报'}
                      </div>
                      <div className="text-muted-foreground text-xs">
                        {song.analysis?.evidenceFamilies.join(', ')}
                      </div>
                    </TableCell>
                    {editable && (
                      <TableCell className="text-right">
                        <div className="flex justify-end gap-1">
                          <ActionIcon
                            label="编辑歌曲"
                            icon={<Pencil className="size-4" />}
                            onClick={() => setEditing(song)}
                          />
                          <ActionIcon
                            label="删除歌曲"
                            icon={<Trash2 className="size-4" />}
                            destructive
                            onClick={() => setDeleting(song)}
                          />
                        </div>
                      </TableCell>
                    )}
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          )}
        </div>
        {page && page.total > 0 && (
          <TablePagination
            className="mt-2 shrink-0 gap-x-2 pb-0"
            pagination={{
              current: pageNum,
              pageSize,
              showSizeChanger: true,
              showQuickJumper: true,
              onChange: (nextPage, nextPageSize) => {
                setPageNum(nextPage);
                if (nextPageSize !== pageSize) setPageSize(nextPageSize);
              },
            }}
            total={page.total}
          />
        )}
      </SectionCard>
      <CatalogEditDialog
        song={editing}
        onClose={() => setEditing(null)}
        onSaved={() => {
          setEditing(null);
          onChanged();
        }}
      />
      <DeleteSongDialog
        song={deleting}
        onClose={() => setDeleting(null)}
        onDeleted={() => {
          setDeleting(null);
          onChanged();
        }}
      />
    </>
  );
}

type CatalogForm = {
  title: string;
  artists: string;
  album: string;
  picUrl: string;
  durationMs: string;
  recordingVersion: string;
  isrc: string;
};

const emptyCatalogForm: CatalogForm = {
  title: '',
  artists: '',
  album: '',
  picUrl: '',
  durationMs: '',
  recordingVersion: '',
  isrc: '',
};

function CatalogEditDialog({
  song,
  onClose,
  onSaved,
}: {
  song: RecommendationSong | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [form, setForm] = useState<CatalogForm>(emptyCatalogForm);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    if (!song) return;
    setForm({
      title: song.title ?? '',
      artists: song.artists.join(', '),
      album: song.album ?? '',
      picUrl: song.picUrl ?? '',
      durationMs: song.durationMs == null ? '' : String(song.durationMs),
      recordingVersion: song.recordingVersion ?? '',
      isrc: song.isrc ?? '',
    });
    setBusy(false);
    setError('');
  }, [song]);
  const update = (key: keyof CatalogForm, value: string) =>
    setForm((current) => ({ ...current, [key]: value }));
  const submit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!song || busy) return;
    setBusy(true);
    setError('');
    try {
      const input: CatalogEdit = {
        title: form.title.trim() || null,
        artists: form.artists
          .split(/[/,，]/)
          .map((value) => value.trim())
          .filter(Boolean),
        album: form.album.trim() || null,
        picUrl: form.picUrl.trim() || null,
        durationMs: form.durationMs.trim() ? Number(form.durationMs) : null,
        recordingVersion: form.recordingVersion.trim() || null,
        isrc: form.isrc.trim() || null,
      };
      await api.updateCatalog(song.songId, input);
      onSaved();
    } catch (err: unknown) {
      setError(message(err));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open={Boolean(song)} onOpenChange={(open) => (!open && !busy ? onClose() : undefined)}>
      <DialogContent className="sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>编辑共享歌曲</DialogTitle>
          <DialogDescription>
            修改元数据不会改变平台 ID 或已完成的分析规则；删除会软归档该歌曲。
          </DialogDescription>
        </DialogHeader>
        <form className="space-y-4" onSubmit={submit}>
          <div className="grid gap-4 sm:grid-cols-2">
            <div className="space-y-2 sm:col-span-2">
              <Label htmlFor="catalog-title">歌曲名</Label>
              <Input
                id="catalog-title"
                value={form.title}
                maxLength={512}
                onChange={(event) => update('title', event.target.value)}
              />
            </div>
            <div className="space-y-2 sm:col-span-2">
              <Label htmlFor="catalog-artists">艺术家（用 / 或逗号分隔）</Label>
              <Input
                id="catalog-artists"
                value={form.artists}
                onChange={(event) => update('artists', event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="catalog-album">专辑</Label>
              <Input
                id="catalog-album"
                value={form.album}
                maxLength={512}
                onChange={(event) => update('album', event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="catalog-duration">时长（毫秒）</Label>
              <Input
                id="catalog-duration"
                type="number"
                min={1}
                max={86400000}
                value={form.durationMs}
                onChange={(event) => update('durationMs', event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="catalog-recording">录音版本</Label>
              <Input
                id="catalog-recording"
                value={form.recordingVersion}
                maxLength={128}
                onChange={(event) => update('recordingVersion', event.target.value)}
              />
            </div>
            <div className="space-y-2">
              <Label htmlFor="catalog-isrc">ISRC</Label>
              <Input
                id="catalog-isrc"
                value={form.isrc}
                maxLength={32}
                onChange={(event) => update('isrc', event.target.value)}
              />
            </div>
            <div className="space-y-2 sm:col-span-2">
              <Label htmlFor="catalog-cover">封面地址</Label>
              <Input
                id="catalog-cover"
                type="url"
                value={form.picUrl}
                maxLength={2048}
                onChange={(event) => update('picUrl', event.target.value)}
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

function DeleteSongDialog({
  song,
  onClose,
  onDeleted,
}: {
  song: RecommendationSong | null;
  onClose: () => void;
  onDeleted: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => {
    setBusy(false);
    setError('');
  }, [song]);
  const confirm = async () => {
    if (!song || busy) return;
    setBusy(true);
    setError('');
    try {
      await api.deleteCatalog(song.songId);
      onDeleted();
    } catch (err: unknown) {
      setError(message(err));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open={Boolean(song)} onOpenChange={(open) => (!open && !busy ? onClose() : undefined)}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>归档这首歌曲？</DialogTitle>
          <DialogDescription>
            「{song?.title ?? song?.trackId}
            」会从共享曲库和推荐候选中移除，历史收听与去重账本仍保留。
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
            {busy ? '归档中…' : '确认归档'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

const ruleFields: {
  key: keyof RecommendationRules;
  label: string;
  min: number;
  max: number;
  step: number;
}[] = [
  { key: 'calmMax', label: '平静能量上界', min: 0.05, max: 0.8, step: 0.01 },
  { key: 'energeticMin', label: '高能能量下界', min: 0.1, max: 0.95, step: 0.01 },
  { key: 'bpmConfidence', label: 'BPM 最低置信度', min: 0.1, max: 1, step: 0.01 },
  { key: 'centroidFloor', label: '明亮度起点（Hz）', min: 0, max: 4000, step: 1 },
  { key: 'centroidSpan', label: '明亮度跨度（Hz）', min: 100, max: 8000, step: 1 },
  { key: 'onsetScale', label: '起音率归一尺度（次/秒）', min: 1, max: 30, step: 0.1 },
  { key: 'halfLifeDays', label: '兴趣衰减半衰期（天）', min: 7, max: 365, step: 1 },
];
function RulesEditor({
  editable,
  revision,
  onSaved,
}: {
  editable: boolean;
  revision: number;
  onSaved: () => void;
}) {
  const [state, setState] = useState<RecommendationRuleState | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const mutation = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    setState(null);
    setBusy(false);
    setError('');
    api
      .rules(controller.signal)
      .then((r) => {
        if (!controller.signal.aborted) setState(r.data);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(message(err));
      });
    return () => {
      controller.abort();
      mutation.current?.abort();
      mutation.current = null;
    };
  }, [revision, editable]);
  const mutate = async (action: 'save' | 'reanalyze') => {
    if (!editable || !state || mutation.current) return;
    const controller = new AbortController();
    mutation.current = controller;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      if (action === 'save') {
        const result = await api.saveRules(state, controller.signal);
        if (controller.signal.aborted) return;
        setState(result.data);
        setNotice('规则已保存，服务器每分钟分批重算歌曲。当天已生成的推荐保持稳定。');
      } else {
        const result = await api.reanalyze(controller.signal);
        if (controller.signal.aborted) return;
        setNotice(`本批已重算 ${result.data} 首歌曲。`);
      }
      onSaved();
    } catch (err: unknown) {
      if (!controller.signal.aborted) setError(message(err));
    } finally {
      if (mutation.current === controller) {
        mutation.current = null;
        setBusy(false);
      }
    }
  };
  return (
    <SectionCard
      className="mt-3"
      title={`分析规则${state ? ` · v${state.version}` : ''}`}
      description="使用可调整的声学规则，无需客户端发版。氛围暂保留未知，避免把声学数值误当情绪。"
    >
      {error && <AnalysisMessage error>{error}</AnalysisMessage>}
      {notice && <AnalysisMessage>{notice}</AnalysisMessage>}
      {!state && !error ? (
        <AnalysisMessage>正在加载规则…</AnalysisMessage>
      ) : state ? (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void mutate('save');
          }}
          className="space-y-5"
        >
          <div className="grid gap-5 sm:grid-cols-2 lg:grid-cols-3">
            {ruleFields.map((field) => (
              <div className="space-y-2" key={field.key}>
                <Label htmlFor={field.key}>{field.label}</Label>
                <Input
                  id={field.key}
                  type="number"
                  min={field.min}
                  max={field.max}
                  step={field.step}
                  required
                  disabled={!editable || busy}
                  value={Number.isFinite(state.rules[field.key]) ? state.rules[field.key] : ''}
                  onChange={(event) =>
                    setState({
                      ...state,
                      rules: {
                        ...state.rules,
                        [field.key]:
                          event.target.value === '' ? Number.NaN : Number(event.target.value),
                      },
                    })
                  }
                />
              </div>
            ))}
          </div>
          {editable && (
            <div className="flex flex-wrap gap-3">
              <Button
                type="submit"
                disabled={busy || Object.values(state.rules).some((v) => !Number.isFinite(v))}
              >
                {busy ? '处理中…' : '保存规则'}
              </Button>
              <Button
                variant="outline"
                type="button"
                disabled={busy}
                onClick={() => void mutate('reanalyze')}
              >
                立即重算一批
              </Button>
            </div>
          )}
        </form>
      ) : null}
    </SectionCard>
  );
}
