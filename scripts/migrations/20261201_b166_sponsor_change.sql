-- Serialize invitation graph writers and retain effective-time F3 attribution.
CREATE TABLE IF NOT EXISTS nx_sponsor_graph_mutex (
  id TINYINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
INSERT IGNORE INTO nx_sponsor_graph_mutex(id) VALUES(1);

CREATE TABLE IF NOT EXISTS nx_sponsor_change_f3_boundary (
  owner_user_id BIGINT NOT NULL,
  order_user_id BIGINT NOT NULL,
  effective_at DATETIME(6) NOT NULL,
  before_root_id BIGINT NULL,
  before_leg CHAR(1) NULL,
  PRIMARY KEY(owner_user_id,order_user_id,effective_at),
  KEY idx_sponsor_f3_owner_effective(owner_user_id,effective_at)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS nx_sponsor_change_registration_origin (
  member_user_id BIGINT NOT NULL PRIMARY KEY,
  original_sponsor_user_id BIGINT NULL
) ENGINE=InnoDB;
