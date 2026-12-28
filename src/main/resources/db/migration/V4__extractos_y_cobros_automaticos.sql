-- Extracto de cada período de una tarjeta. Lo pagado no se guarda: se suma de los pagos posteriores al corte.
CREATE TABLE card_statement (
  account_id uuid NOT NULL REFERENCES account ON DELETE CASCADE,
  cut_date date NOT NULL,
  period_start date NOT NULL,
  due_date date NOT NULL,
  total numeric(19,2) NOT NULL CHECK (total >= 0),
  minimum numeric(19,2) CHECK (minimum >= 0 AND minimum <= total),
  PRIMARY KEY (account_id, cut_date),
  CHECK (period_start <= cut_date AND due_date > cut_date)
);

-- Desde esta fecha FLUIA registra sola cada cobro. Nulo: la persona lo confirma.
ALTER TABLE recurring ADD COLUMN auto_since date;
ALTER TABLE recurring ADD CONSTRAINT recurring_auto_check
  CHECK (auto_since IS NULL OR (kind = 'EXPENSE' AND account_id IS NOT NULL AND category_id IS NOT NULL AND amount > 0));
