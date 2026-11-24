package build.wallet.kotest.paparazzi

import net.bytebuddy.agent.builder.AgentBuilder
import net.bytebuddy.asm.Advice
import net.bytebuddy.matcher.ElementMatchers.named

/**
 * Adds every layoutlib window in touch mode, as on a phone.
 *
 * Since Paparazzi 2.0.0-alpha05.1, dialogs and sheets are real windows with their own
 * `ViewRootImpl`, which reads touch mode from the result of `IWindowSession.addToDisplayAsUser`.
 * Layoutlib's `BridgeWindowSession` never sets `ADD_FLAG_IN_TOUCH_MODE`, so those windows start in
 * keyboard mode. The first traversal then gives focus to the window's first focusable, and
 * Compose draws its focus highlight: a grey box behind Material3's clickable sheet drag handle.
 */
internal object LayoutlibTouchMode {
  private const val BRIDGE_WINDOW_SESSION = "com.android.layoutlib.bridge.impl.BridgeWindowSession"

  private val installed by lazy {
    // `ByteBuddyAgent.install()` returns a `java.lang.instrument.Instrumentation`, which this
    // module can't reference: it compiles against `android.jar`.
    Class.forName("net.bytebuddy.agent.ByteBuddyAgent").getMethod("install").invoke(null)
    AgentBuilder.Default()
      .disableClassFormatChanges()
      // Retransform in case a previous spec in this JVM already loaded the class.
      .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
      .type(named(BRIDGE_WINDOW_SESSION))
      .transform { builder, _, _, _, _ ->
        builder.visit(
          Advice.withCustomMapping()
            .with(Advice.AssignReturned.Factory())
            .to(AddInTouchMode::class.java)
            .on(named("addToDisplayAsUser"))
        )
      }
      .installOnByteBuddyAgent()
  }

  fun install() {
    installed
  }

  object AddInTouchMode {
    /** `WindowManagerGlobal.ADD_FLAG_IN_TOUCH_MODE`. */
    private const val ADD_FLAG_IN_TOUCH_MODE = 0x1

    @JvmStatic
    @Advice.OnMethodExit
    @Advice.AssignReturned.ToReturned
    fun onExit(
      @Advice.Return result: Int,
    ): Int = result or ADD_FLAG_IN_TOUCH_MODE
  }
}
