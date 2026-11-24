// Tests how fingerprint enrollment reacts to a lock. The real auth task and lib/auth run against
// fakes. run_main_thread() and touch_sensor() drive the main and matching threads in turn.

#include "auth.h"
#include "auth_task.h"
#include "bio.h"
#include "criterion_test_utils.h"
#include "fff.h"
#include "fwup.h"
#include "grant_protocol.h"
#include "ipc.h"
#include "log.h"
#include "onboarding.h"
#include "proto_helpers.h"
#include "rtos.h"
#include "secure_channel.h"
#include "secutils.h"
#include "sleep.h"
#include "sysevent.h"
#include "ui_messaging.h"
#include "unlock.h"

#include <criterion/criterion.h>

#include <setjmp.h>
#include <string.h>

#define AUTH_QUEUE_LEN (4)  // As created by auth_task_create().
#define ENROLL_INDEX   (1)
#define ENROLL_PRESSES (3)
#define UI_LOG_LEN     (8)

// One flipped bit: neither SECURE_TRUE nor SECURE_FALSE.
#define CORRUPT_FALSE ((secure_bool_t)(SECURE_FALSE ^ 1u))

#define IN_PROGRESS \
  fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_INCOMPLETE
#define COMPLETE fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_COMPLETE
#define NOT_IN_PROGRESS \
  fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_NOT_IN_PROGRESS
#define START_SUCCESS \
  fwpb_start_fingerprint_enrollment_rsp_start_fingerprint_enrollment_rsp_status_SUCCESS
#define START_UNAUTHENTICATED \
  fwpb_start_fingerprint_enrollment_rsp_start_fingerprint_enrollment_rsp_status_UNAUTHENTICATED

void auth_main_thread(void* args);
void auth_matching_thread(void* args);

static bool fixed_true = true;
volatile bool* secutils_fixed_true = &fixed_true;

const uint32_t auth_port = 1;
const uint32_t key_manager_port = 2;
const uint32_t ui_port = 3;
const ipc_options_t ipc_default_send_opts = {.timeout_ms = IPC_TIMEOUT_MAX};
const ipc_options_t ipc_default_recv_opts = {.timeout_ms = IPC_TIMEOUT_MAX};
rtos_thread_mpu_t _auth_main_thread_regions;
rtos_thread_mpu_t _auth_matching_thread_regions;

void _log(log_level_t UNUSED(level), const char* UNUSED(colour), const char* UNUSED(file),
          int UNUSED(line), const char* UNUSED(format), ...) {}

typedef void (*thread_func_t)(void*);

DEFINE_FFF_GLOBALS;
FAKE_VOID_FUNC(secure_glitch_random_delay);
FAKE_VOID_FUNC(secure_glitch_detect);
FAKE_VALUE_FUNC(unsigned int, secure_glitch_get_count);
FAKE_VOID_FUNC(rtos_mutex_create, rtos_mutex_t*);
FAKE_VALUE_FUNC(bool, rtos_mutex_lock, rtos_mutex_t*);
FAKE_VALUE_FUNC(bool, rtos_mutex_unlock, rtos_mutex_t*);
FAKE_VOID_FUNC(rtos_timer_create_static, rtos_timer_t*, rtos_timer_callback_t);
FAKE_VOID_FUNC(rtos_timer_start, rtos_timer_t*, uint32_t);
FAKE_VOID_FUNC(rtos_timer_stop, rtos_timer_t*);
FAKE_VOID_FUNC(rtos_thread_sleep, uint32_t);
FAKE_VOID_FUNC(sleep_start_power_timer);
FAKE_VOID_FUNC(sleep_stop_power_timer);
FAKE_VOID_FUNC(sleep_refresh_power_timer);
FAKE_VALUE_FUNC(bool, _ipc_send, ipc_port_t, ipc_ref_t*, ipc_options_t);
FAKE_VALUE_FUNC(bool, ipc_recv_opt, ipc_port_t, ipc_ref_t*, ipc_options_t);
FAKE_VALUE_FUNC(fwpb_wallet_cmd*, proto_get_cmd, uint8_t*, uint32_t);
FAKE_VALUE_FUNC(fwpb_wallet_rsp*, proto_get_rsp);
FAKE_VOID_FUNC(proto_send_rsp, fwpb_wallet_cmd*, fwpb_wallet_rsp*);
FAKE_VALUE_FUNC(secure_bool_t, onboarding_complete);
FAKE_VALUE_FUNC(bool, fwup_in_progress);
FAKE_VALUE_FUNC(grant_protocol_result_t, grant_protocol_delete_outstanding_request);
FAKE_VOID_FUNC(sysevent_set, sysevent_t);
FAKE_VOID_FUNC(sysevent_wait, sysevent_t, bool);
FAKE_VOID_FUNC(unlock_init_and_begin_delay);
FAKE_VALUE_FUNC(bool, bio_lib_init);
FAKE_VOID_FUNC(bio_lib_reset);
FAKE_VALUE_FUNC(bool, bio_wait_for_finger_blocking, bio_gesture_t);
FAKE_VALUE_FUNC(bool, bio_enroll_finger, bio_template_id_t, char*, bio_enroll_stats_t*,
                bio_enroll_finger_press_cb_t);
FAKE_VOID_FUNC(bio_enroll_cancel);
FAKE_VALUE_FUNC(bool, bio_fingerprint_exists);
FAKE_VOID_FUNC(bio_storage_get_template_count, uint32_t*);

// Not reached by these tests; defined so that the test links.
FAKE_VOID_FUNC(_ipc_register_port, ipc_port_t, char*, rtos_queue_t*);
FAKE_VOID_FUNC(_rtos_queue_create_static, rtos_queue_t*, uint32_t, uint32_t, void*, StaticQueue_t*);
FAKE_VOID_FUNC(rtos_thread_create_static, rtos_thread_t*, thread_func_t, const char*, void*,
               rtos_thread_priority_t, uint32_t*, uint32_t, StaticTask_t*, rtos_thread_mpu_t);
FAKE_VALUE_FUNC(secure_bool_t, bio_authenticate_finger, secure_bool_t*, bio_template_id_t*,
                uint32_t);
FAKE_VALUE_FUNC(bool, bio_fingerprint_index_exists, bio_template_id_t);
FAKE_VALUE_FUNC(bio_err_t, bio_storage_delete_template, bio_template_id_t);
FAKE_VALUE_FUNC(bool, bio_storage_label_retrieve, bio_template_id_t, char*);
FAKE_VALUE_FUNC(bool, bio_storage_label_save, bio_template_id_t, char*);
FAKE_VALUE_FUNC(bool, proto_secure_channel_message_has_valid_sizes,
                const fwpb_secure_channel_message*, size_t);
FAKE_VALUE_FUNC(secure_channel_err_t, secure_nfc_channel_decrypt, uint8_t*, uint8_t*, uint32_t,
                uint8_t*, uint8_t*);
FAKE_VALUE_FUNC(unlock_err_t, unlock_check_secret, unlock_secret_t*, uint32_t*, uint32_t*);
FAKE_VALUE_FUNC(unlock_err_t, unlock_provision_secret, unlock_secret_t*);
FAKE_VALUE_FUNC(unlock_err_t, unlock_set_configured_limit_response, unlock_limit_response_t);
FAKE_VALUE_FUNC(unlock_err_t, unlock_reset_retry_counter);

// The auth threads loop forever. A fake jumps back here to end a run.
static jmp_buf thread_exit;

// The auth task's queue. Messages to other ports are ignored, except that UI messages are logged.
static struct {
  ipc_ref_t refs[AUTH_QUEUE_LEN];
  uint32_t head;
  uint32_t len;
  uint32_t dropped;  // Sends that found the queue full.
} auth_queue;

// The UI messages, in order. The UI task handles one message per LED animation step.
static struct {
  uint32_t tags[UI_LOG_LEN];
  uint32_t values[UI_LOG_LEN];  // The event, or the idle state.
  uint32_t len;
} ui_log;

static void log_ui_message(const ipc_ref_t* ref) {
  cr_assert_lt(ui_log.len, UI_LOG_LEN, "UI log full");
  uint32_t value = 0;
  if (ref->tag == IPC_UI_SHOW_EVENT) {
    value = ((const ui_show_event_t*)ref->object)->event;
  } else if (ref->tag == IPC_UI_SET_IDLE_STATE) {
    value = ((const ui_set_idle_state_t*)ref->object)->idle_state;
  }
  ui_log.tags[ui_log.len] = ref->tag;
  ui_log.values[ui_log.len] = value;
  ui_log.len++;
}

static bool fake_ipc_send(ipc_port_t port, ipc_ref_t* ref, ipc_options_t options) {
  if (port == ui_port) {
    log_ui_message(ref);
    return true;
  }
  if (port != auth_port) {
    return true;
  }
  if (auth_queue.len == AUTH_QUEUE_LEN) {
    // A send that waits for space would block forever: the auth task is not running.
    cr_assert_eq(options.timeout_ms, 0, "Blocking send to a full auth queue");
    auth_queue.dropped++;
    return false;
  }
  auth_queue.refs[(auth_queue.head + auth_queue.len) % AUTH_QUEUE_LEN] = *ref;
  auth_queue.len++;
  return true;
}

static bool fake_ipc_recv(ipc_port_t UNUSED(port), ipc_ref_t* ref, ipc_options_t UNUSED(options)) {
  if (auth_queue.len == 0) {
    longjmp(thread_exit, 1);
  }
  *ref = auth_queue.refs[auth_queue.head];
  auth_queue.head = (auth_queue.head + 1) % AUTH_QUEUE_LEN;
  auth_queue.len--;
  return true;
}

// Tests queue the decoded command itself.
static fwpb_wallet_cmd* fake_proto_get_cmd(uint8_t* serialized_cmd, uint32_t UNUSED(length)) {
  return (fwpb_wallet_cmd*)serialized_cmd;
}

static fwpb_wallet_rsp rsp;

static fwpb_wallet_rsp* fake_proto_get_rsp(void) {
  memset(&rsp, 0, sizeof(rsp));
  return &rsp;
}

// One touch: the finger goes down and up once. The next wait for a finger ends the run.
static uint32_t finger_downs;

static bool fake_wait_for_finger(bio_gesture_t gesture) {
  if (gesture == BIO_FINGER_DOWN && finger_downs++ > 0) {
    longjmp(thread_exit, 1);
  }
  return true;
}

// The auth timer callback, as registered by auth_init().
static void expire_auth_timer(void) {
  rtos_timer_create_static_fake.arg1_val(NULL);
}

// Run during an enrollment: as the sensor captures the final press, and while the template saves.
static void (*at_final_press)(void);
static void (*while_saving)(void);

static bool press_rejected;

// Each press restarts the power-off timer, and the lock timer while the device is unlocked.
static secure_bool_t checked_press(bio_enroll_finger_press_cb_t on_finger_press) {
  const unsigned int lock_restarts = rtos_timer_start_fake.call_count;
  const unsigned int power_refreshes = sleep_refresh_power_timer_fake.call_count;
  const bool unlocked = (is_authenticated() == SECURE_TRUE);

  const secure_bool_t allowed = on_finger_press();

  cr_assert_eq(rtos_timer_start_fake.call_count, lock_restarts + (unlocked ? 1 : 0));
  cr_assert_eq(sleep_refresh_power_timer_fake.call_count, power_refreshes + 1);
  return allowed;
}

// Like the HAL: fails the enrollment on the first rejected press.
static bool fake_enroll_finger(bio_template_id_t UNUSED(id), char* UNUSED(label),
                               bio_enroll_stats_t* UNUSED(stats),
                               bio_enroll_finger_press_cb_t on_finger_press) {
  for (uint32_t press = 1; press <= ENROLL_PRESSES; press++) {
    if (press == ENROLL_PRESSES && at_final_press) {
      at_final_press();
    }
    if (checked_press(on_finger_press) != SECURE_TRUE) {
      press_rejected = true;
      return false;
    }
  }
  if (while_saving) {
    while_saving();
  }
  return true;
}

// Restores the caller's exit, so that a test can run one thread inside the other.
static void run_thread(void (*thread)(void*)) {
  jmp_buf caller_exit;
  memcpy(caller_exit, thread_exit, sizeof(jmp_buf));
  if (setjmp(thread_exit) == 0) {
    thread(NULL);
  }
  memcpy(thread_exit, caller_exit, sizeof(jmp_buf));
}

static void run_main_thread(void) {
  run_thread(auth_main_thread);
}

static void touch_sensor(void) {
  finger_downs = 0;
  run_thread(auth_matching_thread);
}

// Queues a message for the auth main thread. The object must stay valid until the thread runs.
static void send_to_auth(uint32_t tag, void* object) {
  const bool sent = ipc_send(auth_port, object, 0, tag);
  cr_assert(sent, "Auth queue full");
}

// The W3 display starts an enrollment.
static void start_enrollment(void) {
  static auth_start_fingerprint_enrollment_internal_t cmd = {.index = ENROLL_INDEX};
  send_to_auth(IPC_AUTH_START_FINGERPRINT_ENROLLMENT_INTERNAL, &cmd);
}

// The app starts an enrollment.
static void start_enrollment_over_nfc(void) {
  static fwpb_wallet_cmd cmd = {
    .which_msg = fwpb_wallet_cmd_start_fingerprint_enrollment_cmd_tag,
    .msg.start_fingerprint_enrollment_cmd = {.has_handle = true, .handle = {.index = ENROLL_INDEX}},
  };
  send_to_auth(IPC_PROTO_START_FINGERPRINT_ENROLLMENT_CMD, &cmd);
}

// The key manager authorizes a fingerprint reset.
static void present_grant(void) {
  send_to_auth(IPC_AUTH_PRESENT_GRANT_FOR_FINGERPRINT_ENROLLMENT, NULL);
}

// The device locks, and the user starts a fingerprint reset.
static void lock_and_start_reset(void) {
  expire_auth_timer();
  present_grant();
  start_enrollment();
  run_main_thread();
}

// Another enrollment starts while the matching thread deletes the grant request.
static grant_protocol_result_t start_enrollment_during_grant_delete(void) {
  start_enrollment();
  run_main_thread();
  return GRANT_RESULT_OK;
}

// The onboarding enrollment completes just after a start reads that the device is not onboarded.
static secure_bool_t complete_onboarding_after_read(void) {
  onboarding_complete_fake.custom_fake = NULL;
  onboarding_complete_fake.return_val = SECURE_TRUE;
  touch_sensor();
  return SECURE_FALSE;
}

// Handles all queued messages, then asks for the enrollment status as the app does.
static fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status enrollment_status(
  void) {
  static fwpb_wallet_cmd cmd = {
    .which_msg = fwpb_wallet_cmd_get_fingerprint_enrollment_status_cmd_tag,
    .msg.get_fingerprint_enrollment_status_cmd = {.app_knows_about_this_field = true},
  };
  send_to_auth(IPC_PROTO_GET_FINGERPRINT_ENROLLMENT_STATUS_CMD, &cmd);
  run_main_thread();
  return rsp.msg.get_fingerprint_enrollment_status_rsp.fingerprint_status;
}

static uint32_t times_shown(ui_event_type_t event) {
  uint32_t count = 0;
  for (uint32_t i = 0; i < ui_log.len; i++) {
    if (ui_log.tags[i] == IPC_UI_SHOW_EVENT && ui_log.values[i] == event) {
      count++;
    }
  }
  return count;
}

// The event comes before the idle state is cleared, so that the LED does not turn off first.
static void assert_ui_shows_first(ui_event_type_t event) {
  cr_assert_gt(ui_log.len, 0);
  cr_assert_eq(ui_log.tags[0], IPC_UI_SHOW_EVENT);
  cr_assert_eq(ui_log.values[0], event);
}

static fwpb_start_fingerprint_enrollment_rsp_start_fingerprint_enrollment_rsp_status
start_rsp_status(void) {
  return rsp.msg.start_fingerprint_enrollment_rsp.rsp_status;
}

static void setup(void) {
  _ipc_send_fake.custom_fake = fake_ipc_send;
  ipc_recv_opt_fake.custom_fake = fake_ipc_recv;
  proto_get_cmd_fake.custom_fake = fake_proto_get_cmd;
  proto_get_rsp_fake.custom_fake = fake_proto_get_rsp;
  bio_wait_for_finger_blocking_fake.custom_fake = fake_wait_for_finger;
  bio_enroll_finger_fake.custom_fake = fake_enroll_finger;
  bio_lib_init_fake.return_val = true;
  onboarding_complete_fake.return_val = SECURE_TRUE;

  auth_task_create(true);
}

TestSuite(auth_task_test, .init = setup);

Test(auth_task_test, lock_at_final_press_fails_settings_enrollment) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  at_final_press = expire_auth_timer;
  touch_sensor();

  cr_assert(press_rejected);
  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}

// A failure animation after the lock animation would start a second LED fade.
Test(auth_task_test, lock_at_press_shows_only_the_lock_animation) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();
  ui_log.len = 0;

  at_final_press = expire_auth_timer;
  touch_sensor();

  assert_ui_shows_first(UI_EVENT_AUTH_LOCKED_FROM_ENROLLMENT);
  cr_assert_eq(times_shown(UI_EVENT_AUTH_LOCKED_FROM_ENROLLMENT), 1);
  cr_assert_eq(times_shown(UI_EVENT_ENROLLMENT_FAILED), 0);
}

Test(auth_task_test, sensor_failure_while_unlocked_shows_enrollment_failure) {
  bio_enroll_finger_fake.custom_fake = NULL;
  bio_enroll_finger_fake.return_val = false;
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();
  ui_log.len = 0;

  touch_sensor();

  assert_ui_shows_first(UI_EVENT_ENROLLMENT_FAILED);
  cr_assert_eq(times_shown(UI_EVENT_ENROLLMENT_FAILED), 1);
}

Test(auth_task_test, lock_while_template_saves_keeps_device_locked) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  while_saving = expire_auth_timer;
  touch_sensor();

  cr_assert_eq(enrollment_status(), COMPLETE);
  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}

Test(auth_task_test, lock_cancels_settings_enrollment_once) {
  auth_authenticate_unlock_secret();
  start_enrollment_over_nfc();
  run_main_thread();

  expire_auth_timer();

  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
  cr_assert_eq(bio_enroll_cancel_fake.call_count, 1);
}

Test(auth_task_test, display_start_while_locked_is_refused) {
  start_enrollment();

  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
}

Test(auth_task_test, nfc_start_queued_before_lock_replies_unauthenticated) {
  auth_authenticate_unlock_secret();
  start_enrollment_over_nfc();
  expire_auth_timer();
  run_main_thread();

  cr_assert_eq(start_rsp_status(), START_UNAUTHENTICATED);
  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
}

Test(auth_task_test, lock_handled_after_reset_start_keeps_reset_running) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  // The user starts a fingerprint reset, and the device locks before the auth task handles it.
  present_grant();
  start_enrollment();
  expire_auth_timer();

  cr_assert_eq(enrollment_status(), IN_PROGRESS);
  cr_assert_eq(bio_enroll_cancel_fake.call_count, 1);  // The Settings enrollment only.
}

Test(auth_task_test, reset_started_while_unlocked_survives_lock_and_unlocks) {
  auth_authenticate_unlock_secret();
  present_grant();
  start_enrollment();
  run_main_thread();

  expire_auth_timer();
  cr_assert_eq(enrollment_status(), IN_PROGRESS);

  touch_sensor();

  cr_assert_eq(enrollment_status(), COMPLETE);
  cr_assert_eq(is_authenticated(), SECURE_TRUE);
}

Test(auth_task_test, enrollment_after_reset_completes_ends_on_lock) {
  present_grant();
  start_enrollment();
  run_main_thread();
  touch_sensor();
  cr_assert_eq(is_authenticated(), SECURE_TRUE);

  // The reset used up the grant, so this enrollment is bound to the session that the reset began.
  start_enrollment();
  run_main_thread();
  expire_auth_timer();

  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
}

Test(auth_task_test, reset_started_at_final_press_does_not_extend_settings_enrollment) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  at_final_press = lock_and_start_reset;
  touch_sensor();

  cr_assert(press_rejected);
}

Test(auth_task_test, reset_started_while_template_saves_does_not_unlock) {
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  while_saving = lock_and_start_reset;
  touch_sensor();

  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}

Test(auth_task_test, enrollment_started_while_reset_completes_ends_on_lock) {
  present_grant();
  start_enrollment();
  run_main_thread();

  grant_protocol_delete_outstanding_request_fake.custom_fake = start_enrollment_during_grant_delete;
  touch_sensor();
  cr_assert_eq(is_authenticated(), SECURE_TRUE);

  expire_auth_timer();
  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
}

Test(auth_task_test, corrupted_onboarding_status_never_unlocks_on_completion) {
  onboarding_complete_fake.return_val = CORRUPT_FALSE;
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  while_saving = expire_auth_timer;
  touch_sensor();

  cr_assert_eq(enrollment_status(), COMPLETE);
  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}

Test(auth_task_test, onboarding_enrollment_runs_while_locked_and_unlocks) {
  onboarding_complete_fake.return_val = SECURE_FALSE;
  start_enrollment_over_nfc();
  run_main_thread();
  cr_assert_eq(start_rsp_status(), START_SUCCESS);

  touch_sensor();

  cr_assert_eq(enrollment_status(), COMPLETE);
  cr_assert_eq(is_authenticated(), SECURE_TRUE);
}

Test(auth_task_test, enrollment_started_while_onboarding_completes_ends_on_lock) {
  onboarding_complete_fake.return_val = SECURE_FALSE;
  start_enrollment();
  run_main_thread();

  onboarding_complete_fake.custom_fake = complete_onboarding_after_read;
  start_enrollment();
  run_main_thread();
  cr_assert_eq(is_authenticated(), SECURE_TRUE);

  expire_auth_timer();
  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
}

Test(auth_task_test, lock_with_full_auth_queue_fails_enrollment_at_next_press) {
  static auth_set_timestamp_t timestamp = {0};
  auth_authenticate_unlock_secret();
  start_enrollment();
  run_main_thread();

  for (uint32_t i = 0; i < AUTH_QUEUE_LEN; i++) {
    send_to_auth(IPC_AUTH_SET_TIMESTAMP, &timestamp);
  }
  expire_auth_timer();
  cr_assert_eq(auth_queue.dropped, 1);

  touch_sensor();
  run_main_thread();

  cr_assert(press_rejected);
  cr_assert_eq(enrollment_status(), NOT_IN_PROGRESS);
  cr_assert_eq(is_authenticated(), SECURE_FALSE);
}
