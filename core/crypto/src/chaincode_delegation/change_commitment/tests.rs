use super::*;
use crate::chaincode_delegation::{HwAccountLevelDescriptorPublicKeys, XpubWithOrigin};
use bitcoin::bip32::Fingerprint;
use miniscript::Descriptor;
use quickcheck_macros::quickcheck;
use serde::Deserialize;

#[derive(Deserialize)]
struct Fixtures {
    leaf_version: u8,
    proof_codec_version: u8,
    cases: Vec<Fixture>,
    scalar_cases: Vec<ScalarFixture>,
    repeated_leaves: RepeatedFixture,
}

#[derive(Deserialize)]
struct Fixture {
    name: String,
    coin_type: u32,
    hardware_account: u32,
    range_start: u32,
    range_count: u32,
    base_xpubs: [String; 3],
    base_public_keys: [String; 3],
    base_chaincodes: [String; 3],
    prefix_public_keys: [String; 3],
    prefix_chaincodes: [String; 3],
    prefix_tweaks: [String; 3],
    context_preimage: String,
    context: String,
    leaves: Vec<String>,
    root: String,
    root_preimage: Option<String>,
    outputs: Vec<OutputFixture>,
}

#[derive(Deserialize)]
struct OutputFixture {
    index: u32,
    tweaks: [String; 3],
    leaf_preimage: String,
    witness_script: String,
    script_pubkey: String,
    proof: String,
}

#[derive(Deserialize)]
struct ScalarFixture {
    name: String,
    prefix: String,
    step: String,
    result: Option<String>,
    base_secret: Option<String>,
}

#[derive(Deserialize)]
struct RepeatedFixture {
    leaf: String,
    root: String,
    proofs: Vec<String>,
}

fn fixtures() -> Fixtures {
    serde_json::from_str(include_str!(
        "../../../tests/fixtures/change_commitment.json"
    ))
    .unwrap()
}

fn bytes(s: &str) -> Vec<u8> {
    hex::decode(s).unwrap()
}

fn hash(s: &str) -> Hash {
    bytes(s).try_into().unwrap()
}

fn scalar(s: &str) -> Scalar {
    Scalar::from_be_bytes(hash(s)).unwrap()
}

fn small_scalar(n: u32) -> Scalar {
    let mut bytes = [0; 32];
    bytes[28..].copy_from_slice(&n.to_be_bytes());
    Scalar::from_be_bytes(bytes).unwrap()
}

impl Fixture {
    fn base_xpubs(&self) -> [Xpub; 3] {
        self.base_xpubs
            .each_ref()
            .map(|s| Xpub::decode(&bytes(s)).unwrap())
    }

    fn keyset(&self) -> Keyset {
        let [app, hardware, server] = self.base_xpubs();
        Keyset {
            app_account_xpub_with_origin: XpubWithOrigin {
                fingerprint: Fingerprint::default(),
                xpub: app,
            },
            hw_descriptor_public_keys: HwAccountLevelDescriptorPublicKeys::new(
                Fingerprint::default(),
                hardware,
            ),
            server_root_xpub: server,
        }
    }
}

#[test]
fn independent_derivation_tree_and_script_fixtures() {
    let fixtures = fixtures();
    assert_eq!(fixtures.leaf_version, LEAF_VERSION);
    assert_eq!(fixtures.proof_codec_version, PROOF_CODEC_VERSION);
    let secp = Secp256k1::new();
    for fixture in fixtures.cases {
        let bases = fixture.base_xpubs();
        assert_eq!(
            bases[1].child_number,
            ChildNumber::Hardened {
                index: fixture.hardware_account
            }
        );
        assert_eq!(bases[2].depth, 0);
        let derivation = ChangeTweakDerivation::new(&secp, &fixture.keyset()).unwrap();
        assert_eq!(
            derivation.context,
            hash(&fixture.context),
            "{}",
            fixture.name
        );
        let context_preimage = bytes(&fixture.context_preimage);
        assert_eq!(&context_preimage[..6], b"BKCC1\x02");
        assert_eq!(
            context_preimage[6..],
            bases.map(|key| key.public_key.serialize()).concat()
        );
        assert_eq!(
            Sha256::digest(context_preimage).as_slice(),
            derivation.context
        );
        for (role, branch) in derivation.branches.iter().enumerate() {
            assert_eq!(
                bases[role].public_key.serialize().as_slice(),
                bytes(&fixture.base_public_keys[role])
            );
            assert_eq!(
                bases[role].chain_code.as_bytes(),
                bytes(&fixture.base_chaincodes[role]).as_slice()
            );
            assert_eq!(
                branch.xpub.public_key.serialize().as_slice(),
                bytes(&fixture.prefix_public_keys[role])
            );
            assert_eq!(
                branch.xpub.chain_code.as_bytes(),
                bytes(&fixture.prefix_chaincodes[role]).as_slice()
            );
            assert_eq!(branch.prefix_tweak, scalar(&fixture.prefix_tweaks[role]));
        }
        let range = ChangeRange::new(
            fixture.range_start,
            fixture.range_count,
            fixture.range_count,
        )
        .unwrap();
        let tree = ChangeCommitmentTree::new(&derivation, range, LEAF_VERSION).unwrap();
        assert_eq!(tree.commitment.root, hash(&fixture.root));
        if let Some(preimage) = &fixture.root_preimage {
            let preimage = bytes(preimage);
            assert_eq!(&preimage[..6], b"BKCC1\x01");
            assert_eq!(preimage.len(), 70);
            assert_eq!(Sha256::digest(&preimage).as_slice(), tree.commitment.root);
        }
        assert_eq!(
            tree.levels[0],
            fixture.leaves.iter().map(|s| hash(s)).collect::<Vec<_>>()
        );
        for output in fixture.outputs {
            let tweaks = derivation.tweaks(output.index).unwrap();
            assert_eq!(tweaks, output.tweaks.each_ref().map(|s| scalar(s)));
            let leaf_preimage = bytes(&output.leaf_preimage);
            assert_eq!(&leaf_preimage[..6], b"BKCC1\x00");
            assert_eq!(&leaf_preimage[6..38], derivation.context);
            assert_eq!(
                leaf_preimage[38..],
                tweaks.map(|t| t.to_be_bytes()).concat()
            );
            assert_eq!(
                Sha256::digest(leaf_preimage).as_slice(),
                tree.levels[0][(output.index - range.start) as usize]
            );
            let paths = [
                vec![1, output.index],
                vec![1, output.index],
                vec![84, fixture.coin_type, 0, 1, output.index],
            ];
            let expected_keys: Vec<_> = bases
                .iter()
                .zip(paths)
                .zip(tweaks)
                .map(|((base, path), tweak)| {
                    let path: Vec<_> = path
                        .into_iter()
                        .map(|index| ChildNumber::Normal { index })
                        .collect();
                    let (existing_tweak, derived) = tweak_from_path(&secp, *base, &path).unwrap();
                    assert_eq!(existing_tweak, tweak);
                    assert_eq!(
                        base.public_key.add_exp_tweak(&secp, &tweak).unwrap(),
                        derived.public_key
                    );
                    derived.public_key
                })
                .collect();
            let descriptor = Descriptor::new_wsh_sortedmulti(2, expected_keys).unwrap();
            assert_eq!(
                descriptor.script_pubkey().as_bytes(),
                bytes(&output.script_pubkey)
            );
            assert_eq!(
                descriptor.explicit_script().unwrap().as_bytes(),
                bytes(&output.witness_script)
            );
            let proof = tree.proof(output.index).unwrap();
            assert_eq!(proof.encode(), bytes(&output.proof));
            assert_eq!(ChangeProof::decode(&bytes(&output.proof)).unwrap(), proof);
            assert_eq!(
                tree.commitment.verify(&derivation.context, &tweaks, &proof),
                Ok(output.index)
            );
        }
        assert!(tree.proof(range.end).is_err());
        if let Some(before_range) = range.start.checked_sub(1) {
            assert!(tree.proof(before_range).is_err());
        }
        assert!(derivation.tweaks(INDEX_END).is_err());
    }
}

#[test]
fn injected_scalar_edge_cases() {
    for fixture in fixtures().scalar_cases {
        let result = accumulate_tweak(scalar(&fixture.prefix), &bytes(&fixture.step));
        if let Some(expected) = fixture.result {
            let tweak = result.unwrap();
            assert_eq!(tweak, scalar(&expected), "{}", fixture.name);
            if let Some(secret) = fixture.base_secret {
                let secp = Secp256k1::new();
                let base = PublicKey::from_secret_key(
                    &secp,
                    &SecretKey::from_slice(&bytes(&secret)).unwrap(),
                );
                assert!(base.add_exp_tweak(&secp, &tweak).is_err());
                assert_ne!(leaf_hash(&[0; 32], &[tweak; 3]), [0; 32]);
            }
        } else {
            assert!(
                matches!(result, Err(ChangeCommitmentError::Derivation(_))),
                "{}",
                fixture.name
            );
        }
    }
}

#[test]
fn invalid_prefix_aborts_derivation() {
    let mut keyset = fixtures().cases[0].keyset();
    keyset.app_account_xpub_with_origin.xpub.depth = u8::MAX;
    assert!(ChangeTweakDerivation::new(&Secp256k1::new(), &keyset).is_err());
    let base = keyset.server_root_xpub;
    assert!(TweakBranch::new(
        &Secp256k1::new(),
        base,
        &[ChildNumber::Hardened { index: 0 }]
    )
    .is_err());
}

fn reference_node(left: Hash, right: Hash) -> Hash {
    Sha256::digest([b"BKCC1\x01".as_slice(), &left, &right].concat()).into()
}

fn reference_root(leaves: &[Hash]) -> Hash {
    if leaves.len() == 1 {
        return leaves[0];
    }
    let split = leaves.len().next_power_of_two() / 2;
    reference_node(
        reference_root(&leaves[..split]),
        reference_root(&leaves[split..]),
    )
}

fn reference_path(leaves: &[Hash], position: usize) -> Vec<Hash> {
    if leaves.len() == 1 {
        return vec![];
    }
    let split = leaves.len().next_power_of_two() / 2;
    let (mut path, sibling) = if position < split {
        (
            reference_path(&leaves[..split], position),
            reference_root(&leaves[split..]),
        )
    } else {
        (
            reference_path(&leaves[split..], position - split),
            reference_root(&leaves[..split]),
        )
    };
    path.push(sibling);
    path
}

fn tree_from_leaves(leaves: Vec<Hash>, start: u32) -> ChangeCommitmentTree {
    let range = ChangeRange::new(start, leaves.len() as u32, 1024).unwrap();
    let levels = build_levels(leaves).unwrap();
    let commitment = ChangeCommitment::new(levels.last().unwrap()[0], range, LEAF_VERSION).unwrap();
    ChangeCommitmentTree { commitment, levels }
}

#[test]
fn all_positions_match_recursive_ct_reference() {
    let context = [42; 32];
    for count in 1..=129 {
        let triples: Vec<_> = (0..count).map(|i| [small_scalar(i + 1); 3]).collect();
        let leaves: Vec<_> = triples.iter().map(|t| leaf_hash(&context, t)).collect();
        let expected_root = reference_root(&leaves);
        let tree = tree_from_leaves(leaves.clone(), 123);
        assert_eq!(tree.commitment.root, expected_root);
        for position in 0..count {
            let index = position + 123;
            let proof = tree.proof(index).unwrap();
            assert_eq!(proof.siblings, reference_path(&leaves, position as usize));
            assert_eq!(
                tree.commitment
                    .verify(&context, &triples[position as usize], &proof),
                Ok(index)
            );
            for wrong_position in [position ^ 1, count - 1, count] {
                if position == wrong_position {
                    continue;
                }
                let wrong = ChangeProof {
                    leaf_position: wrong_position,
                    ..proof.clone()
                };
                assert_eq!(
                    tree.commitment
                        .verify(&context, &triples[position as usize], &wrong),
                    Err(ChangeCommitmentError::InvalidProof)
                );
            }
        }
    }
}

#[test]
fn repeated_leaves_are_neither_sorted_nor_deduplicated() {
    let fixture = fixtures().repeated_leaves;
    let repeated = hash(&fixture.leaf);
    let tree = tree_from_leaves(vec![repeated; 3], 0);
    assert_eq!(tree.commitment.root, hash(&fixture.root));
    assert_ne!(tree.commitment.root, repeated);
    assert_ne!(
        tree.commitment.root,
        node_hash(
            &node_hash(&repeated, &repeated),
            &node_hash(&repeated, &repeated)
        )
    );
    for (i, expected) in fixture.proofs.iter().enumerate() {
        assert_eq!(tree.proof(i as u32).unwrap().encode(), bytes(expected));
    }
    let ordered = vec![[3; 32], [1; 32], [2; 32]];
    let mut sorted = ordered.clone();
    sorted.sort();
    assert_ne!(
        tree_from_leaves(ordered, 0).commitment.root,
        tree_from_leaves(sorted, 0).commitment.root
    );
}

#[test]
fn rejects_wrong_context_triple_root_position_and_path() {
    let fixture = &fixtures().cases[1];
    let derivation = ChangeTweakDerivation::new(&Secp256k1::new(), &fixture.keyset()).unwrap();
    let range = ChangeRange::new(fixture.range_start, fixture.range_count, 1000).unwrap();
    let tree = ChangeCommitmentTree::new(&derivation, range, LEAF_VERSION).unwrap();
    let tweaks = derivation.tweaks(range.start).unwrap();
    let proof = tree.proof(range.start).unwrap();
    let invalid = Err(ChangeCommitmentError::InvalidProof);
    let mut changed = tweaks;
    changed[0] = Scalar::ONE;
    let mixed = [
        tweaks[0],
        derivation.tweaks(range.start + 1).unwrap()[1],
        tweaks[2],
    ];
    for bad in [changed, mixed, [tweaks[1], tweaks[0], tweaks[2]]] {
        assert_eq!(
            tree.commitment.verify(&derivation.context, &bad, &proof),
            invalid
        );
    }
    let keys = fixture.base_xpubs().map(|key| key.public_key);
    let wrong_context = keyset_context(&[keys[1], keys[0], keys[2]]);
    assert_ne!(
        leaf_hash(&wrong_context, &tweaks),
        leaf_hash(&derivation.context, &tweaks)
    );
    assert_eq!(
        tree.commitment.verify(&wrong_context, &tweaks, &proof),
        invalid
    );
    let mut stale = tree.commitment.clone();
    stale.root[0] ^= 1;
    assert_eq!(stale.verify(&derivation.context, &tweaks, &proof), invalid);
    let mut extra = proof.clone();
    extra.siblings.push([0; 32]);
    assert_eq!(
        tree.commitment.verify(&derivation.context, &tweaks, &extra),
        invalid
    );
    let mut missing = proof.clone();
    missing.siblings.pop();
    assert_eq!(
        tree.commitment
            .verify(&derivation.context, &tweaks, &missing),
        invalid
    );
    let mut reversed = proof.clone();
    reversed.siblings.reverse();
    assert_eq!(
        tree.commitment
            .verify(&derivation.context, &tweaks, &reversed),
        invalid
    );
    let wrong_size = ChangeCommitment::new(
        tree.commitment.root,
        ChangeRange::new(range.start, 4, 4).unwrap(),
        LEAF_VERSION,
    )
    .unwrap();
    assert_eq!(
        wrong_size.verify(&derivation.context, &tweaks, &proof),
        invalid
    );
    let unfinished =
        ChangeCommitment::new(leaf_hash(&derivation.context, &tweaks), range, LEAF_VERSION)
            .unwrap();
    assert_eq!(
        unfinished.verify(
            &derivation.context,
            &tweaks,
            &ChangeProof {
                leaf_position: 0,
                siblings: vec![]
            }
        ),
        invalid
    );
}

#[test]
fn exact_codec_and_range_boundaries() {
    for bad in [
        vec![],
        vec![1; 4],
        vec![1; 6],
        vec![1; 36],
        vec![1; 5 + 32 * 32],
    ] {
        assert_eq!(
            ChangeProof::decode(&bad),
            Err(ChangeCommitmentError::InvalidProof)
        );
    }
    for version in [0, 2, 255] {
        assert_eq!(
            ChangeProof::decode(&[version, 0, 0, 0, 0]),
            Err(ChangeCommitmentError::UnsupportedProofVersion(version))
        );
    }
    let singleton = ChangeProof::decode(&[1, 0, 0, 0, 0]).unwrap();
    assert_eq!(singleton.encode(), [1, 0, 0, 0, 0]);
    assert_eq!(
        ChangeProof::decode(&[1, 0x78, 0x56, 0x34, 0x12])
            .unwrap()
            .leaf_position(),
        0x12345678
    );
    let range = ChangeRange::new(INDEX_END - 1, 1, 1).unwrap();
    assert_eq!(
        (range.start(), range.end(), range.count()),
        (INDEX_END - 1, INDEX_END, 1)
    );
    for (start, count) in [
        (0, 0),
        (INDEX_END, 1),
        (INDEX_END - 1, 2),
        (u32::MAX, 1),
        (1, u32::MAX),
    ] {
        assert_eq!(
            ChangeRange::new(start, count, u32::MAX),
            Err(ChangeCommitmentError::InvalidRange)
        );
    }
    assert_eq!(
        ChangeRange::new(0, 1, 0),
        Err(ChangeCommitmentError::WindowTooLarge)
    );
    assert_eq!(
        ChangeRange::new(0, 3, 2),
        Err(ChangeCommitmentError::WindowTooLarge)
    );
    for version in [0, 2, 255] {
        assert_eq!(
            ChangeCommitment::new([0; 32], range, version),
            Err(ChangeCommitmentError::UnsupportedLeafVersion(version))
        );
    }
    let full_range = ChangeRange::new(0, INDEX_END, INDEX_END).unwrap();
    let tweaks = [Scalar::ONE; 3];
    let siblings = vec![[9; 32]; 31];
    let root = siblings
        .iter()
        .fold(leaf_hash(&[0; 32], &tweaks), |hash, sibling| {
            reference_node(*sibling, hash)
        });
    let commitment = ChangeCommitment::new(root, full_range, LEAF_VERSION).unwrap();
    let proof = ChangeProof {
        leaf_position: INDEX_END - 1,
        siblings,
    };
    let decoded = ChangeProof::decode(&proof.encode()).unwrap();
    assert_eq!(
        commitment.verify(&[0; 32], &tweaks, &decoded),
        Ok(INDEX_END - 1)
    );
    let wrong_position = ChangeProof {
        leaf_position: INDEX_END,
        ..decoded
    };
    assert_eq!(
        commitment.verify(&[0; 32], &tweaks, &wrong_position),
        Err(ChangeCommitmentError::InvalidProof)
    );
}

#[quickcheck]
fn proof_decoder_is_bounded_and_roundtrips(bytes: Vec<u8>) -> bool {
    match ChangeProof::decode(&bytes) {
        Ok(proof) => proof.siblings.len() <= MAX_PROOF_SIBLINGS && proof.encode() == bytes,
        Err(_) => true,
    }
}
