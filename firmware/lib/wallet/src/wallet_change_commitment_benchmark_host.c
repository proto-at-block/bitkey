#include "change_commitment_vectors.h"
#include "wallet_change_commitment_benchmark.h"

#include <stdio.h>
#include <stdlib.h>
#include <time.h>

static uint64_t now_us(void) {
  struct timespec time;
  clock_gettime(CLOCK_MONOTONIC, &time);
  return (uint64_t)time.tv_sec * 1000000 + (uint64_t)time.tv_nsec / 1000;
}

static bool poll(void) {
  return true;
}

int main(int argc, char** argv) {
  if (argc != 2) {
    fprintf(stderr, "Usage: %s <benchmark-window-count>\n", argv[0]);
    return 1;
  }
  char* end;
  unsigned long count = strtoul(argv[1], &end, 10);
  if (!*argv[1] || *end || !count || count > WALLET_CHANGE_INDEX_END) {
    return 1;
  }
  crypto_ecc_secp256k1_init();
  wallet_change_commitment_t state;
  wallet_change_benchmark_result_t result;
  wallet_change_result_t status = wallet_change_benchmark(&state, &change_fixtures[0].keyset,
                                                          (uint32_t)count, now_us, poll, &result);
  printf(
    "HOST ONLY count=%lu status=%d setup_us=%llu leaves_us=%llu folding_us=%llu "
    "finish_us=%llu total_us=%llu max_index_us=%llu state_bytes=%u\n",
    count, status, (unsigned long long)result.setup_us, (unsigned long long)result.leaves_us,
    (unsigned long long)result.folding_us, (unsigned long long)result.finish_us,
    (unsigned long long)result.total_us, (unsigned long long)result.max_index_us,
    result.state_bytes);
  return status == WALLET_CHANGE_OK ? 0 : 1;
}
