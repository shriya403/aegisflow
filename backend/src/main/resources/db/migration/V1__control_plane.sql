CREATE TABLE tenants (
 id uuid PRIMARY KEY, name text NOT NULL, demo boolean NOT NULL DEFAULT false, weight int NOT NULL DEFAULT 1 CHECK(weight>0),
 quota int NOT NULL DEFAULT 8 CHECK(quota>0), created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE users (id uuid PRIMARY KEY, username text UNIQUE NOT NULL, password_hash text, display_name text NOT NULL);
CREATE TABLE tenant_memberships (tenant_id uuid REFERENCES tenants, user_id uuid REFERENCES users, role text NOT NULL CHECK(role IN ('PLATFORM_ADMIN','TENANT_ADMIN','WORKFLOW_DESIGNER','OPERATOR','APPROVER','VIEWER')), PRIMARY KEY(tenant_id,user_id));
CREATE TABLE sessions (digest text PRIMARY KEY, tenant_id uuid NOT NULL, user_id uuid NOT NULL, expires_at timestamptz NOT NULL, FOREIGN KEY(tenant_id,user_id) REFERENCES tenant_memberships);
CREATE INDEX session_expiry ON sessions(expires_at);
CREATE TABLE workflows (id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants, name text NOT NULL, current_version int NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX workflows_owner ON workflows(tenant_id,created_at DESC);
CREATE TABLE workflow_versions (workflow_id uuid REFERENCES workflows, version int, definition jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(workflow_id,version));
CREATE TABLE workflow_executions (id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants, workflow_id uuid NOT NULL, version int NOT NULL, status text NOT NULL CHECK(status IN ('QUEUED','RUNNING','PAUSED','SUCCEEDED','FAILED','CANCELLED')), request_key text, created_at timestamptz NOT NULL DEFAULT now(), scheduled_at timestamptz NOT NULL DEFAULT now(), started_at timestamptz, ended_at timestamptz, deadline timestamptz NOT NULL, FOREIGN KEY(workflow_id,version) REFERENCES workflow_versions, UNIQUE(tenant_id,request_key));
CREATE INDEX executions_owner ON workflow_executions(tenant_id,created_at DESC);
CREATE INDEX executions_due ON workflow_executions(status,scheduled_at);
CREATE TABLE worker_instances (id text PRIMARY KEY, slots int NOT NULL, cpu int NOT NULL, memory_mb int NOT NULL, capabilities text NOT NULL, heartbeat timestamptz NOT NULL, draining boolean NOT NULL DEFAULT false);
CREATE TABLE task_executions (
 run_id uuid REFERENCES workflow_executions, node_id text, type text NOT NULL, status text NOT NULL CHECK(status IN ('PENDING','READY','LEASED','RUNNING','RETRY_WAIT','SUCCEEDED','FAILED','SKIPPED','CANCELLED','DEAD_LETTERED')), priority int NOT NULL, duration_ms int NOT NULL, timeout_ms int NOT NULL, max_attempts int NOT NULL, cpu int NOT NULL, memory_mb int NOT NULL, critical_ms bigint NOT NULL,
 attempt int NOT NULL DEFAULT 0, fence uuid, worker_id text REFERENCES worker_instances, lease_until timestamptz, timeout_at timestamptz, abandoned boolean NOT NULL DEFAULT false, ready_at timestamptz, started_at timestamptz, ended_at timestamptz, output jsonb, PRIMARY KEY(run_id,node_id)
);
CREATE INDEX task_dispatch ON task_executions(ready_at) WHERE status='READY';
CREATE INDEX task_recovery ON task_executions(lease_until) WHERE status IN ('LEASED','RUNNING');
CREATE INDEX task_worker ON task_executions(worker_id,status);
CREATE TABLE task_attempts (run_id uuid, node_id text, attempt int, worker_id text NOT NULL REFERENCES worker_instances, started_at timestamptz NOT NULL DEFAULT now(), ended_at timestamptz, outcome text, PRIMARY KEY(run_id,node_id,attempt), FOREIGN KEY(run_id,node_id) REFERENCES task_executions);
CREATE TABLE execution_events (id bigserial PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants, run_id uuid REFERENCES workflow_executions, node_id text, kind text NOT NULL, detail text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX events_feed ON execution_events(tenant_id,id);
CREATE INDEX events_run ON execution_events(run_id,id);
CREATE TABLE dead_letter_tasks (run_id uuid, node_id text, reason text NOT NULL, created_at timestamptz DEFAULT now(), PRIMARY KEY(run_id,node_id), FOREIGN KEY(run_id,node_id) REFERENCES task_executions);
CREATE TABLE audit_logs (id bigserial PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenants, actor text NOT NULL, action text NOT NULL, subject text NOT NULL, created_at timestamptz DEFAULT now());
CREATE INDEX audit_owner ON audit_logs(tenant_id,id DESC);
