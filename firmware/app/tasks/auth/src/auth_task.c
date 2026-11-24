#include "auth_task.h"

#include "assert.h"
#include "attributes.h"
#include "auth.h"
#include "bio.h"
#include "feature_flags.h"
#include "filesystem.h"
#include "fwup.h"
#include "grant_protocol.h"
#include "hex.h"
#include "ipc.h"
#include "log.h"
#include "onboarding.h"
#include "platform.h"
#include "proto_helpers.h"
#include "rtos.h"
#include "secure_channel.h"
#include "sleep.h"
#include "sysevent.h"
#include "ui_messaging.h"
#include "unlock.h"

#include <ctype.h>

#define RATE_LIMIT_MS      (1000)
#define RATE_LIMIT_FAIL_MS (1000)

typedef struct {
  volatile bool enrollment_in_progress;
  volatile auth_enrollment_policy_t policy;
  volatile secure_bool_t enroll_ok;
  volatile bio_template_id_t index;
  char label[BIO_LABEL_MAX_LEN];
} enrollment_ctx_t;

static struct {
  rtos_thread_t* main_thread_handle;
  rtos_thread_t* matching_thread_handle;
  rtos_queue_t* queue;
  enrollment_ctx_t current_enrollment_ctx;
  // The policy of the enrollment that the sensor runs. A start can replace the context meanwhile.
  auth_enrollment_policy_t running_policy;
  bio_enroll_stats_t enroll_stats;
  uint32_t timestamp;
} auth_priv SHARED_TASK_DATA = {
  .main_thread_handle = NULL,
  .queue = NULL,
  .current_enrollment_ctx =
    {
      .enrollment_in_progress = false,
      .policy = {.runs_while_locked = SECURE_FALSE},
      .enroll_ok = SECURE_FALSE,
      .index = BIO_TEMPLATE_ID_INVALID,
      .label = {0},
    },
  .running_policy = {.runs_while_locked = SECURE_FALSE},
  .enroll_stats = {0},
  .timestamp = 0,
};

static const uint32_t bio_lib_retry_ms = 5000u;

static void fingerprint_label_default_for_index(uint8_t index, char* label, size_t label_size) {
  if (label == NULL || label_size == 0) {
    return;
  }

  (void)snprintf(label, label_size, "Fingerprint %u", (unsigned)index + 1u);
}

static bool fingerprint_label_is_blank(const char* label) {
  if (label == NULL) {
    return true;
  }

  while (*label != '\0') {
    if (!isspace((unsigned char)*label)) {
      return false;
    }
    label++;
  }

  return true;
}

static void fingerprint_label_normalize_blank_for_index(uint8_t index, char* label,
                                                        size_t label_size) {
  if (fingerprint_label_is_blank(label)) {
    fingerprint_label_default_for_index(index, label, label_size);
  }
}

static fwpb_status unlock_err_to_fwpb_status(unlock_err_t err) {
  switch (err) {
    case UNLOCK_OK:
      return fwpb_status_SUCCESS;
    case UNLOCK_WRONG_SECRET:
      return fwpb_status_WRONG_SECRET;
    case UNLOCK_STORAGE_ERR:
      return fwpb_status_STORAGE_ERR;
    case UNLOCK_NO_SECRET_PROVISIONED:
      return fwpb_status_NO_SECRET_PROVISIONED;
    case UNLOCK_WAITING_ON_DELAY:
      return fwpb_status_WAITING_ON_DELAY;
    default:
      return fwpb_status_ERROR;
  }
}

static void finger_down_animation(void) {
  // We play different animations here because the prior LED state is different.
  // When we're unlocked already, we fade from green to white, then to either green or red.
  // When we're locked, we fade from off to white, then to either green or red.
  //
  // NOTE: Strictly speaking, we should also check if a red animation is playing, and if so, play a
  // different fade. But in practice, the rate limit for bad fingerprints is high enough that the
  // transition from fading-out red to white doesn't look bad.
  if (is_authenticated() == SECURE_TRUE) {
    UI_SHOW_EVENT(UI_EVENT_FINGER_DOWN_FROM_UNLOCKED);
  } else {
    UI_SHOW_EVENT(UI_EVENT_FINGER_DOWN_FROM_LOCKED);
  }
}

static void lock_animation(void) {
  // Use specific lock events based on context
  if (fwup_in_progress()) {
    UI_SHOW_EVENT(UI_EVENT_AUTH_LOCKED_FROM_FWUP);
  } else if (auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    UI_SHOW_EVENT(UI_EVENT_AUTH_LOCKED_FROM_ENROLLMENT);
  } else {
    UI_SHOW_EVENT(UI_EVENT_AUTH_LOCKED);
  }

  // TODO(W-4580)
  // After the event, so that the LEDs do not go off before the lock animation starts.
  UI_SET_IDLE_STATE(UI_EVENT_NO_IDLE);
}

// Callback: called when device locks (from lib/auth)
static void on_lock(bool show_animation, bool was_authenticated) {
  if (show_animation) {
    lock_animation();
  }
  // End a session-bound enrollment on the auth main thread, in order with the start handlers.
  // Don't block the lock source. If the queue is full, the next press is rejected instead.
  if (was_authenticated &&
      !ipc_send_opt(auth_port, NULL, 0, IPC_AUTH_LOCKED, (ipc_options_t){.timeout_ms = 0})) {
    LOGW("Auth queue full on lock");
  }
  ipc_send_empty(key_manager_port, IPC_KEY_MANAGER_CLEAR_DERIVED_KEY_CACHE);
}

// Callback: each enrollment press is user activity, so restart the lock and power-off timers.
// Reject the press if the session that the enrollment is bound to has ended.
static secure_bool_t on_enrollment_finger_press(void) {
  (void)refresh_auth();
  sleep_refresh_power_timer();
  return auth_enrollment_may_continue(auth_priv.running_policy);
}

// Ends the current enrollment, unless it runs while locked or the device is unlocked again.
static NO_OPTIMIZE void handle_locked(void) {
  if (!auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    return;
  }

  volatile secure_bool_t may_continue =
    auth_enrollment_may_continue(auth_priv.current_enrollment_ctx.policy);
  SECURE_IF_FAILIN(may_continue != SECURE_TRUE) {
    auth_priv.current_enrollment_ctx.enrollment_in_progress = false;
    bio_enroll_cancel();
  }
}

// ========== Internal fingerprint command handlers ==========
NO_OPTIMIZE void handle_start_fingerprint_enrollment_internal(ipc_ref_t* message) {
  auth_start_fingerprint_enrollment_internal_t* cmd =
    (auth_start_fingerprint_enrollment_internal_t*)message->object;

  // Never arm a session-bound enrollment on a locked device.
  volatile auth_enrollment_policy_t policy = auth_enrollment_policy(onboarding_complete);
  volatile secure_bool_t may_start = auth_enrollment_may_continue(policy);
  SECURE_IF_FAILIN(may_start != SECURE_TRUE) {
    LOGW("Enroll start while locked");
    return;
  }

  // Cancel any in-progress enrollment before starting a new one
  if (auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    LOGW("Enroll busy, cancel");
    auth_priv.current_enrollment_ctx.enrollment_in_progress = false;
    bio_enroll_cancel();
  }

  // Set up enrollment context
  auth_priv.current_enrollment_ctx.index = cmd->index;
  SECURE_DO({ auth_priv.current_enrollment_ctx.enroll_ok = SECURE_FALSE; });
  auth_priv.current_enrollment_ctx.policy = policy;
  auth_priv.current_enrollment_ctx.enrollment_in_progress = true;
  strncpy(auth_priv.current_enrollment_ctx.label, cmd->label, BIO_LABEL_MAX_LEN);
  auth_priv.current_enrollment_ctx.label[BIO_LABEL_MAX_LEN - 1] = '\0';
  fingerprint_label_normalize_blank_for_index(auth_priv.current_enrollment_ctx.index,
                                              auth_priv.current_enrollment_ctx.label,
                                              sizeof(auth_priv.current_enrollment_ctx.label));

  // Send UI event to indicate enrollment has started
  UI_SHOW_EVENT(UI_EVENT_ENROLLMENT_START);
}

void handle_cancel_fingerprint_enrollment_internal(ipc_ref_t* UNUSED(message)) {
  if (!auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    return;
  }

  auth_priv.current_enrollment_ctx.enrollment_in_progress = false;
  bio_enroll_cancel();
}

NO_OPTIMIZE void handle_get_enrolled_fingerprints_internal(ipc_ref_t* UNUSED(message)) {
  // Prepare response
  auth_enrolled_fingerprints_response_t response = {0};
  response.count = 0;

  // Collect enrolled fingerprints
  for (uint8_t i = 0; i < TEMPLATE_MAX_COUNT; i++) {
    if (bio_fingerprint_index_exists(i)) {
      response.indices[response.count] = i;

      // Retrieve the label for this fingerprint
      if (!bio_storage_label_retrieve(i, response.labels[response.count])) {
        LOGE("Label fail %d", i);
      }
      fingerprint_label_normalize_blank_for_index(i, response.labels[response.count],
                                                  sizeof(response.labels[response.count]));

      response.count++;
    }
  }

  // Send response with labels via UI event
  UI_SHOW_EVENT_WITH_DATA(UI_EVENT_FINGERPRINT_STATUS, &response, sizeof(response));
}

NO_OPTIMIZE void handle_delete_fingerprint_internal(ipc_ref_t* message) {
  auth_delete_fingerprint_internal_t* cmd = (auth_delete_fingerprint_internal_t*)message->object;

  uint32_t num_templates = 0;
  bio_storage_get_template_count(&num_templates);

  // Enforce the same minimum as phone-initiated removal at the storage owner.
  bool success = false;
  if (num_templates > 1) {
    bio_err_t err = bio_storage_delete_template(cmd->index);
    success = (err == BIO_ERR_NONE);
  }

  // Send UI event to update display
  if (success) {
    UI_SHOW_EVENT(UI_EVENT_FINGERPRINT_DELETED);
  } else {
    UI_SHOW_EVENT(UI_EVENT_FINGERPRINT_DELETE_FAILED);
  }
}

void enroll_failed_animation(void) {
  if (onboarding_complete()) {
    // A lock ended the enrollment, and lock_animation() already shows that.
    const bool ended_by_lock =
      auth_enrollment_may_continue(auth_priv.running_policy) != SECURE_TRUE;
    if (!ended_by_lock) {
      UI_SHOW_EVENT(UI_EVENT_ENROLLMENT_FAILED);
    }
    // After the event, as in lock_animation().
    UI_SET_IDLE_STATE(UI_EVENT_NO_IDLE);
  } else {
    UI_SET_IDLE_STATE(UI_EVENT_IDLE);
    UI_SHOW_EVENT(UI_EVENT_LED_CLEAR);
  }
}

NO_OPTIMIZE static void set_authenticated_via_fingerprint(uint8_t fingerprint_index) {
  auth_authenticate_biometrics(fingerprint_index);
}

NO_OPTIMIZE void handle_match_fail(void) {
  LOGE("FP match fail");
#if defined(PLATFORM_CFG_RELOCK_ON_FP_MISMATCH) && (PLATFORM_CFG_RELOCK_ON_FP_MISMATCH)
  deauthenticate();
#else
  if (is_authenticated() != SECURE_TRUE) {
    deauthenticate();
  }
#endif
  rtos_thread_sleep(RATE_LIMIT_FAIL_MS);
}

NO_OPTIMIZE void handle_start_fingerprint_enrollment(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_start_fingerprint_enrollment_rsp_tag;

  // Never arm a session-bound enrollment on a locked device. It can lock after the command check.
  volatile auth_enrollment_policy_t policy = auth_enrollment_policy(onboarding_complete);
  volatile secure_bool_t may_start = auth_enrollment_may_continue(policy);
  SECURE_IF_FAILIN(may_start != SECURE_TRUE) {
    rsp->msg.start_fingerprint_enrollment_rsp.rsp_status =
      fwpb_start_fingerprint_enrollment_rsp_start_fingerprint_enrollment_rsp_status_UNAUTHENTICATED;
    proto_send_rsp(cmd, rsp);
    return;
  }

  if (!cmd->msg.start_fingerprint_enrollment_cmd.has_handle) {
    auth_priv.current_enrollment_ctx.index = 0;
    memset(auth_priv.current_enrollment_ctx.label, 0, BIO_LABEL_MAX_LEN);
  } else {
    auth_priv.current_enrollment_ctx.index = cmd->msg.start_fingerprint_enrollment_cmd.handle.index;
    strncpy(auth_priv.current_enrollment_ctx.label,
            cmd->msg.start_fingerprint_enrollment_cmd.handle.label, BIO_LABEL_MAX_LEN);
    auth_priv.current_enrollment_ctx.label[BIO_LABEL_MAX_LEN - 1] = '\0';
  }
  fingerprint_label_normalize_blank_for_index(auth_priv.current_enrollment_ctx.index,
                                              auth_priv.current_enrollment_ctx.label,
                                              sizeof(auth_priv.current_enrollment_ctx.label));

  SECURE_DO({ auth_priv.current_enrollment_ctx.enroll_ok = SECURE_FALSE; });
  auth_priv.current_enrollment_ctx.policy = policy;
  auth_priv.current_enrollment_ctx.enrollment_in_progress = true;

  UI_SHOW_EVENT(UI_EVENT_ENROLLMENT_START);

  // Immediately reply -- enrollment doesn't happen within the NFC field.
  // This indicates to the caller that enrollment will begin.
  rsp->msg.start_fingerprint_enrollment_rsp.rsp_status =
    fwpb_start_fingerprint_enrollment_rsp_start_fingerprint_enrollment_rsp_status_SUCCESS;

  proto_send_rsp(cmd, rsp);
}

void handle_get_fingerprint_enrollment_status(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_get_fingerprint_enrollment_status_rsp_tag;

  uint32_t existing_template_count = 0;
  bio_storage_get_template_count(&existing_template_count);
  bool enroll_ok = false;
  if (cmd->msg.get_fingerprint_enrollment_status_cmd.app_knows_about_this_field) {
    // The app has been updated to a version that knows about this field, so we can use
    // the new fingerprint enrollment status logic.
    enroll_ok = auth_priv.current_enrollment_ctx.enroll_ok == SECURE_TRUE;
  } else {
    enroll_ok = existing_template_count > 0;
  }

  if (enroll_ok) {
    rsp->msg.get_fingerprint_enrollment_status_rsp.fingerprint_status =
      fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_COMPLETE;

    rsp->msg.get_fingerprint_enrollment_status_rsp.pass_count = auth_priv.enroll_stats.pass_count;
    rsp->msg.get_fingerprint_enrollment_status_rsp.fail_count = auth_priv.enroll_stats.fail_count;
    rsp->msg.get_fingerprint_enrollment_status_rsp.has_diagnostics = true;

    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.finger_coverage_valid =
      auth_priv.enroll_stats.diagnostics.finger_coverage_valid;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.finger_coverage =
      auth_priv.enroll_stats.diagnostics.finger_coverage;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.common_mode_noise_valid =
      auth_priv.enroll_stats.diagnostics.common_mode_noise_valid;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.common_mode_noise =
      auth_priv.enroll_stats.diagnostics.common_mode_noise;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.image_quality_valid =
      auth_priv.enroll_stats.diagnostics.image_quality_valid;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.image_quality =
      auth_priv.enroll_stats.diagnostics.image_quality;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.sensor_coverage_valid =
      auth_priv.enroll_stats.diagnostics.sensor_coverage_valid;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.sensor_coverage =
      auth_priv.enroll_stats.diagnostics.sensor_coverage;
    rsp->msg.get_fingerprint_enrollment_status_rsp.diagnostics.template_data_update_valid =
      auth_priv.enroll_stats.diagnostics.template_data_update_valid;

    goto out;
  }

  if (!auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    rsp->msg.get_fingerprint_enrollment_status_rsp.fingerprint_status =
      fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_NOT_IN_PROGRESS;
  } else {
    rsp->msg.get_fingerprint_enrollment_status_rsp.fingerprint_status =
      fwpb_get_fingerprint_enrollment_status_rsp_fingerprint_enrollment_status_INCOMPLETE;
  }

out:
  rsp->msg.get_fingerprint_enrollment_status_rsp.rsp_status =
    fwpb_get_fingerprint_enrollment_status_rsp_get_fingerprint_enrollment_status_rsp_status_SUCCESS;
  proto_send_rsp(cmd, rsp);
}

NO_OPTIMIZE void handle_query_authentication(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_query_authentication_rsp_tag;
  SECURE_DO_FAILOUT(is_authenticated() == SECURE_TRUE, {
    rsp->msg.query_authentication_rsp.rsp_status =
      fwpb_query_authentication_rsp_query_authentication_rsp_status_AUTHENTICATED;
    goto out;
  });

  rsp->msg.query_authentication_rsp.rsp_status =
    fwpb_query_authentication_rsp_query_authentication_rsp_status_UNAUTHENTICATED;

out:
  proto_send_rsp(cmd, rsp);
}

void handle_unlock_secret(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_send_unlock_secret_rsp_tag;
  rsp->status = fwpb_status_ERROR;

#ifdef CONFIG_PROD
  if (!feature_flags_get(fwpb_feature_flag_FEATURE_FLAG_UNLOCK)) {
    rsp->status = fwpb_status_FEATURE_NOT_SUPPORTED;
    goto out;
  }
#endif

  if (!proto_secure_channel_message_has_valid_sizes(&cmd->msg.send_unlock_secret_cmd.secret,
                                                    sizeof(unlock_secret_t))) {
    rsp->status = fwpb_status_INVALID_ARGUMENT;
    goto out;
  }

  _Static_assert(sizeof(cmd->msg.send_unlock_secret_cmd.secret.nonce.bytes) == AES_GCM_IV_LENGTH,
                 "nonce size mismatch");
  _Static_assert(sizeof(cmd->msg.send_unlock_secret_cmd.secret.mac.bytes) == AES_GCM_TAG_LENGTH,
                 "mac size mismatch");

  unlock_secret_t decrypted_secret = {0};
  if (secure_nfc_channel_decrypt(
        cmd->msg.send_unlock_secret_cmd.secret.ciphertext.bytes, decrypted_secret.bytes,
        cmd->msg.send_unlock_secret_cmd.secret.ciphertext.size,
        cmd->msg.send_unlock_secret_cmd.secret.nonce.bytes,
        cmd->msg.send_unlock_secret_cmd.secret.mac.bytes) != SECURE_CHANNEL_OK) {
    LOGE("Unlock decrypt fail");
    rsp->status = fwpb_status_SECURE_CHANNEL_ERROR;
    goto out;
  }

  unlock_err_t err =
    unlock_check_secret(&decrypted_secret, &rsp->msg.send_unlock_secret_rsp.remaining_delay_ms,
                        &rsp->msg.send_unlock_secret_rsp.retry_counter);
  if (err == UNLOCK_OK) {
#ifndef CONFIG_PROD
    auth_authenticate_unlock_secret();
#endif
    UI_SHOW_EVENT(UI_EVENT_AUTH_SUCCESS);
  }
  rsp->status = unlock_err_to_fwpb_status(err);

out:
  proto_send_rsp(cmd, rsp);
}

void handle_provision_unlock_secret(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_provision_unlock_secret_rsp_tag;
  rsp->status = fwpb_status_ERROR;

#ifdef CONFIG_PROD
  // Password/PIN unlock is disabled in production, so provisioning and replacement are unsupported.
  rsp->status = fwpb_status_FEATURE_NOT_SUPPORTED;
  goto out;
#endif

  if (!proto_secure_channel_message_has_valid_sizes(&cmd->msg.provision_unlock_secret_cmd.secret,
                                                    sizeof(unlock_secret_t))) {
    rsp->status = fwpb_status_INVALID_ARGUMENT;
    goto out;
  }

  _Static_assert(
    sizeof(cmd->msg.provision_unlock_secret_cmd.secret.nonce.bytes) == AES_GCM_IV_LENGTH,
    "nonce size mismatch");
  _Static_assert(
    sizeof(cmd->msg.provision_unlock_secret_cmd.secret.mac.bytes) == AES_GCM_TAG_LENGTH,
    "mac size mismatch");

  unlock_secret_t decrypted_secret = {0};
  if (secure_nfc_channel_decrypt(
        cmd->msg.provision_unlock_secret_cmd.secret.ciphertext.bytes, decrypted_secret.bytes,
        cmd->msg.provision_unlock_secret_cmd.secret.ciphertext.size,
        cmd->msg.provision_unlock_secret_cmd.secret.nonce.bytes,
        cmd->msg.provision_unlock_secret_cmd.secret.mac.bytes) != SECURE_CHANNEL_OK) {
    LOGE("Unlock decrypt fail");
    rsp->status = fwpb_status_SECURE_CHANNEL_ERROR;
    goto out;
  }

  unlock_err_t err = unlock_provision_secret(&decrypted_secret);
  rsp->status = unlock_err_to_fwpb_status(err);

out:
  proto_send_rsp(cmd, rsp);
}

void handle_unlock_limit_response(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_configure_unlock_limit_response_rsp_tag;
  rsp->status = fwpb_status_ERROR;

#ifdef CONFIG_PROD
  if (!feature_flags_get(fwpb_feature_flag_FEATURE_FLAG_UNLOCK)) {
    rsp->status = fwpb_status_FEATURE_NOT_SUPPORTED;
    goto out;
  }
#endif

  unlock_limit_response_t limit_response = DEFAULT_LIMIT_RESPONSE;

  switch (cmd->msg.configure_unlock_limit_response_cmd.unlock_limit_response) {
    case fwpb_configure_unlock_limit_response_cmd_response_cfg_UNLOCK_LIMIT_RESPONSE_DELAY:
      limit_response = RESPONSE_DELAY;
      break;
    case fwpb_configure_unlock_limit_response_cmd_response_cfg_UNLOCK_LIMIT_RESPONSE_WIPE_STATE:
      limit_response = RESPONSE_WIPE_STATE;
      break;
    default:
      LOGE("Bad limit response %d",
           cmd->msg.configure_unlock_limit_response_cmd.unlock_limit_response);
      goto out;
  }

  if (unlock_set_configured_limit_response(limit_response) != UNLOCK_OK) {
    LOGE("Limit response set fail");
    goto out;
  }

  rsp->status = fwpb_status_SUCCESS;

out:
  proto_send_rsp(cmd, rsp);
}

void handle_delete_fingerprint(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_delete_fingerprint_rsp_tag;
  rsp->status = fwpb_status_ERROR;

  uint32_t num_templates = 0;
  bio_storage_get_template_count(&num_templates);

  if (num_templates == 1) {
    rsp->status = fwpb_status_INVALID_STATE;
    goto out;
  }

  bio_err_t err = bio_storage_delete_template(cmd->msg.delete_fingerprint_cmd.index);
  switch (err) {
    case BIO_ERR_NONE:
      rsp->status = fwpb_status_SUCCESS;
      break;
    case BIO_ERR_TEMPLATE_DOESNT_EXIST:
      // intentional fall-through
    case BIO_ERR_LABEL_DOESNT_EXIST:
      rsp->status = fwpb_status_FILE_NOT_FOUND;
      break;
    default:
      break;
  }

out:
  proto_send_rsp(cmd, rsp);
}

void handle_get_enrolled_fingerprints(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_get_enrolled_fingerprints_rsp_tag;
  rsp->status = fwpb_status_ERROR;

  uint32_t count = 0;
  bio_storage_get_template_count(&count);

  rsp->msg.get_enrolled_fingerprints_rsp.handles_count = 0;
  rsp->msg.get_enrolled_fingerprints_rsp.max_count = TEMPLATE_MAX_COUNT;

  uint32_t filled = 0;
  for (uint32_t i = 0; i < TEMPLATE_MAX_COUNT && filled < count; i++) {
    if (bio_fingerprint_index_exists(i)) {
      // Only increment handles_count and retrieve labels for existing templates
      rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].index = i;
      memset(rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].label, 0,
             sizeof(rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].label));
      if (!bio_storage_label_retrieve(
            i, rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].label)) {
        LOGE("Label fail %ld", i);
      }
      fingerprint_label_normalize_blank_for_index(
        i, rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].label,
        sizeof(rsp->msg.get_enrolled_fingerprints_rsp.handles[filled].label));
      filled++;
    }
  }

  // Update handles_count based on actual filled templates
  rsp->msg.get_enrolled_fingerprints_rsp.handles_count = filled;

  if (filled == count) {
    rsp->status = fwpb_status_SUCCESS;
  } else {
    rsp->status = fwpb_status_STORAGE_ERR;
  }

  proto_send_rsp(cmd, rsp);
}

void handle_get_unlock_method(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  // This endpoint requires auth. So, at this point, we're *should* be guaranteed to have some kind
  // of valid state.
  if (is_authenticated() != SECURE_TRUE) {
    // Double check that we're authenticated. Not a security sensitive check.
    rsp->status = fwpb_status_UNAUTHENTICATED;
    goto out;
  }

  rsp->which_msg = fwpb_wallet_rsp_get_unlock_method_rsp_tag;
  rsp->status = fwpb_status_SUCCESS;
  rsp->msg.get_unlock_method_rsp.fingerprint_index = BIO_TEMPLATE_ID_INVALID;

  // IMPORTANT: Must match unlock_method in wallet.proto
  auth_unlock_method_t method = auth_get_unlock_method();
  rsp->msg.get_unlock_method_rsp.method = (fwpb_get_unlock_method_rsp_unlock_method)method;

  if (method == AUTH_METHOD_BIOMETRICS) {
    rsp->msg.get_unlock_method_rsp.fingerprint_index = auth_get_fingerprint_index();
  }

out:
  proto_send_rsp(cmd, rsp);
}

void handle_set_fingerprint_label(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();
  char label[BIO_LABEL_MAX_LEN] = {0};

  rsp->which_msg = fwpb_wallet_rsp_set_fingerprint_label_rsp_tag;
  rsp->status = fwpb_status_ERROR;

  strncpy(label, cmd->msg.set_fingerprint_label_cmd.handle.label, sizeof(label) - 1);
  fingerprint_label_normalize_blank_for_index(cmd->msg.set_fingerprint_label_cmd.handle.index,
                                              label, sizeof(label));

  if (!bio_storage_label_save(cmd->msg.set_fingerprint_label_cmd.handle.index, label)) {
    rsp->status = fwpb_status_STORAGE_ERR;
    goto out;
  }

  rsp->status = fwpb_status_SUCCESS;

out:
  proto_send_rsp(cmd, rsp);
}

void handle_cancel_fingerprint_enrollment(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_cancel_fingerprint_enrollment_rsp_tag;

  if (!auth_priv.current_enrollment_ctx.enrollment_in_progress) {
    rsp->status = fwpb_status_INVALID_STATE;
    goto out;
  }

  auth_priv.current_enrollment_ctx.enrollment_in_progress = false;
  // Don't clear index here — the matching thread may still need it if
  // bio_enroll_finger completes despite the cancel. The matching thread
  // saves used_index before clearing index itself.
  bio_enroll_cancel();
  rsp->status = fwpb_status_SUCCESS;

out:
  proto_send_rsp(cmd, rsp);
}

#ifndef CONFIG_PROD
NO_OPTIMIZE static void handle_unlock_device(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd((uint8_t*)message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();

  rsp->which_msg = fwpb_wallet_rsp_unlock_device_rsp_tag;
  rsp->status = fwpb_status_SUCCESS;
  rsp->msg.unlock_device_rsp.rsp_status = fwpb_unlock_device_rsp_unlock_device_rsp_status_SUCCESS;
  auth_authenticate_unlock_secret();

  proto_send_rsp(cmd, rsp);
}
#endif

void auth_main_thread(void* UNUSED(args)) {
  sysevent_wait(SYSEVENT_SLEEP_TIMER_READY | SYSEVENT_FEATURE_FLAGS_READY, true);

#ifndef CONFIG_PROD
  unlock_init_and_begin_delay();
#else
  if (feature_flags_get(fwpb_feature_flag_FEATURE_FLAG_UNLOCK)) {
    unlock_init_and_begin_delay();
  }
#endif

  for (;;) {
    ipc_ref_t message = {0};
    ipc_recv(auth_port, &message);

    switch (message.tag) {
        // ========== PROTO/NFC COMMANDS (External) ==========
        // These commands come from phone app via NFC and send proto responses

      case IPC_PROTO_START_FINGERPRINT_ENROLLMENT_CMD: {
        handle_start_fingerprint_enrollment(&message);
        break;
      }
      case IPC_PROTO_GET_FINGERPRINT_ENROLLMENT_STATUS_CMD: {
        handle_get_fingerprint_enrollment_status(&message);
        break;
      }
      case IPC_PROTO_QUERY_AUTHENTICATION_CMD: {
        handle_query_authentication(&message);
        break;
      }
      case IPC_PROTO_SEND_UNLOCK_SECRET_CMD: {
        handle_unlock_secret(&message);
        break;
      }
      case IPC_PROTO_PROVISION_UNLOCK_SECRET_CMD: {
        handle_provision_unlock_secret(&message);
        break;
      }
      case IPC_PROTO_CONFIGURE_UNLOCK_LIMIT_RESPONSE_CMD: {
        handle_unlock_limit_response(&message);
        break;
      }
      case IPC_PROTO_DELETE_FINGERPRINT_CMD: {
        handle_delete_fingerprint(&message);
        break;
      }
      case IPC_PROTO_GET_ENROLLED_FINGERPRINTS_CMD: {
        handle_get_enrolled_fingerprints(&message);
        break;
      }
      case IPC_PROTO_GET_UNLOCK_METHOD_CMD: {
        handle_get_unlock_method(&message);
        break;
      }
      case IPC_PROTO_SET_FINGERPRINT_LABEL_CMD: {
        handle_set_fingerprint_label(&message);
        break;
      }
      case IPC_PROTO_CANCEL_FINGERPRINT_ENROLLMENT_CMD: {
        handle_cancel_fingerprint_enrollment(&message);
        break;
      }
      case IPC_PROTO_UNLOCK_DEVICE_CMD: {
#ifndef CONFIG_PROD
        handle_unlock_device(&message);
#else
        LOGE("Unsupported");
#endif
        break;
      }

        // ========== INTERNAL COMMANDS (Firmware-to-Firmware) ==========
        // These commands come from internal firmware components
        // They do NOT send proto responses back via NFC

      case IPC_AUTH_SET_TIMESTAMP: {
        auth_priv.timestamp = ((auth_set_timestamp_t*)message.object)->timestamp;
        break;
      }
      case IPC_AUTH_PRESENT_GRANT_FOR_FINGERPRINT_ENROLLMENT: {
        present_grant_for_fingerprint_enrollment();
        break;
      }
      case IPC_AUTH_START_FINGERPRINT_ENROLLMENT_INTERNAL: {
        handle_start_fingerprint_enrollment_internal(&message);
        break;
      }
      case IPC_AUTH_GET_ENROLLED_FINGERPRINTS_INTERNAL: {
        handle_get_enrolled_fingerprints_internal(&message);
        break;
      }
      case IPC_AUTH_CANCEL_FINGERPRINT_ENROLLMENT_INTERNAL: {
        handle_cancel_fingerprint_enrollment_internal(&message);
        break;
      }
      case IPC_AUTH_LOCKED: {
        handle_locked();
        break;
      }
      case IPC_AUTH_DELETE_FINGERPRINT_INTERNAL: {
        handle_delete_fingerprint_internal(&message);
        break;
      }
      default: {
        LOGE("Unknown msg %ld", message.tag);
      }
    }
  }
}

NO_OPTIMIZE void auth_matching_thread(void* UNUSED(args)) {
  bool bio_lib_ready = bio_lib_init();
  if (bio_lib_ready) {
    sysevent_set(SYSEVENT_BIO_READY);
  }
  for (;;) {
    unsigned int glitch_count = secure_glitch_get_count();
    if (!bio_lib_ready) {
      LOGW("Retrying bio init");
      rtos_thread_sleep(bio_lib_retry_ms);
      bio_lib_reset();
      bio_lib_ready = bio_lib_init();
      if (bio_lib_ready) {
        sysevent_set(SYSEVENT_BIO_READY);
      }
      continue;
    }

    // Wait indefinitely for an external interrupt from the fingerprint sensor
    // which indicates that there is a finger on the sensor.
    if (!bio_wait_for_finger_blocking(BIO_FINGER_DOWN)) {
      // Cancelled -- enrollment state already cleared by cancel handler
      continue;
    }

    sleep_refresh_power_timer();

    if (auth_priv.current_enrollment_ctx.enrollment_in_progress &&
        auth_priv.current_enrollment_ctx.index !=
          BIO_TEMPLATE_ID_INVALID) {  // Fingerprint enrollment
      auth_priv.running_policy = auth_priv.current_enrollment_ctx.policy;
      SECURE_DO_ONCE({
        bool res = bio_enroll_finger(auth_priv.current_enrollment_ctx.index,
                                     auth_priv.current_enrollment_ctx.label,
                                     &auth_priv.enroll_stats, on_enrollment_finger_press);
        SECURE_IF_FAILOUT(res == true) { auth_priv.current_enrollment_ctx.enroll_ok = SECURE_TRUE; }
        else {
          auth_priv.current_enrollment_ctx.enroll_ok = SECURE_FALSE;
          enroll_failed_animation();
        }
      });

      if (auth_priv.current_enrollment_ctx.enroll_ok != SECURE_TRUE) {
        LOGE("Enroll fail id %d", auth_priv.current_enrollment_ctx.index);
      }

      uint32_t used_index = auth_priv.current_enrollment_ctx.index;
      auth_priv.current_enrollment_ctx.enrollment_in_progress = false;
      auth_priv.current_enrollment_ctx.index = BIO_TEMPLATE_ID_INVALID;

      SECURE_DO_FAILOUT(auth_priv.current_enrollment_ctx.enroll_ok == SECURE_TRUE, {
        // Deletes an outstanding grant if this fingerprint enrollment happened as part
        // of the fingerprint reset flow. This does nothing if there is no persisted grant request.
        grant_protocol_delete_outstanding_request();

        auth_complete_enrollment(auth_priv.running_policy, used_index);

        // Clear the enrollment rest animation now that enrollment is complete
        UI_SET_IDLE_STATE(UI_EVENT_NO_IDLE);
      });
    } else if ((onboarding_complete() == SECURE_TRUE)) {  // Fingerprint unlock
      // Give the user some immediate feedback by turning on the LED; the actual matching takes
      // a few hundred ms, so this makes the device feel more responsive.
      finger_down_animation();

      if (!bio_fingerprint_exists()) {
        LOGW("No fp enrolled");
        rtos_thread_sleep(RATE_LIMIT_MS);
        goto wait_for_up;
      }

      // Fingerprint matching.
      secure_bool_t matched = SECURE_FALSE;
      bio_template_id_t fingerprint_index = 0;
      if (bio_authenticate_finger(&matched, &fingerprint_index, auth_priv.timestamp) !=
          SECURE_TRUE) {
        handle_match_fail();
        goto wait_for_up;
      }

      // Only update authentication state if match was okay.
      // Also check that no glitches have been detected since the last run of this thread loop.
      SECURE_DO_FAILOUT((matched == SECURE_TRUE) && (glitch_count == secure_glitch_get_count()), {
        set_authenticated_via_fingerprint(fingerprint_index);

        // Reset retry unlock counter on successful fingerprint match.
        unlock_err_t unlock_err = unlock_reset_retry_counter();
        if ((unlock_err != UNLOCK_OK) && (unlock_err != UNLOCK_NOT_INITIALIZED)) {
          LOGW("Retry counter reset fail");
        }
      });

      SECURE_DO_FAILIN(matched != SECURE_TRUE, { handle_match_fail(); });
    }

  wait_for_up:
    (void)bio_wait_for_finger_blocking(BIO_FINGER_UP);
  }
}

void auth_task_create(bool no_threads) {
  auth_init((auth_config_t){.expiry_ms = PLATFORM_CFG_AUTH_EXPIRY_MS},
            (auth_callbacks_t){.on_lock = on_lock});

  if (no_threads) {
    // An unfortunate workaround, but: the mfgtest image calls functions that require
    // the above objects to be created. However, it can't run the auth threads, because
    // they actively use the sensor, but the mfgtest image needs to use the sensor for
    // self tests.
    return;
  }

  auth_priv.main_thread_handle =
    rtos_thread_create(auth_main_thread, NULL, RTOS_THREAD_PRIORITY_NORMAL, 2048);
  ASSERT(auth_priv.main_thread_handle);

  auth_priv.matching_thread_handle =
    rtos_thread_create(auth_matching_thread, NULL, RTOS_THREAD_PRIORITY_HIGH, 2048);
  ASSERT(auth_priv.matching_thread_handle);

  auth_priv.queue = rtos_queue_create(auth_queue, ipc_ref_t, 4);
  ASSERT(auth_priv.queue);

  ipc_register_port(auth_port, auth_priv.queue);
}
