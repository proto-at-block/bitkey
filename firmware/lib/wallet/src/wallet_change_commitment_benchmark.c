#include "wallet_change_commitment_benchmark.h"

#include "wallet_change_commitment_internal.h"
#include "wstring.h"

wallet_change_result_t wallet_change_benchmark(wallet_change_commitment_t* state,
                                               const wallet_keyset_t* keyset, uint32_t count,
                                               uint64_t (*now_us)(void), bool (*poll)(void),
                                               wallet_change_benchmark_result_t* result) {
  if (!state || !now_us || !poll || !result) {
    return WALLET_CHANGE_INVALID_ARGUMENT;
  }
  *result = (wallet_change_benchmark_result_t){.state_bytes = sizeof(*state)};
  uint64_t start = now_us();
  // count is the explicit benchmark input, not a production resource policy.
  wallet_change_result_t status = wallet_change_commitment_init(state, keyset, 0, count, count);
  result->setup_us = now_us() - start;
  if (status != WALLET_CHANGE_IN_PROGRESS) {
    goto out;
  }
  for (uint32_t i = 0; i < count; i++) {
    uint8_t tweaks[3][32], leaf[32];
    uint64_t before = now_us();
    status = wallet_change_leaf(state, i, tweaks, leaf);
    memzero(tweaks, sizeof(tweaks));
    uint64_t derived = now_us();
    result->leaves_us += derived - before;
    if (status != WALLET_CHANGE_OK) {
      goto out;
    }
    if (!wallet_change_fold(state, leaf)) {
      status = WALLET_CHANGE_HASH_ERROR;
      goto out;
    }
    uint64_t folded = now_us();
    result->folding_us += folded - derived;
    if (folded - before > result->max_index_us) {
      result->max_index_us = folded - before;
    }
    result->completed = state->completed;
    if (!poll()) {
      status = WALLET_CHANGE_INVALID_STATE;
      goto out;
    }
  }
  state->status = WALLET_CHANGE_OK;
  uint8_t root[32];
  uint64_t before = now_us();
  status = wallet_change_commitment_root(state, root);
  result->finish_us = now_us() - before;
  memzero(root, sizeof(root));
out:
  result->total_us = now_us() - start;
  wallet_change_commitment_clear(state);
  return status;
}
