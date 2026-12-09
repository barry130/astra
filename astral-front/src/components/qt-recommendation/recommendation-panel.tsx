'use client';

import { useEffect, useRef, useState } from 'react';
import { RefreshCw } from 'lucide-react';
import { dictLabel, fetchDictOptions } from '@/api/dict';
import {
  recommendationAdminApi as api,
  type RecommendationOverview,
  type RecommendationListener,
  type CursorPage,
  type RecommendationSong,
  type RecommendationRuleState,
  type RecommendationRules,
} from '@/api/qt-recommendation';
import { SectionCard } from '@/components/section-card';
import { StatCard } from '@/components/stat-card';
import {
  AnalysisMessage,
  UserMusicPanel,
  type RecommendationDictionaries,
} from '@/components/qt-recommendation/user-analysis';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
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
  const [revision, setRevision] = useState(0);
  const [overview, setOverview] = useState<RecommendationOverview | null>(null);
  const [dictionaries, setDictionaries] = useState<RecommendationDictionaries>({});
  const [error, setError] = useState('');
  useEffect(() => {
    if (!allowed) return;
    const controller = new AbortController();
    setError('');
    Promise.all([api.overview(controller.signal), fetchDictOptions(codes)])
      .then(([data, dicts]) => {
        if (!controller.signal.aborted) {
          setOverview(data.data);
          setDictionaries(dicts);
        }
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(message(err));
      });
    return () => controller.abort();
  }, [allowed, revision]);
  if (!allowed) return <AnalysisMessage error>无用户曲风推荐分析权限。</AnalysisMessage>;
  return (
    <div className="space-y-5 md:min-h-0 md:overflow-y-auto md:pr-1 md:pb-1">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="text-muted-foreground text-sm">从合格收听中理解用户，以全站曲库生成推荐。</p>
        <Button variant="outline" onClick={() => setRevision((v) => v + 1)}>
          <RefreshCw className="mr-2 size-4" />
          刷新分析
        </Button>
      </div>
      {error && <AnalysisMessage error>{error}</AnalysisMessage>}
      <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">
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
      <Tabs defaultValue="users">
        <TabsList>
          <TabsTrigger value="users">用户兴趣</TabsTrigger>
          <TabsTrigger value="catalog">共享曲库</TabsTrigger>
          <TabsTrigger value="rules">分析规则</TabsTrigger>
        </TabsList>
        <TabsContent value="users">
          <Users dictionaries={dictionaries} revision={revision} />
        </TabsContent>
        <TabsContent value="catalog">
          <Catalog dictionaries={dictionaries} revision={revision} />
        </TabsContent>
        <TabsContent value="rules">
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
      <SelectTrigger aria-label="音源平台" className="w-36">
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
}: {
  dictionaries: RecommendationDictionaries;
  revision: number;
}) {
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [after, setAfter] = useState('0');
  const [page, setPage] = useState<CursorPage<RecommendationListener> | null>(null);
  const [uid, setUid] = useState('');
  const [platform, setPlatform] = useState('');
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setPage(null);
    setError('');
    api
      .users(query, after, controller.signal)
      .then((result) => {
        if (!controller.signal.aborted) setPage(result.data);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(message(err));
      });
    return () => controller.abort();
  }, [query, after, revision]);
  return (
    <div className="grid items-start gap-5 pt-3 xl:grid-cols-[300px_minmax(0,1fr)]">
      <SectionCard title="选择用户">
        <form
          className="mb-4 flex gap-2"
          onSubmit={(e) => {
            e.preventDefault();
            setAfter('0');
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
        {error ? (
          <AnalysisMessage error>{error}</AnalysisMessage>
        ) : !page ? (
          <AnalysisMessage>正在加载用户…</AnalysisMessage>
        ) : !page.items.length ? (
          <AnalysisMessage>没有匹配的收听用户。</AnalysisMessage>
        ) : (
          <div className="space-y-1">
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
        <div className="mt-4 flex gap-2">
          <Button variant="ghost" size="sm" disabled={after === '0'} onClick={() => setAfter('0')}>
            回到首页
          </Button>
          <Button
            variant="outline"
            size="sm"
            disabled={!page?.nextAfter}
            onClick={() => {
              if (page?.nextAfter) setAfter(page.nextAfter);
            }}
          >
            下一页
          </Button>
        </div>
      </SectionCard>
      <div className="min-w-0 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span className="text-muted-foreground text-sm">
            {uid ? `用户 ID ${uid}` : '选择用户查看兴趣与推荐依据'}
          </span>
          <PlatformSelect value={platform} onChange={setPlatform} dictionaries={dictionaries} />
        </div>
        {uid ? (
          <UserMusicPanel
            uid={uid}
            platform={platform}
            dictionaries={dictionaries}
            revision={revision}
          />
        ) : (
          <SectionCard>
            <AnalysisMessage>
              从左侧选择用户。推荐会结合曲风、声学相似度、共同收听和探索候选。
            </AnalysisMessage>
          </SectionCard>
        )}
      </div>
    </div>
  );
}
function Catalog({
  dictionaries,
  revision,
}: {
  dictionaries: RecommendationDictionaries;
  revision: number;
}) {
  const [platform, setPlatform] = useState('');
  const [label, setLabel] = useState('');
  const [after, setAfter] = useState('0');
  const [page, setPage] = useState<CursorPage<RecommendationSong> | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setPage(null);
    setError('');
    api
      .catalog(platform, label, after, controller.signal)
      .then((result) => {
        if (!controller.signal.aborted) setPage(result.data);
      })
      .catch((err: unknown) => {
        if (!controller.signal.aborted) setError(message(err));
      });
    return () => controller.abort();
  }, [platform, label, after, revision]);
  return (
    <SectionCard
      className="mt-3"
      title="全站共享曲库"
      description="平台与歌曲 ID 独立保留；分析结果不包含播放地址。"
      actions={
        <>
          <PlatformSelect
            value={platform}
            onChange={(v) => {
              setPlatform(v);
              setAfter('0');
            }}
            dictionaries={dictionaries}
          />
          <Select
            value={label || 'all'}
            onValueChange={(v) => {
              setLabel(v === 'all' ? '' : v);
              setAfter('0');
            }}
          >
            <SelectTrigger className="w-36" aria-label="曲风标签">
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
      {error ? (
        <AnalysisMessage error>{error}</AnalysisMessage>
      ) : !page ? (
        <AnalysisMessage>正在加载曲库…</AnalysisMessage>
      ) : !page.items.length ? (
        <AnalysisMessage>当前筛选下没有歌曲，等待客户端上报。</AnalysisMessage>
      ) : (
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>歌曲 / 平台 ID</TableHead>
              <TableHead>推荐标签</TableHead>
              <TableHead>听感</TableHead>
              <TableHead>证据 / 规则</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {page.items.map((song) => (
              <TableRow key={song.songId}>
                <TableCell>
                  <div className="font-medium">{song.title ?? '元数据待补充'}</div>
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
                    {!Object.keys(song.analysis?.labels ?? {}).length && '未知'}
                  </div>
                </TableCell>
                <TableCell>
                  {dictLabel(dictionaries.qt_rec_energy, song.analysis?.energy ?? 'unknown')} /{' '}
                  {dictLabel(dictionaries.qt_rec_tempo, song.analysis?.tempoBand ?? 'unknown')}
                </TableCell>
                <TableCell>
                  <div>
                    {song.analysis?.evidenceCount ?? 0} 份证据 · v{song.analysis?.ruleVersion ?? 0}
                  </div>
                  <div className="text-muted-foreground text-xs">
                    {song.analysis?.evidenceFamilies.join(', ') || '待补传'}
                  </div>
                </TableCell>
              </TableRow>
            ))}
          </TableBody>
        </Table>
      )}
      <div className="mt-4 flex gap-2">
        <Button variant="ghost" disabled={after === '0'} onClick={() => setAfter('0')}>
          回到首页
        </Button>
        <Button
          variant="outline"
          disabled={!page?.nextAfter}
          onClick={() => {
            if (page?.nextAfter) setAfter(page.nextAfter);
          }}
        >
          下一页
        </Button>
      </div>
    </SectionCard>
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
