-- Tipos de crédito: lista común y, aparte, lo que cada hogar cambia o agrega.
CREATE TABLE loan_type_catalog (
  code text PRIMARY KEY,
  name text NOT NULL,
  description text NOT NULL
);
INSERT INTO loan_type_catalog (code, name, description) VALUES
  ('MORTGAGE', 'Hipotecario', 'Compra de vivienda con el inmueble como garantía. La cuota suele incluir seguros.'),
  ('HOUSING_LEASE', 'Leasing habitacional', 'Pagas un canon por la vivienda y al final puedes comprarla.'),
  ('VEHICLE', 'Vehículo', 'Compra de carro o moto. Suele llevar prenda y seguros.'),
  ('PERSONAL', 'Libre inversión', 'Dinero para lo que necesites, sin destino fijo.'),
  ('PAYROLL', 'Libranza', 'La cuota se descuenta de tu salario o pensión.'),
  ('CONSOLIDATION', 'Compra de cartera', 'Un crédito nuevo que recoge otras deudas.'),
  ('EDUCATION', 'Educativo', 'Matrícula y estudios.'),
  ('REVOLVING', 'Rotativo', 'Cupo que se libera a medida que pagas.'),
  ('MICROCREDIT', 'Microcrédito', 'Préstamo pequeño para un negocio propio.'),
  ('BUSINESS', 'Negocio o empresa', 'Capital de trabajo, equipos o inversión del negocio.'),
  ('INFORMAL', 'Con una persona', 'Préstamo de un familiar, amigo o conocido.'),
  ('OTHER', 'Otro', 'Cualquier crédito que no encaje en los demás.');

CREATE TABLE loan_type (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  catalog_code text REFERENCES loan_type_catalog,
  name text NOT NULL,
  description text,
  hidden boolean NOT NULL DEFAULT false,
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (household_id, catalog_code)
);
CREATE UNIQUE INDEX ux_loan_type_name ON loan_type (household_id, lower(name));

ALTER TABLE loan_detail DROP CONSTRAINT loan_detail_loan_type_check;
ALTER TABLE loan_detail
  ADD CONSTRAINT loan_detail_loan_type_fkey FOREIGN KEY (loan_type) REFERENCES loan_type_catalog,
  ADD COLUMN loan_type_id uuid REFERENCES loan_type,
  ADD COLUMN agreed_installments int CHECK (agreed_installments BETWEEN 1 AND 600),
  ADD COLUMN last_digits text CHECK (last_digits ~ '^[0-9]{1,4}$'),
  ADD COLUMN rate_behavior text CHECK (rate_behavior IN ('FIXED','VARIABLE')),
  ADD COLUMN day_count text NOT NULL DEFAULT 'MONTH' CHECK (day_count IN ('MONTH','DAYS_360','DAYS_365'));

-- interest es el interés total del pago; late_interest, la parte que fue de mora.
ALTER TABLE txn
  ADD COLUMN late_interest numeric(19,2) NOT NULL DEFAULT 0,
  ADD CONSTRAINT txn_late_interest_check CHECK (late_interest >= 0 AND late_interest <= interest);
