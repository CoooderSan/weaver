CREATE UNIQUE INDEX uq_outbox_run_cancel
    ON outbox_event(aggregate_id, event_type)
    WHERE event_type = 'run.cancel';
