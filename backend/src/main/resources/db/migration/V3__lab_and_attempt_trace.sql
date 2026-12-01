CREATE TABLE lab_templates (
 tenant_id uuid REFERENCES tenants, scenario text NOT NULL, workflow_id uuid NOT NULL, version int NOT NULL DEFAULT 1 CHECK(version=1),
 PRIMARY KEY(tenant_id,scenario), FOREIGN KEY(workflow_id,version) REFERENCES workflow_versions
);
ALTER TABLE task_attempts ADD COLUMN trace_id text CHECK(trace_id IS NULL OR length(trace_id)=32);
