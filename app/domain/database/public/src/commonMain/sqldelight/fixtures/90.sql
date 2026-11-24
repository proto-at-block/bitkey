INSERT INTO sweepRoundEntity(
  sweepId,
  roundNumber,
  destinationKeysetId,
  feeRateSatsPerVByte,
  w3Payload,
  w3UploadStarted,
  w3ChunksAcknowledged,
  w3ApprovalRequested,
  createdAt
)
VALUES ('fixture-sweep-id', 1, 'fixture-destination-keyset-id', 2.0, X'00', 1, 1, 0, '2026-01-01T00:00:00Z');

INSERT INTO sweepRoundTransactionEntity(
  sweepId,
  roundNumber,
  txIndex,
  inputTxid,
  inputVout,
  sourceKeysetId,
  txid,
  unsignedPsbt,
  amountSats,
  feeSats,
  destinationAddress,
  destinationAddressIndex,
  hardwarePubkey,
  hardwareSignature,
  serverSignedPsbt,
  broadcastAt,
  supersededAt
)
VALUES (
  'fixture-sweep-id',
  1,
  0,
  '4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b',
  0,
  'fixture-source-keyset-id',
  '0e3e2357e806b6cdb1f70b54c3a3a17b6714ee1f0e68bebb44a74b1efd512098',
  'fixture-psbt',
  10000,
  200,
  'fixture-destination-address',
  0,
  NULL,
  NULL,
  NULL,
  NULL,
  NULL
);
