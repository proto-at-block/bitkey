package build.wallet.bitcoin.bdk

class ElectrumConnectionsDisabledException :
  Exception("Electrum connections are disabled in the debug menu")
