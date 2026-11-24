import build.wallet.gradle.logic.extensions.allTargets
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
  id("build.wallet.kmp")
  id("build.wallet.di")
}

kotlin {
  allTargets()

  sourceSets {
    commonMain {
      dependencies {
        implementation(projects.libs.stdlibPublic)
        implementation(projects.libs.chaincodeDelegationPublic)
        implementation(projects.libs.loggingPublic)
        implementation(projects.domain.walletPublic)
      }
    }

    jvmMain {
      dependencies {
        implementation(projects.rust.coreFfi)
        implementation(projects.domain.walletImpl)
      }
    }

    androidMain {
      dependencies {
        implementation(projects.rust.coreFfi)
        implementation(projects.domain.walletImpl)
      }
    }

    commonTest {
      dependencies {
        implementation(projects.libs.testingPublic)
        implementation(projects.libs.chaincodeDelegationFake)
        implementation(projects.domain.walletFake)
        implementation(projects.domain.bitkeyPrimitivesFake)
      }
    }
  }
}

// Read the canonical limit used by W3; never maintain a copied test fixture.
tasks.named<ProcessResources>("jvmTestProcessResources") {
  from(rootProject.file("../core/crypto/change_commitment_limits.json"))
}
