-- Importaciones hechas con las plantillas de FLUIA.
ALTER TABLE import_batch DROP CONSTRAINT import_batch_layout_check,
  ADD CONSTRAINT import_batch_layout_check CHECK (layout IN ('BUDGET','TABLE','TEMPLATE'));
