#include "wallet_change_commitment.h"

#include "wallet_change_commitment_internal.h"
#include "wstring.h"

#include <string.h>

static const uint8_t tag[] = {'B', 'K', 'C', 'C', '1'};

static bool hash_node(const uint8_t left[32], const uint8_t right[32], uint8_t out[32]) {
  uint8_t preimage[70];
  memcpy(preimage, tag, sizeof(tag));
  preimage[5] = 1;
  memcpy(preimage + 6, left, 32);
  memcpy(preimage + 38, right, 32);
  return crypto_hash(preimage, sizeof(preimage), out, 32, ALG_SHA256);
}

// Secret-key addition is scalar-only. Start with the nonzero step, not the
// initially-zero prefix, to match core's SecretKey(step).add_tweak(prefix).
bool wallet_change_accumulate(const uint8_t prefix[32], const uint8_t step[32], uint8_t out[32]) {
  uint8_t sum[32];
  uint8_t addend[32];
  memcpy(sum, step, sizeof(sum));
  memcpy(addend, prefix, sizeof(addend));
  bool ok =
    crypto_ecc_secp256k1_priv_verify(sum) && crypto_ecc_secp256k1_priv_tweak_add(sum, addend);
  if (ok) {
    memcpy(out, sum, sizeof(sum));
  } else {
    memzero(out, 32);
  }
  memzero(sum, sizeof(sum));
  memzero(addend, sizeof(addend));
  return ok;
}

static bool derive_digest(const xpub_t* xpub, uint32_t index, uint8_t digest[64]) {
  uint8_t data[37];
  memcpy(data, xpub->pubkey, 33);
  data[33] = (uint8_t)(index >> 24);
  data[34] = (uint8_t)(index >> 16);
  data[35] = (uint8_t)(index >> 8);
  data[36] = (uint8_t)index;
  key_handle_t key = {
    .alg = ALG_HMAC,
    .storage_type = KEY_STORAGE_EXTERNAL_PLAINTEXT,
    .key.bytes = (uint8_t*)xpub->chaincode,
    .key.size = CHAINCODE_LENGTH,
  };
  return crypto_hmac(data, sizeof(data), &key, digest, 64, ALG_SHA512);
}

static bool prefix_step(wallet_change_branch_t* branch, uint32_t index) {
  uint8_t digest[64] = {0};
  bool ok = derive_digest(&branch->xpub, index, digest) &&
            wallet_change_accumulate(branch->tweak, digest, branch->tweak) &&
            crypto_ecc_secp256k1_pub_tweak_add(branch->xpub.pubkey, digest);
  if (ok) {
    memcpy(branch->xpub.chaincode, digest + 32, 32);
  }
  memzero(digest, sizeof(digest));
  return ok;
}

static wallet_change_result_t invalidate(wallet_change_commitment_t* state,
                                         wallet_change_result_t result) {
  wallet_change_commitment_clear(state);
  state->status = result;
  return result;
}

void wallet_change_commitment_clear(wallet_change_commitment_t* state) {
  if (state) {
    memzero(state, sizeof(*state));
    state->status = WALLET_CHANGE_INVALID_STATE;
  }
}

wallet_change_result_t wallet_change_commitment_init(wallet_change_commitment_t* state,
                                                     const wallet_keyset_t* keyset, uint32_t start,
                                                     uint32_t count, uint32_t max_window) {
  if (!state) {
    return WALLET_CHANGE_INVALID_ARGUMENT;
  }
  wallet_change_commitment_clear(state);
  if (!keyset || keyset->version != WALLET_KEYSET_VERSION ||
      (keyset->network != NETWORK_MAINNET && keyset->network != NETWORK_TESTNET)) {
    return invalidate(state, WALLET_CHANGE_INVALID_ARGUMENT);
  }
  if (!count || start >= WALLET_CHANGE_INDEX_END || count > WALLET_CHANGE_INDEX_END - start) {
    return invalidate(state, WALLET_CHANGE_INVALID_RANGE);
  }
  if (count > max_window) {
    return invalidate(state, WALLET_CHANGE_WINDOW_TOO_LARGE);
  }
  state->branches[0].xpub = keyset->app;
  state->branches[1].xpub = keyset->hw;
  state->branches[2].xpub = keyset->server;
  uint8_t preimage[105];
  memcpy(preimage, tag, sizeof(tag));
  preimage[5] = 2;
  for (size_t role = 0; role < 3; role++) {
    if (!crypto_ecc_secp256k1_pubkey_verify(state->branches[role].xpub.pubkey)) {
      return invalidate(state, WALLET_CHANGE_DERIVATION_ERROR);
    }
    memcpy(preimage + 6 + role * 33, state->branches[role].xpub.pubkey, 33);
  }
  if (!crypto_hash(preimage, sizeof(preimage), state->keyset_context, 32, ALG_SHA256)) {
    return invalidate(state, WALLET_CHANGE_HASH_ERROR);
  }
  // App/hardware are already at account depth 3. The server is at depth 0;
  // its account is always zero, even after hardware account rotation/recovery.
  const uint32_t server_path[] = {84, keyset->network == NETWORK_MAINNET ? 0 : 1, 0, 1};
  if (!prefix_step(&state->branches[0], 1) || !prefix_step(&state->branches[1], 1)) {
    return invalidate(state, WALLET_CHANGE_DERIVATION_ERROR);
  }
  for (size_t i = 0; i < sizeof(server_path) / sizeof(server_path[0]); i++) {
    if (!prefix_step(&state->branches[2], server_path[i])) {
      return invalidate(state, WALLET_CHANGE_DERIVATION_ERROR);
    }
  }
  state->start = start;
  state->count = count;
  state->status = WALLET_CHANGE_IN_PROGRESS;
  return state->status;
}

wallet_change_result_t wallet_change_leaf(const wallet_change_commitment_t* state, uint32_t index,
                                          uint8_t tweaks[3][32], uint8_t leaf[32]) {
  uint8_t preimage[134];
  uint8_t digest[64] = {0};
  memcpy(preimage, tag, sizeof(tag));
  preimage[5] = 0;
  memcpy(preimage + 6, state->keyset_context, 32);
  for (size_t role = 0; role < 3; role++) {
    if (!derive_digest(&state->branches[role].xpub, index, digest) ||
        !wallet_change_accumulate(state->branches[role].tweak, digest, tweaks[role])) {
      memzero(digest, sizeof(digest));
      memzero(tweaks, 3 * 32);
      return WALLET_CHANGE_DERIVATION_ERROR;
    }
    memcpy(preimage + 38 + role * 32, tweaks[role], 32);
  }
  memzero(digest, sizeof(digest));
  return crypto_hash(preimage, sizeof(preimage), leaf, 32, ALG_SHA256) ? WALLET_CHANGE_OK
                                                                       : WALLET_CHANGE_HASH_ERROR;
}

bool wallet_change_fold(wallet_change_commitment_t* state, const uint8_t leaf[32]) {
  uint8_t node[32];
  memcpy(node, leaf, sizeof(node));
  uint32_t occupied = state->completed;
  size_t level = 0;
  while (occupied & 1u) {
    if (!hash_node(state->subtrees[level], node, node)) {
      return false;
    }
    occupied >>= 1;
    level++;
  }
  memcpy(state->subtrees[level], node, sizeof(node));
  state->completed++;
  return true;
}

wallet_change_result_t wallet_change_commitment_step(wallet_change_commitment_t* state,
                                                     uint32_t max_leaves) {
  if (!state || !max_leaves) {
    return WALLET_CHANGE_INVALID_ARGUMENT;
  }
  if (state->status == WALLET_CHANGE_OK && state->count && state->completed == state->count) {
    return WALLET_CHANGE_OK;
  }
  if (state->status != WALLET_CHANGE_IN_PROGRESS || !state->count ||
      state->completed >= state->count) {
    return WALLET_CHANGE_INVALID_STATE;
  }
  uint32_t remaining = state->count - state->completed;
  if (max_leaves > remaining) {
    max_leaves = remaining;
  }
  for (uint32_t i = 0; i < max_leaves; i++) {
    uint8_t tweaks[3][32];
    uint8_t leaf[32];
    wallet_change_result_t result =
      wallet_change_leaf(state, state->start + state->completed, tweaks, leaf);
    memzero(tweaks, sizeof(tweaks));
    if (result != WALLET_CHANGE_OK) {
      return invalidate(state, result);
    }
    if (!wallet_change_fold(state, leaf)) {
      return invalidate(state, WALLET_CHANGE_HASH_ERROR);
    }
  }
  state->status = state->completed == state->count ? WALLET_CHANGE_OK : WALLET_CHANGE_IN_PROGRESS;
  return state->status;
}

wallet_change_result_t wallet_change_commitment_root(wallet_change_commitment_t* state,
                                                     uint8_t root[32]) {
  if (!root) {
    return WALLET_CHANGE_INVALID_ARGUMENT;
  }
  memzero(root, 32);
  if (!state || state->status != WALLET_CHANGE_OK || !state->count ||
      state->completed != state->count) {
    return WALLET_CHANGE_INVALID_STATE;
  }
  // Fold the smallest rightmost subtree into larger left subtrees. This is
  // the CT split rule for every tree size, without duplicating unpaired nodes.
  uint8_t result[32];
  bool have_result = false;
  for (size_t level = 0; level < WALLET_CHANGE_TREE_LEVELS; level++) {
    if ((state->completed >> level) & 1u) {
      if (!have_result) {
        memcpy(result, state->subtrees[level], 32);
        have_result = true;
      } else if (!hash_node(state->subtrees[level], result, result)) {
        return invalidate(state, WALLET_CHANGE_HASH_ERROR);
      }
    }
  }
  memcpy(root, result, 32);
  return WALLET_CHANGE_OK;
}
