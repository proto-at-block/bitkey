// Exercise the real manager, replacing only RTOS, logging and RNG boundaries.
#include "confirmation_manager.c"

#include <criterion/criterion.h>

static uint32_t now;
static uint8_t random_byte;
static bool locked;
void rtos_mutex_create(rtos_mutex_t* mutex) {
  mutex->handle = (void*)1;
}
bool rtos_mutex_lock(rtos_mutex_t* mutex) {
  (void)mutex;
  cr_assert_not(locked);
  locked = true;
  return true;
}
bool rtos_mutex_unlock(rtos_mutex_t* mutex) {
  (void)mutex;
  cr_assert(locked);
  locked = false;
  return true;
}
uint32_t rtos_thread_systime(void) {
  return now;
}
bool crypto_random(uint8_t* bytes, uint32_t size) {
  memset(bytes, ++random_byte, size);
  return true;
}
void _log(log_level_t level, const char* colour, const char* file, int line, const char* format,
          ...) {
  (void)level;
  (void)colour;
  (void)file;
  (void)line;
  (void)format;
}
static uint16_t random_for_secutils(void) {
  return 0;
}
static uint32_t frequency(void) {
  return 1000000;
}
static void glitch(void) {
  cr_assert_fail("Unexpected glitch");
}
static void setup(void) {
  locked = false;
  now = 0;
  random_byte = 0;
  secutils_init((secutils_api_t){
    .secure_random = random_for_secutils, .cpu_freq = frequency, .detect_glitch = glitch});
  confirmation_manager_init();
}
static confirmation_result_t create(confirmation_type_t type) {
  uint8_t binding[32] = {1}, response[32], confirm[32];
  return confirmation_manager_create(type, binding, sizeof(binding), response, sizeof(response),
                                     confirm, sizeof(confirm));
}
Test(confirmation_manager, commitment_cannot_replace_or_be_replaced, .init = setup) {
  for (unsigned approved = 0; approved < 2; approved++) {
    confirmation_manager_clear();
    cr_assert_eq(create(CONFIRMATION_TYPE_SIGN_ACTION_PROOF), CONFIRMATION_RESULT_SUCCESS);
    if (approved)
      confirmation_manager_approve();
    pending_confirmation_t before = pending_confirmation;
    cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT),
                 CONFIRMATION_RESULT_ALREADY_PENDING);
    cr_assert_arr_eq(&pending_confirmation, &before, sizeof(before));
    confirmation_manager_clear();
    cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
    if (approved)
      confirmation_manager_approve();
    before = pending_confirmation;
    cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT),
                 CONFIRMATION_RESULT_ALREADY_PENDING);
    cr_assert_eq(create(CONFIRMATION_TYPE_SIGN_ACTION_PROOF), CONFIRMATION_RESULT_ALREADY_PENDING);
    cr_assert_arr_eq(&pending_confirmation, &before, sizeof(before));
  }
}
Test(confirmation_manager, timed_out_approval_does_not_block_commitment, .init = setup) {
  cr_assert_eq(create(CONFIRMATION_TYPE_SIGN_ACTION_PROOF), CONFIRMATION_RESULT_SUCCESS);
  confirmation_manager_approve();
  now = CONFIRMATION_TIMEOUT_MS;
  cr_assert(confirmation_manager_is_pending_and_valid());
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT),
               CONFIRMATION_RESULT_ALREADY_PENDING);
  now = CONFIRMATION_TIMEOUT_MS + 1;
  cr_assert(confirmation_manager_is_pending());
  cr_assert_not(confirmation_manager_is_pending_and_valid());
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);

  uint8_t token[16];
  memcpy(token, pending_confirmation.confirmation_handle, sizeof(token));
  cr_assert(confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT,
                                                    token, sizeof(token)));
  now += CONFIRMATION_TIMEOUT_MS + 1;
  cr_assert_not(confirmation_manager_is_pending_and_valid());
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  cr_assert_not(confirmation_manager_is_approved());
}

Test(confirmation_manager, existing_flows_keep_replacement_semantics, .init = setup) {
  cr_assert_eq(create(CONFIRMATION_TYPE_SIGN_ACTION_PROOF), CONFIRMATION_RESULT_SUCCESS);
  confirmation_manager_approve();
  cr_assert_eq(create(CONFIRMATION_TYPE_SIGN_TRANSACTION), CONFIRMATION_RESULT_SUCCESS);
  cr_assert_not(confirmation_manager_is_approved());
  cr_assert_eq(confirmation_manager_get_type(), CONFIRMATION_TYPE_SIGN_TRANSACTION);
}

Test(confirmation_manager, instance_token_rejects_stale_legacy_and_reset_approval, .init = setup) {
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  uint8_t old_token[16];
  memcpy(old_token, pending_confirmation.confirmation_handle, sizeof(old_token));
  confirmation_manager_approve();
  cr_assert_not(confirmation_manager_is_approved());
  confirmation_manager_init();  // new CORE confirmation state; RNG remains fresh
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  cr_assert_not(confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT,
                                                        old_token, 16));
  cr_assert_not(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, NULL, 0));
  uint8_t token[16];
  memcpy(token, pending_confirmation.confirmation_handle, 16);
  cr_assert_not(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_SIGN_ACTION_PROOF, token, 16));
  cr_assert_not(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, token, 15));
  cr_assert_not(confirmation_manager_is_approved());
  now = CONFIRMATION_TIMEOUT_MS + 1;
  cr_assert_not(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, token, 16));
  now = 0;
  cr_assert(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, token, 16));
  cr_assert(confirmation_manager_is_approved());
}

Test(confirmation_manager, progress_snapshot_is_bound_approved_and_cleared, .init = setup) {
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  uint8_t token[16];
  memcpy(token, pending_confirmation.confirmation_handle, 16);
  fwpb_display_commitment_progress
    input = {.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING,
             .completed = 16,
             .total = 32},
    output = {0};
  cr_assert_not(confirmation_manager_set_commitment_progress(token, 16, &input));
  cr_assert(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(output.phase, fwpb_display_commitment_phase_DISPLAY_COMMITMENT_NONE);
  cr_assert(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, token, 16));
  cr_assert(confirmation_manager_set_commitment_progress(token, 16, &input));
  cr_assert(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(output.completed, 16);
  cr_assert_eq(output.total, 32);
  input.completed = 31;  // stored snapshot must not alias caller memory
  cr_assert(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(output.completed, 16);
  cr_assert_not(confirmation_manager_get_commitment_progress(NULL, 0, &output));
  cr_assert_not(confirmation_manager_set_commitment_progress(token, 15, &input));
  now = CONFIRMATION_TIMEOUT_MS + 1;
  cr_assert_not(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_not(confirmation_manager_set_commitment_progress(token, 16, &input));
  now = 0;
  confirmation_manager_clear();
  cr_assert_not(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  cr_assert_not(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_not(confirmation_manager_set_commitment_progress(token, 16, &input));
  memcpy(token, pending_confirmation.confirmation_handle, 16);
  cr_assert(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(output.phase, fwpb_display_commitment_phase_DISPLAY_COMMITMENT_NONE);
}

Test(confirmation_manager, unapproved_failure_is_visible_without_granting_approval, .init = setup) {
  cr_assert_eq(create(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT), CONFIRMATION_RESULT_SUCCESS);
  uint8_t token[16];
  memcpy(token, pending_confirmation.confirmation_handle, 16);
  fwpb_display_commitment_progress
    input = {.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED, .total = 32},
    output = {0};
  cr_assert(confirmation_manager_set_commitment_progress(token, 16, &input));
  cr_assert_not(confirmation_manager_is_approved());
  cr_assert(confirmation_manager_get_commitment_progress(token, 16, &output));
  cr_assert_eq(output.phase, fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED);
  cr_assert_not(
    confirmation_manager_approve_with_token(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, token, 16));
}
