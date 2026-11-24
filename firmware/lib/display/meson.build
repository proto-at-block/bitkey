srcs = [
  'ui/ui.c',
  'ui/screens.c',
  'ui/display_send.c',
  'ui/display_action.c',
  'ui/widgets/top_back.c',
  'ui/widgets/nfc_dots_animation.c',
  'ui/widgets/mfg_starfield_fps.c',
  'ui/widgets/mfg_burnin_grid.c',
  'ui/widgets/mfg_burnin_checker.c',
  'ui/widgets/mfg_scrolling_h.c',
  'ui/widgets/top_menu.c',
  'ui/widgets/hold_cancel.c',
  'ui/widgets/address_display.c',
  'ui/widgets/approval_button.c',
  'ui/widgets/dot_ring.c',
  'ui/widgets/loading_ring.c',
  'ui/widgets/fingerprint_dots.c',
  'ui/widgets/scroll_arc_indicator.c',
  'ui/screens/screen_about.c',
  'ui/screens/screen_money_movement.c',
  'ui/screens/screen_scan.c',
  'ui/screens/screen_onboarding.c',
  'ui/screens/screen_brightness.c',
  'ui/screens/screen_locked.c',
  'ui/screens/screen_menu.c',
  'ui/screens/screen_menu_fingerprints.c',
  'ui/screens/screen_firmware_update.c',


  'ui/screens/screen_mfg.c',
  'ui/screens/screen_mfg_run_in.c',
  'ui/screens/screen_mfg_touch_test.c',

  'ui/screens/screen_fingerprint.c',
  'ui/screens/screen_privileged_action.c',
  'ui/screens/screen_power_off.c',
  'ui/screens/screen_mfg_touch_debug.c',
  'ui/screens/screen_mfg_touch_debug_viewers.c',
  'ui/screens/screen_mfg_touch_debug_diag.c',
  'ui/screens/screen_confirmation.c',
  'ui/screens/screen_onboarding_complete.c',
  'ui/screens/screen_game.c',
]

includes = [
  '.',
  'inc/',
  'ui/',
  'ui/screens/',
  'ui/widgets/',
  '../../third-party',
  'ui/images',
  'ui/fonts',
  touch_includes,
]

deps = [
  assert_dep,
  crypto_dep,
  langpack_dep,
  log_dep,
  lvgl_dep,
  mcu_dep,
  protos_dep,
  sap_core_dep,

  uc_dep,
]

display_ui_c_args = []

if meson.can_run_host_binaries()
  # The simulator can momentarily hold both the outgoing and incoming screens
  # during transitions, so give LVGL more heap headroom without changing the
  # embedded builds' memory budget.
  display_ui_c_args += ['-DLV_MEM_SIZE=(1024*1024U)']
endif

python = find_program('python3')

# Font sizes we need for CashSansMono
font_sizes = [20, 22, 24, 26, 28, 30, 34, 36, 40, 48]

# Font variants: Regular
font_variants = {
  'regular': ['CashSansMono-Regular.otf', 'CashSansMono-Regular-slashed-zero.otf'],
}

lv_font_conv = find_program('lv_font_conv')
# Hermit installs lv_font_conv's node@lts runtime on first use, and concurrent
# first-use installs from the parallel font targets below race in Hermit v0.54
# (missing-archive error). Every font target waits for this single run. It runs
# at build time, so configurations that never generate fonts do not need node.
lv_font_conv_ready = custom_target(
  'lv_font_conv_ready',
  output : 'lv_font_conv_ready.txt',
  command : [lv_font_conv, '--help'],
  capture : true,
  build_always_stale : true,
)
pngquant = find_program('pngquant', native : true)
run_command(pngquant, '--version', check : true)

# Generate CashSansMono fonts at build time
foreach variant_name, font_files : font_variants
  base_font_file = font_files[0]
  slashed_zero_font_file = font_files[1]

  foreach size : font_sizes
    font_target = custom_target(
      'cash_sans_mono_' + variant_name + '_' + size.to_string(),
      input : [
        files('ui/fonts/' + base_font_file),
        files('ui/fonts/' + slashed_zero_font_file),
        files('ui/fonts/CashSansMono-Regular-v3.ttf'),
      ],
      output : ['cash_sans_mono_' + variant_name + '_' + size.to_string() + '.c'],
      command : [
        lv_font_conv,
        '--bpp', '4',
        '--size', size.to_string(),
        '--font', '@INPUT0@',
        '--range', '0x20-0x2F',
        '--range', '0x31-0x7F',
        # Pull U+0030 from the slashed-zero companion font.
        '--font', '@INPUT1@',
        '--range', '0x30',
        # Pull ₿ (U+20BF, BIP 177 double-stroke Bitcoin sign) from v3 font.
        '--font', '@INPUT2@',
        '--range', '0x20BF',
        '--format', 'lvgl',
        '--no-compress',
        '--no-prefilter',
        '--force-fast-kern-format',
        '-o', '@OUTPUT@'
      ],
      depend_files : [
        meson.project_source_root() + '/lib/display/ui/fonts/' + base_font_file,
        meson.project_source_root() + '/lib/display/ui/fonts/' + slashed_zero_font_file,
        meson.project_source_root() + '/lib/display/ui/fonts/CashSansMono-Regular-v3.ttf',
      ],
      depends : lv_font_conv_ready,
      build_always_stale : true,
    )

    srcs += font_target
  endforeach
endforeach

image_pngs_rgb565 = [
  # Currently empty, but keeping for future RGB images
]

# Alpha-only images preserve anti-aliased edges while staying much smaller than ARGB8888.
image_pngs_a8 = [
  'ui/images/arrow_right.png',
  'ui/images/back_arrow.png',
  'ui/images/brightness.png',
  'ui/images/brightness_min.png',
  'ui/images/brightness_mid.png',
  'ui/images/brightness_max.png',
  'ui/images/ellipsis_horizontal.png',
  'ui/images/exclamation_circle.png',
  'ui/images/fingerprint.png',
  'ui/images/info_circle.png',
  'ui/images/lock.png',
  'ui/images/locked.png',
  'ui/images/unlocked.png',
  'ui/images/power.png',
  'ui/images/check.png',
  'ui/images/cross.png',
  'ui/images/battery_10.png',
  'ui/images/battery_25.png',
  'ui/images/battery_50.png',
  'ui/images/battery_75.png',
  'ui/images/battery_100.png',
  'ui/images/battery_charging.png',
  'ui/images/touch.png',
  'ui/images/sleep.png',
  'ui/images/run_in.png',
  'ui/images/plus.png',
]

# Monochrome images (1-bit indexed)
image_pngs_i1 = [
  'ui/images/bitkey_logo_key.png',
  'ui/images/bitkey_text.png',
  'ui/images/rcm_logo.png',
]

foreach img : image_pngs_rgb565
  img_base = img.split('/')[-1].split('.')[0]
  image_target = custom_target(
    img_base + '_lvgl_image',
    input : files(img),
    output : [img_base + '.c'],
    command : [
      python,
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py',
      '--ofmt', 'C',
      '--cf',   'RGB565',
      '-o',     'lib/display/',
      '@INPUT@'
    ],
    depend_files : [
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py'
    ],
    build_always_stale : true,
  )

  srcs += image_target
endforeach

foreach img : image_pngs_a8
  img_base = img.split('/')[-1].split('.')[0]
  image_target = custom_target(
    img_base + '_lvgl_image',
    input : files(img),
    output : [img_base + '.c'],
    command : [
      python,
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py',
      '--ofmt', 'C',
      '--cf',   'A8',
      '-o',     'lib/display/',
      '@INPUT@'
    ],
    depend_files : [
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py'
    ],
    build_always_stale : true,
  )

  srcs += image_target
endforeach

foreach img : image_pngs_i1
  img_base = img.split('/')[-1].split('.')[0]
  image_target = custom_target(
    img_base + '_lvgl_image',
    input : files(img),
    output : [img_base + '.c'],
    command : [
      python,
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py',
      '--ofmt', 'C',
      '--cf',   'I1',
      '-o',     'lib/display/',
      '@INPUT@'
    ],
    depend_files : [
      meson.project_source_root() + '/third-party/lvgl/scripts/LVGLImage.py'
    ],
    build_always_stale : true,
  )

  srcs += image_target
endforeach

display_includes = include_directories('.', 'driver')

display_ui_lib = library('display_ui',
  srcs,
  include_directories : includes,
  dependencies        : deps,
  c_args              : display_ui_c_args,
)
display_ui_dep = declare_dependency(
  link_with : display_ui_lib,
  include_directories : includes,
  dependencies : deps,
)

display_ui_mfgtest_lib = library('display_ui_mfgtest',
  srcs,
  include_directories : includes,
  dependencies        : deps,
  c_args : display_ui_c_args + ['-DMFGTEST=1'],
)
display_ui_mfgtest_dep = declare_dependency(
  link_with : display_ui_mfgtest_lib,
  include_directories : includes,
  dependencies : deps,
)

# Build display_ui with test-enabled LVGL for snapshot testing (desktop only)
# Use crypto_deps['posix'] instead of crypto_dep to get crypto_rand_short implementation
# Use langpack_deps['en'] to get the actual langpack_load_default implementation
# NOTE: Must be BEFORE subdir('driver') because that redefines 'srcs'
if system == 'darwin' or system == 'linux'
  test_deps_list = [
    assert_dep,
    crypto_deps['posix'],
    langpack_deps['en'],
    log_dep,
    lvgl_test_dep,
    mcu_dep,
    protos_dep,
    sap_core_dep,
    uc_dep,
  ]

  display_ui_test_lib = library('display_ui_test',
    srcs,
    include_directories : includes,
    dependencies : test_deps_list,
    c_args : ['-DLV_USE_LODEPNG=1', '-DLV_USE_SNAPSHOT=1'],
  )

  display_ui_test_dep = declare_dependency(
    link_with : display_ui_test_lib,
    include_directories : includes,
    dependencies : test_deps_list,
  )
endif

# Build subdirectories (independent libraries)
subdir('driver')
