#include "bio.h"
#include "bio_impl.h"

// clang-format off
#include <stddef.h>  // FPC forgot to include stddef.h in some of their headers,
                     // so this include must come first.
// clang-format on
#include "auth.h"
#include "bitlog.h"
#include "fpc_bep_algorithms.h"
#include "fpc_bep_bio.h"
#include "fpc_bep_image.h"
#include "fpc_bep_sensor.h"
#include "fpc_bep_sensor_test.h"
#include "fpc_bep_types.h"
#include "fpc_timebase.h"
#include "ipc.h"
#include "kv.h"
#include "log.h"
#include "metadata.h"
#include "perf.h"
#include "rtos.h"
#include "sysinfo.h"
#include "ui_messaging.h"

#define BIO_IMAGE_CAPTURE_MAX_TRIES (4)
#define BLOCKING_WAIT               (RTOS_EVENT_GROUP_TIMEOUT_MAX)

#define TEMPLATE_TO_FW_VERSION_KEY_LEN (4)
#define TEMPLATE_TO_FW_VERSION_KEY_FMT "fp%d"

// See note in fpc_hal.c about why this is bad.
uint32_t number_required_samples = 0;

static struct {
  uint32_t sensor_hw_detect_poll_period_ms;
  uint32_t finger_detect_timeout_ms;
  uint32_t image_capture_tries;
  uint32_t enroll_tries;
  fpc_bep_template_t* template;
  volatile bool cancel_triggered;
  bio_template_id_t template_id;
  bio_match_stats_t match_stats;
} bio_priv = {
  .sensor_hw_detect_poll_period_ms = 4,  // Was 20, not sure if this helps.
  .finger_detect_timeout_ms = 10000,
  .image_capture_tries = 4,
  .enroll_tries = 4,
  .template = NULL,
  .template_id = TEMPLATE_MAX_COUNT + 1,  // Only valid if template != NULL
  .cancel_triggered = false,
  .match_stats = {.pass_counts = {[0 ... TEMPLATE_MAX_COUNT - 1] = {0}}, .fail_count = 0},
};

static struct {
  perf_counter_t* enroll;
  perf_counter_t* auth;
  perf_counter_t* capture;
  perf_counter_t* errors;
  perf_counter_t* enroll_pass;
  perf_counter_t* enroll_fail;
} perf;

static void bio_update_match_stats(bio_template_id_t template, bool matched) {
  if (matched) {
    bio_priv.match_stats.pass_counts[template].tally++;
  } else {
    bio_priv.match_stats.fail_count++;
  }
}

static fpc_bep_result_t wait_for_finger_status(fpc_bep_finger_status_t status,
                                               uint32_t timeout_ms) {
  // We must use a busy wait if checking for finger not present (i.e. finger up), since the
  // external interrupt is only generated when the finger is present. While this does consume
  // more power, this is only required for fingerprint enrollment.
  const bool use_exti = (status == FPC_BEP_FINGER_STATUS_PRESENT);

  for (;;) {
    fpc_bep_result_t result = fpc_bep_sensor_sleep(bio_priv.sensor_hw_detect_poll_period_ms);
    if (result != FPC_BEP_RESULT_OK) {
      LOGE("Sleep fail: %d", result);
      goto fail;
    }

    bio_sensor_unlock();
    fpc_sensor_wfi(timeout_ms, fpc_sensor_spi_check_irq, use_exti);
    bio_sensor_lock();

    if (bio_priv.cancel_triggered) {
      goto cancel;
    }

    fpc_bep_finger_status_t finger_present;
    result = fpc_bep_check_finger_present(&finger_present);
    if (finger_present == status) {
      break;
    }
    if (result != FPC_BEP_RESULT_OK) {
      LOGE("Finger chk: %d", result);
      goto fail;
    }
  }

  perf_end(perf.capture);
  return FPC_BEP_RESULT_OK;

cancel:
  perf_cancel(perf.capture);
  perf_count(perf.errors);
  fpc_bep_sensor_deep_sleep();
  return FPC_BEP_RESULT_CANCELLED;

fail:
  perf_cancel(perf.capture);
  perf_count(perf.errors);
  fpc_bep_sensor_deep_sleep();
  return FPC_BEP_RESULT_GENERAL_ERROR;
}

static fpc_bep_result_t wait_for_finger_down(uint32_t timeout_ms) {
  return wait_for_finger_status(FPC_BEP_FINGER_STATUS_PRESENT, timeout_ms);
}

static fpc_bep_result_t wait_for_finger_up(uint32_t timeout_ms) {
  return wait_for_finger_status(FPC_BEP_FINGER_STATUS_NOT_PRESENT, timeout_ms);
}

static bool capture_image_and_extract_template(fpc_bep_image_t* image) {
  bool capture_result = bio_capture_image(image, bio_priv.image_capture_tries);
  if (!capture_result) {
    LOGE("Image capture fail");
    return false;
  }

  // Extract template from image, template stored within bep_lib for internal matching.
  fpc_bep_result_t result = fpc_bep_image_extract(&image, NULL);
  if (result != FPC_BEP_RESULT_OK) {
    LOGE("Tmpl extract: %d", result);
    return false;
  }

  return true;
}

NO_OPTIMIZE static secure_bool_t match_image(fpc_bep_identify_result_t* identify_result) {
  volatile fpc_bep_result_t result =
    fpc_bep_identify((const fpc_bep_template_t**)&bio_priv.template, 1, identify_result);

  SECURE_IF_FAILIN(result != FPC_BEP_RESULT_OK) {
    BITLOG_EVENT(bio_auth_error, result);
    return SECURE_FALSE;
  }

  SECURE_DO({ ASSERT_LOG(result == FPC_BEP_RESULT_OK, "%d", result); });

  SECURE_DO_FAILIN(identify_result->match != true, {
    // Free resources for template which didn't match.
    result = fpc_bep_template_delete(&bio_priv.template);
    ASSERT_LOG(result == FPC_BEP_RESULT_OK, "%d", result);
    SECURE_ASSERT(result == FPC_BEP_RESULT_OK);
  });

  SECURE_DO_FAILOUT(identify_result->match == true, { return SECURE_TRUE; });

  return SECURE_FALSE;
}

// Match the currently image (held by FPC-BEP library) against all templates
static secure_bool_t match_against_all_templates(fpc_bep_identify_result_t* identify_result,
                                                 bool* update_template) {
  *update_template = false;
  secure_bool_t match_found = SECURE_FALSE;

  for (bio_template_id_t id = 0; id < TEMPLATE_MAX_COUNT; id++) {
    if (!bio_storage_template_retrieve(id, &bio_priv.template)) {
      continue;
    }

    if (match_image(identify_result) == SECURE_TRUE) {
      identify_result->index = id;
      bio_priv.template_id = id;
      match_found = SECURE_TRUE;

      // Send AUTH_SUCCESS event with correct template index
      fingerprint_auth_data_t auth_data = {.template_index = id};
      UI_SHOW_EVENT_WITH_DATA(UI_EVENT_AUTH_SUCCESS, &auth_data, sizeof(auth_data));

      goto out;
    }
  }

out:
  fpc_bep_identify_release(update_template);
  return match_found;
}

void bio_perf_init(void) {
  perf.enroll = perf_create(PERF_COUNT, bio_enroll);
  perf.auth = perf_create(PERF_ELAPSED, bio_auth);
  perf.capture = perf_create(PERF_ELAPSED, bio_capture);
  perf.errors = perf_create(PERF_COUNT, bio_errors);
  perf.enroll_pass = perf_create(PERF_COUNT, bio_enroll_pass);
  perf.enroll_fail = perf_create(PERF_COUNT, bio_enroll_fail);
}

bool bio_capture_image(fpc_bep_image_t* image, uint8_t max_tries) {
  perf_begin(perf.capture);

  uint8_t tries = 0;
  while (tries < max_tries) {
    fpc_bep_result_t result = wait_for_finger_down(bio_priv.finger_detect_timeout_ms);
    if (result != FPC_BEP_RESULT_OK) {
      LOGE("Finger down fail: %d", result);
      goto fail;
    }

    result = fpc_bep_capture(image);  // Sensor is put into deep sleep mode after this call
    if (result == FPC_BEP_RESULT_OK) {
      // Clean capture
      break;
    }

    // Errors can easily be happen in case of a partial fingerprint capture: try again.
    tries++;
  }

  if (tries >= max_tries) {
    goto fail;
  }

  perf_end(perf.capture);
  return true;

fail:
  perf_cancel(perf.capture);
  perf_count(perf.errors);
  return false;
}

bool bio_wait_for_finger_non_blocking(bio_gesture_t gesture) {
  fpc_bep_finger_status_t status;
  switch (gesture) {
    case BIO_FINGER_DOWN:
      status = FPC_BEP_FINGER_STATUS_PRESENT;
      break;
    case BIO_FINGER_UP:
      status = FPC_BEP_FINGER_STATUS_NOT_PRESENT;
      break;
    default:
      LOGE("Bad gesture: %d", gesture);
      return false;
  }

  bio_sensor_lock();
  fpc_bep_result_t result = fpc_bep_sensor_sleep(bio_priv.sensor_hw_detect_poll_period_ms);
  if (result != FPC_BEP_RESULT_OK) {
    LOGE("Sleep fail: %d", result);
    fpc_bep_sensor_deep_sleep();
    bio_sensor_unlock();
    return false;
  }

  fpc_bep_finger_status_t finger_present;
  result = fpc_bep_check_finger_present(&finger_present);
  if (result != FPC_BEP_RESULT_OK) {
    fpc_bep_sensor_deep_sleep();
    bio_sensor_unlock();
    return false;
  }
  bio_sensor_unlock();
  return (finger_present == status);
}

bool bio_wait_for_finger_blocking(bio_gesture_t gesture) {
#if BIO_DEV_MODE
  // This function is called from auth_task, and interferes with other FPC
  // sensor API calls.
  while (true) rtos_thread_sleep(5000);
#endif
  bio_sensor_lock();
  fpc_bep_result_t result = FPC_BEP_RESULT_GENERAL_ERROR;
  switch (gesture) {
    case BIO_FINGER_DOWN:
      result = wait_for_finger_down(BLOCKING_WAIT);
      break;
    case BIO_FINGER_UP:
      result = wait_for_finger_up(BLOCKING_WAIT);
      break;
    default:
      LOGE("Bad gesture: %d", gesture);
      break;
  }
  bio_sensor_unlock();
  if (result == FPC_BEP_RESULT_CANCELLED) {
    bio_priv.cancel_triggered = false;
    return false;
  }
  ASSERT_LOG(result == FPC_BEP_RESULT_OK, "%d", result);
  return true;
}

// Enrolls the image only if the caller accepts the press.
NO_OPTIMIZE static fpc_bep_result_t enroll_image(fpc_bep_image_t* image,
                                                 fpc_bep_enrollment_status_t* enroll_status,
                                                 bio_enroll_finger_press_cb_t on_finger_press) {
  volatile secure_bool_t press_allowed = on_finger_press();
  SECURE_IF_FAILIN(press_allowed != SECURE_TRUE) { return FPC_BEP_RESULT_CANCELLED; }
  return fpc_bep_enroll(image, enroll_status);
}

bool bio_enroll_finger(bio_template_id_t id, char label[BIO_LABEL_MAX_LEN],
                       bio_enroll_stats_t* stats, bio_enroll_finger_press_cb_t on_finger_press) {
  bio_sensor_lock();
  perf_count(perf.enroll);
  perf_reset(perf.enroll_pass);
  perf_reset(perf.enroll_fail);

  enrollment_progress_data_t start_data = {.samples_remaining = number_required_samples,
                                           .total_samples = number_required_samples};
  UI_SHOW_EVENT_WITH_DATA(UI_EVENT_ENROLLMENT_START, &start_data, sizeof(start_data));

  fpc_bep_enrollment_status_t enroll_status;

  fpc_biometrics_init();

  fpc_bep_image_t* image = fpc_bep_image_new();
  fpc_bep_template_t* enroll_template = NULL;
  bool template_persisted = false;
  if (id >= TEMPLATE_MAX_COUNT) {
    LOGE("Bad tmpl id: %d", id);
    goto hard_fail;
  }

  fpc_bep_result_t result = fpc_bep_enroll_start();
  if (result != FPC_BEP_RESULT_OK) {
    LOGE("Enroll start fail: %d", result);
    BITLOG_EVENT(bio_enroll_error, result);
    goto hard_fail;
  }

  uint32_t tries = 0;
  uint32_t previous_samples_remaining = number_required_samples;
  while (tries < bio_priv.enroll_tries) {
    if (bio_priv.cancel_triggered) {
      bio_priv.cancel_triggered = false;
      goto fail;
    }

    if (image == NULL) {
      BITLOG_EVENT(fp_err, BIO_FP_ERR_OOM);
      goto fail;
    }

    // Capture image. Finger must be lifted before capture.
    if (!bio_capture_image(image, BIO_IMAGE_CAPTURE_MAX_TRIES)) {
      continue;
    }

    // Enroll fingerprint
    result = enroll_image(image, &enroll_status, on_finger_press);
    if (result == FPC_BEP_RESULT_CANCELLED) {
      LOGW("Enroll stopped");
      goto fail;
    }
    if (result != FPC_BEP_RESULT_OK) {
      BITLOG_EVENT(bio_enroll_error, result);

      if (result == FPC_BEP_RESULT_TOO_MANY_BAD_IMAGES) {
        // Must abort
        goto fail;
      }

      LOGE("Enroll fail: %d", result);
      tries++;
      continue;
    }

    if (enroll_status.samples_remaining == 0) {
      perf_count(perf.enroll_pass);
      break;
    }

    // Indicate whether the sample was accepted to the user via the LED.
    if (enroll_status.samples_remaining < previous_samples_remaining) {
      // Record good samples only; we want to see the quality of the template, which
      // is formed from only samples we accept.
      bio_get_and_update_diagnostics(&stats->diagnostics);

      perf_count(perf.enroll_pass);
      enrollment_progress_data_t progress_data = {
        .samples_remaining = enroll_status.samples_remaining,
        .total_samples = number_required_samples};
      UI_SHOW_EVENT_WITH_DATA(UI_EVENT_ENROLLMENT_PROGRESS_GOOD, &progress_data,
                              sizeof(progress_data));
    } else {
      enrollment_progress_data_t progress_data = {
        .samples_remaining = enroll_status.samples_remaining,
        .total_samples = number_required_samples};
      UI_SHOW_EVENT_WITH_DATA(UI_EVENT_ENROLLMENT_PROGRESS_BAD, &progress_data,
                              sizeof(progress_data));
      perf_count(perf.enroll_fail);
    }

    previous_samples_remaining = enroll_status.samples_remaining;

    wait_for_finger_up(BLOCKING_WAIT);
  }

  result = fpc_bep_enroll_finish(&enroll_template);  // May be null
  if (result != FPC_BEP_RESULT_OK) {
    BITLOG_EVENT(bio_enroll_error, result);
    goto hard_fail;
  }

  // Free the image before saving — it's no longer needed after enroll_finish.
  fpc_bep_image_delete(&image);

  // Save the template
  result = bio_storage_template_save(id, enroll_template);
  if (!result) {
    LOGE("Tmpl save fail");
    goto fail;
  }
  template_persisted = true;

  fpc_bep_template_delete(&enroll_template);

  // Save the label
  if (!bio_storage_label_save(id, label)) {
    LOGE("Label save fail");
    goto fail;
  }

  // Save which firmware version this template was enrolled with
  kv_result_t kv_result = bio_template_enrolled_by_version_store(id);
  if (kv_result != KV_ERR_NONE) {
    LOGE("FW ver save: %d", kv_result);
    goto fail;
  }

  // Signal completion only after all artifacts are persisted, so any
  // status query triggered by this event sees consistent storage.
  UI_SHOW_EVENT(UI_EVENT_ENROLLMENT_COMPLETE);

  const uint32_t pass = (uint32_t)perf_get_count(perf.enroll_pass);
  const uint32_t fail = (uint32_t)perf_get_count(perf.enroll_fail);
  stats->pass_count = pass;
  stats->fail_count = fail;

  bio_sensor_unlock();
  return true;

hard_fail:
  perf_count(perf.errors);
fail:
  if (image != NULL) {
    fpc_bep_image_delete(&image);
  }
  (void)fpc_bep_enroll_finish(&enroll_template);
  fpc_bep_template_delete(&enroll_template);
  // Roll back any persisted template and label to avoid orphaned state.
  if (template_persisted) {
    bio_storage_delete_template(id);
  }
  // NOTE: Caller must play an animation here.
  bio_sensor_unlock();
  return false;
}

void bio_enroll_cancel(void) {
  bio_priv.cancel_triggered = true;
  fpc_sensor_wfi_cancel();
}

NO_OPTIMIZE secure_bool_t bio_authenticate_finger(secure_bool_t* is_match,
                                                  bio_template_id_t* match_template_id,
                                                  uint32_t comms_timestamp) {
  secure_bool_t ret = SECURE_FALSE;

  SECURE_DO({ *is_match = SECURE_FALSE; });
  *match_template_id = BIO_TEMPLATE_ID_INVALID;

  bio_sensor_lock();
  perf_begin(perf.auth);

  fpc_bep_image_t* image = fpc_bep_image_new();
  if (!image) {
    LOGE("Image alloc fail");
    BITLOG_EVENT(fp_err, BIO_FP_ERR_OOM);
    perf_cancel(perf.auth);
    perf_count(perf.errors);
    goto out;
  }

  if (!capture_image_and_extract_template(image)) {
    UI_SHOW_EVENT(UI_EVENT_FINGERPRINT_BAD);
    perf_cancel(perf.auth);
    perf_count(perf.errors);
    goto out;
  }

  fpc_bep_identify_result_t identify_result = {.match = false, .index = 0};
  bool update_template = false;
  if (match_against_all_templates(&identify_result, &update_template) != SECURE_TRUE) {
    UI_SHOW_EVENT(UI_EVENT_FINGERPRINT_BAD);
    perf_cancel(perf.auth);
    perf_count(perf.errors);
    goto out;
  }

  SECURE_DO_FAILOUT(identify_result.match, {
    *match_template_id = identify_result.index;
    *is_match = SECURE_TRUE;

    if (update_template) {
      bio_update_template(*match_template_id, bio_priv.template, comms_timestamp);
    }
  });

  ret = SECURE_TRUE;

  perf_end(perf.auth);

out:
  bio_update_match_stats(*match_template_id, identify_result.match);
  fpc_bep_template_delete(&bio_priv.template);
  if (image != NULL) {
    fpc_bep_image_delete(&image);
  }
  bio_sensor_unlock();
  return ret;
}

bio_match_stats_t* bio_match_stats_get(void) {
  return &bio_priv.match_stats;
}

void bio_match_stats_clear(void) {
  bio_priv.match_stats.fail_count = 0;
  for (uint32_t i = 0; i < TEMPLATE_MAX_COUNT; i++) {
    bio_priv.match_stats.pass_counts[i].tally = 0;
  }
}

bio_diagnostics_t bio_get_diagnostics(void) {
  const fpc_bep_diagnostics_parameters_t diagnostics = fpc_bep_diagnostic_data_read();

  bio_diagnostics_t out = {0};

  if (diagnostics.finger_coverage & 0x8000) {
    out.finger_coverage = diagnostics.finger_coverage & 0x7FFF;
    out.finger_coverage_valid = true;
  }

  if (diagnostics.common_mode_noise & 0x80) {
    out.common_mode_noise = diagnostics.common_mode_noise & 0x7F;
    out.common_mode_noise_valid = true;
  }

  if (diagnostics.image_quality & 0x80) {
    out.image_quality = diagnostics.image_quality & 0x7F;
    out.image_quality_valid = true;
  }

  if (diagnostics.sensor_coverage & 0x80) {
    out.sensor_coverage = diagnostics.sensor_coverage & 0x7F;
    out.sensor_coverage_valid = true;
  }

  if (diagnostics.template_data_update & 0x80) {
    out.template_data_update = diagnostics.template_data_update & 0x7F;
    out.template_data_update_valid = true;
  }

  return out;
}

// Calculate a running average of the diagnostics fields.
#define UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, field)           \
  do {                                                             \
    if (new.field##_valid) {                                       \
      if (diagnostics->field##_valid) {                            \
        diagnostics->field = (diagnostics->field + new.field) / 2; \
      } else {                                                     \
        diagnostics->field = new.field;                            \
        diagnostics->field##_valid = true;                         \
      }                                                            \
    }                                                              \
  } while (0)

void bio_get_and_update_diagnostics(bio_diagnostics_t* diagnostics) {
  ASSERT(diagnostics);
  const bio_diagnostics_t new = bio_get_diagnostics();
  UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, finger_coverage);
  UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, common_mode_noise);
  UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, image_quality);
  UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, sensor_coverage);
  UPDATE_DIAGNOSTIC_FIELD(diagnostics, new, template_data_update);
}

kv_result_t bio_template_enrolled_by_version_get(bio_template_id_t id, uint32_t* version_out) {
  char template_id[TEMPLATE_TO_FW_VERSION_KEY_LEN] = {0};
  snprintf(template_id, sizeof(template_id), TEMPLATE_TO_FW_VERSION_KEY_FMT, id);
  uint8_t length = sizeof(*version_out);
  return kv_get(template_id, version_out, &length);
}

kv_result_t bio_template_enrolled_by_version_store(bio_template_id_t id) {
  uint32_t fw_version = 0;
  if (metadata_get_firmware_version(&fw_version) != METADATA_VALID) {
    LOGE("FW ver get fail");
    return KV_ERR_IO;
  }

  char template_id[TEMPLATE_TO_FW_VERSION_KEY_LEN] = {0};
  snprintf(template_id, sizeof(template_id), TEMPLATE_TO_FW_VERSION_KEY_FMT, id);

  return kv_set(template_id, &fw_version, sizeof(fw_version));
}
