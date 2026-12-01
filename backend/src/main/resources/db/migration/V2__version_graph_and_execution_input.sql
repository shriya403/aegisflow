-- Retain the immutable JSON document for import/export and index its dependency edges relationally.
CREATE TABLE workflow_nodes (
 workflow_id uuid NOT NULL, version integer NOT NULL, node_id text NOT NULL, handler text NOT NULL,
 PRIMARY KEY(workflow_id,version,node_id), FOREIGN KEY(workflow_id,version) REFERENCES workflow_versions
);
CREATE TABLE workflow_edges (
 workflow_id uuid NOT NULL, version integer NOT NULL, source text NOT NULL, target text NOT NULL, condition boolean,
 PRIMARY KEY(workflow_id,version,source,target),
 FOREIGN KEY(workflow_id,version,source) REFERENCES workflow_nodes,
 FOREIGN KEY(workflow_id,version,target) REFERENCES workflow_nodes
);
CREATE INDEX workflow_edges_incoming ON workflow_edges(workflow_id,version,target);
CREATE FUNCTION index_workflow_graph(w uuid,v integer,d jsonb) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO workflow_nodes SELECT w,v,n->>'id',n->>'type' FROM jsonb_array_elements(d->'nodes') n;
 INSERT INTO workflow_edges SELECT w,v,e->>'from',e->>'to',(e->>'when')::boolean FROM jsonb_array_elements(d->'edges') e;
END $$;
SELECT index_workflow_graph(workflow_id,version,definition) FROM workflow_versions;
CREATE FUNCTION inserted_workflow_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM index_workflow_graph(NEW.workflow_id,NEW.version,NEW.definition); RETURN NEW; END $$;
CREATE TRIGGER index_graph AFTER INSERT ON workflow_versions FOR EACH ROW EXECUTE FUNCTION inserted_workflow_version();
CREATE FUNCTION protect_workflow_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'A workflow version is immutable'; END $$;
CREATE TRIGGER immutable_versions BEFORE UPDATE ON workflow_versions FOR EACH ROW EXECUTE FUNCTION protect_workflow_version();
ALTER TABLE workflow_executions ADD COLUMN input jsonb NOT NULL DEFAULT '[4,7,12]'::jsonb CHECK(jsonb_typeof(input)='array');
ALTER TABLE workflow_executions ADD COLUMN request_hash text;
ALTER TABLE workflow_executions ADD COLUMN lab_scenario text;
ALTER TABLE workflow_executions ADD COLUMN worker_slot_limit integer CHECK(worker_slot_limit>0);
ALTER TABLE task_executions ADD COLUMN input jsonb;
CREATE INDEX attempts_recent ON task_attempts(started_at);
CREATE INDEX events_kind ON execution_events(kind);
CREATE INDEX tasks_run_state ON task_executions(run_id,status);
