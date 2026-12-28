CREATE FUNCTION notify_client_catalog_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('plateview_catalog_changed', '');
    RETURN NULL;
END;
$$;

CREATE TRIGGER notify_client_catalog_change
AFTER UPDATE ON client_catalog_state
FOR EACH ROW
WHEN ((OLD.vehicle_revision, OLD.work_order_revision, OLD.wechat_message_revision,
       OLD.attachment_manifest_revision, OLD.rebuild_generation) IS DISTINCT FROM
      (NEW.vehicle_revision, NEW.work_order_revision, NEW.wechat_message_revision,
       NEW.attachment_manifest_revision, NEW.rebuild_generation))
EXECUTE FUNCTION notify_client_catalog_change();
