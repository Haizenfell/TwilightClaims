CREATE TABLE IF NOT EXISTS twclaims_schema (
  id TINYINT UNSIGNED PRIMARY KEY,
  version INT UNSIGNED NOT NULL,
  migration_ready BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS twclaims_nodes (
  server_id VARCHAR(128) PRIMARY KEY,
  dataset CHAR(36) NOT NULL UNIQUE,
  boot CHAR(36) NOT NULL,
  generation BIGINT NOT NULL,
  lease_until DATETIME(3) NOT NULL,
  import_boot CHAR(36) NULL,
  inventory_complete BOOLEAN NOT NULL DEFAULT FALSE,
  enrolled BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS twclaims_owners (
  owner_id CHAR(36) PRIMARY KEY,
  version BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE TABLE IF NOT EXISTS twclaims_worlds (
  server_id VARCHAR(128) NOT NULL,
  world_id CHAR(36) NOT NULL,
  world_name VARCHAR(255) NOT NULL,
  PRIMARY KEY (server_id,world_id),
  UNIQUE KEY twclaims_world_name (server_id,world_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS twclaims_claims (
  claim_id CHAR(36) PRIMARY KEY,
  server_id VARCHAR(128) NOT NULL,
  world_id CHAR(36) NOT NULL,
  wg_id VARCHAR(191) NOT NULL,
  owner_id CHAR(36) NOT NULL,
  display_number BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  status VARCHAR(24) NOT NULL,
  operation_id CHAR(36) NULL,
  snapshot LONGTEXT NOT NULL,
  UNIQUE KEY twclaims_address (server_id,world_id,wg_id),
  KEY twclaims_hosted (server_id,world_id,claim_id),
  KEY twclaims_list (owner_id,display_number,claim_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS twclaims_slots (
  owner_id CHAR(36) NOT NULL,
  display_number BIGINT NOT NULL,
  claim_id CHAR(36) NOT NULL,
  held_area BIGINT NOT NULL CHECK (held_area >= 0),
  PRIMARY KEY (owner_id,display_number),
  UNIQUE KEY twclaims_slot_claim (owner_id,claim_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
CREATE TABLE IF NOT EXISTS twclaims_jobs (
  operation_id CHAR(36) PRIMARY KEY,
  fingerprint CHAR(64) NOT NULL,
  target_server VARCHAR(128) NOT NULL,
  claim_id CHAR(36) NOT NULL,
  kind VARCHAR(40) NOT NULL,
  actor CHAR(36) NULL,
  before_json LONGTEXT NULL,
  after_json LONGTEXT NULL,
  status VARCHAR(24) NOT NULL,
  ready_at DATETIME(3) NOT NULL,
  lease_until DATETIME(3) NULL,
  boot CHAR(36) NULL,
  generation BIGINT NOT NULL DEFAULT 0,
  detail VARCHAR(512) NOT NULL DEFAULT '',
  KEY twclaims_due (target_server,status,ready_at,operation_id),
  KEY twclaims_leases (target_server,status,lease_until,operation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS twclaims_inventory (
  claim_id CHAR(36) PRIMARY KEY,
  server_id VARCHAR(128) NOT NULL,
  world_id CHAR(36) NOT NULL,
  wg_id VARCHAR(191) NOT NULL,
  owner_id CHAR(36) NOT NULL,
  preferred BIGINT NOT NULL,
  snapshot LONGTEXT NOT NULL,
  UNIQUE KEY twclaims_import_address (server_id,world_id,wg_id),
  KEY twclaims_preferred (owner_id,preferred,server_id,world_id,wg_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
