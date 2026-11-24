change_commitment_limits = custom_target('change-commitment-limits',
  input : '../../../../core/crypto/change_commitment_limits.json',
  output : 'change_commitment_limits.h',
  command : [py, files('generate_change_commitment_limits.py'), '@INPUT@', '@OUTPUT@'],
)

if (get_option('config_prod') or get_option('config_mfgtest_prod')) and get_option('change_commitment_batch_size_dev') != 0
  error('change_commitment_batch_size_dev is only available in development builds')
endif
if (get_option('config_prod') or get_option('config_mfgtest_prod')) and get_option('enable_change_commitment_command')
  error('enable_change_commitment_command is only available in development builds')
endif
change_commitment_args = [
  get_option('enable_change_commitment_command') ? '-DENABLE_CHANGE_COMMITMENT_COMMAND=1' : '-DENABLE_CHANGE_COMMITMENT_COMMAND=0',
  '-DCHANGE_COMMITMENT_BATCH_SIZE_DEV=' + get_option('change_commitment_batch_size_dev').to_string(),
] + (get_option('config_mfgtest_prod') ? ['-DMFGTEST_PROD=1'] : [])

core_common_deps = [
  rtos_dep,
  ipc_dep,
  mempool_dep,
  proto_helpers_dep,
  wallet_dep,
  psbt_dep,
  auth_dep,
  fs_dep,
  sysevent_dep,
  ui_messaging_dep,
  ui_messaging_lib_dep,
  onboarding_dep,
  grant_dep,
  policy_dep,
  wstd_dep,
  fwup_dep,
]

key_manager_platform_configs = {
  'w1' : {
    'srcs' : [
      'src/core/key_manager_task.c',
      'src/w1/key_manager_task_port.c',
      'src/core/key_manager_mpu.c',
      'src/core/crypto_task.c',
      'src/core/psbt_signing.c',
    ],
    'deps' : core_common_deps + [secure_channel_deps['w1']],
  },
  'w3-core' : {
    'srcs' : [
      'src/core/key_manager_task.c',
      'src/w3-core/key_manager_task_port.c',
      'src/w3-core/change_commitment.c',
      'src/w3-core/full_account_cloud_backup_restoration.c',
      'src/w3-core/eek_restoration.c',
      'src/w3-core/keyset_repair.c',
      'src/w3-core/lost_app_recovery.c',
      'src/w3-core/rotate_app_auth_keys.c',
      'src/w3-core/upgrade_rotate_app_auth_keys.c',
      'src/w3-core/recovery_composites.c',
      'src/w3-core/sealed_data_utils.c',
      'src/core/key_manager_mpu.c',
      'src/core/crypto_task.c',
      'src/core/psbt_signing.c',
    ],
    'deps' : core_common_deps + [secure_channel_deps['w3-core'], uc_dep, libew_dep, confirmation_dep, psbt_dep, sap_dep, langpack_dep],
  },
  'w3-uxc' : {
    'srcs' : [
      'src/w3-uxc/key_manager_task.c',
      'src/w3-uxc/key_manager_task_mpu.c',
    ],
    'deps' : [
      rtos_dep,
      uc_dep,
      secure_channel_deps['w3-uxc'],
    ],
  },
}

key_manager_task_dep = declare_dependency(
  include_directories : include_directories('inc'),
)

key_manager_task_libs = {}
key_manager_task_deps = {}

foreach platform : key_manager_platform_configs.keys()
  key_manager_config = key_manager_platform_configs[platform]

  key_manager_task_libs += {
    platform : library('key-manager-task-' + platform,
      key_manager_config['srcs'], platform == 'w3-core' ? [change_commitment_limits] : [],
      include_directories : ['.', 'inc', 'inc-private', mpu_regions_includes],
      dependencies : key_manager_config['deps'],
      c_args : platform == 'w3-core' ? change_commitment_args : [],
    )
  }

  key_manager_task_deps += {
    platform: declare_dependency(
      link_with : key_manager_task_libs[platform],
      include_directories : include_directories('inc'),
    )
  }
endforeach

lost_app_recovery_test = executable('lost-app-recovery-test',
  'src/w3-core/lost_app_recovery_test.c',
  dependencies : [sap_core_dep, wallet_dep, test_deps],
)
test('lost_app_recovery test', lost_app_recovery_test)

rotate_app_auth_keys_test = executable('rotate-app-auth-keys-test',
  'src/w3-core/rotate_app_auth_keys_test.c',
  dependencies : [sap_core_dep, test_deps],
)
test('rotate_app_auth_keys test', rotate_app_auth_keys_test)

recovery_composites_test = executable('recovery-composites-test',
  'src/w3-core/recovery_composites_test.c',
  dependencies : [sap_core_dep, test_deps],
)
test('recovery_composites test', recovery_composites_test)

streaming_signing_test = executable('streaming-signing-test',
  'src/w3-core/streaming_signing_test.c',
  dependencies : [wallet_dep, test_deps],
)
test('streaming_signing test', streaming_signing_test)

crypto_task_test = executable('crypto-task-test',
  'src/core/crypto_task_test.c',
  include_directories : ['inc-private'],
  dependencies : [bip32_dep, wstd_dep, test_deps],
)
test('crypto_task test', crypto_task_test)

# Include the production command source in the test translation unit so the
# tests can inspect zeroization and inject state corruption at trust boundaries.
foreach disabled : [false, true]
  command_test = executable(disabled ? 'change-commitment-disabled-test' : 'change-commitment-command-test',
    'src/w3-core/change_commitment_test.c', change_commitment_vectors, change_commitment_limits,
    include_directories : ['.', 'inc-private', '../../../lib/wallet',
                           '../../../lib/display_controller/inc', '../../../lib/display_controller/inc-private', '../../../lib/display/inc'],
    dependencies : [wallet_dep, sap_dep, confirmation_dep, proto_helpers_dep,
                    ui_messaging_dep, langpack_dep, crypto_deps['posix'], test_deps],
    c_args : disabled ? ['-DTEST_DISABLED=1'] : [],
  )
  test(disabled ? 'change commitment disabled test' : 'change commitment command test', command_test)
endforeach

confirmation_manager_test = executable('change-commitment-confirmation-test',
  '../../../lib/confirmation/src/confirmation_manager_test.c',
  dependencies : [confirmation_dep, crypto_deps['posix'], test_deps],
)
test('change commitment confirmation test', confirmation_manager_test)
