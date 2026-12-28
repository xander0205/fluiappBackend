-- Un abono extra va completo a capital y no cuenta como cuota pagada.
ALTER TABLE txn
  ADD COLUMN extra_payment boolean NOT NULL DEFAULT false,
  ADD CONSTRAINT txn_extra_payment_check CHECK (NOT extra_payment OR (type = 'DEBT_PAYMENT' AND interest + insurance + fees = 0));
