#include "display_action.h"

#include "display_send.h"

#include <string.h>

// Action payload structure
typedef struct {
  fwpb_display_action_display_action_type action;
  uint32_t data;
} action_payload_t;

_Static_assert(sizeof(action_payload_t) <= DISPLAY_SEND_PAYLOAD_MAX_SIZE,
               "action_payload_t exceeds DISPLAY_SEND_PAYLOAD_MAX_SIZE");

// Handler to encode action payload into protobuf
static void action_encode_handler(fwpb_uxc_msg_device* proto, const void* payload) {
  const action_payload_t* action_payload = (const action_payload_t*)payload;

  proto->which_msg = fwpb_uxc_msg_device_display_action_tag;
  proto->msg.display_action = (fwpb_display_action){0};
  proto->msg.display_action.action = action_payload->action;
  proto->msg.display_action.data = action_payload->data;
}

void display_send_action(fwpb_display_action_display_action_type action, uint32_t data) {
  // Build action payload
  action_payload_t payload = {
    .action = action,
    .data = data,
  };

  // Build message with handler and payload
  display_send_msg_t msg = {
    .handler = action_encode_handler,
    // Actions drive navigation on Core, so request an immediate ACK to avoid
    // retransmits during bursts of back/menu input.
    .flags = DISPLAY_SEND_FLAG_IMMEDIATE,
    .sent = NULL,
  };
  memcpy(msg.payload, &payload, sizeof(payload));

  display_send_queue_msg(&msg);
}

static void commitment_approval_encode_handler(fwpb_uxc_msg_device* proto, const void* payload) {
  proto->which_msg = fwpb_uxc_msg_device_display_action_tag;
  proto->msg.display_action = (fwpb_display_action){0};
  proto->msg.display_action.action = fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE;
  proto->msg.display_action.confirmation_token.size = 16;
  memcpy(proto->msg.display_action.confirmation_token.bytes, payload, 16);
}
void display_send_commitment_approval(const uint8_t token[16]) {
  _Static_assert(16 <= DISPLAY_SEND_PAYLOAD_MAX_SIZE, "Confirmation token exceeds queue payload");
  display_send_msg_t msg = {.handler = commitment_approval_encode_handler,
                            .flags = DISPLAY_SEND_FLAG_IMMEDIATE,
                            .sent = NULL};
  memcpy(msg.payload, token, 16);
  display_send_queue_msg(&msg);
}
