#pragma once

#include "wallet.h"

// BKCC1 commitments use the whole non-hardened index domain. This is a format
// bound, NOT a measured W3 window limit or the server's spend-time M ceiling.
#define WALLET_CHANGE_INDEX_END    (UINT32_C(1) << 31)
#define WALLET_CHANGE_LEAF_VERSION (1u)
#define WALLET_CHANGE_TREE_LEVELS  (32u)

typedef enum {
  WALLET_CHANGE_OK = 0,
  WALLET_CHANGE_IN_PROGRESS,
  WALLET_CHANGE_INVALID_ARGUMENT,
  WALLET_CHANGE_INVALID_RANGE,
  WALLET_CHANGE_WINDOW_TOO_LARGE,
  WALLET_CHANGE_DERIVATION_ERROR,
  WALLET_CHANGE_HASH_ERROR,
  WALLET_CHANGE_INVALID_STATE,
} wallet_change_result_t;

typedef struct {
  xpub_t xpub;
  uint8_t tweak[32];
} wallet_change_branch_t;

// Caller-owned, fixed-size working state; never heap allocated by this library.
// Treat members as private. Keep one state per command session, and do not use
// it concurrently. There is one retained subtree per occupied binary level.
typedef struct {
  wallet_change_branch_t branches[3];  // App, hardware, server (CCDT subtype 0 order).
  uint8_t keyset_context[32];
  uint8_t subtrees[WALLET_CHANGE_TREE_LEVELS][32];
  uint32_t start;
  uint32_t count;
  uint32_t completed;
  wallet_change_result_t status;
} wallet_change_commitment_t;

// The caller must initialize the crypto subsystem first, and supply the
// validated persisted W3 keyset (app/hardware account xpubs; server root xpub).
// max_window is the caller's supported computation bound, independent of M.
// Zero fails closed. The library does not select rollout gates or batch budgets;
// integrated device validation is separate from this input bound.
// Initialization caches six fixed CKDpub steps, including server 84/coin/0/1.
wallet_change_result_t wallet_change_commitment_init(wallet_change_commitment_t* state,
                                                     const wallet_keyset_t* keyset, uint32_t start,
                                                     uint32_t count, uint32_t max_window);

// Process at most max_leaves indexes; each index uses three HMAC-SHA512 calls
// and scalar arithmetic, without terminal EC operations or script construction.
// Returns IN_PROGRESS or OK. Yield/poll between calls. Cancel via clear().
// Any derivation/hash failure invalidates the entire session; never skip an index.
wallet_change_result_t wallet_change_commitment_step(wallet_change_commitment_t* state,
                                                     uint32_t max_leaves);

// Only produces a root after all indexes have completed. Success preserves state;
// a hash failure invalidates the session and leaves root zeroed.
wallet_change_result_t wallet_change_commitment_root(wallet_change_commitment_t* state,
                                                     uint8_t root[32]);
void wallet_change_commitment_clear(wallet_change_commitment_t* state);
