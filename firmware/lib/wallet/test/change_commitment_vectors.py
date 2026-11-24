"""Render the shared core fixtures as C constants; no independent crypto code."""
import json
import sys
from pathlib import Path


def array(value):
    if isinstance(value, list):
        return '{' + ', '.join(array(v) for v in value) + '}'
    return '{' + ', '.join(f'0x{b:02x}' for b in bytes.fromhex(value)) + '}'


fixtures = json.loads(Path(sys.argv[1]).read_text())
assert fixtures['leaf_version'] == 1
lines = ['// Generated from core/crypto/tests/fixtures/change_commitment.json. Do not edit.',
         '#pragma once', '#include "wallet_change_commitment.h"',
         'typedef struct { uint32_t index; uint8_t tweaks[3][32]; } change_output_fixture_t;',
         'typedef struct { const char* name; wallet_keyset_t keyset; uint32_t start, count;',
         'wallet_change_branch_t branches[3]; uint8_t context[32], root[32];',
         'const uint8_t (*leaves)[32]; const change_output_fixture_t* outputs;',
         'size_t output_count; } change_fixture_t;']
for i, case in enumerate(fixtures['cases']):
    lines.append(f'static const uint8_t leaves_{i}[][32] = {array(case["leaves"])};')
    lines.append(f'static const change_output_fixture_t outputs_{i}[] = {{')
    for output in case['outputs']:
        lines.append(f'{{{output["index"]}u, {array(output["tweaks"])}}},')
    lines.append('};')
lines.append('static const change_fixture_t change_fixtures[] = {')
for i, case in enumerate(fixtures['cases']):
    keys = ', '.join('{' + array(pk) + ', ' + array(cc) + '}' for pk, cc in
                     zip(case['base_public_keys'], case['base_chaincodes']))
    branches = ', '.join('{{' + array(pk) + ', ' + array(cc) + '}, ' + array(tweak) + '}'
                         for pk, cc, tweak in zip(case['prefix_public_keys'],
                                                 case['prefix_chaincodes'], case['prefix_tweaks']))
    lines.append('{' + json.dumps(case['name']) + ', {' +
                 f'WALLET_KEYSET_VERSION, {case["coin_type"]}, {case["hardware_account"]}, ' +
                 keys + '}, ' + f'{case["range_start"]}u, {case["range_count"]}u, ' +
                 '{' + branches + '}, ' + array(case['context']) + ', ' + array(case['root']) +
                 f', leaves_{i}, outputs_{i}, sizeof(outputs_{i}) / sizeof(outputs_{i}[0])' + '},')
lines.append('};')
lines.extend(['typedef struct { const char* name; uint8_t prefix[32], step[32], result[32];',
              'bool valid; uint8_t base_secret[32]; bool infinity; } scalar_fixture_t;',
              'static const scalar_fixture_t scalar_fixtures[] = {'])
for case in fixtures['scalar_cases']:
    lines.append('{' + ', '.join([json.dumps(case['name']), array(case['prefix']),
                                  array(case['step']), array(case['result'] or '00' * 32),
                                  str(case['result'] is not None).lower(),
                                  array(case['base_secret'] or '00' * 32),
                                  str(case['base_secret'] is not None).lower()]) + '},')
lines.append('};')
repeated = fixtures['repeated_leaves']
lines.append('static const uint8_t repeated_leaf[32] = ' + array(repeated['leaf']) + ';')
lines.append('static const uint8_t repeated_root[32] = ' + array(repeated['root']) + ';')
Path(sys.argv[2]).write_text('\n'.join(lines) + '\n')
