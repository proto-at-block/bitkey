srcs = [
  'src/auth.c',
]

deps = [
  secutils_dep,
  rtos_dep,
  helpers_dep,
  sleep_dep,
]

auth_lib = static_library('auth',
  srcs,
  include_directories: ['inc', 'src'],
  dependencies: deps,
)

auth_dep = declare_dependency(
  include_directories: ['inc'],
  link_with: auth_lib,
  dependencies: deps,
)

auth_test = executable('auth-test',
  ['src/auth_test.c', 'src/auth.c'],
  include_directories: ['inc', 'src'],
  # Headers only: the test fakes the glitch, RTOS, and power timer functions.
  dependencies: [
    secutils_dep.partial_dependency(includes: true),
    sleep_dep.partial_dependency(includes: true),
    rtos_dep,
    helpers_dep,
    test_deps,
  ],
)
test('auth test', auth_test)
