-- FLUIA: esquema inicial. El hogar (household) es la unidad de aislamiento de datos.
CREATE TABLE app_user (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  email text NOT NULL,
  password_hash text NOT NULL,
  full_name text NOT NULL,
  currency char(3) NOT NULL DEFAULT 'COP',
  locale text NOT NULL DEFAULT 'es-CO',
  time_zone text NOT NULL DEFAULT 'America/Bogota',
  mfa_enabled boolean NOT NULL DEFAULT false,
  failed_logins int NOT NULL DEFAULT 0,
  locked_until timestamptz,
  privacy_accepted_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_user_email ON app_user (lower(email));

CREATE TABLE user_session (
  token_hash text PRIMARY KEY,
  user_id uuid NOT NULL REFERENCES app_user ON DELETE CASCADE,
  created_at timestamptz NOT NULL DEFAULT now(),
  last_seen_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL
);
CREATE INDEX ix_session_user ON user_session (user_id);

CREATE TABLE password_reset (
  token_hash text PRIMARY KEY,
  user_id uuid NOT NULL REFERENCES app_user ON DELETE CASCADE,
  expires_at timestamptz NOT NULL,
  used_at timestamptz
);

CREATE TABLE plan (
  code text PRIMARY KEY,
  name text NOT NULL,
  max_members int NOT NULL,
  max_accounts int NOT NULL,
  features text NOT NULL DEFAULT ''
);
INSERT INTO plan VALUES
  ('FREE','Gratuito',1,5,'CORE'),
  ('PRO','Personal Pro',1,100,'CORE,IMPORT,SIMULATORS'),
  ('FAMILY','Familiar',8,200,'CORE,IMPORT,SIMULATORS,SHARED');

CREATE TABLE household (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  name text NOT NULL,
  created_by uuid NOT NULL REFERENCES app_user,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE subscription (
  household_id uuid PRIMARY KEY REFERENCES household ON DELETE CASCADE,
  plan_code text NOT NULL REFERENCES plan,
  status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','CANCELLED')),
  started_at timestamptz NOT NULL DEFAULT now(),
  current_period_end timestamptz
);
CREATE TABLE household_member (
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  user_id uuid NOT NULL REFERENCES app_user ON DELETE CASCADE,
  role text NOT NULL CHECK (role IN ('OWNER','ADMIN','MEMBER','VIEWER')),
  joined_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (household_id, user_id)
);
CREATE INDEX ix_member_user ON household_member (user_id);
CREATE TABLE household_invite (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  email text NOT NULL,
  role text NOT NULL CHECK (role IN ('ADMIN','MEMBER','VIEWER')),
  invited_by uuid NOT NULL REFERENCES app_user,
  status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','ACCEPTED','DECLINED','REVOKED')),
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_invite_pending ON household_invite (household_id, lower(email)) WHERE status='PENDING';

CREATE TABLE category (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  parent_id uuid,
  kind text NOT NULL CHECK (kind IN ('INCOME','EXPENSE')),
  name text NOT NULL,
  system_code text,
  archived boolean NOT NULL DEFAULT false,
  UNIQUE (id, household_id),
  FOREIGN KEY (parent_id, household_id) REFERENCES category (id, household_id)
);
CREATE UNIQUE INDEX ux_category_name ON category (household_id, kind, coalesce(parent_id,'00000000-0000-0000-0000-000000000000'::uuid), lower(name));
CREATE UNIQUE INDEX ux_category_code ON category (household_id, system_code) WHERE system_code IS NOT NULL;

-- Cuentas: activos (saldo positivo) y pasivos (saldo negativo = deuda).
CREATE TABLE account (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  owner_id uuid NOT NULL REFERENCES app_user,
  name text NOT NULL,
  type text NOT NULL CHECK (type IN ('CASH','BANK','SAVINGS','WALLET','CREDIT_CARD','LOAN')),
  institution text,
  currency char(3) NOT NULL DEFAULT 'COP',
  opening_balance numeric(19,2) NOT NULL DEFAULT 0,
  opening_date date NOT NULL,
  is_private boolean NOT NULL DEFAULT false,
  gmf_applies boolean NOT NULL DEFAULT false,
  archived boolean NOT NULL DEFAULT false,
  version int NOT NULL DEFAULT 0,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, household_id),
  CHECK (type NOT IN ('CREDIT_CARD','LOAN') OR gmf_applies = false)
);
CREATE INDEX ix_account_household ON account (household_id);

CREATE TABLE card_detail (
  account_id uuid PRIMARY KEY REFERENCES account ON DELETE CASCADE,
  credit_limit numeric(19,2) NOT NULL CHECK (credit_limit >= 0),
  cut_day int CHECK (cut_day BETWEEN 1 AND 31),
  due_day int CHECK (due_day BETWEEN 1 AND 31),
  annual_rate numeric(9,6) CHECK (annual_rate >= 0),
  monthly_fee numeric(19,2) NOT NULL DEFAULT 0 CHECK (monthly_fee >= 0),
  planned_payment numeric(19,2) CHECK (planned_payment >= 0)
);
CREATE TABLE loan_detail (
  account_id uuid PRIMARY KEY REFERENCES account ON DELETE CASCADE,
  loan_type text NOT NULL CHECK (loan_type IN ('PERSONAL','MORTGAGE','VEHICLE','EDUCATION','REVOLVING','INFORMAL','OTHER')),
  rate numeric(9,6) NOT NULL CHECK (rate >= 0),
  rate_type text NOT NULL CHECK (rate_type IN ('EA','NMV','MV')),
  remaining_installments int NOT NULL CHECK (remaining_installments BETWEEN 1 AND 600),
  installment numeric(19,2) CHECK (installment > 0),
  insurance numeric(19,2) NOT NULL DEFAULT 0 CHECK (insurance >= 0),
  payment_day int NOT NULL CHECK (payment_day BETWEEN 1 AND 31),
  original_amount numeric(19,2),
  start_date date
);

CREATE TABLE tax_rule (
  code text NOT NULL,
  rate numeric(9,6) NOT NULL,
  valid_from date NOT NULL,
  valid_to date,
  source text NOT NULL,
  PRIMARY KEY (code, valid_from)
);

CREATE TABLE txn (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  type text NOT NULL CHECK (type IN ('INCOME','EXPENSE','TRANSFER','DEBT_PAYMENT','ADJUSTMENT')),
  from_account_id uuid,
  to_account_id uuid,
  category_id uuid,
  amount numeric(19,2) NOT NULL CHECK (amount > 0),
  interest numeric(19,2) NOT NULL DEFAULT 0 CHECK (interest >= 0),
  insurance numeric(19,2) NOT NULL DEFAULT 0 CHECK (insurance >= 0),
  fees numeric(19,2) NOT NULL DEFAULT 0 CHECK (fees >= 0),
  txn_date date NOT NULL,
  effective_date date NOT NULL,
  description text NOT NULL,
  notes text,
  tags text[] NOT NULL DEFAULT '{}',
  nature text CHECK (nature IN ('FIXED','VARIABLE','OCCASIONAL')),
  installments int NOT NULL DEFAULT 1 CHECK (installments BETWEEN 1 AND 60),
  responsible_id uuid REFERENCES app_user,
  parent_id uuid REFERENCES txn,
  status text NOT NULL DEFAULT 'POSTED' CHECK (status IN ('POSTED','VOID')),
  reconciled boolean NOT NULL DEFAULT false,
  import_hash text,
  idempotency_key text,
  created_by uuid NOT NULL REFERENCES app_user,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, household_id),
  FOREIGN KEY (from_account_id, household_id) REFERENCES account (id, household_id),
  FOREIGN KEY (to_account_id, household_id) REFERENCES account (id, household_id),
  FOREIGN KEY (category_id, household_id) REFERENCES category (id, household_id),
  CHECK (from_account_id IS DISTINCT FROM to_account_id),
  CHECK (interest + insurance + fees <= amount),
  CHECK (type = 'DEBT_PAYMENT' OR interest + insurance + fees = 0),
  CHECK (CASE type
    WHEN 'INCOME' THEN from_account_id IS NULL AND to_account_id IS NOT NULL
    WHEN 'EXPENSE' THEN from_account_id IS NOT NULL AND to_account_id IS NULL
    WHEN 'ADJUSTMENT' THEN num_nonnulls(from_account_id, to_account_id) = 1 AND category_id IS NULL
    ELSE from_account_id IS NOT NULL AND to_account_id IS NOT NULL AND category_id IS NULL END)
);
CREATE INDEX ix_txn_household_date ON txn (household_id, effective_date DESC);
CREATE INDEX ix_txn_from ON txn (from_account_id);
CREATE INDEX ix_txn_to ON txn (to_account_id);
CREATE INDEX ix_txn_parent ON txn (parent_id);
CREATE INDEX ix_txn_hash ON txn (household_id, import_hash);
CREATE UNIQUE INDEX ux_txn_idem ON txn (household_id, created_by, idempotency_key) WHERE idempotency_key IS NOT NULL;

-- Unica fuente de verdad de los saldos: cada movimiento genera sus efectos por cuenta.
-- En un pago de deuda solo el capital reduce la obligacion.
CREATE VIEW v_posting AS
  SELECT id AS txn_id, household_id, from_account_id AS account_id, -amount AS delta, effective_date
    FROM txn WHERE status='POSTED' AND from_account_id IS NOT NULL
  UNION ALL
  SELECT id, household_id, to_account_id, amount - interest - insurance - fees, effective_date
    FROM txn WHERE status='POSTED' AND to_account_id IS NOT NULL;

-- Ingresos y gastos reales. Transferencias, ajustes y capital de deuda no aparecen.
CREATE VIEW v_result AS
  SELECT t.id AS txn_id, t.household_id, t.type AS kind, t.category_id,
         coalesce(t.from_account_id, t.to_account_id) AS account_id, t.amount, t.effective_date, t.responsible_id
    FROM txn t WHERE t.status='POSTED' AND t.type IN ('INCOME','EXPENSE')
  UNION ALL
  SELECT t.id, t.household_id, 'EXPENSE', c.id, t.from_account_id, t.interest + t.insurance + t.fees, t.effective_date, t.responsible_id
    FROM txn t LEFT JOIN category c ON c.household_id=t.household_id AND c.system_code='FINANCIAL_COST'
   WHERE t.status='POSTED' AND t.type='DEBT_PAYMENT' AND t.interest + t.insurance + t.fees > 0;

CREATE TABLE expense_share (
  txn_id uuid NOT NULL REFERENCES txn ON DELETE CASCADE,
  user_id uuid NOT NULL REFERENCES app_user,
  amount numeric(19,2) NOT NULL CHECK (amount >= 0),
  PRIMARY KEY (txn_id, user_id)
);
CREATE TABLE settlement (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  from_user_id uuid NOT NULL REFERENCES app_user,
  to_user_id uuid NOT NULL REFERENCES app_user,
  amount numeric(19,2) NOT NULL CHECK (amount > 0),
  settled_on date NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  CHECK (from_user_id <> to_user_id)
);
CREATE TABLE attachment (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL,
  txn_id uuid NOT NULL,
  file_name text NOT NULL,
  content_type text NOT NULL,
  content bytea NOT NULL CHECK (octet_length(content) <= 5242880),
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (txn_id, household_id) REFERENCES txn (id, household_id) ON DELETE CASCADE
);
CREATE INDEX ix_attachment_txn ON attachment (txn_id);

CREATE TABLE budget (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  month date NOT NULL CHECK (extract(day FROM month) = 1),
  category_id uuid NOT NULL,
  user_id uuid REFERENCES app_user,
  amount numeric(19,2) NOT NULL CHECK (amount >= 0),
  FOREIGN KEY (category_id, household_id) REFERENCES category (id, household_id),
  UNIQUE NULLS NOT DISTINCT (household_id, month, category_id, user_id)
);

-- Bolsillos y metas: reservan dinero de una cuenta sin gastarlo.
CREATE TABLE pocket (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  account_id uuid NOT NULL,
  kind text NOT NULL CHECK (kind IN ('POCKET','GOAL')),
  name text NOT NULL,
  target_amount numeric(19,2) CHECK (target_amount > 0),
  target_date date,
  archived boolean NOT NULL DEFAULT false,
  created_at timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (account_id, household_id) REFERENCES account (id, household_id),
  CHECK (kind = 'POCKET' OR target_amount IS NOT NULL)
);
CREATE INDEX ix_pocket_account ON pocket (account_id);
CREATE TABLE pocket_movement (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  pocket_id uuid NOT NULL REFERENCES pocket ON DELETE CASCADE,
  amount numeric(19,2) NOT NULL CHECK (amount <> 0),
  moved_on date NOT NULL,
  note text,
  created_by uuid NOT NULL REFERENCES app_user,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_pocket_movement ON pocket_movement (pocket_id);

CREATE TABLE recurring (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  owner_id uuid NOT NULL REFERENCES app_user,
  kind text NOT NULL CHECK (kind IN ('INCOME','EXPENSE','OBLIGATION')),
  name text NOT NULL,
  amount numeric(19,2) NOT NULL CHECK (amount >= 0),
  category_id uuid,
  account_id uuid,
  debt_account_id uuid,
  frequency text NOT NULL CHECK (frequency IN ('WEEKLY','BIWEEKLY','SEMIMONTHLY','MONTHLY','BIMONTHLY','QUARTERLY','SEMIANNUAL','YEARLY')),
  start_date date NOT NULL,
  end_date date,
  reminder_days int NOT NULL DEFAULT 3 CHECK (reminder_days BETWEEN 0 AND 60),
  needs_review boolean NOT NULL DEFAULT false,
  is_private boolean NOT NULL DEFAULT false,
  active boolean NOT NULL DEFAULT true,
  FOREIGN KEY (category_id, household_id) REFERENCES category (id, household_id),
  FOREIGN KEY (account_id, household_id) REFERENCES account (id, household_id),
  FOREIGN KEY (debt_account_id, household_id) REFERENCES account (id, household_id),
  CHECK (kind = 'OBLIGATION' OR debt_account_id IS NULL),
  CHECK (end_date IS NULL OR end_date >= start_date)
);
CREATE INDEX ix_recurring_household ON recurring (household_id);
CREATE TABLE recurring_occurrence (
  recurring_id uuid NOT NULL REFERENCES recurring ON DELETE CASCADE,
  due_date date NOT NULL,
  status text NOT NULL CHECK (status IN ('DONE','SKIPPED')),
  txn_id uuid REFERENCES txn,
  PRIMARY KEY (recurring_id, due_date)
);

CREATE TABLE asset (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  owner_id uuid NOT NULL REFERENCES app_user,
  kind text NOT NULL CHECK (kind IN ('PROPERTY','VEHICLE','INVESTMENT','OTHER')),
  name text NOT NULL,
  is_private boolean NOT NULL DEFAULT false,
  archived boolean NOT NULL DEFAULT false
);
CREATE TABLE asset_valuation (
  asset_id uuid NOT NULL REFERENCES asset ON DELETE CASCADE,
  valued_on date NOT NULL,
  value numeric(19,2) NOT NULL CHECK (value >= 0),
  PRIMARY KEY (asset_id, valued_on)
);

CREATE TABLE import_batch (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  created_by uuid NOT NULL REFERENCES app_user,
  file_name text NOT NULL,
  file_sha256 text NOT NULL,
  layout text NOT NULL CHECK (layout IN ('BUDGET','TABLE')),
  status text NOT NULL DEFAULT 'PREVIEW' CHECK (status IN ('PREVIEW','CONFIRMED','CANCELLED')),
  content jsonb NOT NULL,
  result jsonb,
  created_at timestamptz NOT NULL DEFAULT now(),
  confirmed_at timestamptz
);
CREATE INDEX ix_import_household ON import_batch (household_id, file_sha256);

CREATE TABLE notification (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  household_id uuid NOT NULL REFERENCES household ON DELETE CASCADE,
  user_id uuid NOT NULL REFERENCES app_user ON DELETE CASCADE,
  kind text NOT NULL,
  severity text NOT NULL CHECK (severity IN ('INFO','WARNING','DANGER')),
  title text NOT NULL,
  body text NOT NULL,
  dedupe_key text NOT NULL,
  read_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (user_id, dedupe_key)
);

CREATE TABLE audit_log (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  household_id uuid,
  user_id uuid,
  action text NOT NULL,
  entity text,
  entity_id text,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_audit_household ON audit_log (household_id, created_at DESC);
