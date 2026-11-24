#pragma once

#include "wallet_change_commitment.h"

typedef struct {
  uint64_t setup_us;
  uint64_t leaves_us;
  uint64_t folding_us;
  uint64_t finish_us;
  uint64_t total_us;
  uint64_t max_index_us;
  uint32_t completed;
  uint32_t state_bytes;
} wallet_change_benchmark_result_t;

// Harness for host and W3 measurement using the actual engine primitives.
// now_us must be monotonic. poll runs after every leaf; false cancels and clears
// state. Timings contain no key material. Caller supplies static working state
// on constrained targets and records stack/flash separately from the toolchain.
wallet_change_result_t wallet_change_benchmark(wallet_change_commitment_t* state,
                                               const wallet_keyset_t* keyset, uint32_t count,
                                               uint64_t (*now_us)(void), bool (*poll)(void),
                                               wallet_change_benchmark_result_t* result);
