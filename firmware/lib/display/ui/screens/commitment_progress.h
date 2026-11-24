#pragma once

#include "display.pb.h"
#include "sign_action_proof_core.h"

#include <stdbool.h>
#include <string.h>

// Progress is an update of the already displayed confirmation, never a request
// to create a screen. Reject cancelled/stale instances and reordered snapshots.
static inline bool commitment_progress_accept_update(
  const fwpb_display_params_privileged_action* current,
  const fwpb_display_params_privileged_action* next, bool cancelled) {
  if (cancelled || current->sap_action != SAP_ACTION_REGISTER_CHANGE_COMMITMENT ||
      next->sap_action != SAP_ACTION_REGISTER_CHANGE_COMMITMENT ||
      current->confirmation_token.size != 16 || next->confirmation_token.size != 16 ||
      memcmp(current->confirmation_token.bytes, next->confirmation_token.bytes, 16) != 0 ||
      !current->has_commitment_progress || !next->has_commitment_progress) {
    return false;
  }
  const fwpb_display_commitment_progress* old = &current->commitment_progress;
  const fwpb_display_commitment_progress* update = &next->commitment_progress;
  if ((old->phase == fwpb_display_commitment_phase_DISPLAY_COMMITMENT_NONE &&
       update->phase != fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED) ||
      update->phase <= fwpb_display_commitment_phase_DISPLAY_COMMITMENT_NONE ||
      update->phase > fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED ||
      update->phase < old->phase || update->total == 0 || update->total != old->total ||
      update->completed > update->total) {
    return false;
  }
  // A transport retry after ACK loss must not recreate the live scan page.
  if (update->phase == old->phase && update->completed == old->completed) {
    return false;
  }
  if (update->phase == fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FAILED) {
    return true;
  }
  if (update->completed < old->completed ||
      (update->phase == fwpb_display_commitment_phase_DISPLAY_COMMITMENT_PREPARING &&
       update->completed != 0) ||
      (update->phase == fwpb_display_commitment_phase_DISPLAY_COMMITMENT_DERIVING &&
       update->completed == update->total) ||
      (update->phase >= fwpb_display_commitment_phase_DISPLAY_COMMITMENT_FINALIZING &&
       update->completed != update->total)) {
    return false;
  }
  return true;
}
