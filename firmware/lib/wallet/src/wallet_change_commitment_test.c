#include "change_commitment_vectors.h"
#include "wallet_change_commitment_internal.h"

#include <criterion/criterion.h>

#include <string.h>

static unsigned hmac_calls, ec_calls, hash_calls;
static unsigned fail_hmac, fail_hash, inject_hmac;
static uint8_t injected_step[32];

// Only the engine's test object redirects these primitives. Successful paths
// still use the production POSIX crypto and libsecp256k1 implementations.
bool wallet_change_test_hmac(const uint8_t* message, uint32_t message_size, key_handle_t* key,
                             uint8_t* digest, uint32_t digest_size, hash_alg_t alg) {
  hmac_calls++;
  if (hmac_calls == fail_hmac) {
    return false;
  }
  bool ok = crypto_hmac(message, message_size, key, digest, digest_size, alg);
  if (hmac_calls == inject_hmac) {
    memcpy(digest, injected_step, 32);
  }
  return ok;
}

bool wallet_change_test_pub_tweak_add(uint8_t pubkey[33], uint8_t tweak[32]) {
  ec_calls++;
  return crypto_ecc_secp256k1_pub_tweak_add(pubkey, tweak);
}

bool wallet_change_test_hash(const uint8_t* message, uint32_t message_size, uint8_t* digest,
                             uint32_t digest_size, hash_alg_t alg) {
  hash_calls++;
  return hash_calls != fail_hash && crypto_hash(message, message_size, digest, digest_size, alg);
}

static void setup(void) {
  crypto_ecc_secp256k1_init();
  hmac_calls = ec_calls = hash_calls = fail_hmac = fail_hash = inject_hmac = 0;
}

Test(change_commitment, shared_vectors_and_bounded_execution, .init = setup) {
  for (size_t i = 0; i < sizeof(change_fixtures) / sizeof(change_fixtures[0]); i++) {
    const change_fixture_t* fixture = &change_fixtures[i];
    wallet_change_commitment_t state;
    setup();
    cr_assert_eq(wallet_change_commitment_init(&state, &fixture->keyset, fixture->start,
                                               fixture->count, fixture->count),
                 WALLET_CHANGE_IN_PROGRESS, "%s", fixture->name);
    cr_assert_eq(hmac_calls, 6);
    cr_assert_eq(ec_calls, 6);
    cr_assert_arr_eq(state.keyset_context, fixture->context, 32);
    cr_assert_arr_eq(state.branches, fixture->branches, sizeof(state.branches));
    for (size_t output = 0; output < fixture->output_count; output++) {
      uint8_t tweaks[3][32], leaf[32];
      uint32_t index = fixture->outputs[output].index;
      cr_assert_eq(wallet_change_leaf(&state, index, tweaks, leaf), WALLET_CHANGE_OK);
      cr_assert_arr_eq(tweaks, fixture->outputs[output].tweaks, sizeof(tweaks));
      cr_assert_arr_eq(leaf, fixture->leaves[index - fixture->start], 32);
    }
    uint8_t root[32];
    cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_INVALID_STATE);
    unsigned before_hmac = hmac_calls;
    for (uint32_t index = 0; index < fixture->count; index++) {
      cr_assert_eq(wallet_change_commitment_step(&state, 1),
                   index + 1 == fixture->count ? WALLET_CHANGE_OK : WALLET_CHANGE_IN_PROGRESS);
      cr_assert_eq(state.completed, index + 1);
    }
    cr_assert_eq(hmac_calls - before_hmac, 3 * fixture->count);
    cr_assert_eq(ec_calls, 6, "Terminal indexes must not perform EC");
    cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_OK);
    cr_assert_arr_eq(root, fixture->root, 32, "%s", fixture->name);
    cr_assert_eq(wallet_change_commitment_step(&state, 1), WALLET_CHANGE_OK);
    cr_assert_eq(wallet_change_commitment_init(&state, &fixture->keyset, fixture->start,
                                               fixture->count, fixture->count),
                 WALLET_CHANGE_IN_PROGRESS);
    cr_assert_eq(wallet_change_commitment_step(&state, UINT32_MAX), WALLET_CHANGE_OK);
    cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_OK);
    cr_assert_arr_eq(root, fixture->root, 32);
    wallet_change_commitment_clear(&state);
    cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_INVALID_STATE);
    cr_assert_eq(wallet_change_commitment_step(&state, 1), WALLET_CHANGE_INVALID_STATE);
  }
}

Test(change_commitment, shared_scalar_exceptions, .init = setup) {
  for (size_t i = 0; i < sizeof(scalar_fixtures) / sizeof(scalar_fixtures[0]); i++) {
    const scalar_fixture_t* fixture = &scalar_fixtures[i];
    uint8_t result[32];
    cr_assert_eq(wallet_change_accumulate(fixture->prefix, fixture->step, result), fixture->valid,
                 "%s", fixture->name);
    cr_assert_arr_eq(result, fixture->result, 32);
    if (fixture->infinity) {
      uint8_t secret[32], pubkey[33];
      memcpy(secret, fixture->base_secret, 32);
      cr_assert(crypto_ecc_secp256k1_priv_to_sec_encoded_pub(secret, pubkey));
      cr_assert_not(crypto_ecc_secp256k1_pub_tweak_add(pubkey, result));
    }
  }
}

Test(change_commitment, injected_failure_aborts_without_skipping, .init = setup) {
  wallet_change_commitment_t state;
  uint8_t root[32], zero[32] = {0};
  for (unsigned call = 1; call <= 12; call++) {
    setup();
    fail_hmac = call;
    wallet_change_result_t result =
      wallet_change_commitment_init(&state, &change_fixtures[0].keyset, 0, 2, 2);
    if (call > 6) {
      cr_assert_eq(result, WALLET_CHANGE_IN_PROGRESS);
      result = wallet_change_commitment_step(&state, 2);
    }
    cr_assert_eq(result, WALLET_CHANGE_DERIVATION_ERROR);
    cr_assert_eq(hmac_calls, call);
    cr_assert_eq(state.completed, 0);
    cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_INVALID_STATE);
    cr_assert_arr_eq(root, zero, 32);
    cr_assert_eq(wallet_change_commitment_step(&state, 1), WALLET_CHANGE_INVALID_STATE);
  }
  // An injected zero step must reject both prefix and terminal derivation.
  for (unsigned call = 1; call <= 9; call++) {
    setup();
    inject_hmac = call;
    memset(injected_step, 0, 32);
    wallet_change_result_t result =
      wallet_change_commitment_init(&state, &change_fixtures[0].keyset, 0, 1, 1);
    if (call > 6) {
      result = wallet_change_commitment_step(&state, 1);
    }
    cr_assert_eq(result, WALLET_CHANGE_DERIVATION_ERROR);
    cr_assert_eq(hmac_calls, call);
  }
}

Test(change_commitment, hash_failure_does_not_expose_partial_root, .init = setup) {
  wallet_change_commitment_t state;
  uint8_t root[32], zero[32] = {0};
  // Context, leaf, incremental node and final unbalanced-tree fold.
  for (unsigned call = 1; call <= 6; call++) {
    setup();
    fail_hash = call;
    wallet_change_result_t result =
      wallet_change_commitment_init(&state, &change_fixtures[0].keyset, 0, 3, 3);
    if (result == WALLET_CHANGE_IN_PROGRESS) {
      result = wallet_change_commitment_step(&state, 3);
    }
    if (result == WALLET_CHANGE_OK) {
      result = wallet_change_commitment_root(&state, root);
    } else {
      cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_INVALID_STATE);
    }
    cr_assert_eq(result, WALLET_CHANGE_HASH_ERROR);
    cr_assert_arr_eq(root, zero, 32);
  }
}

Test(change_commitment, range_and_keyset_validation, .init = setup) {
  wallet_change_commitment_t state = {0};
  const wallet_keyset_t* keyset = &change_fixtures[0].keyset;
  uint8_t root[32];
  cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_INVALID_STATE);
  cr_assert_eq(wallet_change_commitment_step(&state, 1), WALLET_CHANGE_INVALID_STATE);
  const uint32_t invalid[][2] = {{0, 0},
                                 {WALLET_CHANGE_INDEX_END, 1},
                                 {WALLET_CHANGE_INDEX_END - 1, 2},
                                 {UINT32_MAX, 1},
                                 {1, UINT32_MAX}};
  for (size_t i = 0; i < sizeof(invalid) / sizeof(invalid[0]); i++) {
    cr_assert_eq(
      wallet_change_commitment_init(&state, keyset, invalid[i][0], invalid[i][1], UINT32_MAX),
      WALLET_CHANGE_INVALID_RANGE);
  }
  cr_assert_eq(wallet_change_commitment_init(&state, keyset, 0, 1, 0),
               WALLET_CHANGE_WINDOW_TOO_LARGE);
  cr_assert_eq(wallet_change_commitment_init(&state, keyset, 0, 5, 4),
               WALLET_CHANGE_WINDOW_TOO_LARGE);
  cr_assert_eq(wallet_change_commitment_init(NULL, keyset, 0, 1, 1),
               WALLET_CHANGE_INVALID_ARGUMENT);
  cr_assert_eq(wallet_change_commitment_init(&state, NULL, 0, 1, 1),
               WALLET_CHANGE_INVALID_ARGUMENT);
  wallet_keyset_t bad = *keyset;
  bad.version++;
  cr_assert_eq(wallet_change_commitment_init(&state, &bad, 0, 1, 1),
               WALLET_CHANGE_INVALID_ARGUMENT);
  bad = *keyset;
  bad.network = 3;
  cr_assert_eq(wallet_change_commitment_init(&state, &bad, 0, 1, 1),
               WALLET_CHANGE_INVALID_ARGUMENT);
  bad = *keyset;
  memset(bad.server.pubkey, 0, 33);
  cr_assert_eq(wallet_change_commitment_init(&state, &bad, 0, 1, 1),
               WALLET_CHANGE_DERIVATION_ERROR);
  cr_assert_eq(wallet_change_commitment_step(NULL, 1), WALLET_CHANGE_INVALID_ARGUMENT);
  cr_assert_eq(wallet_change_commitment_step(&state, 0), WALLET_CHANGE_INVALID_ARGUMENT);
  cr_assert_eq(wallet_change_commitment_root(&state, NULL), WALLET_CHANGE_INVALID_ARGUMENT);
}

static void reference_root(const uint8_t (*leaves)[32], uint32_t count, uint8_t out[32]) {
  if (count == 1) {
    memcpy(out, leaves[0], 32);
    return;
  }
  uint32_t split = 1;
  while (split * 2 < count) {
    split *= 2;
  }
  uint8_t preimage[70] = {'B', 'K', 'C', 'C', '1', 1};
  reference_root(leaves, split, preimage + 6);
  reference_root(leaves + split, count - split, preimage + 38);
  cr_assert(crypto_hash(preimage, sizeof(preimage), out, 32, ALG_SHA256));
}

Test(change_commitment, ct_shape_order_and_multiplicity, .init = setup) {
  uint8_t leaves[129][32];
  for (uint32_t i = 0; i < 129; i++) {
    memset(leaves[i], (uint8_t)(129 - i), 32);  // Deliberately not sorted.
  }
  for (uint32_t count = 1; count <= 129; count++) {
    wallet_change_commitment_t state = {.count = count, .status = WALLET_CHANGE_OK};
    for (uint32_t i = 0; i < count; i++) {
      cr_assert(wallet_change_fold(&state, leaves[i]));
    }
    uint8_t expected[32], actual[32];
    reference_root(leaves, count, expected);
    cr_assert_eq(wallet_change_commitment_root(&state, actual), WALLET_CHANGE_OK);
    cr_assert_arr_eq(actual, expected, 32, "count=%u", count);
  }
  wallet_change_commitment_t state = {.count = 3, .status = WALLET_CHANGE_OK};
  for (int i = 0; i < 3; i++) {
    cr_assert(wallet_change_fold(&state, repeated_leaf));
  }
  uint8_t root[32];
  cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_OK);
  cr_assert_arr_eq(root, repeated_root, 32);
}

Test(change_commitment, injected_terminal_scalar_fixtures, .init = setup) {
  for (size_t i = 0; i < sizeof(scalar_fixtures) / sizeof(scalar_fixtures[0]); i++) {
    setup();
    const scalar_fixture_t* fixture = &scalar_fixtures[i];
    wallet_change_commitment_t state;
    cr_assert_eq(wallet_change_commitment_init(&state, &change_fixtures[0].keyset, 0, 1, 1),
                 WALLET_CHANGE_IN_PROGRESS);
    memcpy(state.branches[0].tweak, fixture->prefix, 32);
    memcpy(injected_step, fixture->step, 32);
    inject_hmac = 7;
    uint8_t tweaks[3][32], leaf[32];
    cr_assert_eq(wallet_change_leaf(&state, 0, tweaks, leaf),
                 fixture->valid ? WALLET_CHANGE_OK : WALLET_CHANGE_DERIVATION_ERROR, "%s",
                 fixture->name);
    if (fixture->valid) {
      cr_assert_arr_eq(tweaks[0], fixture->result, 32);
      cr_assert(wallet_change_fold(&state, leaf));
      state.status = WALLET_CHANGE_OK;
      uint8_t root[32];
      cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_OK);
      cr_assert_arr_eq(root, leaf, 32);
    }
    cr_assert_eq(ec_calls, 6);
  }
}

#include "wallet_change_commitment_benchmark.h"
static uint64_t benchmark_clock;
static uint32_t benchmark_polls, cancel_after;
static uint64_t benchmark_now(void) {
  return benchmark_clock++;
}
static bool benchmark_poll(void) {
  return ++benchmark_polls != cancel_after;
}

Test(change_commitment, benchmark_reports_costs_and_cancellation, .init = setup) {
  wallet_change_commitment_t state;
  wallet_change_benchmark_result_t result;
  benchmark_clock = benchmark_polls = cancel_after = 0;
  cr_assert_eq(wallet_change_benchmark(&state, &change_fixtures[0].keyset, 7, benchmark_now,
                                       benchmark_poll, &result),
               WALLET_CHANGE_OK);
  cr_assert_eq(result.completed, 7);
  cr_assert_eq(result.state_bytes, sizeof(state));
  cr_assert_eq(result.setup_us, 1);
  cr_assert_eq(result.leaves_us, 7);
  cr_assert_eq(result.folding_us, 7);
  cr_assert_eq(result.finish_us, 1);
  cr_assert_eq(result.max_index_us, 2);
  cr_assert_eq(state.status, WALLET_CHANGE_INVALID_STATE);
  benchmark_polls = 0;
  cancel_after = 3;
  cr_assert_eq(wallet_change_benchmark(&state, &change_fixtures[0].keyset, 7, benchmark_now,
                                       benchmark_poll, &result),
               WALLET_CHANGE_INVALID_STATE);
  cr_assert_eq(result.completed, 3);
  cr_assert_eq(state.count, 0);
  cr_assert_eq(state.status, WALLET_CHANGE_INVALID_STATE);
}

Test(change_commitment, full_domain_carry_fits_fixed_stack, .init = setup) {
  wallet_change_commitment_t state = {
    .count = WALLET_CHANGE_INDEX_END,
    .completed = WALLET_CHANGE_INDEX_END - 1,
    .status = WALLET_CHANGE_OK,
  };
  uint8_t expected[32];
  memcpy(expected, repeated_leaf, 32);
  // Synthetic complete subtrees avoid deriving 2^31 leaves while exercising
  // the carry into level 31. Each subtree is an independently doubled root.
  for (size_t level = 0; level < 31; level++) {
    memcpy(state.subtrees[level], expected, 32);
    uint8_t preimage[70] = {'B', 'K', 'C', 'C', '1', 1};
    memcpy(preimage + 6, expected, 32);
    memcpy(preimage + 38, expected, 32);
    cr_assert(crypto_hash(preimage, sizeof(preimage), expected, 32, ALG_SHA256));
  }
  cr_assert(wallet_change_fold(&state, repeated_leaf));
  cr_assert_eq(state.completed, WALLET_CHANGE_INDEX_END);
  uint8_t root[32];
  cr_assert_eq(wallet_change_commitment_root(&state, root), WALLET_CHANGE_OK);
  cr_assert_arr_eq(root, expected, 32);
}
