-- Período que cubre la factura del primer vencimiento. Los siguientes se calculan con la misma frecuencia.
ALTER TABLE recurring ADD COLUMN period_start date, ADD COLUMN period_end date;
ALTER TABLE recurring ADD CONSTRAINT recurring_period_check
  CHECK (num_nonnulls(period_start, period_end) IN (0, 2) AND (period_start IS NULL OR (kind = 'EXPENSE' AND period_end >= period_start)));
