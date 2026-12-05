-- kernel.scheduled_tasks für db-scheduler, mit Row Level Security
-- DDL nach der Postgres-Vorlage von db-scheduler 17.3.0 (db-scheduler/src/test/resources/postgresql_tables.sql).
-- task_data ist bytea, enthält bei uns aber JSON (JacksonSerializer), nie Java-Serialisierung.
CREATE TABLE scheduled_tasks (
    task_name            text                     NOT NULL,
    task_instance        text                     NOT NULL,
    task_data            bytea,
    execution_time       timestamp with time zone NOT NULL,
    picked               boolean                  NOT NULL,
    picked_by            text,
    last_success         timestamp with time zone,
    last_failure         timestamp with time zone,
    consecutive_failures int,
    last_heartbeat       timestamp with time zone,
    version              bigint                   NOT NULL,
    priority             smallint,
    PRIMARY KEY (task_name, task_instance)
);

CREATE INDEX execution_time_idx ON scheduled_tasks (execution_time);
CREATE INDEX last_heartbeat_idx ON scheduled_tasks (last_heartbeat);
CREATE INDEX priority_execution_time_idx ON scheduled_tasks (priority DESC, execution_time ASC);

-- FORCE: RLS gilt auch für den Owner yb_migrator.
ALTER TABLE scheduled_tasks ENABLE ROW LEVEL SECURITY;
ALTER TABLE scheduled_tasks FORCE ROW LEVEL SECURITY;

-- yb_kernel betreibt den Scheduler: Polling, Ausführung, Aufräumen.
GRANT USAGE ON SCHEMA kernel TO yb_kernel;
GRANT SELECT, INSERT, UPDATE, DELETE ON scheduled_tasks TO yb_kernel;
CREATE POLICY kernel_all ON scheduled_tasks TO yb_kernel USING (true) WITH CHECK (true);

-- Module: SchedulerClient.scheduleIfNotExists setzt genau zwei Anweisungen ab (JdbcTaskRepository.createIfNotExists):
--   select * from kernel.scheduled_tasks where task_name = ? and task_instance = ?
--   insert into kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version) values (...)
-- Die GRANTs (SELECT, INSERT) vergibt der Migrator pro Modul. Beide Policies erlauben nur Zeilen mit dem eigenen Präfix.
CREATE POLICY module_select ON scheduled_tasks FOR SELECT TO PUBLIC
    USING (split_part(task_name, '.', 1) = current_user);
CREATE POLICY module_insert ON scheduled_tasks FOR INSERT TO PUBLIC
    WITH CHECK (split_part(task_name, '.', 1) = current_user);
