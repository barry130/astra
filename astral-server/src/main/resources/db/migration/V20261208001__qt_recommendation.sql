-- Listening-derived recommendations. No media URLs or audio are stored.
CREATE TABLE qt_rec_song (
    id BIGINT PRIMARY KEY NOT NULL,
    platform VARCHAR(16) NOT NULL,
    track_id VARCHAR(256) NOT NULL,
    title VARCHAR(512),
    artists_json TEXT,
    album VARCHAR(512),
    duration_ms BIGINT,
    recording_version VARCHAR(128),
    isrc VARCHAR(32),
    analysis_json TEXT,
    tags_json TEXT NOT NULL DEFAULT '[]',
    energy VARCHAR(24),
    tempo_band VARCHAR(24),
    rule_version INTEGER NOT NULL DEFAULT 0,
    play_count BIGINT NOT NULL DEFAULT 0,
    last_played_at BIGINT,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_song_key ON qt_rec_song (platform, track_id);
CREATE INDEX idx_qt_rec_song_popular ON qt_rec_song (platform, play_count);
CREATE INDEX idx_qt_rec_song_energy ON qt_rec_song (energy, play_count);
CREATE INDEX idx_qt_rec_song_rule ON qt_rec_song (rule_version, id);

CREATE TABLE qt_rec_event (
    id BIGINT PRIMARY KEY NOT NULL,
    uid BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    kind VARCHAR(12) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    details TEXT,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_event_key ON qt_rec_event (uid, kind, event_id);
CREATE INDEX idx_qt_rec_event_song ON qt_rec_event (song_id);

CREATE TABLE qt_rec_user_song (
    id BIGINT PRIMARY KEY NOT NULL,
    uid BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    play_count BIGINT NOT NULL DEFAULT 0,
    listened_ms BIGINT NOT NULL DEFAULT 0,
    completed_count BIGINT NOT NULL DEFAULT 0,
    first_played_at BIGINT NOT NULL,
    last_played_at BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_user_song_key ON qt_rec_user_song (uid, song_id);
CREATE INDEX idx_qt_rec_user_recent ON qt_rec_user_song (uid, last_played_at);
CREATE INDEX idx_qt_rec_song_users ON qt_rec_user_song (song_id, play_count, uid);

CREATE TABLE qt_rec_evidence (
    id BIGINT PRIMARY KEY NOT NULL,
    uid BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    evidence_key VARCHAR(96) NOT NULL,
    analyzed_at BIGINT NOT NULL,
    payload TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_evidence_key ON qt_rec_evidence (song_id, uid, evidence_key);
CREATE INDEX idx_qt_rec_evidence_recent ON qt_rec_evidence (song_id, analyzed_at);
CREATE INDEX idx_qt_rec_evidence_uid ON qt_rec_evidence (uid);

CREATE TABLE qt_rec_result (
    id BIGINT PRIMARY KEY NOT NULL,
    uid BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    cache_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    recommendation_id VARCHAR(64) NOT NULL,
    mode VARCHAR(12) NOT NULL,
    payload TEXT NOT NULL,
    expires_at BIGINT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_result_key ON qt_rec_result (uid, cache_key);
CREATE UNIQUE INDEX uk_qt_rec_result_id ON qt_rec_result (recommendation_id);
CREATE INDEX idx_qt_rec_result_expiry ON qt_rec_result (expires_at);
CREATE INDEX idx_qt_rec_result_user ON qt_rec_result (uid, create_time);

CREATE TABLE qt_rec_preference (
    id BIGINT PRIMARY KEY NOT NULL,
    uid BIGINT NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    song_id BIGINT NOT NULL REFERENCES qt_rec_song(id) ON DELETE CASCADE,
    value VARCHAR(16) NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_preference_key ON qt_rec_preference (uid, song_id);

CREATE TABLE qt_rec_rule (
    id BIGINT PRIMARY KEY NOT NULL,
    rule_key VARCHAR(32) NOT NULL,
    version INTEGER NOT NULL,
    payload TEXT NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_qt_rec_rule_key ON qt_rec_rule (rule_key);

CREATE INDEX idx_qt_rec_song_tags ON qt_rec_song USING gin ((tags_json::jsonb));
CREATE INDEX idx_qt_rec_song_global_popular ON qt_rec_song (play_count DESC,id);
CREATE INDEX idx_qt_rec_user_favorite ON qt_rec_user_song (uid,play_count DESC,song_id);
