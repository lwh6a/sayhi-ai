-- SH-32: SayHi AI Fleet Hub shared D1 schema (idempotent)

CREATE TABLE IF NOT EXISTS fleet_devices (
  device TEXT PRIMARY KEY NOT NULL CHECK (device IN ('pro', 'air')),
  label TEXT NOT NULL DEFAULT '',
  capabilities TEXT NOT NULL DEFAULT '[]' CHECK (json_valid(capabilities) AND json_type(capabilities) = 'array'),
  base TEXT NOT NULL DEFAULT '',
  busy INTEGER NOT NULL DEFAULT 0 CHECK (busy IN (0,1)),
  seen INTEGER NOT NULL DEFAULT 0 CHECK (seen >= 0)
);

CREATE TABLE IF NOT EXISTS fleet_jobs (
  id TEXT PRIMARY KEY NOT NULL CHECK (
    length(id) = 36 AND
    substr(id, 9, 1) = '-' AND substr(id, 14, 1) = '-' AND
    substr(id, 19, 1) = '-' AND substr(id, 24, 1) = '-' AND
    length(replace(id, '-', '')) = 32 AND replace(id, '-', '') NOT GLOB '*[^0-9a-f]*'
  ),
  project TEXT NOT NULL DEFAULT 'sayhi-ai-zero' CHECK (project = 'sayhi-ai-zero'),
  title TEXT NOT NULL DEFAULT '',
  brief TEXT NOT NULL DEFAULT '',
  base TEXT NOT NULL CHECK (length(base) = 40 AND base NOT GLOB '*[^0-9a-f]*'),
  scope TEXT NOT NULL DEFAULT 'all' CHECK (scope IN ('all', 'web', 'core', 'docs')),
  kind TEXT NOT NULL DEFAULT 'develop' CHECK (kind IN ('develop', 'probe')),
  target TEXT NOT NULL DEFAULT '' CHECK (target IN ('', 'pro', 'air')),
  status TEXT NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'leased', 'running', 'done', 'failed', 'reconcile')),
  device TEXT NOT NULL DEFAULT '' CHECK (device IN ('', 'pro', 'air')),
  attempt TEXT NOT NULL DEFAULT '',
  lease_until INTEGER NOT NULL DEFAULT 0 CHECK (lease_until >= 0),
  created INTEGER NOT NULL DEFAULT 0 CHECK (created >= 0),
  updated INTEGER NOT NULL DEFAULT 0 CHECK (updated >= 0),
  result TEXT NOT NULL DEFAULT '',
  run_id TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS fleet_receipts (
  attempt TEXT NOT NULL DEFAULT '',
  call_id TEXT NOT NULL DEFAULT '',
  job_id TEXT NOT NULL DEFAULT '',
  device TEXT NOT NULL CHECK (device IN ('pro', 'air')),
  model TEXT NOT NULL DEFAULT '',
  input_tokens INTEGER NOT NULL DEFAULT -1 CHECK (input_tokens >= -1),
  output_tokens INTEGER NOT NULL DEFAULT -1 CHECK (output_tokens >= -1),
  cache_read INTEGER NOT NULL DEFAULT -1 CHECK (cache_read >= -1),
  cache_write INTEGER NOT NULL DEFAULT -1 CHECK (cache_write >= -1),
  total INTEGER NOT NULL DEFAULT -1 CHECK (total >= -1),
  recorded INTEGER NOT NULL DEFAULT 0 CHECK (recorded >= 0),
  PRIMARY KEY (attempt, call_id),
  UNIQUE (job_id, call_id),
  FOREIGN KEY (job_id) REFERENCES fleet_jobs(id)
);

CREATE INDEX IF NOT EXISTS idx_fleet_jobs_created
  ON fleet_jobs (created DESC);

CREATE INDEX IF NOT EXISTS idx_fleet_jobs_claim
  ON fleet_jobs (status, target, created);

CREATE INDEX IF NOT EXISTS idx_fleet_jobs_device_lease
  ON fleet_jobs (device, status, lease_until);

CREATE INDEX IF NOT EXISTS idx_fleet_receipts_job_id
  ON fleet_receipts (job_id);
