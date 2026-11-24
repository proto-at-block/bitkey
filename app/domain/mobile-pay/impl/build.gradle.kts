import build.wallet.gradle.logic.extensions.allTargets
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
  id("build.wallet.kmp")
  id("build.wallet.di")
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  allTargets()

  sourceSets {
    commonMain {
      dependencies {
        implementation(libs.kmp.kotlin.datetime)
        implementation(libs.kmp.okio)
        implementation(projects.domain.accountPublic)
        implementation(projects.domain.authPublic)
        implementation(projects.libs.encryptionPublic)
        implementation(projects.domain.privilegedActionsPublic)
        implementation(projects.rust.actionProofFfi)
        implementation(projects.domain.debugPublic)
        implementation(projects.libs.moneyPublic)
        implementation(projects.libs.ktorClientPublic)
        implementation(projects.domain.databasePublic)
        implementation(projects.domain.walletPublic)
        implementation(projects.libs.chaincodeDelegationPublic)
      }
    }

    val jvmIntegrationTest by getting {
      dependencies {
        implementation(projects.domain.accountFake)
        implementation(projects.domain.authFake)
        implementation(projects.domain.authImpl)
        implementation(projects.domain.bitkeyPrimitivesFake)
        implementation(projects.domain.f8eClientFake)
        implementation(projects.domain.featureFlagFake)
        implementation(projects.domain.privilegedActionsImpl)
        implementation(projects.domain.walletFake)
        implementation(projects.libs.chaincodeDelegationImpl)
        implementation(projects.libs.encryptionImpl)
        implementation(projects.libs.testingPublic)
        implementation(projects.libs.timeFake)
      }
    }

    commonTest {
      dependencies {
        implementation(projects.domain.accountFake)
        implementation(projects.domain.authFake)
        implementation(projects.libs.encryptionFake)
        implementation(projects.domain.privilegedActionsFake)
        implementation(projects.domain.hardwareFake)
        implementation(projects.domain.analyticsFake)
        implementation(projects.domain.debugFake)
        implementation(projects.domain.featureFlagFake)
        implementation(projects.domain.f8eClientFake)
        implementation(projects.domain.mobilePayFake)
        implementation(projects.domain.txVerificationFake)
        implementation(projects.domain.walletFake)
        implementation(projects.libs.moneyFake)
        implementation(projects.libs.sqldelightTesting)
        implementation(projects.libs.timeFake)
        implementation(projects.libs.testingPublic)
        implementation(projects.libs.chaincodeDelegationFake)
      }
    }
  }
}

// Share the byte-for-byte native conformance vectors with the component tests.
tasks.named<ProcessResources>("jvmIntegrationTestProcessResources") {
  from(rootProject.file("libs/chaincode-delegation/impl/src/jvmTest/resources"))
}
