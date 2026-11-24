#pragma once

#include "ipc.h"

// Queue/cleanup cadence; crypto work runs separately in bounded batches.
#define CHANGE_COMMITMENT_IDLE_WAIT_MS 50u

// Owned exclusively by the key-manager task; UI cancellation invalidates the
// confirmation manager and is observed by the next tick.
void change_commitment_handle_init(ipc_ref_t* message);
void change_commitment_handle_result(ipc_ref_t* message);
void change_commitment_register_handlers(void);
void change_commitment_clear_session(void);
void change_commitment_tick(void);
bool change_commitment_active(void);
