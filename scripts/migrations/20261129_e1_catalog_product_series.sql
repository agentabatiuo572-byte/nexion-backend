-- Leave the delivery and capacity series_code intact. Existing SKUs use it as their default catalog series.
SET @catalog_series_ddl = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'nx_product' AND COLUMN_NAME = 'catalog_series_code'),
  'SELECT 1',
  'ALTER TABLE nx_product ADD COLUMN catalog_series_code VARCHAR(32) NULL'
);
PREPARE catalog_series_statement FROM @catalog_series_ddl;
EXECUTE catalog_series_statement;
DEALLOCATE PREPARE catalog_series_statement;
