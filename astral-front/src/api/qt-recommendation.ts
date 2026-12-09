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
export interface CursorPage<T> {
  items: T[];
  nextAfter: string | null;
}
export interface UserMusicAnalysis {
  uid: string;
  sampledSongs: number;
  interests: Record<string, number>;
  history: { song: RecommendationSong; plays: number; listenedMs: number; lastPlayedAt: number }[];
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
  users: (search = '', after = '0', signal?: AbortSignal) =>
    request.get<CursorPage<RecommendationListener>>(`${base}/users`, {
      params: { search, after },
      signal,
    }),
  catalog: (platform = '', label = '', after = '0', signal?: AbortSignal) =>
    request.get<CursorPage<RecommendationSong>>(`${base}/catalog`, {
      params: { after, ...(platform ? { platform } : {}), ...(label ? { label } : {}) },
      signal,
    }),
  analysis: (uid: string, signal?: AbortSignal) =>
    request.get<UserMusicAnalysis>(`${base}/users/${encodeURIComponent(uid)}/analysis`, { signal }),
  preview: (
    uid: string,
    platforms: string[],
    taste: RecommendationTaste = 'heart',
    signal?: AbortSignal,
  ) =>
    request.post<RecommendationPreview>(
      `${base}/users/${encodeURIComponent(uid)}/preview`,
      { platforms, taste, limit: 20, excludeSongIds: [] },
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
