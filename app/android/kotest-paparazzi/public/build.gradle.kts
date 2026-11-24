plugins {
  id("build.wallet.android.lib")
  kotlin("android")
}

buildLogic {
  compose {
    composeUi()
  }
}

dependencies {
  api(libs.android.test.paparazzi)
  implementation(libs.jvm.bytebuddy)
  implementation(libs.jvm.bytebuddy.agent)
  api(libs.kmp.test.kotest.framework.engine)
  api(projects.android.uiCorePublic)
}
