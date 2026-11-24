import Shared
import UIKit
import UIKit.UIGestureRecognizerSubclass

// MARK: -

@MainActor
class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?
    private var connectionTask: Task<Void, Never>?

    func scene(
        _ scene: UIScene,
        willConnectTo _: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene,
              let appDelegate = UIApplication.shared.delegate as? AppDelegate
        else {
            return
        }

        connectionTask = Task { [weak self, weak windowScene] in
            guard let self,
                  let windowScene,
                  let appContext = await appDelegate.appContext()
            else {
                return
            }

            guard windowScene.activationState != .unattached else { return }

            let window = UIWindow(windowScene: windowScene)
            let composeAppUIController = appContext.activityComponent.composeAppUIController
            let host = VerticalBarHostController(content: composeAppUIController.viewController)
            composeAppUIController.onVerticalBarChanged = { [weak host] bar in
                MainActor.assumeIsolated { host?.update(bar: bar) }
            }
            host.onAvailabilityChanged = { available in
                composeAppUIController.isVerticalBarAvailable = available
            }
            composeAppUIController.verticalBarTap = { [weak host] in
                MainActor.assumeIsolated { host?.lastTap() }
            }
            composeAppUIController.onVerticalBarScrimChanged = { [weak host] alpha in
                MainActor.assumeIsolated { host?.setScrim(alpha: alpha.doubleValue) }
            }
            window.rootViewController = host
            self.window = window
            appDelegate.scenePresentationContext.attach(window: window)
            window.makeKeyAndVisible()

            connectionOptions.userActivities.forEach { appDelegate.handle($0) }
            connectionOptions.urlContexts.forEach { appDelegate.handle(url: $0.url) }
            if let notificationResponse = connectionOptions.notificationResponse {
                await appContext.notificationManager.didReceive(response: notificationResponse)
            }
        }
    }

    func sceneDidBecomeActive(_: UIScene) {
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        Task {
            guard let appContext = await appDelegate.appContext() else { return }
            appContext.appComponent.appSessionManager.appDidEnterForeground()
            appContext.notificationManager.applicationDidEnterForeground(UIApplication.shared)
        }
    }

    func sceneWillResignActive(_: UIScene) {
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        Task {
            guard let appContext = await appDelegate.appContext() else { return }
            if !appContext.appComponent.biometricPrompter.isPrompting,
               !appContext.activityComponent.nfcTransactor.isTransacting
            {
                appContext.appComponent.appSessionManager.appDidEnterBackground()
            }
        }
    }

    func scene(_ scene: UIScene, continue userActivity: NSUserActivity) {
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        appDelegate.handle(userActivity)
    }

    func scene(_: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        guard let appDelegate = UIApplication.shared.delegate as? AppDelegate else { return }
        URLContexts.forEach { appDelegate.handle(url: $0.url) }
    }

    func sceneDidDisconnect(_: UIScene) {
        connectionTask?.cancel()
        connectionTask = nil

        guard let window,
              let appDelegate = UIApplication.shared.delegate as? AppDelegate
        else {
            return
        }
        appDelegate.scenePresentationContext.detach(window: window)
        self.window = nil
    }
}

// MARK: - Vertical bar

// Kotlin prefixes these with their module name, since the framework doesn't export that module.
typealias VerticalBarSpec = Compose_app_controller_publicVerticalBarSpec
typealias VerticalBarItemSpec = Compose_app_controller_publicVerticalBarItemSpec
typealias VerticalBarMenuSpec = Compose_app_controller_publicVerticalBarMenuSpec
typealias VerticalBarMenuOrigin = Compose_app_controller_publicVerticalBarMenuOrigin
typealias VerticalBarTap = Compose_app_controller_publicVerticalBarTap

/// Hosts the Compose UI. Where the system shows a vertical bar (the side status bar strip on the
/// iPhone Duo, folded or unfolded), shows the controls the current screen publishes there.
///
/// The navigation bar and toolbar are shown only where the system places a vertical bar, and stay
/// put as screens change: showing and hiding them with each screen switched the bar back to
/// horizontal. Everywhere else they stay hidden, so other devices and orientations are unaffected.
///
/// The tabs, the screen's actions and the menu are toolbar items, which the vertical bar anchors at
/// the bottom. The screen's
/// toolbar buttons (such as back, close, help and settings) are navigation bar items, which the
/// vertical bar places at the top. Buttons animate in and out as screens change, such as the tabs
/// giving way to a nested screen's back button.
final class VerticalBarHostController: UINavigationController {
    private var signature: [String] = []
    private var handlers: [String: () -> Void] = [:]
    /// Buttons are kept and updated in place, so selecting a tab only changes its icon and color,
    /// instead of the bar replacing (and animating) every button.
    private var tabButtons: [String: UIBarButtonItem] = [:]
    private var actionButtons: [String: UIBarButtonItem] = [:]
    private var menuButton: UIBarButtonItem?
    private var leadingButton: UIBarButtonItem?
    private var trailingButton: UIBarButtonItem?
    private var layoutKeys: [String] = []
    private var bar: VerticalBarSpec?
    /// The open menu (a `VerticalBarMenuOverlay`), until it has closed.
    private var menuOverlay: UIView?
    /// Whether the menu button is blanked out, keeping its place, while its menu grows out of it.
    private var isMenuButtonBlank = false
    /// Holding the menu button opens its menu, for the finger to slide onto an item. A system bar
    /// button takes no gestures of its own, so this one sits on this view, limited to the button.
    private lazy var menuHold: UILongPressGestureRecognizer = {
        let hold = UILongPressGestureRecognizer(target: self, action: #selector(heldMenu))
        hold.minimumPressDuration = 0.25
        hold.allowableMovement = .greatestFiniteMagnitude
        hold.delegate = menuHoldGate
        return hold
    }()

    private lazy var menuHoldGate = GestureGate { [weak self] gesture in
        guard #available(iOS 26.0, *), let self, let item = menuButton, item.isEnabled,
              let host = gesture.view, let frame = item.frame(in: host),
              !frame.isNull, !frame.isInfinite
        else { return false }
        return frame.contains(gesture.location(in: host))
    }

    private var isLayoutScheduled = false
    /// Called as the system's vertical bar appears and goes away, so screens can move their
    /// controls into it and back.
    var onAvailabilityChanged: ((Bool) -> Void)?

    init(content: UIViewController) {
        super.init(rootViewController: content)
        setNavigationBarHidden(true, animated: false)
        setToolbarHidden(true, animated: false)
        view.addGestureRecognizer(touchRecorder)
        view.addGestureRecognizer(menuHold)
        touchRecorder.onTouch = { [weak self] location in self?.recordTouch(at: location) }
        view.backgroundColor = .black
        let appearance = UINavigationBarAppearance()
        appearance.configureWithTransparentBackground()
        navigationBar.standardAppearance = appearance
        navigationBar.scrollEdgeAppearance = appearance
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(closeMenuAtOnce),
            name: UIApplication.didEnterBackgroundNotification,
            object: nil
        )
        // The menu is laid out for the text size it opened with.
        if #available(iOS 17.0, *) {
            registerForTraitChanges([UITraitPreferredContentSizeCategory.self]) {
                (self: Self, _: UITraitCollection) in
                self.closeMenuAtOnce()
            }
        }
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    // The Compose UI owns these, as it did when it was the root view controller.
    override var childForStatusBarStyle: UIViewController? { topViewController }
    override var childForStatusBarHidden: UIViewController? { topViewController }
    override var childForHomeIndicatorAutoHidden: UIViewController? { topViewController }
    override var childForScreenEdgesDeferringSystemGestures: UIViewController? { topViewController }
    override var supportedInterfaceOrientations: UIInterfaceOrientationMask {
        topViewController?.supportedInterfaceOrientations ?? .portrait
    }

    private var showsBar = false

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        updateBarVisibility()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        cancelBarInsets()
        if scrimView.superview != nil { layOutScrim() }
        // Folding or unfolding moves the button out from under the menu.
        if let menuOverlay, menuOverlay.frame != menuOverlay.superview?.bounds { closeMenuAtOnce() }
    }

    override func viewWillTransition(
        to size: CGSize,
        with coordinator: any UIViewControllerTransitionCoordinator
    ) {
        closeMenuAtOnce()
        super.viewWillTransition(to: size, with: coordinator)
    }


    /// The navigation bar and toolbar are only here to host the vertical bar, but they also add
    /// top and bottom safe area insets to the content. Compose reads the top one as a status bar
    /// above the app, so it stops seeing the side status bar and never publishes items. Cancel
    /// them, so the content's safe area matches the window's as it did when the Compose UI was the
    /// root view controller.
    private func cancelBarInsets() {
        guard let content = topViewController else { return }
        let safe = content.view.safeAreaInsets
        let additional = content.additionalSafeAreaInsets
        let addedTop = safe.top - additional.top - view.safeAreaInsets.top
        let addedBottom = safe.bottom - additional.bottom - view.safeAreaInsets.bottom
        var target = additional
        target.top = isNavigationBarHidden ? 0 : -max(0, addedTop)
        target.bottom = isToolbarHidden ? 0 : -max(0, addedBottom)
        guard target != additional else { return }
        content.additionalSafeAreaInsets = target
    }

    private func updateBarVisibility() {
        var hasVerticalBar = false
        if #available(iOS 27.1, *) {
            hasVerticalBar = traitCollection.verticalBarEdge != .unspecified
        }
        guard hasVerticalBar != showsBar else { return }
        showsBar = hasVerticalBar
        closeMenuAtOnce()
        setNavigationBarHidden(!hasVerticalBar, animated: false)
        setToolbarHidden(!hasVerticalBar, animated: false)
        onAvailabilityChanged?(hasVerticalBar)
    }

    /// Shows the tabs anchored at the bottom of the vertical bar, the screen's actions and then the
    /// menu above them, and the screen's toolbar buttons at the top. Icons and colors come from the
    /// app, so they match its own tab bar and toolbar.
    func update(bar: VerticalBarSpec?) {
        let tabs = bar?.tabs ?? []
        let menuItems = bar?.menu?.items ?? []
        let actions = bar?.actions ?? []
        let top = [bar?.leading, bar?.trailing].compactMap { $0 }
        // Compose republishes on every recomposition; keep the latest callbacks, but only update
        // the bar when what it shows changes.
        handlers = Dictionary(
            (tabs + actions + menuItems + top).map { ($0.key, $0.onClick) },
            uniquingKeysWith: { _, last in last }
        )
        // The open menu follows its items, and closes when they go away, change, or are all
        // disabled, as when a sheet comes up over the screen.
        if #available(iOS 26.0, *), let overlay = menuOverlay as? VerticalBarMenuOverlay,
           !overlay.isClosing, !(bar?.menu.map(overlay.update(spec:)) ?? false)
        {
            overlay.close()
        }
        let newSignature = (top + tabs + actions + menuItems).map(Self.signatureOf)
            + (bar?.menu.map { [Self.signatureOf(menu: $0)] } ?? [])
        guard newSignature != signature else { return }
        signature = newSignature
        self.bar = bar
        scheduleLayout()
    }

    /// Lays the bar out once the current screen switch has settled. The outgoing screen can clear
    /// the bar before the incoming one publishes; laying out each step would animate every button
    /// out and back in.
    private func scheduleLayout() {
        guard !isLayoutScheduled else { return }
        isLayoutScheduled = true
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            isLayoutScheduled = false
            layOutBar()
        }
    }

    /// The bar from the bottom: the tabs, the screen's actions, then the menu button above them. The
    /// toolbar buttons sit at the top.
    private func layOutBar() {
        // The prominent style and badges need iOS 26; the vertical bar itself needs iOS 27.1.
        guard #available(iOS 26.0, *), let content = topViewController else { return }
        let tabs = bar?.tabs ?? []
        let menu = bar?.menu

        let tabItems = tabs.map { tab -> UIBarButtonItem in
            let item = tabButtons[tab.key] ?? makeButton(key: tab.key)
            configure(item, tab: tab)
            return item
        }
        tabButtons = Dictionary(
            zip(tabs.map(\.key), tabItems),
            uniquingKeysWith: { _, last in last }
        )

        let actions = bar?.actions ?? []
        let actionItems = actions.map { action -> UIBarButtonItem in
            let item = actionButtons[action.key] ?? makeButton(key: action.key)
            configure(item, tab: action)
            return item
        }
        actionButtons = Dictionary(
            zip(actions.map(\.key), actionItems),
            uniquingKeysWith: { _, last in last }
        )

        menuButton = menu.map { menu in
            let item = menuButton ?? makeMenuButton()
            configure(item, menu: menu)
            return item
        }

        let hadLeading = leadingButton != nil
        leadingButton = topButton(leadingButton, for: bar?.leading) { $0?.leading }
        if (leadingButton != nil) != hadLeading {
            content.navigationItem.setLeftBarButtonItems(leadingButton.map { [$0] }, animated: true)
        }
        let hadTrailing = trailingButton != nil
        trailingButton = topButton(trailingButton, for: bar?.trailing) { $0?.trailing }
        if (trailingButton != nil) != hadTrailing {
            content.navigationItem.setRightBarButtonItems(
                trailingButton.map { [$0] },
                animated: true
            )
        }

        // Only lay the bar out again when its buttons change, not when they only change state.
        let keys = (menu.map { [$0.key] } ?? []) + actions.map(\.key) + tabs.map(\.key)
        guard keys != layoutKeys else { return }
        layoutKeys = keys
        // Fixed spaces separate each group's background from the next.
        var items: [UIBarButtonItem] = menuButton.map { [$0] } ?? []
        if !actionItems.isEmpty {
            if !items.isEmpty { items.append(.fixedSpace(0)) }
            items += actionItems
        }
        if !tabItems.isEmpty {
            if !items.isEmpty { items.append(.fixedSpace(0)) }
            items += tabItems
        }
        content.setToolbarItems(items, animated: true)
    }

    /// Reuses `existing` for `spec`, so a screen switch that only changes the icon (back to close)
    /// updates it in place. Taps go to whatever item is in `slot` at the time, not the one the
    /// button was made for.
    @available(iOS 26.0, *)
    private func topButton(
        _ existing: UIBarButtonItem?,
        for spec: VerticalBarItemSpec?,
        slot: @escaping (VerticalBarSpec?) -> VerticalBarItemSpec?
    ) -> UIBarButtonItem? {
        spec.map { spec in
            let item = existing ?? makeButton { [weak self] in
                guard let self, let key = slot(bar)?.key else { return }
                handlers[key]?()
            }
            configure(item, tab: spec)
            return item
        }
    }

    private func makeButton(key: String) -> UIBarButtonItem {
        makeButton { [weak self] in self?.handlers[key]?() }
    }

    private func makeButton(onTap: @escaping () -> Void) -> UIBarButtonItem {
        verticalPreferred(UIBarButtonItem(primaryAction: UIAction { _ in onTap() }))
    }

    /// Opens the app's own menu, which grows out of the button. A system bar button, rather than a
    /// custom view, so its glass morphs with the bar's other buttons as screens change them.
    @available(iOS 26.0, *)
    private func makeMenuButton() -> UIBarButtonItem {
        return verticalPreferred(UIBarButtonItem(primaryAction: UIAction { [weak self] _ in
            self?.toggleMenu()
        }))
    }

    private func verticalPreferred(_ item: UIBarButtonItem) -> UIBarButtonItem {
        if #available(iOS 27.1, *) {
            item.axisBehavior = .verticalPreferred
        }
        return item
    }

    /// Like the app's tab bar: the selected tab shows its filled icon in the foreground color, the
    /// others their outlined icons dimmed, and a warning-colored dot marks a badged tab.
    @available(iOS 26.0, *)
    private func configure(_ item: UIBarButtonItem, tab: VerticalBarItemSpec) {
        item.title = tab.title
        item.image = tab.image
        item.tintColor = tab.tint
        item.isEnabled = tab.enabled
        item.accessibilityLabel = tab.title
        item.accessibilityTraits = tab.selected ? [.button, .selected] : .button
        item.badge = tab.badgeColor.map { color in
            var badge = UIBarButtonItem.Badge.indicator()
            badge.backgroundColor = color
            return badge
        }
    }

    /// A button that opens a menu of its actions: prominent, filled like the app's primary button,
    /// or glass like the bar's other buttons. Like the in-app money-movement buttons, unavailable
    /// actions are disabled, and the button too while none are. Partner logos keep their own
    /// colors.
    ///
    /// While its menu is open, it's blank, with no glass, and keeps its place in the bar.
    @available(iOS 26.0, *)
    private func configure(_ item: UIBarButtonItem, menu: VerticalBarMenuSpec) {
        item.title = menu.title
        item.accessibilityLabel = menu.title
        item.isEnabled = menu.items.contains(where: \.enabled)
        if isMenuButtonBlank {
            item.image = UIGraphicsImageRenderer(size: menu.image.size).image { _ in }
            item.style = .plain
            item.hidesSharedBackground = true
            return
        }
        // A prominent button's icon is drawn in its own color, as the menu's starts out.
        item.image = menu.prominent && menu.image.renderingMode != .alwaysOriginal
            ? menu.image.withTintColor(menu.iconColor, renderingMode: .alwaysOriginal)
            : menu.image
        item.style = menu.prominent ? .prominent : .plain
        item.tintColor = menu.tint
        item.hidesSharedBackground = false
    }

    /// Where the bar draws the image of the button at `frame`, in `host`: its image view's, which can
    /// sit off the button's center or draw the image at another size than its own, so the icons
    /// flying out of it start exactly over it.
    private func drawnImageFrame(in frame: CGRect, host: UIView) -> CGRect? {
        func imageViews(in view: UIView) -> [UIImageView] {
            view.subviews.flatMap { subview -> [UIImageView] in
                if let imageView = subview as? UIImageView, imageView.image != nil, !imageView.isHidden {
                    return [imageView]
                }
                return imageViews(in: subview)
            }
        }
        let center = CGPoint(x: frame.midX, y: frame.midY)
        let imageView = imageViews(in: view)
            .map { ($0, $0.convert($0.bounds, to: host)) }
            .filter { frame.contains(CGPoint(x: $0.1.midX, y: $0.1.midY)) }
            .min { hypot($0.1.midX - center.x, $0.1.midY - center.y) < hypot($1.1.midX - center.x, $1.1.midY - center.y) }
        guard let (imageView, viewFrame) = imageView, let image = imageView.image,
              image.size.width > 0, image.size.height > 0
        else { return nil }
        // Fitted into its view, unless the view only centers it.
        let fits = [.scaleAspectFit, .scaleToFill, .scaleAspectFill].contains(imageView.contentMode)
        let scale = fits
            ? min(viewFrame.width / image.size.width, viewFrame.height / image.size.height)
            : viewFrame.width / imageView.bounds.width
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        return CGRect(
            x: viewFrame.midX - size.width / 2,
            y: viewFrame.midY - size.height / 2,
            width: size.width,
            height: size.height
        )
    }

    /// The circle of glass the bar draws behind the button in `frame`, wider than the button's own
    /// frame: as it shows now, swelling with a press, and its size at rest. The square view centered
    /// on the button, a little larger than it, that's the smallest such.
    private func glassFrames(around frame: CGRect, host: UIView) -> (now: CGRect, rest: CGSize)? {
        func views(in view: UIView) -> [UIView] {
            view.subviews.flatMap { [$0] + views(in: $0) }
        }
        let center = CGPoint(x: frame.midX, y: frame.midY)
        let side = min(frame.width, frame.height)
        func isGlass(_ rect: CGRect) -> Bool {
            let centered = abs(rect.midX - center.x) < 1.5 && abs(rect.midY - center.y) < 1.5
            let square = abs(rect.width - rect.height) < 1
            return centered && square && rect.width > side + 1 && rect.width < side * 1.6
        }
        var glass: (UIView, CGRect)?
        for candidate in views(in: view) where !candidate.isHidden && candidate.alpha > 0 {
            let rect = candidate.convert(candidate.bounds, to: host)
            if isGlass(rect), rect.width < (glass?.1.width ?? .infinity) { glass = (candidate, rect) }
        }
        guard let (glassView, now) = glass else { return nil }
        // Its bounds don't swell with the press, which scales it.
        let scale = host.convert(CGRect(x: 0, y: 0, width: 1, height: 1), from: glassView.superview).width
        return (now, CGSize(width: glassView.bounds.width * scale, height: glassView.bounds.height * scale))
    }

    /// Blanks the menu button while its menu is open, or brings it back.
    @available(iOS 26.0, *)
    private func setMenuButtonBlank(_ blank: Bool) {
        isMenuButtonBlank = blank
        if let item = menuButton, let menu = bar?.menu { configure(item, menu: menu) }
    }

    // MARK: Menu

    @available(iOS 26.0, *)
    private func toggleMenu() {
        if let overlay = menuOverlay as? VerticalBarMenuOverlay, !overlay.isClosing {
            overlay.close()
            return
        }
        // In the window, above the whole bar: the bar's top buttons draw over anything in this
        // view, even its topmost subview.
        let host: UIView = view.window ?? view
        guard let menu = bar?.menu, menu.items.contains(where: \.enabled),
              let frame = menuButton?.frame(in: host)
        else { return }
        // One still closing goes at once, so a quick second tap opens it again.
        (menuOverlay as? VerticalBarMenuOverlay)?.close(animated: false)

        // The button's glass is a circle a little wider than the button's own frame. A tap catches
        // it swelling with its press, its image with it, so the menu grows out of it as it looks
        // now, and closes into it as it rests, its image at its own size.
        let imageSize = menu.image.size
        let center = CGPoint(x: frame.midX, y: frame.midY)
        let glass = glassFrames(around: frame, host: host)
        let side = glass.map { min($0.now.width, $0.now.height) } ?? min(frame.width, frame.height)
        let drawn = drawnImageFrame(in: frame, host: host)
            ?? CGRect(origin: .zero, size: imageSize).centered(at: center)
        let pressed = drawn.width / max(imageSize.width, 1)
        let restSide = glass.map { min($0.rest.width, $0.rest.height) } ?? side / max(pressed, 0.01)
        let overlay = VerticalBarMenuOverlay(
            spec: menu,
            button: CGRect(origin: .zero, size: CGSize(width: side, height: side)).centered(at: center),
            buttonImage: drawn,
            restButton: CGRect(origin: .zero, size: CGSize(width: restSide, height: restSide))
                .centered(at: center),
            restButtonImage: CGRect(origin: .zero, size: imageSize)
                .centered(at: CGPoint(x: drawn.midX, y: drawn.midY)),
            bounds: host.bounds
        )
        // The window doesn't take the app's Light or Dark setting, which is set on this controller.
        overlay.overrideUserInterfaceStyle = traitCollection.userInterfaceStyle
        overlay.onSelect = { [weak self] key in self?.handlers[key]?() }
        overlay.onClosed = { [weak self, weak overlay] in
            overlay?.removeFromSuperview()
            guard let self else { return }
            if menuOverlay === overlay {
                menuOverlay = nil
                setMenuButtonBlank(false)
            }
            UIAccessibility.post(notification: .screenChanged, argument: menuButton)
        }
        host.addSubview(overlay)
        menuOverlay = overlay
        // The menu takes the button's place as it grows out of it, once it shows over it. With
        // Reduce Motion it fades in over the button instead.
        if !UIAccessibility.isReduceMotionEnabled {
            overlay.onShown = { [weak self, weak overlay] in
                guard let self, let overlay, menuOverlay === overlay, !overlay.isClosing else { return }
                setMenuButtonBlank(true)
            }
        }
        overlay.open()
    }

    /// Holding the button opens the menu, and the finger can slide onto an item and lift to pick
    /// it.
    @objc private func heldMenu(_ gesture: UILongPressGestureRecognizer) {
        guard #available(iOS 26.0, *) else { return }
        if gesture.state == .began,
           (menuOverlay as? VerticalBarMenuOverlay)?.isClosing ?? true
        {
            toggleMenu()
        }
        guard let overlay = menuOverlay as? VerticalBarMenuOverlay else { return }
        let point = gesture.location(in: overlay)
        switch gesture.state {
        case .began, .changed: overlay.track(point)
        case .ended: overlay.release(at: point)
        default: overlay.release(at: nil)
        }
    }

    @objc private func closeMenuAtOnce() {
        guard #available(iOS 26.0, *) else { return }
        (menuOverlay as? VerticalBarMenuOverlay)?.close(animated: false)
    }

    // MARK: Taps and scrim

    /// Records where each touch lands, without taking part in it, so a screen can animate out of
    /// the exact spot the user tapped a bar button.
    private let touchRecorder = TouchLocationRecognizer()

    /// The last touch on one of the bar's top buttons, in the Compose UI's view, caught as it lands:
    /// by the time a screen asks, tapping the button may already have swapped it. Cleared by a
    /// touch anywhere else.
    private var lastButtonTouch: (tap: VerticalBarTap, time: Date)?

    /// Where the user just tapped one of the bar's top buttons, and that button, in the Compose UI's
    /// view. When the last touch wasn't on one, such as when a screen closes by a swipe, the center
    /// of the leading button (or the trailing one when there's no leading), where a screen closes into.
    func lastTap() -> VerticalBarTap? {
        if let touch = lastButtonTouch, Date().timeIntervalSince(touch.time) < Self.tapLifetime {
            return touch.tap
        }
        return topButtonFrames().last.map { button in
            Self.tap(at: CGPoint(x: button.midX, y: button.midY), on: button)
        }
    }

    private func recordTouch(at location: CGPoint) {
        guard let content = topViewController else { return }
        let point = view.convert(location, to: content.view)
        lastButtonTouch = topButtonFrames()
            .first { $0.insetBy(dx: -8, dy: -8).contains(point) }
            .map { button in (Self.tap(at: point, on: button), Date()) }
    }

    private static func tap(at point: CGPoint, on button: CGRect) -> VerticalBarTap {
        VerticalBarTap(
            x: point.x,
            y: point.y,
            buttonX: button.midX,
            buttonY: button.midY,
            buttonSize: min(button.width, button.height)
        )
    }

    /// The trailing then leading top buttons' frames in the Compose UI's view.
    private func topButtonFrames() -> [CGRect] {
        guard #available(iOS 17.0, *), let content = topViewController else { return [] }
        return [trailingButton, leadingButton].compactMap { button -> CGRect? in
            guard let frame = button?.frame(in: content.view),
                  !frame.isNull, !frame.isInfinite, !frame.isEmpty
            else { return nil }
            return frame
        }
    }

    private static let tapLifetime: TimeInterval = 1.5

    /// Dims the bar like the scrim over the app below it, as Send's QR scanner does. Compose's scrim
    /// stops at the app's safe area, so this covers the strip beside it, above the app but below
    /// the bar's own buttons, which stay clear.
    private let scrimView: UIView = {
        let view = UIView()
        view.backgroundColor = .black
        view.isUserInteractionEnabled = false
        view.alpha = 0
        return view
    }()

    func setScrim(alpha: Double) {
        guard alpha > 0, let content = topViewController else {
            scrimView.removeFromSuperview()
            scrimView.alpha = 0
            return
        }
        // Just above the subview holding the app, so below the bar, which UIKit lays out above it.
        guard let appContainer = view.subviews.first(where: { content.view.isDescendant(of: $0) })
        else { return }
        if scrimView.superview !== view || view.subviews.firstIndex(of: scrimView)
            != view.subviews.firstIndex(of: appContainer).map({ $0 + 1 })
        {
            view.insertSubview(scrimView, aboveSubview: appContainer)
        }
        scrimView.alpha = alpha
        layOutScrim()
    }

    /// Over the strip beside the app's safe area.
    private func layOutScrim() {
        guard let content = topViewController else { return }
        let insets = content.view.safeAreaInsets
        let bounds = view.bounds
        if insets.right > insets.left {
            scrimView.frame = CGRect(
                x: bounds.maxX - insets.right, y: 0, width: insets.right, height: bounds.height
            )
        } else {
            scrimView.frame = CGRect(x: 0, y: 0, width: insets.left, height: bounds.height)
        }
    }

    private static func signatureOf(_ item: VerticalBarItemSpec) -> String {
        "\(item.key)|\(item.selected)|\(item.enabled)|\(ObjectIdentifier(item.image))|"
            + "\(item.tint)|\(item.badgeColor.map { "\($0)" } ?? "-")"
    }

    private static func signatureOf(menu: VerticalBarMenuSpec) -> String {
        "\(menu.key)|\(ObjectIdentifier(menu.image))|\(menu.tint)|\(menu.prominent)"
    }
}

/// Notes where each touch begins, then fails, so it never delays or cancels the touch for the views
/// and gestures that handle it.
private final class TouchLocationRecognizer: UIGestureRecognizer {
    var onTouch: ((CGPoint) -> Void)?

    init() {
        super.init(target: nil, action: nil)
        cancelsTouchesInView = false
        delaysTouchesBegan = false
        delaysTouchesEnded = false
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
        if let touch = touches.first, let view {
            onTouch?(touch.location(in: view))
        }
        state = .failed
    }

    override func canPrevent(_: UIGestureRecognizer) -> Bool { false }
    override func canBePrevented(by _: UIGestureRecognizer) -> Bool { false }
}

/// Lets a gesture begin only where `shouldBegin` says.
private final class GestureGate: NSObject, UIGestureRecognizerDelegate {
    private let shouldBegin: (UIGestureRecognizer) -> Bool

    init(_ shouldBegin: @escaping (UIGestureRecognizer) -> Bool) {
        self.shouldBegin = shouldBegin
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        shouldBegin(gestureRecognizer)
    }

    /// Alongside the bar button's own handling, which would otherwise keep it from starting.
    func gestureRecognizer(
        _: UIGestureRecognizer,
        shouldRecognizeSimultaneouslyWith _: UIGestureRecognizer
    ) -> Bool {
        true
    }
}

private extension CGRect {
    /// This rectangle's size, centered on `point`.
    func centered(at point: CGPoint) -> CGRect {
        CGRect(x: point.x - width / 2, y: point.y - height / 2, width: width, height: height)
    }
}
