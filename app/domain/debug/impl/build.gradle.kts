import build.wallet.gradle.logic.extensions.allTargets
import build.wallet.gradle.logic.extensions.commonIntegrationTest
import build.wallet.gradle.logic.extensions.invoke

plugins {
  id("build.wallet.kmp")
  id("build.wallet.di")
}

kotlin {
  allTargets()

  sourceSets {
    commonMain {
      dependencies {
        implementation(projects.libs.chaincodeDelegationPublic)
        implementation(projects.domain.databasePublic)
        implementation(projects.domain.hardwarePublic)
        implementation(projects.domain.inAppSecurityPublic)
        implementation(projects.domain.inheritancePublic)
        implementation(projects.domain.metricsPublic)
        implementation(projects.domain.relationshipsPublic)
        implementation(projects.domain.notificationsPublic)
        implementation(projects.domain.walletPublic)
        implementation(projects.libs.platformPublic)
        implementation(projects.domain.securityCenterPublic)
        implementation(projects.domain.walletmigrationPublic)
        implementation(projects.shared.priceChartPublic)
      }
    }

    iosMain {
      dependencies {
        implementation(projects.domain.featureFlagPublic)
      }
    }

    commonTest {
      dependencies {
        implementation(projects.libs.chaincodeDelegationFake)
        implementation(projects.domain.accountFake)
        implementation(projects.domain.authFake)
        implementation(projects.domain.availabilityFake)
        implementation(projects.domain.cloudBackupFake)
        implementation(projects.libs.cloudStoreFake)
        implementation(projects.domain.debugFake)
        implementation(projects.domain.hardwareFake)
        implementation(projects.domain.inAppSecurityFake)
        implementation(projects.domain.inheritanceFake)
        implementation(projects.domain.metricsFake)
        implementation(projects.domain.mobilePayFake)
        implementation(projects.libs.moneyFake)
        implementation(projects.domain.notificationsFake)
        implementation(projects.domain.onboardingFake)
        implementation(projects.domain.recoveryFake)
        implementation(projects.domain.walletFake)
        implementation(projects.domain.relationshipsFake)
        implementation(projects.libs.sqldelightTesting)
        implementation(projects.libs.testingPublic)
        implementation(projects.domain.securityCenterFake)
        implementation(projects.domain.coachmarkFake)
        implementation(projects.domain.walletmigrationFake)
        implementation(projects.domain.featureFlagFake)
        implementation(projects.shared.priceChartFake)
      }
    }

    commonIntegrationTest {
      dependencies {
        implementation(projects.shared.integrationTestingPublic)
        implementation(projects.libs.stateMachineTesting)
        implementation(projects.ui.featuresTesting)
        implementation(projects.libs.testingPublic)
      }
    }
  }
}
