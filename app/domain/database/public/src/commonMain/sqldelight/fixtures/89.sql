INSERT INTO walletMetadataUtxoLabelEntity(accountId, labelId, name, inheritsToChange, createdAt, updatedAt)
VALUES (
  'fixture-account-id',
  'fixture-label-id',
  'fixture label',
  1,
  '2026-01-01T00:00:00Z',
  '2026-01-01T00:00:00Z'
);

INSERT INTO walletMetadataUtxoLabelTombstoneEntity(accountId, labelId, deletedAt)
VALUES (
  'fixture-account-id',
  'fixture-deleted-label-id',
  '2026-01-01T00:00:00Z'
);

INSERT INTO walletMetadataUtxoLabelAssignmentEntity(accountId, txid, vout, labelId, isAssigned, updatedAt)
VALUES (
  'fixture-account-id',
  'fixture-transaction-id',
  0,
  'fixture-label-id',
  1,
  '2026-01-01T00:00:00Z'
);

INSERT INTO walletMetadataUtxoFreezeStateEntity(accountId, txid, vout, isFrozen, updatedAt)
VALUES (
  'fixture-account-id',
  'fixture-transaction-id',
  0,
  1,
  '2026-01-01T00:00:00Z'
);
