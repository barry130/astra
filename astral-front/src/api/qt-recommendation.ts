import { request } from './client';

export interface Signal<T> {
  value: T;
  source: string | null;
  score: number | null;
}
export interface SongAnalysis {
  labels: Record<string, number>;
  energy: string;
  energyScore: number | null;
  tempoBand: string;
  mood: string;
  bpm: Signal<number> | null;
  vocal: Signal<string> | null;
  language: Signal<string> | null;
  ruleVersion: number;
  evidenceCount: number;
  evidenceFamilies: string[];
}
export interface RecommendationSong {
  songId: string;
  platform: string;
  trackId: string;
  title: string | null;
  artists: string[];
  album: string | null;
  picUrl: string | null;
  durationMs: number | null;
  recordingVersion: string | null;
  isrc: string | null;
  analysis: SongAnalysis | null;
}
export interface RecommendationOverview {
  songs: number;
  analyzedSongs: number;
  listeners: number;
  qualifiedPlays: number;
  pendingAnalysis: number;
  ruleVersion: number;
}
export interface RecommendationListener {
  uid: string;
  username: string;
  songs: number;
  plays: number;
  lastPlayedAt: number;
}
export interface RecommendationPage<T> {
  items: T[];
  pageNum: number;
  pageSize: number;
  total: number;
}
export interface RecommendationHistory {
  song: RecommendationSong;
  plays: number;
  listenedMs: number;
  completedCount: number;
  lastPlayedAt: number;
}
export interface UserMusicAnalysis {
  uid: string;
  sampledSongs: number;
  interests: Record<string, number>;
  history: RecommendationHistory[];
  historyPageNum: number;
  historyPageSize: number;
  historyTotal: number;
}
export interface CatalogEdit {
  title: string | null;
  artists: string[];
  album: string | null;
  picUrl: string | null;
  durationMs: number | null;
  recordingVersion: string | null;
  isrc: string | null;
}
export interface HistoryEdit {
  playCount: number;
  listenedMs: number;
  completedCount: number;
}
export type RecommendationTaste = 'heart' | 'familiar' | 'explore';

export interface RecommendationPreview {
  recommendationId: string;
  mode: string;
  taste: RecommendationTaste;
  date: string;
  ruleVersion: number;
  coldStart: boolean;
  status: string;
  expiresAt: number;
  items: (Omit<RecommendationSong, 'analysis'> & { score: number; reason: string })[];
}
export interface RecommendationRules {
  calmMax: number;
  energeticMin: number;
  bpmConfidence: number;
  centroidFloor: number;
  centroidSpan: number;
  onsetScale: number;
  halfLifeDays: number;
}
export interface RecommendationRuleState {
  version: number;
  rules: RecommendationRules;
}
const base = '/api/v1/admin/qt/recommend';

export const recommendationAdminApi = {
  overview: (signal?: AbortSignal) =>
    request.get<RecommendationOverview>(`${base}/overview`, { signal }),
  users: (search = '', pageNum = 1, pageSize = 20, signal?: AbortSignal) =>
    request.get<RecommendationPage<RecommendationListener>>(`${base}/users`, {
      params: { search, pageNum, pageSize },
      signal,
    }),
  catalog: (platform = '', label = '', pageNum = 1, pageSize = 20, signal?: AbortSignal) =>
    request.get<RecommendationPage<RecommendationSong>>(`${base}/catalog`, {
      params: { pageNum, pageSize, ...(platform ? { platform } : {}), ...(label ? { label } : {}) },
      signal,
    }),
  analysis: (uid: string, pageNum = 1, pageSize = 20, signal?: AbortSignal) =>
    request.get<UserMusicAnalysis>(`${base}/users/${encodeURIComponent(uid)}/analysis`, {
      params: { pageNum, pageSize },
      signal,
    }),
  preview: (
    uid: string,
    platforms: string[],
    taste: RecommendationTaste = 'heart',
    nonce = '',
    signal?: AbortSignal,
  ) =>
    request.post<RecommendationPreview>(
      `${base}/users/${encodeURIComponent(uid)}/preview`,
      { platforms, taste, limit: 20, excludeSongIds: [] },
      { params: nonce ? { nonce } : {}, signal },
    ),
  updateCatalog: (songId: string, input: CatalogEdit, signal?: AbortSignal) =>
    request.put<RecommendationSong>(`${base}/catalog/${encodeURIComponent(songId)}`, input, {
      signal,
    }),
  deleteCatalog: (songId: string, signal?: AbortSignal) =>
    request.delete<boolean>(`${base}/catalog/${encodeURIComponent(songId)}`, { signal }),
  updateHistory: (uid: string, songId: string, input: HistoryEdit, signal?: AbortSignal) =>
    request.put<RecommendationHistory>(
      `${base}/users/${encodeURIComponent(uid)}/history/${encodeURIComponent(songId)}`,
      input,
      { signal },
    ),
  deleteHistory: (uid: string, songId: string, signal?: AbortSignal) =>
    request.delete<boolean>(
      `${base}/users/${encodeURIComponent(uid)}/history/${encodeURIComponent(songId)}`,
      { signal },
    ),
  rules: (signal?: AbortSignal) =>
    request.get<RecommendationRuleState>(`${base}/rules`, { signal }),
  saveRules: ({ version, rules: r }: RecommendationRuleState, signal?: AbortSignal) =>
    request.put<RecommendationRuleState>(
      `${base}/rules`,
      {
        version,
        rules: {
          calmMax: r.calmMax,
          energeticMin: r.energeticMin,
          bpmConfidence: r.bpmConfidence,
          centroidFloor: r.centroidFloor,
          centroidSpan: r.centroidSpan,
          onsetScale: r.onsetScale,
          halfLifeDays: r.halfLifeDays,
        },
      },
      { signal },
    ),
  reanalyze: (signal?: AbortSignal) =>
    request.post<number>(`${base}/reanalyze`, undefined, { params: { limit: 100 }, signal }),
};
