CREATE TABLE IF NOT EXISTS schema_migrations (
    version integer PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS catalog (
    kind text NOT NULL, id text NOT NULL, payload jsonb NOT NULL,
    PRIMARY KEY(kind, id)
);
CREATE TABLE IF NOT EXISTS tasks (
    id text PRIMARY KEY, device_id text NOT NULL, request jsonb NOT NULL,
    envelope jsonb NOT NULL, status text NOT NULL DEFAULT 'queued'
        CHECK(status IN ('queued', 'received', 'completed')),
    created_at timestamptz NOT NULL DEFAULT now(), received_at timestamptz, completed_at timestamptz
);
CREATE UNIQUE INDEX IF NOT EXISTS one_active_task_per_device
    ON tasks(device_id) WHERE status <> 'completed';
CREATE TABLE IF NOT EXISTS reports (
    task_id text PRIMARY KEY, device_id text NOT NULL, payload jsonb NOT NULL,
    digest text NOT NULL, state text NOT NULL DEFAULT 'awaiting_photos'
        CHECK(state IN ('awaiting_photos', 'complete')),
    received_at timestamptz NOT NULL DEFAULT now(), finalized_at timestamptz
);
CREATE TABLE IF NOT EXISTS photos (
    task_id text NOT NULL REFERENCES reports(task_id), photo_id text NOT NULL,
    step_id text NOT NULL, metadata jsonb NOT NULL, storage_key text,
    uploaded_at timestamptz, PRIMARY KEY(task_id, photo_id)
);
CREATE TABLE IF NOT EXISTS audit_events (
    id bigserial PRIMARY KEY, actor text NOT NULL, task_id text NOT NULL,
    action text NOT NULL, occurred_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO schema_migrations(version) VALUES (1) ON CONFLICT DO NOTHING;
