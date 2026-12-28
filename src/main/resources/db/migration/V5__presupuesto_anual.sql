-- Lo presupuestado para cada recurrente, mes a mes. Queda fijo aunque después cambie el valor del recurrente:
-- así se puede comparar lo planeado con lo pagado.
CREATE TABLE recurring_budget (
  recurring_id uuid NOT NULL REFERENCES recurring ON DELETE CASCADE,
  month date NOT NULL CHECK (extract(day FROM month) = 1),
  amount numeric(19,2) NOT NULL CHECK (amount >= 0),
  PRIMARY KEY (recurring_id, month)
);
