package build.wallet.account.analytics

import app.cash.turbine.test
import build.wallet.account.AccountServiceImpl
import build.wallet.account.AccountStatus
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.LiteAccountMock
import build.wallet.chaincode.delegation.ChangeCommitmentServiceFake
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class AccountServiceImplTests : FunSpec({
  val accountDao = AccountDaoFake()
  val changeCommitmentService = ChangeCommitmentServiceFake()
  val service = AccountServiceImpl(
    accountDao = accountDao,
    changeCommitmentService = changeCommitmentService
  )

  beforeTest {
    accountDao.clear()
    changeCommitmentService.reset()
  }

  test("clearing account data discards the commitment tree") {
    accountDao.setActiveAccount(FullAccountMock)
    service.clear().shouldBe(Ok(Unit))
    changeCommitmentService.cacheClearCount shouldBe 1
  }

  test("replacing the active account discards the commitment tree") {
    accountDao.setActiveAccount(FullAccountMock)
    service.setActiveAccount(LiteAccountMock).shouldBe(Ok(Unit))
    changeCommitmentService.cacheClearCount shouldBe 1
  }

  test("beginning onboarding discards the previous account commitment tree") {
    service.saveAccountAndBeginOnboarding(FullAccountMock).shouldBe(Ok(Unit))
    changeCommitmentService.cacheClearCount shouldBe 1
  }

  test("receive LiteAccountUpgradingToFullAccount status") {
    accountDao.setActiveAccount(LiteAccountMock)
    accountDao.saveAccountAndBeginOnboarding(FullAccountMock)

    service.accountStatus().test {
      awaitItem().shouldBe(
        Ok(
          AccountStatus.LiteAccountUpgradingToFullAccount(
            liteAccount = LiteAccountMock,
            onboardingAccount = FullAccountMock
          )
        )
      )
    }
  }
})
