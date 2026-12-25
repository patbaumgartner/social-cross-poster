-- V14: connection/bridge-failure notification events. Nullable FK so the dashboard can deep-
-- link connection health events to the accounts page. The category column gains
-- CONNECTION_FAILED|CONNECTION_RECOVERED (no CHECK constraint; categories stay code-enforced).
-- Dialect kept compatible with H2 in PostgreSQL mode (tests).
ALTER TABLE notification_event ADD COLUMN connection_id BIGINT NULL;
ALTER TABLE notification_event ADD CONSTRAINT notification_event_connection_fk FOREIGN KEY (connection_id) REFERENCES connection (id);
