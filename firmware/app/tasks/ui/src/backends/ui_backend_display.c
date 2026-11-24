#include "assert.h"
#include "attributes.h"
#include "auth.h"
#include "button.h"
#include "coproc_power.h"
#include "display_controller.h"
#include "ipc.h"
#include "log.h"
#include "metadata.h"
#include "rtos.h"
#include "sleep.h"
#include "sysevent.h"
#include "sysinfo.h"
#include "uc.h"
#include "uc_route.h"
#include "ui_backend.h"
#include "ui_events.h"
#include "ui_messaging.h"
#include "uxc.pb.h"

#ifdef MFGTEST
#include "ipc_messages_mfgtest_port.h"
#include "rtos_thread.h"
#endif

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

// Display state
static struct {
  ui_event_type_t current_event;
  ui_event_type_t idle_state;
  uint8_t event_data[128];
  uint32_t event_data_len;
  bool button_bypass_enabled;
  uint32_t last_wake_time_ms;
} display_state UI_TASK_DATA = {0};

static void handle_touch_event(void* proto, void* UNUSED(context)) {
  fwpb_uxc_msg_device* msg = (fwpb_uxc_msg_device*)proto;
  if (!msg || msg->which_msg != fwpb_uxc_msg_device_display_touch_tag) {
    uc_free_recv_proto(proto);
    return;
  }

  sysevent_set(SYSEVENT_TOUCH);
  sleep_refresh_power_timer();
  refresh_auth();

#ifdef MFGTEST
  fwpb_display_touch* touch = &msg->msg.display_touch;

  if (touch->event == fwpb_display_touch_display_touch_event_DISPLAY_TOUCH_EVENT_TOUCH) {
    ui_event_touch_t touch_event = {.x = touch->coord.x, .y = touch->coord.y};
    UI_SHOW_EVENT_WITH_DATA(UI_EVENT_MFGTEST_TOUCH, (uint8_t*)&touch_event, sizeof(touch_event));

    // Send touch point to mfgtest task for buffering
    static SHARED_TASK_BSS mfgtest_touch_point_t touch_point_msg;
    touch_point_msg.x = touch->coord.x;
    touch_point_msg.y = touch->coord.y;
    touch_point_msg.timestamp_ms = rtos_thread_systime();
    ipc_send(mfgtest_port, &touch_point_msg, sizeof(touch_point_msg), IPC_MFGTEST_TOUCH_POINT);
  }
#endif

  uc_free_recv_proto(proto);
}

#ifdef MFGTEST
static void handle_touch_test_status(void* proto, void* UNUSED(context)) {
  fwpb_uxc_msg_device* msg = (fwpb_uxc_msg_device*)proto;
  if (msg && (msg->which_msg == fwpb_uxc_msg_device_mfg_touch_test_status_tag)) {
    mfgtest_touch_test_status_payload_t status = {
      .boxes_remaining = (uint16_t)msg->msg.mfg_touch_test_status.boxes_remaining};
    UI_SHOW_EVENT_WITH_DATA(UI_EVENT_MFGTEST_TOUCH_TEST_STATUS, (uint8_t*)&status, sizeof(status));
  }
  uc_free_recv_proto(proto);
}
#endif

static void handle_display_action(void* proto, void* UNUSED(context)) {
  fwpb_uxc_msg_device* msg = (fwpb_uxc_msg_device*)proto;
  if (!msg || msg->which_msg != fwpb_uxc_msg_device_display_action_tag) {
    uc_free_recv_proto(proto);
    return;
  }

  sleep_refresh_power_timer();

  fwpb_display_action* action = &msg->msg.display_action;

  if (action->action == fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE &&
      action->confirmation_token.size != 0) {
    if (action->confirmation_token.size == 16) {
      static SHARED_TASK_BSS ui_commitment_approval_t approval;
      memcpy(approval.token, action->confirmation_token.bytes, sizeof(approval.token));
      ipc_send(ui_port, &approval, sizeof(approval), IPC_UI_COMMITMENT_APPROVAL);
    }
    uc_free_recv_proto(proto);
    return;
  }

  // Send IPC message to UI task
  static SHARED_TASK_BSS ui_display_action_t action_msg;
  action_msg.action = (uint32_t)action->action;
  action_msg.data = (uint32_t)action->data;
  ipc_send(ui_port, &action_msg, sizeof(action_msg), IPC_UI_DISPLAY_ACTION);

  uc_free_recv_proto(proto);
}

static void display_backend_init(void) {
  display_state.idle_state = UI_EVENT_IDLE;
  display_state.current_event = UI_EVENT_IDLE;

  // Handle display action events
  uc_route_register(fwpb_uxc_msg_device_display_action_tag, handle_display_action, NULL);

  // Handle touch events
  uc_route_register(fwpb_uxc_msg_device_display_touch_tag, handle_touch_event, NULL);

#ifdef MFGTEST
  // Handle touch test status updates.
  uc_route_register(fwpb_uxc_msg_device_mfg_touch_test_status_tag, handle_touch_test_status, NULL);
#endif

  coproc_power_on();

  // Initialize display controller immediately - process events while coproc boots
  display_controller_init();

  display_controller_set_rotation(true);
}

static void display_backend_show_event(ui_event_type_t event) {
  display_state.current_event = event;

  display_controller_handle_ui_event(event, NULL, 0);

  // LOGD("Display event: %d", event);
}

static void display_backend_show_event_with_data(ui_event_type_t event, const uint8_t* data,
                                                 uint32_t len) {
  // Handle button bypass event - disables button event processing
#ifdef MFGTEST
  if (event == UI_EVENT_MFGTEST_BUTTON_BYPASS) {
    if (data && len == sizeof(mfgtest_button_bypass_payload_t)) {
      const mfgtest_button_bypass_payload_t* payload = (const mfgtest_button_bypass_payload_t*)data;
      display_state.button_bypass_enabled = payload->bypass_enabled;
    }
    return;
  }
#endif

  display_state.current_event = event;

  // Store event data
  if (data && len > 0) {
    display_state.event_data_len =
      len > sizeof(display_state.event_data) ? sizeof(display_state.event_data) : len;
    memcpy(display_state.event_data, data, display_state.event_data_len);
  } else {
    display_state.event_data_len = 0;
  }

  display_controller_handle_ui_event(event, data, len);

  // LOGD("Display event with data: %d (len: %lu)", event, len);
}

static void display_backend_set_idle_state(ui_event_type_t idle_state) {
  display_state.idle_state = idle_state;

  // TODO: Update display idle screen based on state
}

static void display_backend_clear(void) {
  display_state.current_event = UI_EVENT_IDLE;
  display_state.event_data_len = 0;
  memset(display_state.event_data, 0, sizeof(display_state.event_data));

  // TODO: Clear display
  // display_clear_screen();
}

static void display_backend_handle_display_action(uint32_t action, uint32_t data) {
  // Dispatch to display controller based on action type
  switch (action) {
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_READY:
      display_controller_show_initial_screen();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_APPROVE:
      display_controller_handle_action_approve();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_CANCEL:
      display_controller_handle_action_cancel();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_BACK:
      display_controller_handle_action_back();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_EXIT:
      display_controller_handle_action_exit_with_data(data);
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_MENU:
      display_controller_handle_action_menu();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_LOCK_DEVICE:
      display_controller_handle_action_lock_device();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_POWER_OFF:
      display_controller_handle_action_power_off();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_START_ENROLLMENT:
      display_controller_handle_action_start_enrollment();
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_DELETE_FINGERPRINT:
      display_controller_handle_action_delete_fingerprint((uint8_t)data);
      break;
    case fwpb_display_action_display_action_type_DISPLAY_ACTION_PAGE_CONFIRMED:
      display_controller_handle_action_page_confirmed();
      break;
    default:
      LOGW("unknown action: %lu", action);
      break;
  }
}

static void display_backend_run(void) {
  button_update_state();

  // Process button events
  if (!display_state.button_bypass_enabled) {
    button_event_t event;
    while (button_get_event(&event)) {
      button_event_payload_t payload = {0};

      // Map button IDs from HAL to UI layer
      if (event.button == HAL_BUTTON_LEFT) {
        payload.button = BUTTON_LEFT;
      } else if (event.button == HAL_BUTTON_RIGHT) {
        payload.button = BUTTON_RIGHT;
      } else if (event.button == HAL_BUTTON_BOTH) {
        payload.button = BUTTON_BOTH;
      } else {
        LOGW("unknown btn: %d", event.button);
        continue;
      }
      payload.duration_ms = event.duration_ms;

      sleep_refresh_power_timer();

      // Map event types
      switch (event.type) {
        case BUTTON_EVENT_SHORT_PRESS:
          payload.type = BUTTON_PRESS_SINGLE;
          display_controller_handle_ui_event(UI_EVENT_BUTTON, &payload, sizeof(payload));
          break;

        case BUTTON_EVENT_LONG_PRESS_START:
          payload.type = BUTTON_PRESS_LONG_START;
          display_controller_handle_ui_event(UI_EVENT_BUTTON, &payload, sizeof(payload));
          break;

        case BUTTON_EVENT_LONG_PRESS_STOP:
          payload.type = BUTTON_PRESS_LONG_STOP;
          display_controller_handle_ui_event(UI_EVENT_BUTTON, &payload, sizeof(payload));
          break;
      }
    }
  }

  display_controller_tick();

  rtos_thread_sleep_until(&display_state.last_wake_time_ms, DISPLAY_TICK_MS);
}

// Backend operations table
static const ui_backend_ops_t display_backend_ops = {
  .init = display_backend_init,
  .show_event = display_backend_show_event,
  .show_event_with_data = display_backend_show_event_with_data,
  .set_idle_state = display_backend_set_idle_state,
  .clear = display_backend_clear,
  .handle_display_action = display_backend_handle_display_action,
  .run = display_backend_run,
};

// Backend registration function
const ui_backend_ops_t* ui_backend_get(void) {
  return &display_backend_ops;
}
