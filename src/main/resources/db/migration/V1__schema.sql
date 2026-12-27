CREATE TABLE write_guard (id INT PRIMARY KEY);
INSERT INTO write_guard VALUES (1);
CREATE TABLE business_document (
  kind VARCHAR(20) NOT NULL,
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  origin BIGINT,
  body JSON NOT NULL,
  UNIQUE KEY one_origin(kind,origin),
  INDEX list_documents(kind,id)
);
CREATE TABLE stock (part_id BIGINT PRIMARY KEY, quantity BIGINT NOT NULL CHECK (quantity >= 0));
CREATE TABLE stock_ledger (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, part_id BIGINT NOT NULL, delta BIGINT NOT NULL,
 before_qty BIGINT NOT NULL, after_qty BIGINT NOT NULL, source VARCHAR(20) NOT NULL,
 source_id BIGINT NOT NULL, actor VARCHAR(64) NOT NULL, happened_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE KEY one_post(source, source_id, part_id), INDEX stock_history(part_id,id)
);
CREATE TABLE command_result (
 actor VARCHAR(64) NOT NULL, action VARCHAR(100) NOT NULL, idem_key VARCHAR(128) NOT NULL,
 fingerprint CHAR(64) NOT NULL, result JSON NOT NULL, PRIMARY KEY(actor,action,idem_key)
);
CREATE TABLE business_event (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 kind VARCHAR(20) NOT NULL, document_id BIGINT NOT NULL, action VARCHAR(50) NOT NULL,
 actor VARCHAR(64) NOT NULL, source VARCHAR(15) NOT NULL,
 snapshot JSON NOT NULL, happened_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6),
 INDEX document_history(kind,document_id,id)
);
