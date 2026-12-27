-- Reglas con vigencia y fuente. Para cambiar una tarifa se cierra la fila vigente (valid_to) y se agrega otra.
INSERT INTO tax_rule (code, rate, valid_from, source) VALUES
  ('GMF', 0.004, '2007-01-01', 'Estatuto Tributario, arts. 871 y 872: 4 por mil');
-- Exención de traslados entre cuentas propias en entidades distintas: aprobada por el Congreso en diciembre de 2026,
-- pendiente de sanción y publicación cuando se escribió esta migración. Al confirmarse, agregar:
--   INSERT INTO tax_rule VALUES ('GMF_OWN_TRANSFER_EXEMPT', 0, '<fecha>', NULL, '<ley y artículo>');
