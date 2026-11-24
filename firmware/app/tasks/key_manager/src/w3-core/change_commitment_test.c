// Exercise the production command/session source, real tree engine, canonical
// SAP encoder and ECDSA implementation; only platform boundaries are faked.
#ifndef TEST_DISABLED
#define ENABLE_CHANGE_COMMITMENT_COMMAND 1
#else
// A positive batch override must never implicitly enable the command.
#define CHANGE_COMMITMENT_BATCH_SIZE_DEV 2
#endif
#include "../../../../../lib/display/ui/screens/commitment_progress.h"
#include "change_commitment.c"
#include "change_commitment_vectors.h"
#include "pb_decode.h"
#include "pb_encode.h"

#include <criterion/criterion.h>

#define EMBEDDED_BUILD
#include "../../../../../lib/display_controller/src/flows/privileged_action.c"
#include "../../../../../lib/display_controller/src/flows/scan.c"
#undef EMBEDDED_BUILD
#include "../../../../../lib/display/ui/display_action.c"
static display_send_msg_t queued_display_action;
bool display_send_queue_msg(const display_send_msg_t* msg) {
  queued_display_action = *msg;
  return true;
}

static unsigned screen_updates, scan_updates;
static bool screen_send_available;
static fwpb_display_commitment_progress manager_progress;
bool display_controller_show_screen(display_controller_t* controller, pb_size_t params_tag,
                                    fwpb_display_transition transition, uint32_t duration_ms) {
  (void)controller;
  if (params_tag == fwpb_display_show_screen_scan_tag)
    scan_updates++;
  (void)transition;
  (void)duration_ms;
  return screen_send_available;
}
bool flow_update_current_screen(display_controller_t* controller,
                                fwpb_display_transition transition, uint32_t duration_ms) {
  (void)controller;
  (void)transition;
  (void)duration_ms;
  screen_updates++;
  return screen_send_available;
}

static fwpb_wallet_cmd command;
static fwpb_wallet_rsp response, handles;
static fwpb_display_params_privileged_action displayed;
static wallet_keyset_t persisted;
static uint32_t now;
static uint8_t auth_scalar;
static bool storage_available, auth_available, approved, cm_create_ok, ui_available;
static confirmation_type_t confirmation_type;
static uint8_t confirmation_data[MAX_OPERATION_DATA_SIZE];
static size_t confirmation_size;
static unsigned generation, screens;
static confirmation_result_handler_t result_handler;
static ipc_ref_t queued_result;
static bool result_queue_available, result_queued;
static unsigned decode_count, response_count;
const ipc_options_t ipc_default_send_opts = {0};
const uint32_t ui_port = 1;
const uint32_t key_manager_port = 2;
bool rtos_in_isr(void) {
  return false;
}

uint32_t rtos_thread_systime(void) {
  return now;
}
bool wkek_read_and_decrypt(char* filename, uint8_t* out, uint32_t size) {
  cr_assert_str_eq(filename, WALLET_KEYSET_PATH);
  cr_assert_eq(size, sizeof(persisted));
  memcpy(out, &persisted, size);
  return storage_available;
}
bool wallet_get_w1_auth_key(extended_key_t* key) {
  memset(key, 0, sizeof(*key));
  key->key[31] = auth_scalar;
  return auth_available;
}
fwpb_wallet_cmd* proto_get_cmd(uint8_t* bytes, uint32_t length) {
  (void)bytes;
  (void)length;
  decode_count++;
  return &command;
}
fwpb_wallet_rsp* proto_get_rsp(void) {
  memset(&response, 0, sizeof(response));
  return &response;
}
void proto_send_rsp(fwpb_wallet_cmd* cmd, fwpb_wallet_rsp* rsp) {
  (void)cmd;
  (void)rsp;
  response_count++;
}
bool _ipc_send(ipc_port_t port, ipc_ref_t* ref, ipc_options_t options) {
  if (ref->tag == IPC_KEY_MANAGER_CHANGE_COMMITMENT_RESULT) {
    cr_assert_eq(port, key_manager_port);
    cr_assert_not(options.take_ownership);
    cr_assert_eq(options.timeout_ms, 0);
    if (!result_queue_available)
      return false;
    queued_result = *ref;
    result_queued = true;
    return true;
  }
  if (ref->tag == IPC_KEY_MANAGER_SIGN_DEFERRED)
    return true;
  cr_assert_eq(ref->tag, IPC_UI_SHOW_EVENT_WITH_DATA);
  ui_show_event_with_data_t* event = ref->object;
  cr_assert_eq(event->event, UI_EVENT_START_PRIVILEGED_ACTION);
  fwpb_display_params_privileged_action* display = (void*)&event->data;
  cr_assert_eq(display->sap_action, SAP_ACTION_REGISTER_CHANGE_COMMITMENT);
  cr_assert_eq(display->which_action, fwpb_display_params_privileged_action_confirm_action_tag);
  if (!ui_available)
    return false;
  displayed = *display;
  screens++;
  return true;
}
confirmation_type_t confirmation_manager_get_type(void) {
  return confirmation_type;
}
void confirmation_manager_approve(void) {
  if (confirmation_type != CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT)
    approved = true;
}
bool confirmation_manager_approve_with_token(confirmation_type_t type, const uint8_t* token,
                                             size_t size) {
  if (type != confirmation_type || type != CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT ||
      manager_progress.phase == fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED || !token ||
      size != 16)
    return false;
  for (size_t i = 0; i < size; i++)
    if (token[i] != generation + 100)
      return false;
  approved = true;
  return true;
}
bool confirmation_manager_get_commitment_progress(const uint8_t* token, size_t size,
                                                  fwpb_display_commitment_progress* progress) {
  if (confirmation_type != CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT || !token || size != 16)
    return false;
  for (size_t i = 0; i < size; i++)
    if (token[i] != generation + 100)
      return false;
  *progress = manager_progress;
  return true;
}
bool confirmation_manager_set_commitment_progress(
  const uint8_t* token, size_t size, const fwpb_display_commitment_progress* progress) {
  fwpb_display_commitment_progress ignored;
  if ((!approved && progress->phase != fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED) ||
      !confirmation_manager_get_commitment_progress(token, size, &ignored))
    return false;
  manager_progress = *progress;
  return true;
}
void confirmation_manager_refresh_timestamp(void) {}
bool confirmation_manager_is_expired(void) {
  return false;
}
bool confirmation_manager_is_pending(void) {
  return confirmation_type != CONFIRMATION_TYPE_NONE;
}
bool confirmation_manager_is_pending_and_valid(void) {
  return confirmation_manager_is_pending();
}
bool confirmation_manager_is_approved(void) {
  return approved;
}
void confirmation_manager_clear(void) {
  confirmation_type = CONFIRMATION_TYPE_NONE;
  approved = false;
  memset(&manager_progress, 0, sizeof(manager_progress));
}
bool confirmation_manager_get_operation_data(confirmation_type_t type, void* out, size_t* size) {
  if (type != confirmation_type)
    return false;
  memcpy(out, confirmation_data, confirmation_size);
  *size = confirmation_size;
  return true;
}
confirmation_result_t confirmation_manager_create(confirmation_type_t type, const void* data,
                                                  size_t size, uint8_t* response_out,
                                                  size_t response_size, uint8_t* confirm_out,
                                                  size_t confirm_size) {
  if (!cm_create_ok)
    return CONFIRMATION_RESULT_ERROR;
  if (confirmation_type != CONFIRMATION_TYPE_NONE &&
      (type == CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT ||
       confirmation_type == CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT))
    return CONFIRMATION_RESULT_ALREADY_PENDING;
  cr_assert_eq(response_size, CONFIRMATION_HANDLE_SIZE);
  cr_assert_eq(confirm_size, CONFIRMATION_HANDLE_SIZE);
  cr_assert_leq(size, sizeof(confirmation_data));
  confirmation_type = type;
  approved = false;
  memcpy(confirmation_data, data, size);
  confirmation_size = size;
  memset(response_out, ++generation, response_size);
  memset(confirm_out, generation + 100, confirm_size);
  return CONFIRMATION_RESULT_SUCCESS;
}
confirmation_result_t confirmation_manager_validate(const uint8_t* rh, size_t rs, const uint8_t* ch,
                                                    size_t cs) {
  if (confirmation_type == CONFIRMATION_TYPE_NONE || rs != 32 || cs != 32)
    return CONFIRMATION_RESULT_INVALID_PARAMS;
  for (size_t i = 0; i < 32; i++) {
    if (rh[i] != generation || ch[i] != generation + 100)
      return CONFIRMATION_RESULT_INVALID_PARAMS;
  }
  return approved ? CONFIRMATION_RESULT_SUCCESS : CONFIRMATION_RESULT_NOT_APPROVED;
}
void confirmation_manager_register_result_handler(confirmation_type_t type,
                                                  confirmation_result_handler_t handler) {
  cr_assert_eq(type, CONFIRMATION_TYPE_DERIVE_CHANGE_COMMITMENT);
  result_handler = handler;
}
static uint16_t test_random(void) {
  return 0;
}
static uint32_t test_frequency(void) {
  return 1000000;
}
static void test_glitch(void) {
  cr_assert_fail("Unexpected glitch");
}
static void setup(void) {
  secutils_init((secutils_api_t){
    .secure_random = test_random, .cpu_freq = test_frequency, .detect_glitch = test_glitch});
  crypto_ecc_secp256k1_init();
#ifndef TEST_DISABLED
  memset(&session, 0, sizeof(session));
#endif
  memset(&command, 0, sizeof(command));
  confirmation_type = CONFIRMATION_TYPE_NONE;
  now = 100;
  auth_scalar = 1;
  auth_available = storage_available = cm_create_ok = ui_available = true;
  approved = false;
  screens = 0;
  screen_updates = scan_updates = 0;
  screen_send_available = true;
  memset(&manager_progress, 0, sizeof(manager_progress));
  decode_count = response_count = 0;
  result_queue_available = true;
  result_queued = false;
  persisted = change_fixtures[0].keyset;
  command.msg.derive_change_commitment_cmd = (fwpb_derive_change_commitment_cmd){
    .version = 1,
    .leaf_version = 1,
    .range_start = 0,
    .range_count = 2,
    .entity_id = "keyset",
    .nonce = "0f",
    .token_binding = "abababababababababababababababababababababababababababababababab",
  };
  change_commitment_register_handlers();
}
static void start(void) {
  ipc_ref_t message = {0};
  change_commitment_handle_init(&message);
  handles = response;
}
#ifndef TEST_DISABLED
static void poll(void) {
  memset(&command, 0, sizeof(command));
  memcpy(&command.msg.get_confirmation_result_cmd.response_handle, &handles.response_handle,
         sizeof(handles.response_handle));
  memcpy(&command.msg.get_confirmation_result_cmd.confirmation_handle, &handles.confirmation_handle,
         sizeof(handles.confirmation_handle));
  ipc_ref_t message = {.object = &command, .length = sizeof(command)};
  cr_assert(result_handler(&message));
  if (result_queued) {
    result_queued = false;
    change_commitment_handle_result(&queued_result);
  }
}
#endif
static void assert_cleared(void) {
#ifndef TEST_DISABLED
  commitment_session_t zero = {0};
  cr_assert_arr_eq(&session, &zero, sizeof(zero));
#endif
  cr_assert_not(change_commitment_active());
}
#ifndef TEST_DISABLED
static void complete(void) {
  approved = true;
  for (unsigned i = 0; i < 300 && session.phase != READY && session.phase != FAILED; i++)
    change_commitment_tick();
  cr_assert_eq(session.phase, READY);
}

Test(change_commitment_command, progress_tracks_work_and_never_uses_approval_timer, .init = setup) {
  command.msg.derive_change_commitment_cmd.range_count = 4 * CHANGE_COMMITMENT_BATCH_SIZE;
  start();
  display_controller_t controller = {0};
  display_controller_privileged_action_on_enter(&controller, &displayed);
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         displayed.confirmation_token.bytes, 16);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.phase,
               fwpb_display_commitment_phase_DISPLAY_COMMITMENT_PREPARING);
  unsigned updates = screen_updates;
  // No worker progress for much longer than the former 2.5 second handoff.
  for (unsigned i = 0; i < 80; i++) {
    now += 50;
    display_controller_privileged_action_on_tick(&controller);
  }
  cr_assert_eq(scan_updates, 0);
  cr_assert_eq(screen_updates, updates);
  cr_assert_eq(controller.nav.privileged_action.handoff_timer, 0);
  change_commitment_tick();  // prefix setup
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(manager_progress.phase, fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING);
  cr_assert_eq(manager_progress.completed, 0);
  updates = screen_updates;
  change_commitment_tick();  // one batch
  now += 50;
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(manager_progress.completed, CHANGE_COMMITMENT_BATCH_SIZE);
  cr_assert_eq(screen_updates, updates);  // count updates are throttled
  change_commitment_tick();               // two batches
  now += 250;
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.completed,
               2 * CHANGE_COMMITMENT_BATCH_SIZE);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.total,
               4 * CHANGE_COMMITMENT_BATCH_SIZE);
  change_commitment_tick();  // three batches
  change_commitment_tick();  // derivations done; signature is not
  cr_assert_eq(session.phase, FINALIZING);
  cr_assert_eq(session.result.signature.size, 0);
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.phase,
               fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FINALIZING);
  poll();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
  change_commitment_tick();
  cr_assert_eq(session.phase, READY);
  cr_assert_eq(session.result.signature.size, 64);
  // READY bypasses throttle even when time has not advanced at all.
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.phase,
               fwpb_display_commitment_phase_DISPLAY_COMMITMENT_READY);
  cr_assert_eq(scan_updates, 0);  // Ready stays token-scoped on the same screen.
  poll();
  cr_assert_eq(response.status, fwpb_status_SUCCESS);
  cr_assert_eq(display_controller_privileged_action_on_tick(&controller).type,
               FLOW_RESULT_EXIT_FLOW);
}

// Exercise the real command and engine at the shared supported bound. The fake
// clock counts only idle scheduling: this is not a device latency measurement.
Test(change_commitment_command, supported_bound_finishes_within_idle_scheduling_budget,
     .init = setup) {
  command.msg.derive_change_commitment_cmd.range_count = CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW;
  start();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
  approved = true;
  unsigned ticks = 0;
  const uint32_t started = now;
  while (session.phase != READY && session.phase != FAILED && ticks < 300) {
    now += CHANGE_COMMITMENT_IDLE_WAIT_MS;
    change_commitment_tick();
    ticks++;
  }
  cr_assert_eq(session.phase, READY);
  cr_assert_eq(ticks, (CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW + CHANGE_COMMITMENT_BATCH_SIZE - 1) /
                          CHANGE_COMMITMENT_BATCH_SIZE +
                        2);  // prefix initialization and final signing
  cr_assert_lt(now - started, CONFIRMATION_TIMEOUT_MS);
  poll();
  cr_assert_eq(response.status, fwpb_status_SUCCESS);
  cr_assert_eq(
    response.msg.get_confirmation_result_rsp.result.derive_change_commitment_result.range_end,
    CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW);
}

Test(change_commitment_command, stale_progress_cancel_expiry_and_replacement, .init = setup) {
  for (unsigned mode = 0; mode < 3; mode++) {
    setup();
    start();
    display_controller_t controller = {0};
    display_controller_privileged_action_on_enter(&controller, &displayed);
    display_controller_privileged_action_on_bound_approval(&controller,
                                                           displayed.confirmation_token.bytes, 16);
    complete();
    unsigned updates = screen_updates;
    if (mode == 0) {
      display_controller_privileged_action_on_action(
        &controller, fwpb_display_action_display_action_type_DISPLAY_ACTION_CANCEL, 0);
    } else if (mode == 1) {
      now += CONFIRMATION_TIMEOUT_MS + 1;
      change_commitment_tick();
    } else {
      fwpb_derive_change_commitment_cmd request = session.request;
      confirmation_manager_clear();
      change_commitment_tick();
      command.msg.derive_change_commitment_cmd = request;
      start();  // same type, new token must not inherit old screen's READY
    }
    cr_assert_eq(display_controller_privileged_action_on_tick(&controller).type,
                 FLOW_RESULT_EXIT_FLOW);
    cr_assert_eq(screen_updates, updates);
  }
}

Test(change_commitment_command, uxc_progress_rejects_stale_cancelled_and_reordered_updates,
     .init = setup) {
  start();
  fwpb_display_params_privileged_action current = displayed;
  current.commitment_progress.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_PREPARING;
  current.commitment_progress.total = UINT32_C(1) << 31;
  fwpb_display_params_privileged_action next = current;
  next.commitment_progress.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING;
  next.commitment_progress.completed = UINT32_C(1) << 30;
  cr_assert(commitment_progress_accept_update(&current, &next, false));
  cr_assert_not(commitment_progress_accept_update(&current, &next, true));
  next.confirmation_token.bytes[0] ^= 1;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
  next.confirmation_token.bytes[0] ^= 1;
  next.commitment_progress.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_READY;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
  next.commitment_progress.completed = next.commitment_progress.total;
  cr_assert(commitment_progress_accept_update(&current, &next, false));
  current = next;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
  next.commitment_progress.phase = fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING;
  next.commitment_progress.completed--;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
  next = current;
  next.sap_action = SAP_ACTION_SET_SPEND_WITHOUT_HARDWARE;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
  next = current;
  next.has_commitment_progress = false;
  cr_assert_not(commitment_progress_accept_update(&current, &next, false));
}

Test(change_commitment_command, failed_terminal_display_send_retries_and_cancel_stops_it,
     .init = setup) {
  for (unsigned failure = 0; failure < 2; failure++) {
    setup();
    start();
    display_controller_t controller = {0};
    display_controller_privileged_action_on_enter(&controller, &displayed);
    display_controller_privileged_action_on_bound_approval(&controller,
                                                           displayed.confirmation_token.bytes, 16);
    complete();
    if (failure) {
      fail(fwpb_status_SIGNING_FAILED);
    }
    screen_send_available = false;
    display_controller_privileged_action_on_tick(&controller);
    cr_assert(controller.nav.privileged_action.progress_needs_send);
    unsigned updates = screen_updates;
    now += 249;
    display_controller_privileged_action_on_tick(&controller);
    cr_assert_eq(screen_updates, updates);
    now++;
    display_controller_privileged_action_on_tick(&controller);
    cr_assert_eq(screen_updates, updates + 1);
    cr_assert(controller.nav.privileged_action.progress_needs_send);
    screen_send_available = true;
    now += 250;
    display_controller_privileged_action_on_tick(&controller);
    cr_assert_not(controller.nav.privileged_action.progress_needs_send);
    cr_assert_eq(screen_updates, updates + 2);
    now += 250;
    display_controller_privileged_action_on_tick(&controller);
    cr_assert_eq(screen_updates, updates + 2);
    controller.nav.privileged_action.progress_needs_send = true;
    confirmation_manager_clear();
    now += 250;
    cr_assert_eq(display_controller_privileged_action_on_tick(&controller).type,
                 FLOW_RESULT_EXIT_FLOW);
    cr_assert_eq(screen_updates, updates + 2);
  }
}

Test(change_commitment_command, failed_context_before_approval_displays_failure, .init = setup) {
  start();
  display_controller_t controller = {0};
  display_controller_privileged_action_on_enter(&controller, &displayed);
  persisted.account_index++;
  change_commitment_tick();
  cr_assert_eq(session.phase, FAILED);
  cr_assert_not(approved);
  display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(controller.show_screen.params.privileged_action.commitment_progress.phase,
               fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED);
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         displayed.confirmation_token.bytes, 16);
  cr_assert_not(approved);
  poll();
  cr_assert_eq(response.status, fwpb_status_VERIFICATION_FAILED);
  assert_cleared();
}

Test(change_commitment_command, existing_actions_keep_confirmed_delay, .init = setup) {
  display_controller_t controller = {0};
  controller.nav.privileged_action.params.sap_action = SAP_ACTION_SET_SPEND_WITHOUT_HARDWARE;
  confirmation_type = CONFIRMATION_TYPE_SIGN_ACTION_PROOF;
  display_controller_privileged_action_on_action(
    &controller, fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE, 0);
  cr_assert_eq(controller.nav.privileged_action.handoff_delay_timer,
               PRIVILEGED_ACTION_CONFIRMED_DELAY_TICKS);
  for (unsigned i = 0; i <= PRIVILEGED_ACTION_CONFIRMED_DELAY_TICKS; i++)
    display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(scan_updates, 1);
}

Test(change_commitment_command, result_poll_is_serialized_with_worker_and_reset, .init = setup) {
  start();
  unsigned decodes = decode_count, responses = response_count;
  ipc_ref_t message = {.object = &command, .length = sizeof(command)};
  commitment_session_t before = session;
  cr_assert(result_handler(&message));
  cr_assert(result_queued);
  cr_assert_eq(queued_result.object, message.object);
  cr_assert_eq(queued_result.length, message.length);
  cr_assert_eq(decode_count, decodes);
  cr_assert_eq(response_count, responses);
  cr_assert_arr_eq(&session, &before, sizeof(session));
  // The key-manager can process a reset before the queued poll. The later poll
  // must fail closed, never revive the old operation or race its zeroization.
  change_commitment_clear_session();
  memcpy(&command.msg.get_confirmation_result_cmd.response_handle, &handles.response_handle,
         sizeof(handles.response_handle));
  memcpy(&command.msg.get_confirmation_result_cmd.confirmation_handle, &handles.confirmation_handle,
         sizeof(handles.confirmation_handle));
  result_queued = false;
  change_commitment_handle_result(&queued_result);
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
  assert_cleared();
  setup();
  start();
  before = session;
  result_queue_available = false;
  cr_assert(result_handler(&message));
  cr_assert_not(result_queued);
  cr_assert_eq(response.status, fwpb_status_ERROR);
  cr_assert_arr_eq(&session, &before, sizeof(session));
}

Test(change_commitment_command, shared_roots_and_canonical_signature, .init = setup) {
  for (size_t i = 0; i < sizeof(change_fixtures) / sizeof(change_fixtures[0]); i++) {
    setup();
    const change_fixture_t* f = &change_fixtures[i];
    persisted = f->keyset;
    command.msg.derive_change_commitment_cmd.range_start = f->start;
    command.msg.derive_change_commitment_cmd.range_count = f->count;
    if (i == 3)
      memset(command.msg.derive_change_commitment_cmd.entity_id, 'e', 64);
    start();
    cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
    cr_assert_eq(screens, 1);
    for (unsigned n = 0; n < 3; n++) change_commitment_tick();
    cr_assert_eq(session.phase, AWAITING_APPROVAL);
    poll();
    cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
    approved = true;
    change_commitment_tick();
    cr_assert_eq(session.phase, COMPUTING);
    cr_assert_eq(session.work.engine.completed, 0);
    poll();
    cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
    complete();
    cr_assert_arr_eq(session.result.root.bytes, f->root, 32);
    char root[65] = {0}, payload[600] = {0};
    for (size_t n = 0; n < 32; n++) snprintf(root + 2 * n, 3, "%02x", f->root[n]);
    int len = snprintf(payload, sizeof(payload),
                       "ACTIONPROOF\x1f"
                       "1\x1f"
                       "RegisterChangeCommitment\x1f\x1f"
                       "eid=%s,lv=1,n=0f,range=%" PRIu32 "..%" PRIu32
                       ",root=%s,tb="
                       "abababababababababababababababababababababababababababababababab",
                       session.request.entity_id, f->start, f->start + f->count, root);
    uint8_t pub[33];
    cr_assert(auth_pubkey(pub));
    poll();
    cr_assert_eq(response.status, fwpb_status_SUCCESS);
    cr_assert_eq(response.msg.get_confirmation_result_rsp.which_result,
                 fwpb_get_confirmation_result_rsp_derive_change_commitment_result_tag);
    fwpb_derive_change_commitment_rsp* result =
      &response.msg.get_confirmation_result_rsp.result.derive_change_commitment_result;
    cr_assert_eq(result->range_start, f->start);
    cr_assert_eq(result->range_end, f->start + f->count);
    cr_assert_eq(result->root.size, 32);
    cr_assert_eq(result->signature.size, 64);
    cr_assert(
      crypto_ecc_secp256k1_verify_signature(pub, (uint8_t*)payload, len, result->signature.bytes));
    payload[0] ^= 1;
    cr_assert_not(
      crypto_ecc_secp256k1_verify_signature(pub, (uint8_t*)payload, len, result->signature.bytes));
    assert_cleared();
    poll();
    cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
  }
}
Test(change_commitment_command, rejects_invalid_requests_before_confirmation, .init = setup) {
  for (unsigned i = 0; i < 15; i++) {
    setup();
    fwpb_derive_change_commitment_cmd* req = &command.msg.derive_change_commitment_cmd;
    switch (i) {
      case 0:
        req->version = 2;
        break;
      case 1:
        req->leaf_version = 2;
        break;
      case 2:
        req->range_count = 0;
        break;
      case 3:
        req->range_count = CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW + 1;
        break;
      case 4:
        req->range_start = UINT32_MAX;
        break;
      case 5:
        req->range_start = (1u << 31) - 1;
        break;
      case 6:
        req->nonce[0] = 'F';
        break;
      case 7:
        req->nonce[2] = '0';
        break;
      case 8:
        req->token_binding[63] = '\0';
        break;
      case 9:
        req->token_binding[0] = 'G';
        break;
      case 10:
        req->entity_id[0] = '\0';
        break;
      case 11:
        memset(req->entity_id, 'x', sizeof(req->entity_id));
        break;
      case 12:
        req->entity_id[0] = ',';
        break;
      case 13:
        req->entity_id[0] = '=';
        break;
      case 14:
        req->entity_id[0] = 0x1f;
        break;
    }
    start();
    cr_assert_eq(response.status, fwpb_status_INVALID_ARGUMENT, "case %u", i);
    cr_assert_eq(screens, 0);
    assert_cleared();
  }
}
Test(change_commitment_command, unavailable_state_and_resource_failure, .init = setup) {
  for (unsigned i = 0; i < 6; i++) {
    setup();
    if (i == 0)
      storage_available = false;
    if (i == 1)
      persisted.version++;
    if (i == 2)
      memset(persisted.server.pubkey, 0, 33);
    if (i == 3)
      auth_available = false;
    if (i == 4)
      cm_create_ok = false;
    if (i == 5)
      ui_available = false;
    start();
    cr_assert_neq(response.status, fwpb_status_CONFIRMATION_PENDING);
    cr_assert_eq(screens, 0);
    assert_cleared();
  }
}
Test(change_commitment_command, cancellation_and_expiry_clear_all_phases, .init = setup) {
  for (unsigned phase = 0; phase < 3; phase++)
    for (unsigned mode = 0; mode < 4; mode++) {
      setup();
      start();
      if (phase > 0) {
        approved = true;
        change_commitment_tick();
      }
      if (phase == 2)
        complete();
      if (mode == 0)
        confirmation_manager_clear();  // cancel/menu/power session teardown
      if (mode == 1)
        now += CONFIRMATION_TIMEOUT_MS + 1;
      if (mode == 2)
        confirmation_type = CONFIRMATION_TYPE_SIGN_ACTION_PROOF;  // another operation
      if (mode == 3)
        change_commitment_clear_session();  // UXC restart
      change_commitment_tick();
      assert_cleared();
      if (mode == 2)
        cr_assert_eq(confirmation_type, CONFIRMATION_TYPE_SIGN_ACTION_PROOF);
      poll();
      cr_assert_neq(response.status, fwpb_status_SUCCESS);
    }
}
Test(change_commitment_command, keyset_request_and_auth_replacement_never_expose_success,
     .init = setup) {
  for (unsigned phase = 0; phase < 3; phase++)
    for (unsigned mutation = 0; mutation < 5; mutation++) {
      setup();
      start();
      approved = true;
      change_commitment_tick();
      if (phase == 1)
        change_commitment_tick();
      if (phase == 2)
        complete();
      switch (mutation) {
        case 0:
          persisted.app.chaincode[0] ^= 1;
          break;
        case 1:
          persisted.account_index++;
          break;
        case 2:
          session.request.entity_id[0] = 'x';
          break;
        case 3:
          confirmation_data[0] ^= 1;
          break;
        case 4:
          auth_scalar++;
          break;
      }
      if (phase < 2)
        for (unsigned i = 0; i < 10; i++) change_commitment_tick();
      poll();
      cr_assert_neq(response.status, fwpb_status_SUCCESS);
      cr_assert_eq(response.msg.get_confirmation_result_rsp.which_result, 0);
      assert_cleared();
    }
}
Test(change_commitment_command, new_request_cannot_replace_pending_screen, .init = setup) {
  for (unsigned phase = 0; phase < 3; phase++) {
    setup();
    start();
    if (phase > 0) {
      approved = true;
      change_commitment_tick();
    }
    if (phase == 2)
      complete();
    fwpb_wallet_rsp old_handles = handles;
    commitment_session_t original = session;
    command.msg.derive_change_commitment_cmd = session.request;
    command.msg.derive_change_commitment_cmd.range_start = 7;
    start();
    cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
    cr_assert_arr_eq(&session, &original, sizeof(session));
    cr_assert_eq(screens, 1);
    handles = old_handles;
    complete();
    poll();
    cr_assert_eq(response.status, fwpb_status_SUCCESS);
    cr_assert_eq(
      response.msg.get_confirmation_result_rsp.result.derive_change_commitment_result.range_start,
      0);
    assert_cleared();
  }
  setup();
  confirmation_type = CONFIRMATION_TYPE_SIGN_ACTION_PROOF;
  start();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
  cr_assert_eq(confirmation_type, CONFIRMATION_TYPE_SIGN_ACTION_PROOF);
  cr_assert_eq(screens, 0);
  assert_cleared();
}
Test(change_commitment_command, typed_terminal_failure_and_wraparound_deadline, .init = setup) {
  now = UINT32_MAX - 10;
  start();
  approved = true;
  change_commitment_tick();
  now = 10;
  change_commitment_tick();
  cr_assert_eq(session.phase, FINALIZING);
  change_commitment_tick();
  cr_assert_eq(session.phase, READY);
  poll();
  cr_assert_eq(response.status, fwpb_status_SUCCESS);
  setup();
  start();
  approved = true;
  change_commitment_tick();
  session.work.engine.status = WALLET_CHANGE_INVALID_STATE;
  change_commitment_tick();
  cr_assert_eq(session.phase, FAILED);
  poll();
  cr_assert_eq(response.status, fwpb_status_SIGNING_FAILED);
  assert_cleared();
}
Test(change_commitment_command, scan_handoff_cancel_and_menu_invalidate_only_this_operation,
     .init = setup) {
  display_controller_t controller = {0};
  fwpb_display_action_display_action_type actions[] = {
    fwpb_display_action_display_action_type_DISPLAY_ACTION_CANCEL,
    fwpb_display_action_display_action_type_DISPLAY_ACTION_MENU,
  };
  for (unsigned i = 0; i < 2; i++) {
    setup();
    start();
    complete();
    display_controller_scan_on_action(&controller, actions[i], 0);
    cr_assert_eq(confirmation_type, CONFIRMATION_TYPE_NONE);
    change_commitment_tick();
    assert_cleared();
    confirmation_type = CONFIRMATION_TYPE_SIGN_ACTION_PROOF;
    display_controller_scan_on_action(&controller, actions[i], 0);
    cr_assert_eq(confirmation_type, CONFIRMATION_TYPE_SIGN_ACTION_PROOF);
  }
}

Test(change_commitment_command, expired_worker_dismisses_confirmation_screen, .init = setup) {
  display_controller_t controller = {0};
  controller.nav.privileged_action.params.sap_action = SAP_ACTION_REGISTER_CHANGE_COMMITMENT;
  start();
  complete();
  now += CONFIRMATION_TIMEOUT_MS + 1;
  change_commitment_tick();
  assert_cleared();
  flow_action_result_t result = display_controller_privileged_action_on_tick(&controller);
  cr_assert_eq(result.type, FLOW_RESULT_EXIT_FLOW);
}
Test(change_commitment_command, stale_screen_and_queued_approval_cannot_approve_new_instance,
     .init = setup) {
  start();
  fwpb_derive_change_commitment_cmd request = session.request;
  fwpb_wallet_rsp original_handles = handles;
  fwpb_display_params_privileged_action old_display = displayed;
  handles.confirmation_handle.bytes[0] ^= 1;
  poll();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
  cr_assert(change_commitment_active());
  cr_assert_not(approved);
  command.msg.derive_change_commitment_cmd = request;
  start();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_NOT_COMPLETED);
  handles = original_handles;
  confirmation_manager_clear();  // cancel, expiry or UXC restart between screens
  change_commitment_tick();
  command.msg.derive_change_commitment_cmd = request;
  command.msg.derive_change_commitment_cmd.range_start = 7;
  start();
  cr_assert_eq(response.status, fwpb_status_CONFIRMATION_PENDING);
  display_controller_t controller = {0};
  controller.nav.privileged_action.params = old_display;
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         old_display.confirmation_token.bytes, 16);
  cr_assert_not(approved);
  controller.nav.privileged_action.params = displayed;
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         old_display.confirmation_token.bytes, 16);
  cr_assert_not(approved);
  display_controller_privileged_action_on_action(
    &controller, fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE, 0);
  cr_assert_not(approved);
  confirmation_manager_approve();  // another stale legacy confirmation flow
  cr_assert_not(approved);
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         displayed.confirmation_token.bytes, 15);
  cr_assert_not(approved);
  display_controller_privileged_action_on_bound_approval(&controller,
                                                         displayed.confirmation_token.bytes, 16);
  cr_assert(approved);
  complete();
  poll();
  cr_assert_eq(response.status, fwpb_status_SUCCESS);
  cr_assert_eq(
    response.msg.get_confirmation_result_rsp.result.derive_change_commitment_result.range_start, 7);
}
Test(change_commitment_command, uxc_approval_encoder_copies_exact_instance_and_clears_legacy_token,
     .init = setup) {
  uint8_t token[16];
  memset(token, 0x61, sizeof(token));
  display_send_commitment_approval(token);
  memset(token, 0x72, sizeof(token));  // queued payload must own its immutable token
  fwpb_uxc_msg_device encoded = {0};
  queued_display_action.handler(&encoded, queued_display_action.payload);
  cr_assert_eq(encoded.which_msg, fwpb_uxc_msg_device_display_action_tag);
  cr_assert_eq(encoded.msg.display_action.action,
               fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE);
  cr_assert_eq(encoded.msg.display_action.confirmation_token.size, 16);
  for (unsigned i = 0; i < 16; i++)
    cr_assert_eq(encoded.msg.display_action.confirmation_token.bytes[i], 0x61);
  uint8_t wire[64];
  pb_ostream_t output = pb_ostream_from_buffer(wire, sizeof(wire));
  cr_assert(pb_encode(&output, fwpb_uxc_msg_device_fields, &encoded));
  fwpb_uxc_msg_device decoded = {0};
  pb_istream_t input = pb_istream_from_buffer(wire, output.bytes_written);
  cr_assert(pb_decode(&input, fwpb_uxc_msg_device_fields, &decoded));
  cr_assert_eq(decoded.msg.display_action.confirmation_token.size, 16);
  cr_assert_arr_eq(decoded.msg.display_action.confirmation_token.bytes,
                   encoded.msg.display_action.confirmation_token.bytes, 16);
  display_send_action(fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE, 0);
  queued_display_action.handler(&encoded, queued_display_action.payload);
  cr_assert_eq(encoded.msg.display_action.confirmation_token.size, 0);
}
Test(change_commitment_command, generic_guard_remains_closed, .init = setup) {
  cr_assert_not(sap_action_supports_generic_signing(SAP_ACTION_REGISTER_CHANGE_COMMITMENT));
  for (int i = 0; i < SAP_ACTION_REGISTER_CHANGE_COMMITMENT; i++)
    cr_assert(sap_action_supports_generic_signing((sap_action_t)i));
}
#else
Test(change_commitment_command, default_build_has_no_unmeasured_enablement, .init = setup) {
  start();
  cr_assert_eq(response.status, fwpb_status_FEATURE_NOT_SUPPORTED);
  cr_assert_eq(screens, 0);
  assert_cleared();
}
#endif
