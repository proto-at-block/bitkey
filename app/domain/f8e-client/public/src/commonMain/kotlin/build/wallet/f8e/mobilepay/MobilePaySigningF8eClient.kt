package build.wallet.f8e.mobilepay

import bitkey.verification.TxVerificationApproval
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.f8e.F8eEnvironment
import com.github.michaelbull.result.Result

/**
 * F8e service used to sign Bitcoin transactions with the f8e keyset. Meant to be used in
 * conjunction with signing psbt with the app keyset without the need for hardware - hence the
 * name "mobile pay".
 */
interface MobilePaySigningF8eClient {
  /**
   * Sends partially signed Bitcoin transaction (PSBT) to the server for signing with the keyset of the given ID,
   * and returns signed copy of the transaction.
   * Commitment policy rejections return [MobilePayChangeCommitmentError] without automatic retries.
   *
   * @param fullAccountId The ID of the account building the transaction.
   * @param keysetId The server id of the keyset you wish to sign with.
   * @param psbt The half signed transaction to be signed by the server key before becoming a valid transaction.
   * @param grant If verification was completed for this transaction, the resulting grant can be passed to sign the transaction.
   */
  suspend fun signWithSpecificKeyset(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbt: Psbt,
    grant: TxVerificationApproval? = null,
  ): Result<Psbt, Error>

  /**
   * Sends one page of app-signed sweep PSBTs, all spending from the keyset with [keysetId], to be
   * co-signed by the server. Returns one [SignTransactionsResult] per PSBT, in [psbts] order.
   *
   * A page holds 1 to [MAX_SIGN_TRANSACTIONS_PAGE_SIZE] PSBTs. When the server has no batch
   * route, or has it switched off, each PSBT goes to [signWithSpecificKeyset] instead, with the
   * same results.
   *
   * Fails the whole page, with no signatures, with [ActiveKeysetChangedError] when the account's
   * active keyset changed while the page was signed, and with [HardwareVerificationRequiredError]
   * while a hardware serial check is pending.
   */
  suspend fun signTransactions(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbts: List<Psbt>,
  ): Result<List<SignTransactionsResult>, Error>

  companion object {
    /** The most PSBTs one page of [signTransactions] may hold. */
    const val MAX_SIGN_TRANSACTIONS_PAGE_SIZE = 50
  }
}

/** What the server did with one PSBT of a [MobilePaySigningF8eClient.signTransactions] page. */
sealed interface SignTransactionsResult {
  /**
   * Co-signed. Sending the same PSBT again returns the same signature, so a PSBT whose broadcast
   * fails needs a new PSBT built from the current coins.
   */
  data class Signed(
    val txid: String,
    val psbt: Psbt,
  ) : SignTransactionsResult

  /** Will never be signed as sent, for the reason in [code]. Don't send it again. */
  data class Rejected(
    val code: String,
  ) : SignTransactionsResult

  /** Not signed, and safe to send again. */
  data object NotProcessed : SignTransactionsResult
}

/**
 * The account's active keyset changed while a sweep was signed, so the server returned no
 * signature. The sweep needs planning again for the new destination.
 */
data object ActiveKeysetChangedError : Error("The active keyset changed while the sweep was signed")
