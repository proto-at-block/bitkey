package build.wallet.bitcoin.sync

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import build.wallet.bitcoin.sync.ElectrumServerSetting.UserDefined
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

data class ElectrumServerSettingProviderMock(
  val turbine: (name: String) -> Turbine<Any>,
  val initialSetting: ElectrumServerSetting = DefaultServerSettingMock,
) : ElectrumServerSettingProvider {
  val electrumServerSetting = MutableStateFlow(initialSetting)

  override fun get(): Flow<ElectrumServerSetting> = electrumServerSetting

  val setCalls = turbine("set electrum server pref calls")

  /**
   * When set, [setUserDefinedServer] returns this error and leaves the setting unchanged.
   */
  var setUserDefinedServerError: Error? = null

  override suspend fun setUserDefinedServer(server: ElectrumServer): Result<Unit, Error> {
    setCalls += server
    setUserDefinedServerError?.let { return Err(it) }
    electrumServerSetting.value = UserDefined(server)
    return Ok(Unit)
  }

  val clearCalls = turbine("clear electrum server pref calls")

  fun reset() {
    electrumServerSetting.value = initialSetting
    setUserDefinedServerError = null
  }
}
