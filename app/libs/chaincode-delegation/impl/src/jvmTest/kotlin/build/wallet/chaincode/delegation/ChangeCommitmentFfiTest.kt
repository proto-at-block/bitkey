package build.wallet.chaincode.delegation

import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.keys.DescriptorPublicKey
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.money.BitcoinMoney
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** Real native boundary; data is the core mainnet_nonzero_start conformance fixture. */
class ChangeCommitmentFfiTest : FunSpec({
  val utils = ChangeCommitmentServiceImpl()
  val keys = ChangeCommitmentKeyset(
    keysetId = "test-keyset",
    appAccountDpub = DescriptorPublicKey("[01010101/84'/0'/0']xpub6D2Ghf9ptWKkFYA5SJb9s1YuPion5W75n4Pd2GvTeAX595XqEktwGpBEL9UK38cQvioxW3KWzhXqMMhjCi4K3eo9kXWfZEXjPRZt5npou4j/*"),
    serverRootXpub = "xpub661MyMwAqRbcGFeMhhkrJL6Yj3YKQFNZQSM2BAvoMmhdjNKBh43n5v3c4YT5dFtjkirfhqQHMd22br7cHAQXAV8cZdicedZJkNweja4WWBK",
    hwAccountDpub = DescriptorPublicKey("[02020202/84'/0'/0']xpub6CFtfy4QXsEUW5CtgE7mZe1Lvs15Yw7ctjdyaDRy89JdhtyM1wFf8uY2BdyJ3JmAFfrHdw77hEit1ebVXxB2dytGAvq9mmQJ2c83G1q8P7A/*")
  )
  val window = ChangeCommitmentWindow(7, 12, 1)
  val state = ChangeCommitmentState("8aea877311e017a3ea818b52c1cce0fdda97ef58240a90c03042a2f902315575", window)
  fun fixture(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name"))
    .bufferedReader().use { it.readText().trim() }
  val psbt = Psbt(
    id = "fixture", base64 = fixture("change-commitment-input.psbt"),
    fee = Fee(BitcoinMoney.sats(0)), vsize = 0, numOfInputs = 1, amountSats = 0u
  )

  beforeTest { utils.clearChangeCommitmentCache() }

  test("native final-output inspection returns every actual index before coverage exists") {
    utils.changeOutputIndices(psbt, keys).result.shouldBeOk().indices shouldBe
      listOf(7L, 8L, 9L, 10L, 11L)
    utils.changeOutputIndices(
      psbt.copy(base64 = fixture("change-commitment-unindexed.psbt")), keys
    ).result
      .shouldBeErrOfType<ChaincodeDelegationError.ChangeCommitmentInvalidOutput>()
  }

  test("native root and final serialized proofs match shared conformance fixtures") {
    utils.changeCommitmentRoot(keys, window).result.shouldBeOk(state.root)
    val proved = utils.psbtWithChangeProofs(psbt, keys, state).result.shouldBeOk()
    proved shouldBe fixture("change-commitment-proved.psbt")
    utils.clearChangeCommitmentCache()
    utils.psbtWithChangeProofs(psbt, keys, state).result.shouldBeOk(proved)
    utils.psbtWithChangeProofs(psbt.copy(base64 = proved), keys, state).result.shouldBeOk(proved)
  }

  test("native mismatched root has a typed error") {
    utils.psbtWithChangeProofs(psbt, keys, state.copy(root = "00".repeat(32))).result
      .shouldBeErrOfType<ChaincodeDelegationError.ChangeCommitmentRootMismatch>()
  }

  test("native window errors retain absolute index and both range bounds") {
    val otherWindow = ChangeCommitmentWindow(8, 13, 1)
    val otherRoot = utils.changeCommitmentRoot(keys, otherWindow).result.shouldBeOk()
    val error = utils.psbtWithChangeProofs(psbt, keys, ChangeCommitmentState(otherRoot, otherWindow))
      .result.shouldBeErrOfType<ChaincodeDelegationError.ChangeCommitmentOutOfWindow>()
    error.index shouldBe 7L
    error.rangeStart shouldBe 8L
    error.rangeEnd shouldBe 13L
  }

  test("native preparation rejects owned outputs with missing derivations") {
    // The proved fixture with its first change output's derivations removed and an external
    // recipient added. Final tweaks/scripts and the old proof remain intact.
    val unindexed = psbt.copy(base64 = fixture("change-commitment-unindexed.psbt"))
    utils.psbtWithChangeProofs(unindexed, keys, state).result
      .shouldBeErrOfType<ChaincodeDelegationError.ChangeCommitmentInvalidOutput>()
  }

  test("the full supported window computes a root and proves change through the native boundary") {
    val fullWindow = ChangeCommitmentWindow(0, ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE, 1)
    val fullRoot = utils.changeCommitmentRoot(keys, fullWindow).result.shouldBeOk()
    utils.psbtWithChangeProofs(psbt, keys, ChangeCommitmentState(fullRoot, fullWindow)).result.shouldBeOk()
  }

  test("Kotlin bounds cannot wrap when narrowed to unsigned FFI values") {
    listOf(
      window.copy(rangeStart = -1),
      window.copy(rangeEnd = Long.MAX_VALUE),
      window.copy(rangeEnd = 7),
      window.copy(rangeEnd = window.rangeStart + ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE + 1),
      window.copy(leafVersion = 257)
    ).forEach {
      utils.changeCommitmentRoot(keys, it).result
        .shouldBeErrOfType<ChaincodeDelegationError.ChangeCommitmentInvalidState>()
    }
    ChangeCommitmentWindow(2_147_483_647, 2_147_483_648, 1).isValid() shouldBe true
  }
})
