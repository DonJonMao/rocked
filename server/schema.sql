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
    ON tasks(device_id) WHERE status IN ('queued','received');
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

-- Keep cancelled assignments, including any partial report and its evidence.
-- Existing v1 databases have a predicate which reserves the device forever
-- for every status except completed. Replace it inside this migration only.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM schema_migrations WHERE version = 2) THEN
        ALTER TABLE tasks
            ADD COLUMN returned_at timestamptz,
            ADD COLUMN returned_by text,
            ADD COLUMN return_reason text,
            DROP CONSTRAINT tasks_status_check,
            ADD CONSTRAINT task_lifecycle CHECK (
                (status IN ('queued','received','completed') AND returned_at IS NULL AND
                 returned_by IS NULL AND return_reason IS NULL)
                OR (status = 'returned' AND completed_at IS NULL AND returned_at IS NOT NULL AND
                    returned_by IS NOT NULL AND return_reason IS NOT NULL AND length(trim(return_reason)) > 0)
            );
        ALTER TABLE reports DROP CONSTRAINT reports_state_check,
            ADD CONSTRAINT report_lifecycle CHECK (state IN ('awaiting_photos','complete','returned'));
        DROP INDEX one_active_task_per_device;
        CREATE UNIQUE INDEX one_active_task_per_device ON tasks(device_id) WHERE status IN ('queued','received');
        INSERT INTO schema_migrations(version) VALUES (2);
    END IF;
END $$;
