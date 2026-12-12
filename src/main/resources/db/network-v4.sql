UPDATE twclaims_schema SET migration_ready=1 WHERE id=1;
UPDATE twclaims_nodes SET import_boot=NULL, inventory_complete=0 WHERE enrolled=0;
DELETE FROM twclaims_inventory WHERE server_id IN (SELECT server_id FROM twclaims_nodes WHERE enrolled=0);
DELETE FROM twclaims_worlds WHERE server_id IN (SELECT server_id FROM twclaims_nodes WHERE enrolled=0);
ALTER TABLE twclaims_inventory ADD INDEX IF NOT EXISTS twclaims_node_inventory (server_id,owner_id,world_id,wg_id);
