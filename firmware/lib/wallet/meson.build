srcs = [
  'src/derived_key_cache.c',
  'src/seed.c',
  'src/wallet.c',
  'src/wallet_address.c',
  'src/wallet_change_commitment.c',
  'src/wallet_storage.c',
  'src/wkek.c',
]

deps = [
  helpers_dep,
  bip32_dep,
  libew_headers_dep,
  mempool_dep,
  crypto_dep,
  fs_dep,
  log_dep,
  protos_dep,
  bitlog_dep,
  wstd_dep,
]
includes = ['inc']
private_includes = ['src']

wallet_lib = library('wallet',
  srcs,
  include_directories : [includes, private_includes],
  dependencies : deps,
)
wallet_dep = declare_dependency(
  link_with : wallet_lib,
  include_directories : includes,
  dependencies : deps,
)

seed_test = executable('seed-test',
  'src/seed_test.c',
  srcs,
  include_directories : [includes, private_includes],
  dependencies : [wallet_dep, crypto_deps['posix'], deps, test_deps, libew_dep],
)
test('seed test', seed_test)

derived_key_cache_test = executable('derived-key-cache-test',
  'src/derived_key_cache_test.c',
  srcs,
  include_directories : [includes, private_includes],
  dependencies : [wallet_dep, crypto_deps['posix'], deps, test_deps, libew_dep],
)
test('derived key cache test', derived_key_cache_test)

wallet_address_test = executable('wallet-address-test',
  'src/wallet_address_test.c',
  srcs,
  include_directories : [includes, private_includes],
  dependencies : [wallet_dep, crypto_deps['posix'], deps, test_deps, libew_dep],
)
test('wallet address test', wallet_address_test)

change_commitment_vectors = custom_target('change-commitment-vectors',
  input : '../../../core/crypto/tests/fixtures/change_commitment.json',
  output : 'change_commitment_vectors.h',
  command : [py, files('test/change_commitment_vectors.py'), '@INPUT@', '@OUTPUT@'],
)
change_commitment_test_engine = static_library('change-commitment-test-engine',
  'src/wallet_change_commitment.c',
  include_directories : [includes, private_includes],
  dependencies : deps,
  c_args : [
    '-Dcrypto_hmac=wallet_change_test_hmac',
    '-Dcrypto_hash=wallet_change_test_hash',
    '-Dcrypto_ecc_secp256k1_pub_tweak_add=wallet_change_test_pub_tweak_add',
  ],
)
change_commitment_test = executable('wallet-change-commitment-test',
  'src/wallet_change_commitment_test.c',
  'src/wallet_change_commitment_benchmark.c', change_commitment_vectors,
  include_directories : [includes, private_includes],
  link_with : change_commitment_test_engine,
  dependencies : [deps, crypto_deps['posix'], test_deps],
)
test('wallet change commitment test', change_commitment_test)

change_commitment_benchmark = executable('wallet-change-commitment-benchmark',
  'src/wallet_change_commitment_benchmark_host.c',
  'src/wallet_change_commitment_benchmark.c', change_commitment_vectors,
  include_directories : [includes, private_includes],
  dependencies : [wallet_dep, crypto_deps['posix']],
)

wallet_change_benchmark_cmd_dep = declare_dependency()
if change_commitment_benchmark_enabled
  wallet_change_benchmark_cmd = static_library('wallet-change-benchmark-cmd',
    'src/wallet_change_commitment_benchmark_cmd.c',
    'src/wallet_change_commitment_benchmark.c', change_commitment_vectors,
    include_directories : [includes, private_includes],
    dependencies : [wallet_dep, shell_dep, rtos_dep, printf_dep],
  )
  wallet_change_benchmark_cmd_dep = declare_dependency(link_whole : wallet_change_benchmark_cmd)
endif
