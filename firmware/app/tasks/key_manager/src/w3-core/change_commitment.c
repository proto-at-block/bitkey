#include "bip32.h"
#include "change_commitment_impl.h"
#include "change_commitment_limits.h"
#include "confirmation_manager.h"
#include "display.pb.h"
#include "hash.h"
#include "proto_helpers.h"
#include "secutils.h"
#include "sign_action_proof_core.h"
#include "ui_messaging.h"
#include "wallet_change_commitment.h"
#include "wstring.h"

#include <inttypes.h>
#include <stdio.h>
#include <string.h>

// Enablement is independent of the shared supported window and work-item budget.
// Integrated device acceptance is still required before production enablement.
#ifndef ENABLE_CHANGE_COMMITMENT_COMMAND
#define ENABLE_CHANGE_COMMITMENT_COMMAND 0
#endif
#ifndef CHANGE_COMMITMENT_BATCH_SIZE_DEV
#define CHANGE_COMMITMENT_BATCH_SIZE_DEV 0
#endif
#if ENABLE_CHANGE_COMMITMENT_COMMAND != 0 && ENABLE_CHANGE_COMMITMENT_COMMAND != 1
#error "Invalid command enablement"
#endif
#if (defined(CONFIG_PROD) || defined(MFGTEST_PROD)) && CHANGE_COMMITMENT_BATCH_SIZE_DEV != 0
#error "Development batch override is not allowed in production"
#endif
#if CHANGE_COMMITMENT_BATCH_SIZE_DEV < 0 || \
  CHANGE_COMMITMENT_BATCH_SIZE_DEV > CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW
#error "Invalid development batch size"
#endif
// Experimental engineering default, not an integrated-device measurement.
// At the 4096-index bound this adds 12.8s of idle scheduling at 50ms per step,
// rather than the >102s imposed by the old two-leaf test override.
#define CHANGE_COMMITMENT_DEFAULT_BATCH_SIZE 16u
#if CHANGE_COMMITMENT_BATCH_SIZE_DEV > 0
#define CHANGE_COMMITMENT_BATCH_SIZE CHANGE_COMMITMENT_BATCH_SIZE_DEV
#else
#define CHANGE_COMMITMENT_BATCH_SIZE CHANGE_COMMITMENT_DEFAULT_BATCH_SIZE
#endif
#if CHANGE_COMMITMENT_BATCH_SIZE > CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW
#error "Default batch exceeds the supported window"
#endif

#if ENABLE_CHANGE_COMMITMENT_COMMAND

typedef enum { EMPTY, AWAITING_APPROVAL, COMPUTING, FINALIZING, READY, FAILED } phase_t;
typedef struct {
  phase_t phase;
  uint32_t started_at;
  uint8_t ui_token[CONFIRMATION_UI_TOKEN_SIZE];
  fwpb_status error;
  fwpb_derive_change_commitment_cmd request;
  wallet_keyset_t keyset;
  uint8_t auth_pubkey[BIP32_SEC1_KEY_SIZE];
  fwpb_derive_change_commitment_rsp result;
  // Prefix/tree scratch is no longer needed once we construct the payload.
  union {
    wallet_change_commitment_t engine;
    sap_session_t sap;
  } work;
} commitment_session_t;
// Only the privileged key-manager thread accesses this state. Keep it out of
// the shared-task region; shared placement needlessly increases aligned RAM use.
static commitment_session_t session;

bool change_commitment_active(void) {
  return session.phase != EMPTY;
}

void change_commitment_clear_session(void) {
  // Do not clear a different operation which has replaced this confirmation.
  if (confirmation_manager_get_type() == CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT) {
    confirmation_manager_clear();
  }
  memzero(&session, sizeof(session));
}

static bool lowercase_hex(const char* s, size_t len) {
  for (size_t i = 0; i < len; i++) {
    if (!((s[i] >= '0' && s[i] <= '9') || (s[i] >= 'a' && s[i] <= 'f'))) {
      return false;
    }
  }
  return s[len] == '\0';
}

static bool valid_request(const fwpb_derive_change_commitment_cmd* req) {
  if (req->version != 1 || req->leaf_version != WALLET_CHANGE_LEAF_VERSION ||
      req->range_count == 0 || req->range_count > CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW ||
      req->range_start >= WALLET_CHANGE_INDEX_END ||
      req->range_count > WALLET_CHANGE_INDEX_END - req->range_start ||
      !lowercase_hex(req->nonce, 2) || !lowercase_hex(req->token_binding, 64)) {
    return false;
  }
  size_t length = strnlen(req->entity_id, sizeof(req->entity_id));
  if (length == 0 || length == sizeof(req->entity_id)) {
    return false;
  }
  for (size_t i = 0; i < length; i++) {
    if (req->entity_id[i] == SAP_UNIT_SEPARATOR || req->entity_id[i] == ',' ||
        req->entity_id[i] == '=') {
      return false;
    }
  }
  return true;
}

static bool auth_pubkey(uint8_t out[BIP32_SEC1_KEY_SIZE]) {
  extended_key_t priv __attribute__((__cleanup__(bip32_zero_key))) = {0};
  extended_key_t pub __attribute__((__cleanup__(bip32_zero_key))) = {0};
  if (!wallet_get_w1_auth_key(&priv) || !bip32_priv_to_pub(&priv, &pub)) {
    return false;
  }
  memcpy(out, &pub.prefix, BIP32_SEC1_KEY_SIZE);
  return true;
}

// Internal session identity, not wire encoding. These fixed-size snapshots are
// owned by this task and include every request field, chaincode and auth key.
static bool session_hash(uint8_t out[SHA256_DIGEST_SIZE]) {
  hash_stream_ctx_t hash;
  return crypto_sha256_stream_init(&hash) &&
         crypto_sha256_stream_update(&hash, (uint8_t*)&session.request, sizeof(session.request)) &&
         crypto_sha256_stream_update(&hash, (uint8_t*)&session.keyset, sizeof(session.keyset)) &&
         crypto_sha256_stream_update(&hash, session.auth_pubkey, sizeof(session.auth_pubkey)) &&
         crypto_sha256_stream_final(&hash, out);
}

static bool context_matches(bool require_approval) {
  uint8_t approved_hash[MAX_OPERATION_DATA_SIZE] = {0};
  uint8_t current_hash[SHA256_DIGEST_SIZE] = {0};
  size_t size = 0;
  wallet_keyset_t current_keyset = {0};
  bool matches =
    confirmation_manager_get_type() == CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT &&
    (!require_approval || confirmation_manager_is_approved()) &&
    confirmation_manager_get_operation_data(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT,
                                            approved_hash, &size) &&
    size == sizeof(current_hash) && session_hash(current_hash) &&
    memcmp_s(approved_hash, current_hash, sizeof(current_hash)) == 0 &&
    wkek_read_and_decrypt(WALLET_KEYSET_PATH, (uint8_t*)&current_keyset, sizeof(current_keyset)) &&
    memcmp_s(&current_keyset, &session.keyset, sizeof(current_keyset)) == 0;
  memzero(&current_keyset, sizeof(current_keyset));
  memzero(current_hash, sizeof(current_hash));
  memzero(approved_hash, sizeof(approved_hash));
  return matches;
}

static void publish_progress(fwpb_display_commitment_phase phase, uint32_t completed) {
  const fwpb_display_commitment_progress progress = {
    .phase = phase, .completed = completed, .total = session.request.range_count};
  confirmation_manager_set_commitment_progress(session.ui_token, sizeof(session.ui_token),
                                               &progress);
}

static void fail(fwpb_status error) {
  publish_progress(fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED, 0);
  // Retain only the terminal error/lifetime so a valid poll can retrieve it.
  uint32_t started_at = session.started_at;
  memzero(&session, sizeof(session));
  session.phase = FAILED;
  session.started_at = started_at;
  session.error = error;
}

static bool build_signed_result(void) {
  uint8_t current_auth[BIP32_SEC1_KEY_SIZE] = {0};
  if (!auth_pubkey(current_auth) ||
      memcmp_s(current_auth, session.auth_pubkey, sizeof(current_auth)) != 0) {
    return false;
  }
  if (wallet_change_commitment_root(&session.work.engine, session.result.root.bytes) !=
      WALLET_CHANGE_OK) {
    return false;
  }
  session.result.root.size = sizeof(session.result.root.bytes);
  session.result.range_start = session.request.range_start;
  session.result.range_end = session.request.range_start + session.request.range_count;
  memzero(&session.work, sizeof(session.work));
  sap_session_t* sap = &session.work.sap;
  sap_session_init(sap);
  sap->pending_data.version = 1;
  sap->pending_data.valid = true;
  strcpy(sap->pending_data.action, "RegisterChangeCommitment");
  char root_hex[65] = {0};
  static const char hex[] = "0123456789abcdef";
  for (size_t i = 0; i < 32; i++) {
    root_hex[2 * i] = hex[session.result.root.bytes[i] >> 4];
    root_hex[2 * i + 1] = hex[session.result.root.bytes[i] & 15];
  }
  int size = snprintf(sap->pending_data.bindings, sizeof(sap->pending_data.bindings),
                      "eid=%s,lv=1,n=%s,range=%" PRIu32 "..%" PRIu32 ",root=%s,tb=%s",
                      session.request.entity_id, session.request.nonce, session.result.range_start,
                      session.result.range_end, root_hex, session.request.token_binding);
  if (size <= 0 || (size_t)size >= sizeof(sap->pending_data.bindings) || !context_matches(true) ||
      sap_sign(sap) != fwpb_status_SUCCESS || !context_matches(true)) {
    return false;
  }
  memcpy(session.result.signature.bytes, sap->signature, SAP_SIG_SIZE);
  session.result.signature.size = SAP_SIG_SIZE;
  memzero(&session.work, sizeof(session.work));
  return true;
}

void change_commitment_tick(void) {
  if (!change_commitment_active()) {
    return;
  }
  // Absolute lifetime also covers approved work/results, unlike the UI's
  // pre-approval timeout. Do not keep an abandoned root/signature indefinitely.
  if (confirmation_manager_get_type() != CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT ||
      (uint32_t)(rtos_thread_systime() - session.started_at) > CONFIRMATION_TIMEOUT_MS) {
    change_commitment_clear_session();
    return;
  }
  if (session.phase == FAILED) {
    return;
  }
  if (!context_matches(false)) {
    fail(fwpb_status_VERIFICATION_FAILED);
    return;
  }
  if (session.phase == READY || !confirmation_manager_is_approved()) {
    return;
  }
  if (session.phase == AWAITING_APPROVAL) {
    if (wallet_change_commitment_init(&session.work.engine, &session.keyset,
                                      session.request.range_start, session.request.range_count,
                                      CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW) !=
        WALLET_CHANGE_IN_PROGRESS) {
      fail(fwpb_status_KEY_DERIVATION_FAILED);
      return;
    }
    session.phase = COMPUTING;
    publish_progress(fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING, 0);
    // Prefix setup is its own work item. Give queued NFC/UI work a turn before
    // starting terminal derivations.
    return;
  }
  if (session.phase == FINALIZING) {
    if (!build_signed_result()) {
      fail(fwpb_status_SIGNING_FAILED);
      return;
    }
    session.phase = READY;
    publish_progress(fwpb_display_commitment_phase_DISPLAY_COMMITMENT_READY,
                     session.request.range_count);
    return;
  }
  wallet_change_result_t result =
    wallet_change_commitment_step(&session.work.engine, CHANGE_COMMITMENT_BATCH_SIZE);
  if (result == WALLET_CHANGE_IN_PROGRESS) {
    publish_progress(fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING,
                     session.work.engine.completed);
    return;
  }
  if (result != WALLET_CHANGE_OK) {
    fail(fwpb_status_SIGNING_FAILED);
    return;
  }
  // Final root construction and signing are a separate work item. Completed
  // derivations alone must never expose the second-tap prompt or "100% done".
  session.phase = FINALIZING;
  publish_progress(fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FINALIZING,
                   session.work.engine.completed);
}

void change_commitment_handle_result(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd(message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();
  rsp->which_msg = fwpb_wallet_rsp_get_confirmation_result_rsp_tag;
  confirmation_result_t validation =
    confirmation_manager_validate(cmd->msg.get_confirmation_result_cmd.response_handle.bytes,
                                  cmd->msg.get_confirmation_result_cmd.response_handle.size,
                                  cmd->msg.get_confirmation_result_cmd.confirmation_handle.bytes,
                                  cmd->msg.get_confirmation_result_cmd.confirmation_handle.size);
  if (validation != CONFIRMATION_RESULT_SUCCESS && validation != CONFIRMATION_RESULT_NOT_APPROVED) {
    // An unauthenticated poll must not cancel the legitimate screen/session.
    rsp->status = fwpb_status_CONFIRMATION_NOT_COMPLETED;
  } else if (!change_commitment_active() ||
             (uint32_t)(rtos_thread_systime() - session.started_at) > CONFIRMATION_TIMEOUT_MS) {
    rsp->status = fwpb_status_CONFIRMATION_NOT_COMPLETED;
    change_commitment_clear_session();
  } else if (session.phase == FAILED) {
    rsp->status = session.error;
    change_commitment_clear_session();
  } else if (validation == CONFIRMATION_RESULT_NOT_APPROVED || session.phase != READY) {
    rsp->status = fwpb_status_CONFIRMATION_PENDING;
  } else {
    uint8_t current_auth[BIP32_SEC1_KEY_SIZE] = {0};
    if (!context_matches(true) || !auth_pubkey(current_auth) ||
        memcmp_s(current_auth, session.auth_pubkey, sizeof(current_auth)) != 0) {
      rsp->status = fwpb_status_VERIFICATION_FAILED;
    } else {
      rsp->msg.get_confirmation_result_rsp.which_result =
        fwpb_get_confirmation_result_rsp_derive_change_commitment_result_tag;
      rsp->msg.get_confirmation_result_rsp.result.derive_change_commitment_result = session.result;
      rsp->status = fwpb_status_SUCCESS;
    }
    change_commitment_clear_session();
  }
  proto_send_rsp(cmd, rsp);
}

// The confirmation manager dispatches callbacks on the sysinfo thread. Forward
// the still-encoded, pool-owned request without decoding/freeing it so polling,
// reset and worker steps all access session state on the key-manager thread.
static bool confirmation_result_handler(ipc_ref_t* message) {
  const ipc_options_t options = {.timeout_ms = 0, .take_ownership = false};
  if (!ipc_send_opt(key_manager_port, message->object, message->length,
                    IPC_KEY_MANAGER_CHANGE_COMMITMENT_RESULT, options)) {
    fwpb_wallet_cmd* cmd = proto_get_cmd(message->object, message->length);
    fwpb_wallet_rsp* rsp = proto_get_rsp();
    rsp->which_msg = fwpb_wallet_rsp_get_confirmation_result_rsp_tag;
    rsp->status = fwpb_status_ERROR;
    proto_send_rsp(cmd, rsp);
  }
  return true;
}

void change_commitment_register_handlers(void) {
  confirmation_manager_register_result_handler(CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT,
                                               confirmation_result_handler);
}

void change_commitment_handle_init(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd(message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();
  // Do not replace a request behind a confirmation screen already shown to the
  // user. The manager repeats this check under its mutex at creation time. A
  // timed-out confirmation, including an approved one never retrieved, is replaced.
  if (confirmation_manager_is_pending_and_valid()) {
    rsp->status = fwpb_status_CONFIRMATION_NOT_COMPLETED;
    proto_send_rsp(cmd, rsp);
    return;
  }
  change_commitment_clear_session();
  rsp->status = fwpb_status_INVALID_ARGUMENT;
  if (!valid_request(&cmd->msg.derive_change_commitment_cmd)) {
    goto out;
  }
  session.request = cmd->msg.derive_change_commitment_cmd;
  rsp->status = fwpb_status_DESCRIPTOR_NOT_LOADED;
  if (!wkek_read_and_decrypt(WALLET_KEYSET_PATH, (uint8_t*)&session.keyset,
                             sizeof(session.keyset))) {
    goto out;
  }
  rsp->status = fwpb_status_INVALID_ARGUMENT;
  if (session.keyset.version != WALLET_KEYSET_VERSION ||
      (session.keyset.network != NETWORK_MAINNET && session.keyset.network != NETWORK_TESTNET) ||
      !crypto_ecc_secp256k1_pubkey_verify(session.keyset.app.pubkey) ||
      !crypto_ecc_secp256k1_pubkey_verify(session.keyset.hw.pubkey) ||
      !crypto_ecc_secp256k1_pubkey_verify(session.keyset.server.pubkey)) {
    goto out;
  }
  rsp->status = fwpb_status_KEY_DERIVATION_FAILED;
  if (!auth_pubkey(session.auth_pubkey)) {
    goto out;
  }
  uint8_t binding[SHA256_DIGEST_SIZE] = {0};
  rsp->status = fwpb_status_ERROR;
  if (!session_hash(binding) ||
      confirmation_manager_create(
        CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT, binding, sizeof(binding),
        rsp->response_handle.bytes, sizeof(rsp->response_handle.bytes),
        rsp->confirmation_handle.bytes,
        sizeof(rsp->confirmation_handle.bytes)) != CONFIRMATION_RESULT_SUCCESS) {
    goto out;
  }
  memcpy(session.ui_token, rsp->confirmation_handle.bytes, sizeof(session.ui_token));
  session.phase = AWAITING_APPROVAL;
  session.started_at = rtos_thread_systime();
  rsp->response_handle.size = sizeof(rsp->response_handle.bytes);
  rsp->confirmation_handle.size = sizeof(rsp->confirmation_handle.bytes);
  fwpb_display_params_privileged_action display = {0};
  display.sap_action = SAP_ACTION_REGISTER_CHANGE_COMMITMENT;
  display.has_commitment_progress = true;
  display.commitment_progress.total = session.request.range_count;
  display.confirmation_token.size = CONFIRMATION_UI_TOKEN_SIZE;
  memcpy(display.confirmation_token.bytes, rsp->confirmation_handle.bytes,
         CONFIRMATION_UI_TOKEN_SIZE);
  display.which_action = fwpb_display_params_privileged_action_confirm_action_tag;
  display.action.confirm_action.action_type =
    fwpb_display_privileged_action_type_DISPLAY_PRIVILEGED_ACTION_NONE;
  static SHARED_TASK_BSS ui_show_event_with_data_t event;
  _Static_assert(sizeof(display) <= sizeof(event.data), "Confirmation display too large");
  event.event = UI_EVENT_START_PRIVILEGED_ACTION;
  event.data_len = sizeof(display);
  memcpy(&event.data, &display, sizeof(display));
  const ipc_options_t options = {.timeout_ms = 0, .take_ownership = false};
  if (!ipc_send_opt(ui_port, &event, sizeof(event), IPC_UI_SHOW_EVENT_WITH_DATA, options)) {
    rsp->response_handle.size = 0;
    rsp->confirmation_handle.size = 0;
    goto out;
  }
  rsp->status = fwpb_status_CONFIRMATION_PENDING;
out:
  if (rsp->status != fwpb_status_CONFIRMATION_PENDING) {
    change_commitment_clear_session();
  }
  proto_send_rsp(cmd, rsp);
}

#else

// Default builds retain the protocol's unsupported response and allocate no
// command session/engine/UI scratch until explicitly enabled.
bool change_commitment_active(void) {
  return false;
}
void change_commitment_clear_session(void) {}
void change_commitment_tick(void) {}
void change_commitment_register_handlers(void) {}
void change_commitment_handle_result(ipc_ref_t* message) {
  change_commitment_handle_init(message);
}
void change_commitment_handle_init(ipc_ref_t* message) {
  fwpb_wallet_cmd* cmd = proto_get_cmd(message->object, message->length);
  fwpb_wallet_rsp* rsp = proto_get_rsp();
  rsp->status = fwpb_status_FEATURE_NOT_SUPPORTED;
  proto_send_rsp(cmd, rsp);
}

#endif
