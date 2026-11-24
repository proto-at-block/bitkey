#include "auth.h"
#include "criterion_test_utils.h"
#include "fff.h"
#include "rtos.h"

#include <criterion/criterion.h>

#define EXPIRY_MS (60000)

static bool fixed_true = true;
volatile bool* secutils_fixed_true = &fixed_true;

DEFINE_FFF_GLOBALS;
FAKE_VOID_FUNC(secure_glitch_random_delay);
FAKE_VOID_FUNC(secure_glitch_detect);
FAKE_VOID_FUNC(rtos_mutex_create, rtos_mutex_t*);
FAKE_VALUE_FUNC(bool, rtos_mutex_lock, rtos_mutex_t*);
FAKE_VALUE_FUNC(bool, rtos_mutex_unlock, rtos_mutex_t*);
FAKE_VOID_FUNC(rtos_timer_create_static, rtos_timer_t*, rtos_timer_callback_t);
FAKE_VOID_FUNC(rtos_timer_start, rtos_timer_t*, uint32_t);
FAKE_VOID_FUNC(rtos_timer_stop, rtos_timer_t*);
FAKE_VOID_FUNC(sleep_start_power_timer);
FAKE_VOID_FUNC(sleep_stop_power_timer);
FAKE_VOID_FUNC(on_lock, bool, bool);
FAKE_VALUE_FUNC(secure_bool_t, onboarded);

static void setup(void) {
  onboarded_fake.return_val = SECURE_TRUE;
  auth_init((auth_config_t){.expiry_ms = EXPIRY_MS}, (auth_callbacks_t){.on_lock = on_lock});
}

TestSuite(auth_test, .init = setup);

// One flipped bit: neither SECURE_TRUE nor SECURE_FALSE.
#define CORRUPT_TRUE  ((secure_bool_t)(SECURE_TRUE ^ 1u))
#define CORRUPT_FALSE ((secure_bool_t)(SECURE_FALSE ^ 1u))

// A policy with the current completion count.
static auth_enrollment_policy_t current_policy(secure_bool_t runs_while_locked) {
  auth_enrollment_policy_t policy = auth_enrollment_policy(onboarded);
  policy.runs_while_locked = runs_while_locked;
  return policy;
}

Test(auth_test, session_bound_completion_after_lock_keeps_device_locked) {
  auth_authenticate_biometrics(0);
  deauthenticate();
  RESET_FAKE(rtos_timer_start);

  auth_complete_enrollment(current_policy(SECURE_FALSE), 1);
  auth_complete_enrollment(current_policy(CORRUPT_TRUE), 1);
  auth_complete_enrollment(current_policy(CORRUPT_FALSE), 1);

  cr_assert_eq(is_authenticated(), SECURE_FALSE);
  cr_assert_eq(auth_get_fingerprint_index(), AUTH_INVALID_FINGERPRINT_INDEX);
  cr_assert_eq(rtos_timer_start_fake.call_count, 0);
}

Test(auth_test, session_bound_completion_moves_unlocked_session_to_fingerprint) {
  auth_authenticate_unlock_secret();
  RESET_FAKE(rtos_timer_start);

  auth_complete_enrollment(current_policy(SECURE_FALSE), 2);

  cr_assert_eq(is_authenticated(), SECURE_TRUE);
  cr_assert_eq(auth_get_unlock_method(), AUTH_METHOD_BIOMETRICS);
  cr_assert_eq(auth_get_fingerprint_index(), 2);
  cr_assert_eq(rtos_timer_start_fake.call_count, 1);
  cr_assert_eq(rtos_timer_start_fake.arg1_val, EXPIRY_MS);
}

Test(auth_test, on_lock_reports_unlock_only_for_first_lock) {
  auth_authenticate_biometrics(0);

  deauthenticate();
  deauthenticate();

  cr_assert_eq(on_lock_fake.call_count, 2);
  cr_assert(on_lock_fake.arg0_history[0]);
  cr_assert(on_lock_fake.arg1_history[0]);
  cr_assert_not(on_lock_fake.arg0_history[1]);
  cr_assert_not(on_lock_fake.arg1_history[1]);
}

Test(auth_test, enrollment_after_onboarding_is_session_bound) {
  auth_authenticate_unlock_secret();

  cr_assert_eq(auth_enrollment_policy(onboarded).runs_while_locked, SECURE_FALSE);
}

Test(auth_test, fingerprint_reset_started_while_locked_runs_while_locked) {
  present_grant_for_fingerprint_enrollment();

  cr_assert_eq(auth_enrollment_policy(onboarded).runs_while_locked, SECURE_TRUE);
}

Test(auth_test, corrupted_onboarding_status_is_session_bound) {
  onboarded_fake.return_val = CORRUPT_TRUE;
  cr_assert_eq(auth_enrollment_policy(onboarded).runs_while_locked, SECURE_FALSE);
  onboarded_fake.return_val = CORRUPT_FALSE;
  cr_assert_eq(auth_enrollment_policy(onboarded).runs_while_locked, SECURE_FALSE);
}

Test(auth_test, session_bound_enrollment_continues_only_while_unlocked) {
  cr_assert_eq(auth_enrollment_may_continue(current_policy(SECURE_FALSE)), SECURE_FALSE);

  auth_authenticate_unlock_secret();
  cr_assert_eq(auth_enrollment_may_continue(current_policy(SECURE_FALSE)), SECURE_TRUE);

  deauthenticate();
  cr_assert_eq(auth_enrollment_may_continue(current_policy(SECURE_FALSE)), SECURE_FALSE);
}

Test(auth_test, enrollment_that_runs_while_locked_continues_while_locked) {
  cr_assert_eq(auth_enrollment_may_continue(current_policy(SECURE_TRUE)), SECURE_TRUE);
}

Test(auth_test, corrupted_exemption_does_not_continue_while_locked) {
  cr_assert_eq(auth_enrollment_may_continue(current_policy(CORRUPT_TRUE)), SECURE_FALSE);
  cr_assert_eq(auth_enrollment_may_continue(current_policy(CORRUPT_FALSE)), SECURE_FALSE);
}

Test(auth_test, enrollment_that_runs_while_locked_unlocks_on_completion) {
  auth_complete_enrollment(current_policy(SECURE_TRUE), 1);

  cr_assert_eq(is_authenticated(), SECURE_TRUE);
  cr_assert_eq(auth_get_unlock_method(), AUTH_METHOD_BIOMETRICS);
  cr_assert_eq(auth_get_fingerprint_index(), 1);
}

Test(auth_test, completion_ends_the_exemption_of_other_enrollments) {
  present_grant_for_fingerprint_enrollment();
  const auth_enrollment_policy_t reset = auth_enrollment_policy(onboarded);
  const auth_enrollment_policy_t other = auth_enrollment_policy(onboarded);

  auth_complete_enrollment(reset, 1);
  deauthenticate();

  cr_assert_eq(auth_enrollment_may_continue(other), SECURE_FALSE);
  auth_complete_enrollment(other, 2);
  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}
