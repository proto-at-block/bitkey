INSERT INTO recoveryTransactionEntity(
  txid,
  sourceKeysetId,
  destinationKeysetId,
  amountSats,
  feeSats,
  broadcastAt,
  reason
)
VALUES (
  '0e3e2357e806b6cdb1f70b54c3a3a17b6714ee1f0e68bebb44a74b1efd512098',
  'fixture-source-keyset-id',
  'fixture-destination-keyset-id',
  10000,
  200,
  '2026-01-01T00:00:00Z',
  'RECOVERY'
);
