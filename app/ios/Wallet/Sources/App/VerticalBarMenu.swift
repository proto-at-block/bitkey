import Shared
import UIKit

// MARK: - Menu

/// The vertical bar's menu: Liquid Glass that grows out of the menu button, with the app's own
/// type and colors. Folded, it lists its items; unfolded, it lays them out in a row, as the app's
/// own money-movement and partner buttons are.
///
/// As it opens, the items the button's image holds fly out of it into their places (the halves of
/// Money Home's up/down arrows, or Receive's stacked partner logos), and the others appear. Each
/// icon's circle grows in behind it as it flies, and everything that flies stays inside the
/// glass. Closing plays it back. With Reduce Motion, it fades in place.
///
/// Covers the whole window, above the bar, so a tap anywhere outside it closes it, without reaching
/// what's under it.
@available(iOS 26.0, *)
final class VerticalBarMenuOverlay: UIView {
    /// Called with the key of the item the user picked, once the menu has gone.
    var onSelect: ((String) -> Void)?
    /// The item the user picked, which opens as soon as the menu goes.
    private var selection: String?
    /// Called once the menu has closed, to bring the button back and remove the menu.
    var onClosed: (() -> Void)?
    /// Once the menu shows over its button, opening: the button can go blank under it then, without
    /// a frame where neither shows.
    var onShown: (() -> Void)?

    private(set) var spec: VerticalBarMenuSpec
    /// The button and where it draws its image, as the menu opens: swollen, if it's still showing
    /// its press, as it was a moment ago.
    private let button: CGRect
    private var buttonImage: CGRect
    /// The same, at rest, where the menu closes back into.
    private let restButton: CGRect
    private let restButtonImage: CGRect
    private let reduceMotion = UIAccessibility.isReduceMotionEnabled

    private let backdrop = UIControl()
    private let glass = UIVisualEffectView()
    /// Clips everything on the glass to its shape.
    private let clip = UIView()
    /// A prominent button's fill, fading into the glass as it grows.
    private let fill = UIView()
    private let header = UILabel()
    /// Holds the rows, and scrolls them when they don't all fit on screen.
    private let list = MenuList()
    private var rows: [Row] = []
    private var layout = Layout()

    private var link: CADisplayLink?
    private var phase = Phase.closed
    private var phaseStart: CFTimeInterval = 0
    /// Frames drawn since the menu started opening.
    private var framesShown = 0

    private enum Phase {
        case closed, opening, open, closing
    }

    init(
        spec: VerticalBarMenuSpec,
        button: CGRect,
        buttonImage: CGRect,
        restButton: CGRect,
        restButtonImage: CGRect,
        bounds: CGRect
    ) {
        self.spec = spec
        self.button = button
        self.buttonImage = buttonImage
        self.restButton = restButton
        self.restButtonImage = restButtonImage
        super.init(frame: bounds)

        accessibilityViewIsModal = true
        backdrop.frame = bounds
        backdrop.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        backdrop.addAction(UIAction { [weak self] _ in self?.close() }, for: .touchUpInside)
        backdrop.isAccessibilityElement = true
        backdrop.accessibilityLabel = "Close menu"
        backdrop.accessibilityTraits = .button
        addSubview(backdrop)

        glass.effect = nil
        glass.isUserInteractionEnabled = false
        addSubview(glass)

        clip.clipsToBounds = true
        clip.layer.cornerCurve = .continuous
        addSubview(clip)

        fill.backgroundColor = spec.tint
        fill.isUserInteractionEnabled = false
        fill.isHidden = !spec.prominent
        clip.addSubview(fill)

        list.contentInsetAdjustmentBehavior = .never
        list.clipsToBounds = false
        list.isScrollEnabled = false
        clip.addSubview(list)

        header.text = spec.title.uppercased()
        header.textColor = spec.headerColor
        header.accessibilityTraits = .header
        header.accessibilityLabel = spec.title
        clip.addSubview(header)

        rows = spec.items.map { item in
            let row = Row(item: item, spec: spec, origin: spec.origins[item.key])
            row.control.addAction(UIAction { [weak self] _ in
                self?.select(item.key)
            }, for: .touchUpInside)
            list.addSubview(row.circle)
            list.addSubview(row.label)
            list.addSubview(row.control)
            return row
        }
        // Icons fly over the circles and labels, stacked partner logos in their order on the
        // button, the front one on top.
        let backToFront = rows.sorted { a, b in
            (a.origin?.order ?? Int32.max) > (b.origin?.order ?? Int32.max)
        }
        for row in backToFront {
            list.addSubview(row.icon)
            if let half = row.half { list.addSubview(half) }
        }
        accessibilityElements = ([header] as [UIView]) + rows.map(\.control) + [backdrop]
    }

    @available(*, unavailable)
    required init?(coder _: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    var isClosing: Bool { phase == .closing || phase == .closed }

    // MARK: Opening and closing

    func open() {
        layout = Layout(
            spec: spec,
            rows: rows,
            header: header,
            button: button,
            buttonImage: buttonImage,
            bounds: bounds,
            traits: traitCollection
        )
        for row in rows {
            row.applyLayout(layout)
        }
        list.contentOffset = .zero
        list.contentSize = CGSize(width: layout.list.width, height: layout.listContentHeight)
        list.clipsToBounds = layout.overflows
        list.isScrollEnabled = layout.overflows
        list.alwaysBounceVertical = layout.overflows
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        if reduceMotion {
            fadeIn()
        } else {
            start(.opening)
        }
    }

    /// Closes the menu, playing its opening back, or at once.
    func close(animated: Bool = true) {
        guard phase != .closing, phase != .closed else {
            if !animated { finishClosing() }
            return
        }
        guard animated else {
            finishClosing()
            return
        }
        list.isScrollEnabled = false
        if reduceMotion {
            fadeOut()
        } else {
            // Into the button as it is by now, its press long over.
            buttonImage = restButtonImage
            layout.aim(at: restButton, image: restButtonImage, spec: spec, rows: rows)
            start(.closing)
        }
    }

    /// Takes the latest items: their state, such as whether they're enabled, as a sheet comes up
    /// over the screen. Returns false when the menu no longer matches them, and should close: its
    /// items, or how it looks, such as partner logos that finished loading or a new theme.
    func update(spec newSpec: VerticalBarMenuSpec) -> Bool {
        guard newSpec.key == spec.key,
              newSpec.looksLike(spec),
              newSpec.items.contains(where: \.enabled)
        else { return false }
        spec = newSpec
        for (row, item) in zip(rows, newSpec.items) {
            row.update(item: item)
        }
        if phase == .open { render(at: 0) }
        return true
    }

    private func select(_ key: String) {
        guard phase == .open || phase == .opening,
              spec.items.first(where: { $0.key == key })?.enabled == true
        else { return }
        // The picked screen or sheet takes over at once, rather than waiting on the menu.
        selection = key
        close(animated: false)
    }

    // MARK: Press and slide

    private var tracked: Row?
    /// Whether the held finger has left the button, so lifting it picks the item beneath. Until
    /// then, lifting leaves the menu open, as the button sits over the list's last row.
    private var holdArmed = false
    private let selectionFeedback = UISelectionFeedbackGenerator()

    /// Highlights the item under a finger that pressed the button and slid onto the menu, with a
    /// tick as it moves from one to the next, as the system's menus do.
    func track(_ point: CGPoint) {
        if !holdArmed {
            guard !button.contains(point) else { return }
            holdArmed = true
        }
        let row = enabledRow(at: point)
        guard row !== tracked else { return }
        tracked?.control.isHighlighted = false
        row?.control.isHighlighted = true
        tracked = row
        if row != nil { selectionFeedback.selectionChanged() }
    }

    /// Picks the item under the finger as it lifts. Lifting anywhere else leaves the menu open.
    func release(at point: CGPoint?) {
        tracked?.control.isHighlighted = false
        tracked = nil
        let armed = holdArmed
        holdArmed = false
        guard armed, let point, let row = enabledRow(at: point) else { return }
        select(row.item.key)
    }

    private func enabledRow(at point: CGPoint) -> Row? {
        guard !isClosing, layout.list.contains(point) else { return nil }
        let content = CGPoint(x: point.x, y: point.y + scroll)
        return zip(rows, layout.items).first { row, item in
            row.item.enabled && item.cell.contains(content)
        }?.0
    }

    override func accessibilityPerformEscape() -> Bool {
        close()
        return true
    }

    private func start(_ newPhase: Phase) {
        phaseStart = CACurrentMediaTime()
        phase = newPhase
        framesShown = 0
        if link == nil {
            let link = CADisplayLink(target: self, selector: #selector(step))
            link.add(to: .main, forMode: .common)
            self.link = link
        }
        step()
    }

    @objc private func step() {
        let elapsed = (CACurrentMediaTime() - phaseStart) * 1000
        render(at: elapsed)
        // The first frame is drawn by the time the display link next fires, and on screen by the
        // one after.
        if phase == .opening {
            framesShown += 1
            if framesShown == 3 { onShown?() }
        }
        switch phase {
        case .opening where elapsed >= timings.openTotal:
            phase = .open
            stopLink()
            render(at: 0)
            if layout.overflows { list.flashScrollIndicators() }
            UIAccessibility.post(notification: .screenChanged, argument: rows.first?.control)
        case .closing where elapsed >= timings.closeTotal:
            finishClosing()
        default:
            break
        }
    }

    private func stopLink() {
        link?.invalidate()
        link = nil
    }

    private func finishClosing() {
        stopLink()
        phase = .closed
        onClosed?()
        onClosed = nil
        if let selection {
            self.selection = nil
            onSelect?(selection)
        }
    }

    // MARK: Reduce Motion

    private func fadeIn() {
        phase = .open
        render(at: 0)
        glass.effect = nil
        clip.alpha = 0
        UIView.animate(withDuration: 0.22, animations: {
            self.glass.effect = Self.glassEffect()
            self.clip.alpha = 1
        }, completion: { _ in
            UIAccessibility.post(notification: .screenChanged, argument: self.rows.first?.control)
        })
    }

    private func fadeOut() {
        phase = .closing
        UIView.animate(withDuration: 0.22, animations: {
            self.glass.effect = nil
            self.clip.alpha = 0
        }, completion: { _ in
            self.finishClosing()
        })
    }

    private static func glassEffect() -> UIGlassEffect {
        let effect = UIGlassEffect(style: .regular)
        effect.isInteractive = false
        return effect
    }

    // MARK: Animation

    private struct Timings {
        let open: Double
        let fly: Double
        let iconBack: Double
        let panelCloseDelay: Double
        let panelClose: Double
        let flyBack: Double
        let stagger: Double
        let staggerBack: Double
        let fadeInDelay: Double
        let count: Int

        var openTotal: Double {
            max(
                open,
                Double(max(0, count - 1)) * stagger + fly,
                fadeInDelay + 220 + Double(max(0, count - 1)) * stagger
            )
        }

        var closeTotal: Double {
            max(
                panelCloseDelay + panelClose,
                iconBack + Double(max(0, count - 1)) * staggerBack + flyBack
            )
        }
    }

    /// Milliseconds, from the approved mockup, opening a little quicker. Partner logos are larger, so they fly a little
    /// longer, and there are no Buy and Sell icons to clear the way for before the glass shrinks.
    private var timings: Timings {
        let flies = hasLogoStack
        return Timings(
            open: 340,
            fly: flies ? 400 : 320,
            iconBack: flies ? 0 : 100,
            panelCloseDelay: flies ? 100 : 140,
            panelClose: 320,
            flyBack: 340,
            stagger: 30,
            staggerBack: 30,
            fadeInDelay: 220,
            count: rows.count
        )
    }

    /// Poses everything `ms` milliseconds into the current phase. Open, it's at rest.
    private func render(at ms: Double) {
        let tm = timings
        let opening = phase == .opening
        let closing = phase == .closing
        let atRest = !opening && !closing
        let panel = layout.panel

        // The glass, growing out of the button with the slightest overshoot, and shrinking back.
        let shape: Shape
        let fillAlpha: CGFloat
        if atRest {
            shape = panel
            fillAlpha = 0
        } else if opening {
            let t = clamp(ms / tm.open)
            shape = Shape.mix(
                layout.buttonShape,
                panel,
                lead: glassEase(ahead(t)),
                lag: glassEase(behind(t))
            )
            fillAlpha = 1 - CGFloat(inOut(clamp(ms / (tm.open * 0.75))))
        } else {
            let t = clamp((ms - tm.panelCloseDelay) / tm.panelClose)
            // The same sweep backward: the axis that grew last shrinks first.
            shape = Shape.mix(
                panel,
                layout.buttonShape,
                lead: inOut(behind(t)),
                lag: inOut(ahead(t))
            )
            fillAlpha = CGFloat(inOut(clamp((t - 0.25) / 0.75)))
        }
        apply(shape)
        fill.alpha = spec.prominent ? fillAlpha : 0
        if glass.effect == nil, !reduceMotion { glass.effect = Self.glassEffect() }

        // The header and labels fade in once the glass has mostly grown, and out first.
        header.alpha = CGFloat(fade(ms, delay: tm.fadeInDelay, duration: 160, outDuration: 100))
        header.frame = layout.header.offsetBy(dx: -shape.rect.minX, dy: -shape.rect.minY)
        list.frame = layout.list.offsetBy(dx: -shape.rect.minX, dy: -shape.rect.minY)
        let scroll = self.scroll
        let origin = layout.list.origin

        let count = rows.count
        var logos: [FlyingLogo] = []
        for (index, row) in rows.enumerated() {
            let enabledAlpha: CGFloat = row.item.enabled ? 1 : 0.5
            let target = layout.items[index]
            let stagger = opening ? Double(index) * tm.stagger : Double(count - 1 - index) * tm
                .staggerBack

            row.label.alpha = enabledAlpha * CGFloat(fade(
                ms,
                delay: tm.fadeInDelay + stagger,
                duration: 160,
                outDuration: 100
            ))
            row.label.frame = target.label.offsetBy(dx: -origin.x, dy: -origin.y)
            row.control.frame = target.cell.offsetBy(dx: -origin.x, dy: -origin.y)

            // The circles grow in behind their icons as they fly out, and shrink as they fly back.
            var circleT = 1.0
            if !atRest {
                let start = opening ? stagger : tm.iconBack + stagger
                let t = clamp((ms - start) / (opening ? tm.fly : tm.flyBack))
                // Gone in the first half of the way back, ahead of the glass closing in on it.
                circleT = opening ? glide(t) : 1 - inOut(clamp(t / 0.5))
            }
            // From the size of the button it flies out of, as if the button's own circle grows
            // into it, so it doesn't pop in or out at a size of its own.
            let buttonSide = min(layout.buttonShape.rect.width, layout.buttonShape.rect.height)
            let circleScale = lerp(buttonSide / max(target.circleSide, 1), 1, circleT)
            row.circle.alpha = enabledAlpha * CGFloat(min(1, circleT * 2))
            row.circle.bounds = CGRect(x: 0, y: 0, width: target.circleSide, height: target.circleSide)
            row.circle.layer.cornerRadius = target.circleSide / 2
            row.circle.transform = CGAffineTransform(scaleX: circleScale, y: circleScale)

            // The icon, on a curve from where it starts to its place, kept inside the glass. Its
            // place is where it shows on screen, with the list scrolled.
            let source = layout.sources[index]
            let side = target.iconSide
            let place = CGPoint(x: target.center.x, y: target.center.y - scroll)
            var position = place
            var scale: CGFloat = 1
            var alpha: CGFloat = 1
            var colorT: CGFloat = 1
            // How far along the icon is in turning from the button's into its own: the ring cut
            // around a stacked logo, or the half of the button's icon it flies out of.
            var morph: CGFloat = 1
            if !atRest {
                let start = opening ? stagger : tm.iconBack + stagger
                let duration = opening ? tm.fly : tm.flyBack
                let t = clamp((ms - start) / duration)
                let e = opening ? glide(t) : inOut(t)
                let from = opening ? source : Pose(center: place, scale: 1, opacity: 1)
                let to = opening ? Pose(center: place, scale: 1, opacity: 1) : source
                // Along the same path as the glass grows, across ahead of up and down, so the icon
                // stays inside it.
                let lead = opening ? glide(ahead(t)) : inOut(behind(t))
                let lag = opening ? glide(behind(t)) : inOut(ahead(t))
                let across = lead
                let along = lag
                scale = lerp(from.scale, to.scale, e)
                scale = min(scale, (min(shape.rect.width, shape.rect.height) - 2 * Self.inset) / side)
                scale = max(scale, 0.01)
                let point = CGPoint(
                    x: lerp(from.center.x, to.center.x, across),
                    y: lerp(from.center.y, to.center.y, along)
                )
                if spec.prominent {
                    // In step with the fill fading into the glass behind it, so it keeps its
                    // contrast: from the button's icon color on the fill to the labels' on the glass,
                    // crossing quickly where the two would both match what's behind them.
                    let shown = clamp((Double(1 - fillAlpha) - 0.3) / 0.4)
                    colorT = CGFloat(shown * shown * (3 - 2 * shown))
                } else {
                    colorT = CGFloat(opening ? clamp(t / 0.5) : 1 - clamp((t - 0.5) / 0.5))
                }
                morph = CGFloat(opening ? clamp(t / 0.4) : 1 - clamp((t - 0.6) / 0.4))
                // Kept inside by its own size only as it shows: while it's still the part of the
                // button's image it flies out of, that part is what has to fit, and it already does,
                // so pulling it in would bunch up the halves of a split icon as they leave or land.
                let inside = keepInside(point, shape, margin: side * scale / 2 + Self.inset)
                let keep = row.origin == nil ? 1 : morph
                position = CGPoint(
                    x: point.x + (inside.x - point.x) * keep,
                    y: point.y + (inside.y - point.y) * keep
                )
                if source.opacity < 1 {
                    alpha = CGFloat(opening ? clamp((t - 0.25) / 0.4) : 1 - clamp(t / 0.4))
                }
            }
            row.icon.bounds = CGRect(x: 0, y: 0, width: side, height: side)
            row.icon.center = CGPoint(x: position.x - origin.x, y: position.y - origin.y + scroll)
            row.icon.transform = CGAffineTransform(scaleX: scale, y: scale)
            // Behind its icon wherever it flies.
            row.circle.center = row.icon.center
            row.icon.alpha = alpha * enabledAlpha * (row.half == nil ? 1 : morph)
            let tint = mix(layout.startIconColor, spec.labelColor, colorT)
            if !row.isLogo {
                row.icon.tintColor = tint
            }
            // The half of the button's icon, flying with this one and fading into it.
            if let half = row.half, let origin = row.origin {
                let grow = scale / max(source.scale, 0.01)
                let size = half.image?.size ?? .zero
                // Starting at the size the bar draws the button's image, which can differ from the
                // image's own.
                let drawn = buttonImage.width / max(spec.image.size.width, 1)
                half.bounds = CGRect(origin: .zero, size: size)
                half.transform = CGAffineTransform(scaleX: grow * drawn, y: grow * drawn)
                let offset = CGPoint(
                    x: (row.halfCenter.x - (origin.x + origin.width / 2)) * buttonImage.width,
                    y: (row.halfCenter.y - (origin.y + origin.height / 2)) * buttonImage.height
                )
                half.center = CGPoint(
                    x: row.icon.center.x + offset.x * grow,
                    y: row.icon.center.y + offset.y * grow
                )
                half.alpha = (1 - morph) * enabledAlpha
                half.tintColor = tint
            }
            if row.isLogo, let origin = row.origin {
                logos.append(FlyingLogo(
                    row: row,
                    order: Int(origin.order),
                    center: row.icon.center,
                    radius: side * scale / 2,
                    scale: scale,
                    ring: Self.stackGap * (1 - morph)
                ))
            }
        }
        cutRings(logos)
    }

    /// How far the list is scrolled, when its rows don't all fit.
    private var scroll: CGFloat {
        layout.overflows ? list.contentOffset.y : 0
    }

    /// A stacked partner logo as it flies, in the list's coordinates.
    private struct FlyingLogo {
        let row: Row
        let order: Int
        let center: CGPoint
        let radius: CGFloat
        let scale: CGFloat
        /// The ring cut around it from the logos behind, as on the button.
        let ring: CGFloat
    }

    /// Cuts each stacked logo around those in front of it, as the button's image does, so the
    /// logos leave the stack and land back in it without the rings popping in or out.
    private func cutRings(_ logos: [FlyingLogo]) {
        for logo in logos {
            let side = logo.row.icon.bounds.width
            let cuts = logos
                .filter { $0.order < logo.order && $0.ring > 0 }
                .filter { front in
                    hypot(front.center.x - logo.center.x, front.center.y - logo.center.y)
                        < front.radius + front.ring + logo.radius
                }
                .map { front -> CGPath in
                    let radius = (front.radius + front.ring) / logo.scale
                    let center = CGPoint(
                        x: (front.center.x - logo.center.x) / logo.scale + side / 2,
                        y: (front.center.y - logo.center.y) / logo.scale + side / 2
                    )
                    return CGPath(
                        ellipseIn: CGRect(
                            x: center.x - radius,
                            y: center.y - radius,
                            width: radius * 2,
                            height: radius * 2
                        ),
                        transform: nil
                    )
                }
            guard !cuts.isEmpty else {
                logo.row.icon.layer.mask = nil
                continue
            }
            let mask = (logo.row.icon.layer.mask as? CAShapeLayer) ?? CAShapeLayer()
            let cut = cuts.dropFirst().reduce(cuts[0]) { $0.union($1) }
            mask.path = CGPath(rect: CGRect(x: 0, y: 0, width: side, height: side), transform: nil)
                .subtracting(cut)
            logo.row.icon.layer.mask = mask
        }
    }

    /// The ring the button's image cuts around each stacked logo, as drawn in the app.
    private static let stackGap: CGFloat = 1.5

    private func apply(_ shape: Shape) {
        glass.frame = shape.rect
        glass.cornerConfiguration = .corners(radius: .fixed(Double(shape.radius)))
        clip.frame = shape.rect
        clip.layer.cornerRadius = shape.radius
        fill.frame = clip.bounds
    }

    /// Whether the button shows stacked partner logos, which fly out of it.
    private var hasLogoStack: Bool {
        !spec.origins.isEmpty && spec.image.renderingMode == .alwaysOriginal
    }

    /// How far flying icons keep from the glass's edge.
    private static let inset: CGFloat = 4

    /// An item's opacity `ms` into the phase: fading in after `delay` as the menu opens, out at once
    /// as it closes, and shown at rest.
    private func fade(_ ms: Double, delay: Double, duration: Double, outDuration: Double) -> Double {
        switch phase {
        case .opening: clamp((ms - delay) / duration)
        case .closing: 1 - clamp(ms / outDuration)
        default: 1
        }
    }

    /// Clamps `point` into `shape` inset by `margin`, rounding its corners too.
    private func keepInside(_ point: CGPoint, _ shape: Shape, margin: CGFloat) -> CGPoint {
        let rect = shape.rect
        let left = rect.minX + margin, right = rect.maxX - margin
        let top = rect.minY + margin, bottom = rect.maxY - margin
        var x = left > right ? (left + right) / 2 : min(max(point.x, left), right)
        var y = top > bottom ? (top + bottom) / 2 : min(max(point.y, top), bottom)
        let radius = max(0, min(shape.radius - margin, (right - left) / 2, (bottom - top) / 2))
        let cx = x < left + radius ? left + radius : (x > right - radius ? right - radius : x)
        let cy = y < top + radius ? top + radius : (y > bottom - radius ? bottom - radius : y)
        if cx != x, cy != y {
            let dx = x - cx, dy = y - cy
            let distance = hypot(dx, dy)
            if distance > radius {
                x = cx + dx / distance * radius
                y = cy + dy / distance * radius
            }
        }
        return CGPoint(x: x, y: y)
    }
}

// MARK: - Rows

@available(iOS 26.0, *)
private final class Row {
    private(set) var item: VerticalBarItemSpec
    let isLogo: Bool
    let icon = UIImageView()
    let circle = UIView()
    let label = UILabel()
    let control = RowControl()
    /// Where it starts in the button's image, if it flies out of it.
    let origin: VerticalBarMenuOrigin?
    /// The half of the button's split icon this one flies out of, such as Send's up arrow, and
    /// its center in the button's image, as fractions of its size.
    let half: UIImageView?
    let halfCenter: CGPoint

    init(item: VerticalBarItemSpec, spec: VerticalBarMenuSpec, origin: VerticalBarMenuOrigin?) {
        self.item = item
        self.origin = origin
        isLogo = item.image.renderingMode == .alwaysOriginal
        let isLeft = origin.map { $0.x + $0.width / 2 < 0.5 } ?? true
        halfCenter = CGPoint(x: isLeft ? 0.25 : 0.75, y: 0.5)
        half = origin != nil && !isLogo && spec.image.renderingMode != .alwaysOriginal
            ? Self.half(of: spec.image, left: isLeft).map(UIImageView.init(image:))
            : nil
        half?.isUserInteractionEnabled = false
        // Decoded now, so a logo doesn't take a frame or two to show as the menu starts to open.
        icon.image = item.image.preparingForDisplay()?.withRenderingMode(item.image.renderingMode)
            ?? item.image
        icon.contentMode = .scaleAspectFit
        icon.isUserInteractionEnabled = false
        if isLogo {
            icon.clipsToBounds = true
            icon.layer.cornerCurve = .circular
        }
        circle.backgroundColor = spec.circleColor
        circle.isUserInteractionEnabled = false
        circle.isHidden = isLogo
        label.text = item.title
        label.textColor = spec.labelColor
        label.isAccessibilityElement = false
        control.isAccessibilityElement = true
        control.accessibilityLabel = item.title
        control.onHighlight = { [weak self] highlighted in
            guard let self else { return }
            let alpha: CGFloat = highlighted ? 0.5 : 1
            for view in [icon, circle, label] as [UIView] {
                view.layer.opacity = Float(alpha)
            }
        }
        update(item: item)
    }

    /// The left or right half of `image`, as a template.
    private static func half(of image: UIImage, left: Bool) -> UIImage? {
        guard let cgImage = image.cgImage else { return nil }
        let width = cgImage.width / 2
        let rect = CGRect(x: left ? 0 : cgImage.width - width, y: 0, width: width, height: cgImage.height)
        return cgImage.cropping(to: rect).map {
            UIImage(cgImage: $0, scale: image.scale, orientation: image.imageOrientation)
                .withRenderingMode(.alwaysTemplate)
        }
    }

    func update(item: VerticalBarItemSpec) {
        self.item = item
        control.isEnabled = item.enabled
        control.accessibilityTraits = item.enabled ? .button : [.button, .notEnabled]
    }

    func applyLayout(_ layout: Layout) {
        label.font = layout.labelFont
        label.textAlignment = layout.isTray ? .center : .natural
        label.numberOfLines = layout.isTray ? 1 : 0
        // Logos are drawn as circles already; rounded too in case one isn't.
        if isLogo, let side = layout.items.first?.iconSide {
            icon.layer.cornerRadius = side / 2
        }
    }
}

/// An item's touch target and accessibility element, over its whole cell.
/// Scrolls even when a drag starts on a row, which fills the list's width.
private final class MenuList: UIScrollView {
    override func touchesShouldCancel(in view: UIView) -> Bool {
        true
    }
}

private final class RowControl: UIControl {
    var onHighlight: ((Bool) -> Void)?

    override var isHighlighted: Bool {
        didSet { onHighlight?(isHighlighted) }
    }
}

// MARK: - Layout

/// A rounded rectangle, the glass's shape.
private struct Shape {
    var rect: CGRect = .zero
    var radius: CGFloat = 0

    /// Mixes the shapes, across by `lead` and up and down by `lag`.
    static func mix(_ a: Shape, _ b: Shape, lead: Double, lag: Double) -> Shape {
        let ex = lead
        let ey = lag
        let rect = CGRect(
            x: lerp(a.rect.minX, b.rect.minX, ex),
            y: lerp(a.rect.minY, b.rect.minY, ey),
            width: max(0, lerp(a.rect.width, b.rect.width, ex)),
            height: max(0, lerp(a.rect.height, b.rect.height, ey))
        )
        let radius = max(0, lerp(a.radius, b.radius, (ex + ey) / 2))
        return Shape(rect: rect, radius: min(radius, min(rect.width, rect.height) / 2))
    }
}

/// Where an icon starts: its center, its scale against its place in the menu, and its opacity.
private struct Pose {
    var center: CGPoint
    var scale: CGFloat
    var opacity: CGFloat
}

private struct ItemLayout {
    var center: CGPoint = .zero
    var circleSide: CGFloat = 0
    var iconSide: CGFloat = 0
    var label: CGRect = .zero
    var cell: CGRect = .zero
}

/// The menu's layout, in the overlay's coordinates: folded, a list of rows; unfolded, where there's
/// room and the text isn't too large, a tray of items side by side.
@available(iOS 26.0, *)
private struct Layout {
    var isTray = false
    var panel = Shape()
    var buttonShape = Shape()
    var header: CGRect = .zero
    /// The rows' frame: the whole panel, or below the header when they scroll.
    var list: CGRect = .zero
    var listContentHeight: CGFloat = 0
    /// Whether the rows are too tall for the screen, and scroll below the header.
    var overflows = false
    var items: [ItemLayout] = []
    var sources: [Pose] = []
    var labelFont = UIFont.systemFont(ofSize: 17)
    var startIconColor = UIColor.white

    init() {}

    init(
        spec: VerticalBarMenuSpec,
        rows: [Row],
        header: UILabel,
        button: CGRect,
        buttonImage imageFrame: CGRect,
        bounds: CGRect,
        traits: UITraitCollection
    ) {
        let margin: CGFloat = 12
        let large = traits.preferredContentSizeCategory.isAccessibilityCategory
        let headerFont = Self.mono(13, traits: traits)
        header.font = headerFont
        header.attributedText = NSAttributedString(
            string: spec.title.uppercased(),
            attributes: [.font: headerFont, .kern: 13 * 0.06, .foregroundColor: spec.headerColor]
        )
        let headerHeight = max(44, ceil(headerFont.lineHeight) + 26)
        let titles = rows.map(\.item.title)
        startIconColor = spec.prominent ? spec.iconColor : spec.tint

        // Unfolded: a tray, with columns wide enough that labels never run into each other.
        let trayFont = Self.mono(15, traits: traits)
        let widest = titles.map { Self.width(of: $0, font: trayFont) }.max() ?? 0
        let column = max(72, ceil(widest) + 8)
        let gap: CGFloat = 14
        let count = CGFloat(rows.count)
        let trayWidth = 40 + count * column + max(0, count - 1) * gap
        isTray = bounds.width >= 600 && !large && trayWidth <= bounds.width - 2 * margin

        var size: CGSize
        if isTray {
            labelFont = trayFont
            let labelHeight = ceil(trayFont.lineHeight)
            size = CGSize(width: trayWidth, height: headerHeight + 64 + 10 + labelHeight + 14)
            panel.radius = 34
        } else {
            labelFont = Self.mono(17, traits: traits)
            let labelWidth = titles.map { Self.width(of: $0, font: labelFont) }.max() ?? 0
            let width = min(max(284, 18 + 48 + 16 + ceil(labelWidth) + 20), bounds.width - 2 * margin)
            size = CGSize(width: width, height: 0)
            panel.radius = 30
        }

        // Rows grow with the text, so their labels can wrap at large sizes.
        let listLabelWidth = size.width - (18 + 48 + 16) - 20
        let rowHeights = rows.map { row -> CGFloat in
            let text = (row.item.title as NSString).boundingRect(
                with: CGSize(width: listLabelWidth, height: .greatestFiniteMagnitude),
                options: .usesLineFragmentOrigin,
                attributes: [.font: labelFont],
                context: nil
            )
            return max(62, ceil(text.height) + 24)
        }
        var natural = size.height
        if !isTray {
            natural = headerHeight + rowHeights.reduce(0, +) + 10
            // Up to four rows show at once, and any more scroll, ending on a whole row.
            size.height = rows.count > Self.maxVisibleRows
                ? headerHeight + rowHeights.prefix(Self.maxVisibleRows).reduce(0, +)
                : natural
        }
        size.height = min(size.height, bounds.height - 2 * margin)
        overflows = natural > size.height

        // Grows out of the button: its outer and bottom edges line up with the button's, toward the
        // middle of the screen, and it moves only as far as it must to stay on screen.
        let barOnRight = button.midX > bounds.midX
        var origin = CGPoint(
            x: barOnRight ? button.maxX - size.width : button.minX,
            y: button.maxY - size.height
        )
        if origin.y < bounds.minY + margin {
            origin.y = min(button.minY, bounds.maxY - margin - size.height)
        }
        origin.x = min(max(origin.x, bounds.minX + margin), bounds.maxX - margin - size.width)
        origin.y = max(origin.y, bounds.minY + margin)
        panel.rect = CGRect(origin: origin, size: size)
        let p = panel.rect
        if overflows {
            list = CGRect(x: p.minX, y: p.minY + headerHeight, width: p.width, height: p.height - headerHeight)
            listContentHeight = natural - headerHeight
        } else {
            list = p
            listContentHeight = p.height
        }

        self.header = CGRect(
            x: p.minX + 20,
            y: p.minY + 16,
            width: p.width - 40,
            height: ceil(headerFont.lineHeight)
        )

        var rowTop = p.minY + headerHeight
        items = rows.enumerated().map { index, row in
            var item = ItemLayout()
            if isTray {
                let cx = p.minX + 20 + CGFloat(index) * (column + gap) + column / 2
                item.center = CGPoint(x: cx, y: p.minY + headerHeight + 32)
                item.circleSide = 64
                item.iconSide = row.isLogo ? 64 : 28
                let labelHeight = ceil(labelFont.lineHeight)
                item.label = CGRect(
                    x: cx - column / 2,
                    y: p.minY + headerHeight + 64 + 10,
                    width: column,
                    height: labelHeight
                )
                item.cell = CGRect(
                    x: cx - (column + gap) / 2,
                    y: p.minY + headerHeight - 6,
                    width: column + gap,
                    height: 64 + 10 + labelHeight + 12
                )
            } else {
                let height = rowHeights[index]
                item.center = CGPoint(x: p.minX + 18 + 24, y: rowTop + height / 2)
                item.circleSide = 48
                item.iconSide = row.isLogo ? 48 : 24
                item.label = CGRect(
                    x: p.minX + 18 + 48 + 16,
                    y: rowTop,
                    width: listLabelWidth,
                    height: height
                )
                item.cell = CGRect(x: p.minX, y: rowTop, width: p.width, height: height)
                rowTop += height
            }
            return item
        }

        aim(at: button, image: imageFrame, spec: spec, rows: rows)
    }

    /// Sets the button the glass grows out of, and that the icons fly out of and back into: each
    /// one's spot in the button's image, or, for those without one, the middle of the button (Buy
    /// and Sell), or its own place (partners past the first three).
    mutating func aim(at button: CGRect, image imageFrame: CGRect, spec: VerticalBarMenuSpec, rows: [Row]) {
        buttonShape = Shape(rect: button, radius: min(button.width, button.height) / 2)
        let emergesFromButton = spec.image.renderingMode != .alwaysOriginal
        sources = rows.enumerated().map { index, row in
            let target = items[index]
            if let origin = spec.origins[row.item.key] {
                let rect = CGRect(
                    x: imageFrame.minX + origin.x * imageFrame.width,
                    y: imageFrame.minY + origin.y * imageFrame.height,
                    width: origin.width * imageFrame.width,
                    height: origin.height * imageFrame.height
                )
                return Pose(
                    center: CGPoint(x: rect.midX, y: rect.midY),
                    scale: rect.width / target.iconSide,
                    opacity: 1
                )
            }
            if emergesFromButton {
                return Pose(center: CGPoint(x: button.midX, y: button.midY), scale: 0.25, opacity: 0)
            }
            return Pose(
                center: CGPoint(x: target.center.x, y: target.center.y + 10),
                scale: 0.9,
                opacity: 0
            )
        }
    }

    /// How many rows the list shows before it scrolls.
    static let maxVisibleRows = 4

    /// The app's mono type, Cash Sans Mono, scaled with the user's text size.
    static func mono(_ size: CGFloat, traits: UITraitCollection) -> UIFont {
        let font = UIFont(name: "CashSansMono-Regular", size: size)
            ?? .monospacedSystemFont(ofSize: size, weight: .regular)
        return UIFontMetrics(forTextStyle: .body).scaledFont(for: font, compatibleWith: traits)
    }

    static func width(of text: String, font: UIFont) -> CGFloat {
        (text as NSString).size(withAttributes: [.font: font]).width
    }
}

// MARK: - Easing

/// Eases out with the slightest overshoot, so the glass settles rather than bounces.
private func glassEase(_ t: Double) -> Double {
    let c1 = 0.35, c3 = c1 + 1
    return 1 + c3 * pow(t - 1, 3) + c1 * pow(t - 1, 2)
}

/// Eases out with no overshoot, for the icons.
private func glide(_ t: Double) -> Double { 1 - pow(1 - t, 4) }

private func inOut(_ t: Double) -> Double {
    t < 0.5 ? 4 * t * t * t : 1 - pow(-2 * t + 2, 3) / 2
}

/// How far the glass grows across, out of the bar, ahead of up and down, so its far corner sweeps
/// out along a curve, as the system's menus do, rather than in a straight line. 0 is in step. The
/// axes stay within (1 + sweep) / (1 - sweep) of each other's progress, so the glass never turns
/// into a sliver.
private let sweep = 0.38

/// Progress `t`, a little ahead of itself in the middle, for the axis that leads.
private func ahead(_ t: Double) -> Double { t + sweep * t * (1 - t) }

/// Progress `t`, a little behind itself in the middle, for the axis that follows.
private func behind(_ t: Double) -> Double { t - sweep * t * (1 - t) }

private func clamp(_ value: Double) -> Double { min(1, max(0, value)) }

private func lerp(_ a: CGFloat, _ b: CGFloat, _ t: Double) -> CGFloat { a + (b - a) * CGFloat(t) }

private func mix(_ a: UIColor, _ b: UIColor, _ t: CGFloat) -> UIColor {
    var (ar, ag, ab, aa): (CGFloat, CGFloat, CGFloat, CGFloat) = (0, 0, 0, 0)
    var (br, bg, bb, ba): (CGFloat, CGFloat, CGFloat, CGFloat) = (0, 0, 0, 0)
    a.getRed(&ar, green: &ag, blue: &ab, alpha: &aa)
    b.getRed(&br, green: &bg, blue: &bb, alpha: &ba)
    return UIColor(
        red: ar + (br - ar) * t,
        green: ag + (bg - ag) * t,
        blue: ab + (bb - ab) * t,
        alpha: aa + (ba - aa) * t
    )
}

@available(iOS 26.0, *)
private extension VerticalBarMenuSpec {
    /// Whether the menu would look the same as `other`, apart from which items are enabled. Images
    /// compare by identity: the app converts each drawn icon once, and redraws it only when it
    /// changes, such as when a partner's logo loads.
    func looksLike(_ other: VerticalBarMenuSpec) -> Bool {
        title == other.title
            && image === other.image
            && tint == other.tint
            && prominent == other.prominent
            && iconColor == other.iconColor
            && labelColor == other.labelColor
            && headerColor == other.headerColor
            && circleColor == other.circleColor
            && origins == other.origins
            && items.count == other.items.count
            && zip(items, other.items).allSatisfy { item, old in
                item.key == old.key
                    && item.title == old.title
                    && item.image === old.image
            }
    }
}
