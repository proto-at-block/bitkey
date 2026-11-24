#pragma once

#include "wallet_change_commitment.h"

// Internal primitives shared with conformance tests and the benchmark harness.
// They do not advance session progress. Only the session API is for commands.
bool wallet_change_accumulate(const uint8_t prefix[32], const uint8_t step[32], uint8_t out[32]);
wallet_change_result_t wallet_change_leaf(const wallet_change_commitment_t* state, uint32_t index,
                                          uint8_t tweaks[3][32], uint8_t leaf[32]);
bool wallet_change_fold(wallet_change_commitment_t* state, const uint8_t leaf[32]);
