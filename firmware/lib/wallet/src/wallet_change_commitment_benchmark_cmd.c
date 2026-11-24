#include "change_commitment_vectors.h"
#include "printf.h"
#include "rtos_thread.h"
#include "shell_argparse.h"
#include "shell_cmd.h"
#include "wallet_change_commitment_benchmark.h"

// This optional command is linked only into W3 development images. It uses a
// public fixture, never the persisted wallet, and logs only costs and counts.
static SHARED_TASK_BSS wallet_change_commitment_t state;
static struct {
  arg_int_t* count;
  arg_end_t* end;
} args;

static bool poll(void) {
  rtos_thread_sleep(1);
  return true;
}

static void run(int argc, char** argv) {
  if (shell_argparse_parse(argc, argv, (void**)&args)) {
    return;
  }
  if (!args.count->header.found || args.count->value <= 0) {
    printf("Supply a positive --count for this benchmark run\n");
    return;
  }
  wallet_change_benchmark_result_t result;
  crypto_ecc_secp256k1_init();
  wallet_change_result_t status =
    wallet_change_benchmark(&state, &change_fixtures[0].keyset, (uint32_t)args.count->value,
                            rtos_thread_micros, poll, &result);
  printf(
    "BKCC1 count=%u status=%u setup_us=%llu leaves_us=%llu folding_us=%llu "
    "finish_us=%llu total_us=%llu max_index_us=%llu state_bytes=%u\n",
    (unsigned)args.count->value, (unsigned)status, (unsigned long long)result.setup_us,
    (unsigned long long)result.leaves_us, (unsigned long long)result.folding_us,
    (unsigned long long)result.finish_us, (unsigned long long)result.total_us,
    (unsigned long long)result.max_index_us, (unsigned)result.state_bytes);
}

static void register_command(void) {
  args.count = ARG_INT_OPT('n', "count", "number of change indexes to benchmark");
  args.end = ARG_END();
  static shell_command_t command = {
    .command = "change-commitment-benchmark",
    .help = "measure BKCC1 costs with a public fixture",
    .handler = run,
    .argtable = &args,
  };
  shell_command_register(&command);
}
SHELL_CMD_REGISTER("change-commitment-benchmark", register_command);
