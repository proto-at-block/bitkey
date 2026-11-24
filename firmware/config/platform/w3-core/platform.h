#pragma once

typedef enum {
  HWREV_UNKNOWN,
  HWREV_PROTO,
  HWREV_EVT,
  HWREV_DVT,
} platform_hwrev_t;

// This must come after the definition of platform_hwrev_t to avoid pre-compiler errors
#ifdef CFG_PROTO
#define PLATFORM_HW_REV HWREV_PROTO
#elif defined CFG_EVT
#define PLATFORM_HW_REV HWREV_EVT
#elif defined CFG_DVT
#define PLATFORM_HW_REV HWREV_DVT
#else
#define PLATFORM_HW_REV HWREV_UNKNOWN
#endif

// MCU Configuration
#define PLATFORM_CFG_MCU_UART_CNT 2u

// NFC Configuration
#define PLATFORM_CFG_NFC_LISTENER_MODE  1u
#define PLATFORM_CFG_NFC_READER_MODE    1u
#define PLATFORM_CFG_NFC_TYPE_A_SUPPORT 1u
#define PLATFORM_CFG_NFC_TYPE_B_SUPPORT 1u

// Task Stack Sizes
// The optional dev benchmark performs secp256k1 public derivation on the shell
// task. Its 4 KiB stack faults in secp256k1_ecmult; allow deeper crypto calls
// only in benchmark images. Production and normal dev images remain unchanged.
#ifdef ENABLE_CHANGE_COMMITMENT_BENCHMARK
#define PLATFORM_CFG_SHELL_TASK_STACK_SIZE 8192
#else
#define PLATFORM_CFG_SHELL_TASK_STACK_SIZE 4096
#endif
#define PLATFORM_CFG_SYSINFO_TASK_STACK_SIZE 4096

// LittleFS Configuration
#define PLATFORM_CFG_LFS_READ_SIZE  256
#define PLATFORM_CFG_LFS_PROG_SIZE  256
#define PLATFORM_CFG_LFS_CACHE_SIZE 2048

// FWUP delta patch configuration. W3 core mfgtest images have additional
// filesystem headroom for larger patches.
#ifdef MFGTEST
#define PLATFORM_CFG_FWUP_DELTA_MAX_PATCH_SIZE (168 * 1024)
#else
// Same littlefs size and fingerprint templates as W1. See config/platform/w1/platform.h.
#define PLATFORM_CFG_FWUP_DELTA_MAX_PATCH_SIZE ((14 * 8 * 1024) - (23 * 4))
#endif

// Auth Configuration
#define PLATFORM_CFG_AUTH_EXPIRY_MS (150000)
