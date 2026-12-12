CREATE TABLE IF NOT EXISTS twclaims_budget_requests (
  request_id CHAR(36) PRIMARY KEY,
  owner_id CHAR(36) NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  responder VARCHAR(128) NULL,
  boot CHAR(36) NULL,
  purchased INT NULL,
  hours INT NULL,
  rate INT NULL,
  KEY twclaims_budget_owner (owner_id,responder,expires_at),
  KEY twclaims_budget_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
